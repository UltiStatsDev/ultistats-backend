package com.github.mihanizzm.ultistats.shadow

import com.github.mihanizzm.ultistats.model.MatchStatus
import com.github.mihanizzm.ultistats.model.PointLineupPlayer
import com.github.mihanizzm.ultistats.model.events.AnnouncementStartEvent
import com.github.mihanizzm.ultistats.model.events.Event
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.EventType.*
import com.github.mihanizzm.ultistats.model.events.OnePlayerEvent
import com.github.mihanizzm.ultistats.model.events.PointTimeline
import com.github.mihanizzm.ultistats.model.events.StoredEvent
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import com.github.mihanizzm.ultistats.model.events.actorId
import com.github.mihanizzm.ultistats.model.events.afterSubstitution
import com.github.mihanizzm.ultistats.model.events.substitutions
import com.github.mihanizzm.ultistats.model.events.scoringTeam
import com.github.mihanizzm.ultistats.validation.event.EventHolderPolicy
import com.github.mihanizzm.ultistats.validation.event.EventSequenceDecision
import com.github.mihanizzm.ultistats.validation.event.EventSequencePolicy
import com.github.mihanizzm.ultistats.validation.event.EventSequenceState
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import org.ultistats.engine.Command
import org.ultistats.engine.Event as EngineEvent
import org.ultistats.engine.EventId
import org.ultistats.engine.LineupRead
import org.ultistats.engine.LineupSnapshot
import org.ultistats.engine.MatchState
import org.ultistats.engine.MatchTime
import org.ultistats.engine.ParticipantId
import org.ultistats.engine.Phase
import org.ultistats.engine.Play
import org.ultistats.engine.RallyBoundary
import org.ultistats.engine.TeamId
import org.ultistats.engine.Transition
import org.ultistats.engine.apply
import org.ultistats.engine.eligible
import org.ultistats.engine.replayEvent
import org.ultistats.engine.startMatch
import java.time.Instant
import java.util.UUID

@Component
@ConditionalOnProperty(name = ["ultistats.match.engine.shadow.enabled"], havingValue = "true")
internal class JvmMatchShadowComparator : ShadowComparator {
    private val sequence = EventSequencePolicy()

    override fun compare(prefix: ShadowPrefix, attempt: ShadowAttempt): ShadowReport {
        val candidate = attempt.candidate.event
        val action = if (attempt.undo) "UNDO" else candidate.type.name
        val discrepancies = mutableMapOf<UUID, String>()
        var discrepantJournal = emptyList<EngineEvent>()
        fun retainedIds() = discrepantJournal.map { UUID.fromString(it.id.value) }
        fun uncovered(reason: String) = gap(action, attempt.current, reason).copy(
            replayDiscrepancies = discrepancies.toMap(), retainedHistoryIds = retainedIds(),
        )
        val unsupported = prefix.events.any { it.event.type !in SUPPORTED }
        if (unsupported) return uncovered("UNSUPPORTED_PREFIX")
        if (candidate.type !in SUPPORTED) return uncovered("UNSUPPORTED_EVENT")
        if (prefix.events.any { !it.event.hasRosterActors(prefix.roster) }) return uncovered("UNSUPPORTED_PREFIX_ACTOR")
        if (!candidate.hasRosterActors(prefix.roster)) return uncovered("UNSUPPORTED_ACTOR")

        val firstPull = (prefix.events.firstOrNull()?.event ?: candidate) as? OnePlayerEvent
        val pulling = firstPull?.takeIf { it.type == PULL }?.let { prefix.roster[it.participant] }
            ?: return uncovered("OPENING_PULL_UNAVAILABLE")
        val receiving = prefix.roster.values.toSet().let { teams ->
            teams.singleOrNull { it != pulling }
        } ?: return uncovered("ROSTER_TEAMS_UNAVAILABLE")
        val receivingTeam = TeamId(receiving.toString())
        val pullingTeam = TeamId(pulling.toString())
        val roster = prefix.roster.map { (id, team) -> id.participant() to TeamId(team.toString()) }.toMap()
        val trial = if (attempt.undo) prefix.events else prefix.events + attempt.candidate
        val pointByOpening = PointTimeline.from(prefix.matchId, MatchStatus.IN_PROGRESS, trial)
            .associateBy { it.openingEventId?.toString() }

        fun lineupAt(state: MatchState): LineupRead? {
            val opening = (state.boundary as? RallyBoundary.AfterGoal)?.goal?.value
            val point = pointByOpening[opening] ?: return null
            val saved = prefix.lineups[point.pointId] ?: return LineupRead.Absent
            if (saved.teams.any { team -> team.entries.any { it !is PointLineupPlayer } }) return null
            val active = saved.teams.flatMap { team ->
                team.entries.map { it.actorId.participant() to TeamId(team.teamId.toString()) }
            }.toMap()
            return LineupRead.Confirmed(LineupSnapshot(state.boundary, saved.revision, active))
        }

        fun confirmedAtBoundary(state: MatchState): MatchState? {
            if (state.phase != Phase.AWAITING_PULL) return state
            val lineup = lineupAt(state) ?: return null
            val observed = apply(state, Command.ObserveLineup(state.boundary, lineup))
            return (observed as? Transition.Applied)?.state
        }

        var state = startMatch(receivingTeam, pullingTeam, roster, pullingTeam)
        val committedCount = prefix.events.size - attempt.stagedCount
        for ((index, record) in prefix.events.withIndex()) {
            state = confirmedAtBoundary(state) ?: return uncovered("PREFIX_LINEUP_UNAVAILABLE")
            if (index >= committedCount) {
                val staged = apply(state, state.record(record))
                if (staged is Transition.Rejected) return uncovered("STAGED_PREFIX_REJECTED")
                state = staged.state
            } else {
                val replayed = replayEvent(state, record.engineEvent(state))
                if (replayed.transition is Transition.Rejected) return uncovered("PREFIX_REJECTED")
                replayed.discrepancy?.let { discrepancies[UUID.fromString(it.eventId.value)] = it.reason.name }
                state = replayed.transition.state
                if (discrepancies.isNotEmpty()) discrepantJournal = state.journal
            }
        }
        state = confirmedAtBoundary(state) ?: return uncovered("LINEUP_UNAVAILABLE")
        val command = if (attempt.undo) {
            Command.UndoLast(EventId(attempt.candidate.id.toString()), state.journalRevision)
        } else state.record(attempt.candidate)
        val transition = apply(state, command)
        val engineAccepted = transition is Transition.Applied
        val currentAccepted = attempt.current == CurrentDecision.ACCEPTED
        val engineAfter = confirmedAtBoundary(transition.state) ?: return uncovered("RESULT_LINEUP_UNAVAILABLE")
        val currentEvents = when {
            !currentAccepted -> prefix.events
            attempt.undo -> prefix.events.dropLast(1)
            else -> trial
        }
        val currentPhase = (sequence.validate(currentEvents.map { it.event }) as? EventSequenceDecision.Allowed)
            ?.state?.phase() ?: return uncovered("PHASE_UNAVAILABLE")
        val sideOrder = listOf(receiving, pulling)
        val goals = currentEvents.mapNotNull { it.event.scoringTeam(prefix.roster::get) }
        val currentScore = sideOrder.map { team -> goals.count { it == team } }
        val engineScore = listOf(receivingTeam, pullingTeam).map(engineAfter.score::getValue)
        val currentPoint = PointTimeline.from(prefix.matchId, MatchStatus.IN_PROGRESS, currentEvents).last()
        val confirmed = prefix.lineups[currentPoint.pointId]
        val currentLineup = confirmed?.revision
        val engineLineup = engineAfter.lineupVersion?.snapshot
        val restoredReceivers = if (attempt.undo && candidate.type == GOAL && engineAccepted &&
            confirmed != null && engineAfter.holder != null
        ) {
            val pointEvents = currentEvents.takeLastWhile { it.id != currentPoint.openingEventId }
            val effective = pointEvents.substitutions().fold(confirmed.teams) { teams, replacement ->
                teams.afterSubstitution(replacement)
            }
            val engineEligible = eligible(engineAfter).eligibleReceivers + requireNotNull(engineAfter.holder)
            effective.single { it.teamId.toString() == engineAfter.possession?.value }.entries
                .map { it.actorId.participant() }.toSet() == engineEligible
        } else null
        val currentHolder = currentEvents.fold(null as UUID?) { holder, event -> EventHolderPolicy.holderAfter(holder, event.event) }
        val comparable = mutableListOf("decision", "phase", "score", "lineup", "holder", "possession", "active_journal")
        if (restoredReceivers != null) comparable.add("restored_receiving_lineup")
        val actorMismatch = if (engineAccepted && currentAccepted && !attempt.undo) {
            comparable.add("event")
            comparable.add("actors")
            if (candidate.type == GOAL) comparable.add("assist_and_scorer")
            val actual = engineAfter.journal.lastOrNull()
            actual?.id != EventId(attempt.candidate.id.toString()) || actual.play != candidate.play()
        } else false
        val difference = when {
            currentAccepted != engineAccepted -> (transition as? Transition.Rejected)?.reason?.name ?: "DECISION"
            currentPhase != engineAfter.phase -> "PHASE"
            currentScore != engineScore -> "SCORE"
            currentLineup != engineLineup || restoredReceivers == false -> "LINEUP"
            currentHolder?.toString() != engineAfter.holder?.value -> "HOLDER"
            currentHolder?.let(prefix.roster::get)?.toString() != engineAfter.possession?.value -> "POSSESSION"
            currentEvents.map { it.id.toString() } != engineAfter.journal.map { it.id.value } -> "ACTIVE_JOURNAL"
            actorMismatch -> "EVENT_ATTRIBUTION"
            discrepancies.isNotEmpty() -> "HISTORICAL_DISCREPANCY"
            else -> null
        }
        val lastPlay = engineAfter.journal.lastOrNull()?.play
        val holder = when {
            engineAfter.holder == null -> "NONE"
            lastPlay is Play.Pickup && engineAfter.holder == lastPlay.player -> "LAST_PICKUP"
            lastPlay is Play.Pass && engineAfter.holder == lastPlay.to -> "LAST_RECEIVER"
            lastPlay is Play.PossessionSet && engineAfter.holder == lastPlay.player -> "LAST_POSSESSION_SET"
            else -> "OTHER"
        }
        fun TeamId.side() = if (this == receivingTeam) "FIRST_RECEIVING" else "FIRST_PULLING"
        return ShadowReport(
            action, attempt.current, if (difference == null) "MATCH" else "DIFFERENCE",
            difference ?: (transition as? Transition.Rejected)?.reason?.name,
            if (engineAccepted) "ACCEPTED" else "REJECTED",
            comparable, currentPhase.name, engineAfter.phase.name, currentScore, engineScore, holder,
            engineAfter.possession?.side(),
            if (engineAfter.receivingTeam == receivingTeam) pullingTeam.side() else receivingTeam.side(),
            if (engineLineup == null) "ABSENT" else "CONFIRMED",
            if (state.lineupVersion == null) "ABSENT" else "CONFIRMED",
            replayDiscrepancies = discrepancies.toMap(),
            retainedHistoryIds = retainedIds(),
        )
    }

    private fun EventSequenceState.phase(): Phase? = when (this) {
        EventSequenceState.BeforeFirstPull, EventSequenceState.PointEnded -> Phase.AWAITING_PULL
        EventSequenceState.PullInFlight, EventSequenceState.PickupRequired -> Phase.AWAITING_PICKUP
        EventSequenceState.PossessionActive -> Phase.IN_POSSESSION
        is EventSequenceState.Announcement -> Phase.ANNOUNCEMENT
        else -> null
    }

    private fun MatchState.record(stored: StoredEvent) = stored.engineEvent(this).let { event ->
        Command.Record(event.id, event.boundary, event.lineupVersion, event.play)
    }

    private fun Event.hasRosterActors(roster: Map<UUID, UUID>) = when (this) {
        is OnePlayerEvent -> participant in roster
        is TwoPlayerEvent -> fromParticipant in roster && toParticipant in roster
        is AnnouncementStartEvent -> true
        else -> type == ANNOUNCEMENT_END
    }

    private companion object {
        val SUPPORTED: Set<EventType> =
            setOf(PULL, BRICK, PICKUP, PASS, GOAL, PLAYER_SUBSTITUTION, POSSESSION_SET, ANNOUNCEMENT_START, ANNOUNCEMENT_END)
    }
}

private fun UUID.participant() = ParticipantId(toString())

internal fun Instant.engineTime() = MatchTime(epochSecond, nano)

internal fun StoredEvent.engineEvent(state: MatchState) =
    EngineEvent(EventId(id.toString()), state.boundary, state.lineupVersion, event.play())

private fun Event.play(): Play = when (type) {
    PULL -> Play.Pull((this as OnePlayerEvent).participant.participant())
    BRICK -> Play.Brick((this as OnePlayerEvent).participant.participant())
    PICKUP -> Play.Pickup((this as OnePlayerEvent).participant.participant())
    POSSESSION_SET -> Play.PossessionSet((this as OnePlayerEvent).participant.participant())
    ANNOUNCEMENT_START -> (this as AnnouncementStartEvent).let {
        Play.AnnouncementStart(it.team?.let { team -> TeamId(team.toString()) }, occurredAt.engineTime())
    }
    ANNOUNCEMENT_END -> Play.AnnouncementEnd(occurredAt.engineTime())
    PASS -> (this as TwoPlayerEvent).let { Play.Pass(it.fromParticipant.participant(), it.toParticipant.participant()) }
    GOAL -> (this as TwoPlayerEvent).let { Play.Goal(it.fromParticipant.participant(), it.toParticipant.participant()) }
    PLAYER_SUBSTITUTION -> (this as TwoPlayerEvent).let {
        Play.Substitute(it.fromParticipant.participant(), it.toParticipant.participant())
    }
    else -> error("Event is outside the match engine subset")
}
