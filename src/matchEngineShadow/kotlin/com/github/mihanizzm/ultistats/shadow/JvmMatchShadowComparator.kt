package com.github.mihanizzm.ultistats.shadow

import com.github.mihanizzm.ultistats.model.MatchStatus
import com.github.mihanizzm.ultistats.model.events.AnnouncementStartEvent
import com.github.mihanizzm.ultistats.model.events.Event
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.EventType.*
import com.github.mihanizzm.ultistats.model.events.OnePlayerEvent
import com.github.mihanizzm.ultistats.model.events.PointTimeline
import com.github.mihanizzm.ultistats.model.events.StoredEvent
import com.github.mihanizzm.ultistats.model.events.TeamEvent
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import com.github.mihanizzm.ultistats.model.events.actorId
import com.github.mihanizzm.ultistats.model.events.afterSubstitution
import com.github.mihanizzm.ultistats.model.events.scoringTeam
import com.github.mihanizzm.ultistats.repository.jpa.IntroducedPointSlot
import com.github.mihanizzm.ultistats.validation.event.EventHolderPolicy
import com.github.mihanizzm.ultistats.validation.event.EventSequenceDecision
import com.github.mihanizzm.ultistats.validation.event.EventSequencePolicy
import com.github.mihanizzm.ultistats.validation.event.EventSequenceState
import com.github.mihanizzm.ultistats.validation.event.FirstPickupPolicy
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import org.ultistats.engine.BlockKind
import org.ultistats.engine.Command
import org.ultistats.engine.Event as EngineEvent
import org.ultistats.engine.EventId
import org.ultistats.engine.MatchState
import org.ultistats.engine.MatchTime
import org.ultistats.engine.Phase
import org.ultistats.engine.Play
import org.ultistats.engine.RallyBoundary
import org.ultistats.engine.ReplayWarning
import org.ultistats.engine.TeamId
import org.ultistats.engine.Transition
import org.ultistats.engine.apply
import org.ultistats.engine.applyLegacyAnnouncement
import org.ultistats.engine.eligible
import org.ultistats.engine.replayEvent
import org.ultistats.engine.startMatch
import java.time.Instant
import java.util.UUID

@Component
@ConditionalOnProperty(name = ["ultistats.match.engine.shadow.enabled"], havingValue = "true")
internal class JvmMatchShadowComparator : ShadowComparator {
    private val sequence = EventSequencePolicy()

    override fun compare(prefix: ShadowPrefix, attempt: ShadowAttempt): ShadowReport =
        compare(prefix, attempt, ::replayStoredEvent)

    internal fun compare(
        prefix: ShadowPrefix,
        attempt: ShadowAttempt,
        replay: (MatchState, EngineEvent) -> ReplayObservation,
    ): ShadowReport {
        val candidate = attempt.candidate.event
        val action = if (attempt.undo) "UNDO" else candidate.type.name
        if (prefix.events.any { it.event.type !in SUPPORTED }) return gap(action, attempt.current, "UNSUPPORTED_PREFIX")
        if (candidate.type !in SUPPORTED) return gap(action, attempt.current, "UNSUPPORTED_EVENT")
        if (prefix.events.any { it.event.type in TIMEOUT_TYPES && it.event !is TeamEvent }) {
            return gap(action, attempt.current, "HISTORICAL_TIMEOUT_TEAM_UNAVAILABLE")
        }
        val trial = if (attempt.undo) prefix.events else prefix.events + attempt.candidate
        val slots = ShadowPointSlots(prefix, trial)
        if (slots.hasUnknownCollision) return gap(action, attempt.current, "UNKNOWN_ACTOR_COLLISION")
        val committedCount = prefix.events.size - attempt.stagedCount
        for ((index, record) in prefix.events.withIndex()) {
            slots.gapFor(record, committed = index < committedCount, accepted = true)?.let {
                return gap(action, attempt.current, it)
            }
        }
        if (!attempt.undo) {
            slots.gapFor(attempt.candidate, committed = false, accepted = attempt.current == CurrentDecision.ACCEPTED,
                createsReserve = attempt.createsReserve)?.let { return gap(action, attempt.current, it) }
        }

        val teams = prefix.roster.values.distinct().sorted()
        if (teams.size != 2) return gap(action, attempt.current, "ROSTER_TEAMS_UNAVAILABLE")
        if (prefix.unknownTeams.values.any { it !in teams }) return gap(action, attempt.current, "UNKNOWN_TEAM_UNAVAILABLE")
        val prefixPull = prefix.events.firstOrNull { it.event.type == PULL }
        val acceptedPull = prefixPull ?: attempt.candidate.takeIf {
            candidate.type == PULL && attempt.current == CurrentDecision.ACCEPTED
        }
        val pulling = acceptedPull?.let { slots.teamAt(it, (it.event as OnePlayerEvent).participant) }
        if (pulling != null && pulling !in teams) return gap(action, attempt.current, "PULL_TEAM_UNAVAILABLE")
        val knownAfter = pulling != null && !(attempt.undo && acceptedPull.id == attempt.candidate.id)
        fun hypothesis(team: UUID) =
            compareFromOpeningSide(prefix, attempt, action, teams.single { it != team }, team, knownAfter, trial, slots, replay)

        if (pulling != null) return hypothesis(pulling)
        val first = hypothesis(teams[0])
        val second = hypothesis(teams[1])
        return if (first == second) first else gap(action, attempt.current, "OPENING_PULL_DIRECTION_INCONCLUSIVE")
    }

    private fun compareFromOpeningSide(
        prefix: ShadowPrefix,
        attempt: ShadowAttempt,
        action: String,
        receiving: UUID,
        pulling: UUID,
        directionKnownAfter: Boolean,
        trial: List<StoredEvent>,
        slots: ShadowPointSlots,
        replay: (MatchState, EngineEvent) -> ReplayObservation,
    ): ShadowReport {
        val candidate = attempt.candidate.event
        val discrepancies = mutableListOf<Pair<EventId, ShadowReplayNotice>>()
        var discrepantJournal = emptyList<EngineEvent>()
        fun uncovered(reason: String) = gap(action, attempt.current, reason).copy(
            replayDiscrepancies = discrepancies.map { it.second },
            retainedHistoryIds = discrepantJournal.map { UUID.fromString(it.id.value) },
        )
        val receivingTeam = TeamId(receiving.toString())
        val pullingTeam = TeamId(pulling.toString())
        val roster = prefix.roster.map { (id, team) -> id.participant() to TeamId(team.toString()) }.toMap()
        fun observe(state: MatchState, introductions: List<IntroducedPointSlot> = emptyList()): MatchState? {
            val lineup = slots.read(state.boundary, introductions) ?: return null
            return (apply(state, Command.ObserveLineup(state.boundary, lineup)) as? Transition.Applied)?.state
        }

        fun confirmedAtBoundary(state: MatchState): MatchState? =
            if (state.phase == Phase.AWAITING_PULL) observe(state) else state

        val introduced = mutableListOf<IntroducedPointSlot>()
        fun atIntroduction(state: MatchState, record: StoredEvent, committed: Boolean): MatchState? {
            if (!committed && record.id !in prefix.validatedIntroductions) return state
            val reserve = slots.introduction(record) ?: return state
            introduced.add(reserve)
            return observe(state, introduced.filter { it.pointId == reserve.pointId })
        }

        val unknownParticipants = prefix.unknownTeams.map { (id, team) -> id.participant() to TeamId(team.toString()) }.toMap()
        var state = startMatch(receivingTeam, pullingTeam, roster, pullingTeam, prefix.startedAt?.engineTime(),
            unknownParticipants = unknownParticipants)
        val committedCount = prefix.events.size - attempt.stagedCount
        for ((index, record) in prefix.events.withIndex()) {
            state = confirmedAtBoundary(state) ?: return uncovered("PREFIX_LINEUP_UNAVAILABLE")
            state = atIntroduction(state, record, committed = index < committedCount)
                ?: return uncovered("PREFIX_RESERVE_METADATA_CONFLICT")
            if (!slots.introductionsSeen(record, introduced)) return uncovered("PREFIX_RESERVE_INTRODUCTION_UNAVAILABLE")
            if (index >= committedCount) {
                val staged = applyAppend(state, record)
                if (staged is Transition.Rejected) return uncovered("STAGED_PREFIX_REJECTED")
                state = staged.state
            } else {
                val event = record.engineEvent(state)
                val (replayed, discrepancy, announcementOrder, firstPickupTeam) = replay(state, event)
                val rejected = replayed as? Transition.Rejected
                if (rejected != null) {
                    val reason = when (record.event.type) {
                        in TIMEOUT_TYPES -> "PREFIX_TIMEOUT_${rejected.reason.name}"
                        in ANNOUNCEMENT_TYPES -> "PREFIX_LEGACY_${rejected.reason.name}"
                        INCOMPLETE_PASS -> "PREFIX_INCOMPLETE_PASS_${rejected.reason.name}"
                        else -> "PREFIX_REJECTED"
                    }
                    return uncovered(reason)
                }
                discrepancy?.let { discrepancies.add(event.id to it) }
                announcementOrder?.let { discrepancies.add(event.id to it) }
                firstPickupTeam?.let { discrepancies.add(event.id to it) }
                state = replayed.state
                if (discrepancies.isNotEmpty()) discrepantJournal = state.journal
            }
        }
        state = confirmedAtBoundary(state) ?: return uncovered("LINEUP_UNAVAILABLE")
        if (!attempt.undo) {
            state = atIntroduction(state, attempt.candidate, committed = false)
                ?: return uncovered("RESERVE_METADATA_CONFLICT")
            if (attempt.current == CurrentDecision.ACCEPTED && !slots.introductionsSeen(attempt.candidate, introduced)) {
                return uncovered("RESERVE_INTRODUCTION_UNAVAILABLE")
            }
        }
        val transition = if (attempt.undo) {
            apply(state, Command.UndoLast(EventId(attempt.candidate.id.toString()), state.journalRevision))
        } else applyAppend(state, attempt.candidate)
        val engineAccepted = transition is Transition.Applied
        val currentAccepted = attempt.current == CurrentDecision.ACCEPTED
        val engineAfter = confirmedAtBoundary(transition.state) ?: return uncovered("RESULT_LINEUP_UNAVAILABLE")
        val currentEvents = when {
            !currentAccepted -> prefix.events
            attempt.undo -> prefix.events.dropLast(1)
            else -> trial
        }
        val compareMarkerChronology = !attempt.undo && candidate.type in ANNOUNCEMENT_TYPES
        val compareChronology = compareMarkerChronology || attempt.undo
        // Every record in the complete Backend capture has its effective timestamp.
        val timesIncomplete = compareMarkerChronology && !state.eventTimesComplete ||
            compareChronology && !engineAfter.eventTimesComplete
        if (timesIncomplete) return uncovered("EVENT_TIMES_INCOMPLETE")
        val chronologyMismatch = compareMarkerChronology && prefix.events.latestTime() != state.latestOccurredAt ||
            compareChronology && currentEvents.latestTime() != engineAfter.latestOccurredAt
        val currentState = (sequence.validate(currentEvents.map { it.event }) as? EventSequenceDecision.Allowed)
            ?.state ?: return uncovered("PHASE_UNAVAILABLE")
        val currentPhase = currentState.phase() ?: return uncovered("PHASE_UNAVAILABLE")
        val announcementResume = (currentState as? EventSequenceState.Announcement)?.resume?.phase()
        // The Engine exposes the retained holder of a legacy pause, from which we project its resume phase.
        val engineAnnouncementResume = if (engineAfter.phase != Phase.ANNOUNCEMENT) null else
            if (engineAfter.holder == null) Phase.AWAITING_PICKUP else Phase.IN_POSSESSION
        val resume = (currentState as? EventSequenceState.Timeout)?.resume?.phase()
        val startingTeam = if (resume != null) {
            (currentEvents.last { it.event.type == TIMEOUT_START }.event as TeamEvent).team
        } else null
        val sideOrder = listOf(receiving, pulling).let { if (directionKnownAfter) it else it.sorted() }
        val goals = currentEvents.mapNotNull { record -> record.event.scoringTeam { slots.teamAt(record, it) } }
        val currentScore = sideOrder.map { team -> goals.count { it == team } }
        val engineScore = sideOrder.map { engineAfter.score.getValue(TeamId(it.toString())) }
        val currentPoint = PointTimeline.from(prefix.matchId, MatchStatus.IN_PROGRESS, currentEvents).last()
        val confirmed = prefix.lineups[currentPoint.pointId]
        val currentLineup = confirmed?.revision
        val engineLineup = engineAfter.lineupVersion?.snapshot
        val pointEvents = currentEvents.takeLastWhile { it.id != currentPoint.openingEventId }
        // Derive the operator suggestion from the raw Backend log. The writer has its own acceptance rules.
        val currentReceiving = pointEvents.firstOrNull { it.event.type == PULL }?.let { record ->
            val actor = (record.event as OnePlayerEvent).participant
            slots.teamAt(record, actor)?.let { pulling -> sideOrder.single { it != pulling } }
        }
        val currentPickupHint = if (currentPhase == Phase.AWAITING_PICKUP) {
            val loss = pointEvents.lastOrNull { it.event.type == INCOMPLETE_PASS }
            if (loss == null) currentReceiving else {
                val thrower = (loss.event as OnePlayerEvent).participant
                slots.teamAt(loss, thrower)?.let { team -> sideOrder.single { it != team } }
            }
        } else null
        val activeIntroductions = pointEvents.mapNotNull(slots::introduction)
        val effective = confirmed?.let {
            pointEvents.filter { record -> record.event.type == PLAYER_SUBSTITUTION }.fold(it.teams) { teams, record ->
                val replacement = record.event as TwoPlayerEvent
                val reserve = slots.introduction(record)
                if (reserve == null) teams.afterSubstitution(replacement) else
                    teams.afterSubstitution(replacement, reserve.slot.asTemporary())
            }
        }
        val currentActive = effective?.activeActors()
        val restoredReceivers = if (attempt.undo && candidate.type == GOAL && engineAccepted &&
            effective != null && engineAfter.holder != null
        ) {
            val engineEligible = eligible(engineAfter).eligibleReceivers + requireNotNull(engineAfter.holder)
            effective.single { it.teamId.toString() == engineAfter.possession?.value }.entries
                .map { it.actorId.participant() }.toSet() == engineEligible
        } else null
        val currentHistory = mutableListOf<ShadowReplayNotice>()
        var openAnnouncement: StoredEvent? = null
        var pendingPull: FirstPickupPolicy.PendingPull? = null
        val recordsById = currentEvents.associateBy { it.id }
        val currentHolder = currentEvents.foldIndexed(null as UUID?) { index, holder, record ->
            if (index < committedCount) {
                when (record.event.type) {
                    ANNOUNCEMENT_START -> openAnnouncement = record
                    ANNOUNCEMENT_END -> {
                        val endedAt = record.event.occurredAt
                        val start = openAnnouncement
                        if (start != null && endedAt < start.event.occurredAt) {
                            currentHistory.add(ShadowLegacyAnnouncementOrder(record.id, start.id,
                                "ANNOUNCEMENT_END_BEFORE_START", start.event.occurredAt, endedAt))
                        }
                        openAnnouncement = null
                    }
                    PICKUP -> pendingPull?.let { pull ->
                        val player = (record.event as OnePlayerEvent).participant
                        val pullingSide = slots.teamAt(recordsById.getValue(pull.eventId), pull.participantId)
                        val actualSide = slots.teamAt(record, player)
                        if (actualSide != null && actualSide == pullingSide && actualSide in sideOrder) {
                            val expectedSide = sideOrder.single { it != actualSide }
                            currentHistory.add(ShadowFirstPickupTeam(record.id, "FIRST_PICKUP_WRONG_TEAM",
                                player, expectedSide, actualSide))
                        }
                    }
                    in HISTORY_THROW_TYPES -> EventHolderPolicy.mismatch(holder, record.event)?.let {
                        currentHistory.add(ShadowHistoryDiscrepancy(record.id, "HOLDER_MISMATCH", it.holder, it.thrower))
                    }
                    else -> Unit
                }
                pendingPull = FirstPickupPolicy.after(pendingPull, record)
            }
            EventHolderPolicy.holderAfter(holder, record.event)
        }
        val currentTimeouts = currentEvents.filter { it.event.type in TIMEOUT_TYPES }.map {
            val event = it.event as TeamEvent
            Triple(it.id.toString(), event.type, event.team.toString())
        }
        val engineTimeouts = engineAfter.journal.mapNotNull { event ->
            when (val play = event.play) {
                is Play.TimeoutStart -> Triple(event.id.value, TIMEOUT_START, play.teamId.value)
                is Play.TimeoutEnd -> Triple(event.id.value, TIMEOUT_END, play.teamId.value)
                else -> null
            }
        }
        val currentLosses = currentEvents.mapNotNull(StoredEvent::incompletePass)
        val engineLosses = engineAfter.journal.mapNotNull(EngineEvent::incompletePass)
        val currentAnnouncements = currentEvents.mapNotNull(StoredEvent::announcementMarker)
        val engineAnnouncements = engineAfter.journal.mapNotNull(EngineEvent::announcementMarker)
        val currentBoundary = currentPoint.openingEventId?.let { RallyBoundary.AfterGoal(EventId(it.toString())) }
            ?: RallyBoundary.MatchStart
        val comparable = mutableListOf(
            "decision", "phase", "score", "boundary", "lineup", "active_lineup", "holder", "possession", "active_journal",
            "journal_pass_goal_attribution", "historical_discrepancies",
        )
        if (compareChronology) comparable.addAll(listOf("latest_occurred_at", "event_times_complete"))
        if (currentPhase == Phase.TIMEOUT || engineAfter.phase == Phase.TIMEOUT || candidate.type in TIMEOUT_TYPES) {
            comparable.addAll(listOf("timeout_start_team", "timeout_resume"))
        }
        if (currentTimeouts.isNotEmpty() || engineTimeouts.isNotEmpty()) comparable.add("timeout_journal_teams")
        if (currentAnnouncements.isNotEmpty() || engineAnnouncements.isNotEmpty() ||
            candidate.type in ANNOUNCEMENT_TYPES) {
            comparable.addAll(listOf("legacy_announcement_journal", "legacy_announcement_resume"))
        }
        if (currentReceiving != null) comparable.add("rally_receiving_team")
        if (currentPickupHint != null || engineAfter.pickupTeam != null || currentLosses.isNotEmpty() ||
            engineLosses.isNotEmpty() || candidate.type == INCOMPLETE_PASS
        ) comparable.add("pickup_suggestion")
        if (currentLosses.isNotEmpty() || engineLosses.isNotEmpty() || candidate.type == INCOMPLETE_PASS) {
            comparable.add("journal_incomplete_pass_thrower")
        }
        if (restoredReceivers != null) comparable.add("restored_receiving_lineup")
        val currentSlots = slots.slots(currentPoint.pointId, currentBoundary, activeIntroductions).toSet()
        val activeJournalIds = engineAfter.journal.map { it.id }.toSet()
        val engineHistory = discrepancies.mapNotNull { (source, warning) ->
            // Filter by the replayed record, so a warning with the wrong ID cannot disappear on Undo of another event.
            warning.takeUnless { attempt.undo && engineAccepted && source !in activeJournalIds }
        }
        val retainedIds = if (engineHistory.isEmpty()) emptyList() else
            discrepantJournal.filter { it.id in activeJournalIds }.map { UUID.fromString(it.id.value) }
        val historyEqual = currentHistory == engineHistory
        val retainedPickupIds = currentHistory.filterIsInstance<ShadowFirstPickupTeam>()
            .mapTo(mutableSetOf()) { it.eventId.toString() }
        val pickupJournalMismatch = if (retainedPickupIds.isNotEmpty()) {
            comparable.add("historical_pickup_journal")
            val expected = currentEvents.filter { it.id.toString() in retainedPickupIds }.map {
                Triple(EventId(it.id.toString()), it.event.play(), it.event.occurredAt.engineTime())
            }
            val actual = engineAfter.journal.filter { it.id.value in retainedPickupIds }.map {
                Triple(it.id, it.play, it.occurredAt)
            }
            expected != actual
        } else false
        val engineSlots = engineAfter.temporarySlots.filter {
            it.introducedByEventId == null || it.introducedByEventId in activeJournalIds
        }.toSet()
        if (currentSlots.isNotEmpty() || state.temporarySlots.isNotEmpty() || engineSlots.isNotEmpty()) {
            comparable.add("temporary_slots")
        }
        val removedReserve = attempt.candidate.takeIf { attempt.undo }?.let(slots::introduction)?.slot?.slotId
        val undoneReserveEligible = removedReserve?.participant()?.let { reserve ->
            comparable.add("undone_reserve_ineligible")
            val choices = eligible(engineAfter).substitutions
            reserve in choices || choices.values.any { reserve in it }
        }
        val eventMismatch = if (engineAccepted && currentAccepted && !attempt.undo) {
            comparable.add("event")
            comparable.add(when (candidate.type) {
                in TIMEOUT_TYPES -> "timeout_event_team"
                in ANNOUNCEMENT_TYPES -> "legacy_announcement_event"
                else -> "actors"
            })
            if (candidate.type == GOAL) comparable.add("assist_and_scorer")
            val actual = engineAfter.journal.lastOrNull()
            actual?.id != EventId(attempt.candidate.id.toString()) || actual.play != candidate.play()
        } else false
        val difference = when {
            currentAccepted != engineAccepted -> (transition as? Transition.Rejected)?.reason?.name ?: "DECISION"
            currentPhase != engineAfter.phase -> "PHASE"
            currentScore != engineScore -> "SCORE"
            currentBoundary != engineAfter.boundary -> "BOUNDARY"
            currentReceiving != null && currentReceiving.toString() != engineAfter.receivingTeam.value -> "RALLY_RECEIVING_TEAM"
            currentPickupHint?.toString() != engineAfter.pickupTeam?.value -> "PICKUP_SUGGESTION"
            announcementResume != engineAnnouncementResume -> "ANNOUNCEMENT_RESUME"
            resume != engineAfter.timeout?.resumePhase -> "TIMEOUT_RESUME"
            startingTeam?.toString() != engineAfter.timeout?.teamId?.value -> "TIMEOUT_START_TEAM"
            currentLineup != engineLineup || currentActive != engineAfter.activeLineup ||
                restoredReceivers == false -> "LINEUP"
            currentSlots != engineSlots -> "TEMPORARY_SLOTS"
            undoneReserveEligible == true -> "UNDONE_RESERVE_ELIGIBLE"
            currentHolder?.toString() != engineAfter.holder?.value -> "HOLDER"
            currentHolder?.let { slots.teamAt(currentPoint.pointId, it) }?.toString() != engineAfter.possession?.value -> "POSSESSION"
            currentEvents.map { it.id.toString() } != engineAfter.journal.map { it.id.value } -> "ACTIVE_JOURNAL"
            currentTimeouts != engineTimeouts -> "TIMEOUT_EVENT_ATTRIBUTION"
            currentAnnouncements != engineAnnouncements -> "LEGACY_ANNOUNCEMENT_JOURNAL"
            eventMismatch -> "EVENT_ATTRIBUTION"
            currentLosses != engineLosses -> "INCOMPLETE_PASS_ATTRIBUTION"
            currentEvents.mapNotNull(StoredEvent::journalThrow) != engineAfter.journal.mapNotNull(EngineEvent::journalThrow) ->
                "HISTORICAL_EVENT_ATTRIBUTION"
            !historyEqual -> "HISTORICAL_DISCREPANCY"
            pickupJournalMismatch -> "HISTORICAL_PICKUP_JOURNAL"
            chronologyMismatch -> "LATEST_OCCURRED_AT"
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
            engineAfter.possession?.takeIf { directionKnownAfter }?.side(),
            if (directionKnownAfter) {
                if (engineAfter.receivingTeam == receivingTeam) pullingTeam.side() else receivingTeam.side()
            } else null,
            if (engineLineup == null) "ABSENT" else "CONFIRMED",
            if (state.lineupVersion == null) "ABSENT" else "CONFIRMED",
            engineTimeoutResume = engineAfter.timeout?.resumePhase?.name,
            openingPullDirection = if (directionKnownAfter) "KNOWN" else "UNKNOWN",
            replayDiscrepancies = engineHistory,
            currentReplayDiscrepancies = currentHistory,
            historyEqual = historyEqual,
            retainedHistoryIds = retainedIds,
            engineAnnouncementResume = engineAnnouncementResume?.name,
            currentAnnouncementJournal = currentAnnouncements,
            engineAnnouncementJournal = engineAnnouncements,
            pickupHint = currentPickupHint?.let { TeamId(it.toString()).side() },
            enginePickupHint = engineAfter.pickupTeam?.takeIf { directionKnownAfter }?.side(),
            engineReceivingTeam = engineAfter.receivingTeam.takeIf { currentReceiving != null && directionKnownAfter }?.side(),
            currentHolderId = currentHolder,
            engineHolderId = engineAfter.holder?.let { UUID.fromString(it.value) },
            currentIncompletePasses = currentLosses,
            engineIncompletePasses = engineLosses,
        )
    }

    private fun EventSequenceState.phase(): Phase? = when (this) {
        EventSequenceState.BeforeFirstPull, EventSequenceState.PointEnded -> Phase.AWAITING_PULL
        EventSequenceState.PullInFlight, EventSequenceState.PickupRequired -> Phase.AWAITING_PICKUP
        EventSequenceState.PossessionActive -> Phase.IN_POSSESSION
        is EventSequenceState.Announcement -> Phase.ANNOUNCEMENT
        is EventSequenceState.Timeout -> Phase.TIMEOUT
        else -> null
    }

    private fun applyAppend(state: MatchState, stored: StoredEvent): Transition {
        val event = stored.engineEvent(state)
        // The Backend gameplay protocol includes these two legacy marker types.
        return if (stored.event.type in ANNOUNCEMENT_TYPES) applyLegacyAnnouncement(state, event) else
            apply(state, Command.Record(event.id, event.boundary, event.lineupVersion, event.play, occurredAt = event.occurredAt))
    }

    private companion object {
        val HISTORY_THROW_TYPES = setOf(PASS, GOAL)
        val TIMEOUT_TYPES = setOf(TIMEOUT_START, TIMEOUT_END)
        val ANNOUNCEMENT_TYPES = setOf(ANNOUNCEMENT_START, ANNOUNCEMENT_END)
        val SUPPORTED: Set<EventType> = TIMEOUT_TYPES + ANNOUNCEMENT_TYPES +
            setOf(PULL, BRICK, PICKUP, PASS, GOAL, INCOMPLETE_PASS, PLAYER_SUBSTITUTION, POSSESSION_SET)
    }
}

internal data class ReplayObservation(
    val transition: Transition,
    val discrepancy: ShadowHistoryDiscrepancy?,
    val announcementOrder: ShadowLegacyAnnouncementOrder?,
    val firstPickupTeam: ShadowFirstPickupTeam?,
)

internal fun replayStoredEvent(state: MatchState, event: EngineEvent): ReplayObservation {
    val result = replayEvent(state, event)
    val discrepancy = result.discrepancy?.let {
        ShadowHistoryDiscrepancy(UUID.fromString(it.eventId.value), it.reason.name,
            UUID.fromString(it.holder.value), UUID.fromString(it.thrower.value))
    }
    val announcementOrder = (result.warning as? ReplayWarning.LegacyAnnouncementOrder)?.let {
        ShadowLegacyAnnouncementOrder(UUID.fromString(it.eventId.value), UUID.fromString(it.startEventId.value),
            it.reason.name, it.startedAt.toInstant(), it.endedAt.toInstant())
    }
    val firstPickupTeam = (result.warning as? ReplayWarning.FirstPickupTeam)?.let {
        ShadowFirstPickupTeam(UUID.fromString(it.eventId.value), it.reason.name, UUID.fromString(it.player.value),
            UUID.fromString(it.expectedTeam.value), UUID.fromString(it.actualTeam.value))
    }
    return ReplayObservation(result.transition, discrepancy, announcementOrder, firstPickupTeam)
}

private data class JournalThrow(val id: String, val type: EventType, val from: String, val to: String)

private fun StoredEvent.journalThrow(): JournalThrow? {
    val raw = event as? TwoPlayerEvent ?: return null
    if (raw.type != PASS && raw.type != GOAL) return null
    return JournalThrow(id.toString(), raw.type, raw.fromParticipant.toString(), raw.toParticipant.toString())
}

private fun EngineEvent.journalThrow(): JournalThrow? = when (val raw = play) {
    is Play.Pass -> JournalThrow(id.value, PASS, raw.from.value, raw.to.value)
    is Play.Goal -> JournalThrow(id.value, GOAL, raw.from.value, raw.scorer.value)
    else -> null
}

private fun StoredEvent.incompletePass(): ShadowIncompletePass? =
    (event as? OnePlayerEvent)?.takeIf { it.type == INCOMPLETE_PASS }?.let { ShadowIncompletePass(id, it.participant) }

private fun EngineEvent.incompletePass(): ShadowIncompletePass? =
    (play as? Play.IncompletePass)?.let { ShadowIncompletePass(UUID.fromString(id.value), UUID.fromString(it.player.value)) }

private fun StoredEvent.announcementMarker(): ShadowAnnouncementMarker? = when (event.type) {
    ANNOUNCEMENT_START -> ShadowAnnouncementMarker(id, ANNOUNCEMENT_START, (event as AnnouncementStartEvent).team, event.occurredAt)
    ANNOUNCEMENT_END -> ShadowAnnouncementMarker(id, ANNOUNCEMENT_END, null, event.occurredAt)
    else -> null
}

private fun EngineEvent.announcementMarker(): ShadowAnnouncementMarker? = when (val marker = play) {
    is Play.AnnouncementStart -> ShadowAnnouncementMarker(
        UUID.fromString(id.value), ANNOUNCEMENT_START, marker.teamId?.let { UUID.fromString(it.value) },
        marker.startedAt.toInstant(),
    )
    is Play.AnnouncementEnd -> ShadowAnnouncementMarker(
        UUID.fromString(id.value), ANNOUNCEMENT_END, null,
        marker.endedAt.toInstant(),
    )
    else -> null
}

internal fun Instant.engineTime() = MatchTime(epochSecond, nano)

private fun MatchTime.toInstant() = Instant.ofEpochSecond(epochSecond, nano.toLong())

private fun List<StoredEvent>.latestTime(): MatchTime? = maxOfOrNull { it.event.occurredAt }?.engineTime()

internal fun StoredEvent.engineEvent(state: MatchState): EngineEvent {
    val play = event.play()
    val occurredAt = when (play) {
        is Play.AnnouncementStart, is Play.AnnouncementEnd -> null
        else -> event.occurredAt.engineTime()
    }
    return EngineEvent(EventId(id.toString()), state.boundary, state.lineupVersion, play, occurredAt)
}

private fun Event.play(): Play = when (type) {
    PULL -> Play.Pull((this as OnePlayerEvent).participant.participant())
    BRICK -> Play.Brick((this as OnePlayerEvent).participant.participant())
    PICKUP -> Play.Pickup((this as OnePlayerEvent).participant.participant())
    INCOMPLETE_PASS -> Play.IncompletePass((this as OnePlayerEvent).participant.participant())
    POSSESSION_SET -> Play.PossessionSet((this as OnePlayerEvent).participant.participant())
    ANNOUNCEMENT_START -> (this as AnnouncementStartEvent).let {
        Play.AnnouncementStart(it.team?.let { team -> TeamId(team.toString()) }, occurredAt.engineTime())
    }
    ANNOUNCEMENT_END -> Play.AnnouncementEnd(occurredAt.engineTime())
    TIMEOUT_START -> Play.TimeoutStart(TeamId((this as TeamEvent).team.toString()))
    TIMEOUT_END -> Play.TimeoutEnd(TeamId((this as TeamEvent).team.toString()))
    PASS -> (this as TwoPlayerEvent).let { Play.Pass(it.fromParticipant.participant(), it.toParticipant.participant()) }
    GOAL -> (this as TwoPlayerEvent).let { Play.Goal(it.fromParticipant.participant(), it.toParticipant.participant()) }
    BLOCK, BLOCK_MARKER, BLOCK_FIELD -> (this as TwoPlayerEvent).let {
        Play.Block(it.fromParticipant.participant(), it.toParticipant.participant(), BlockKind.valueOf(type.name))
    }
    INTERCEPTION -> (this as TwoPlayerEvent).let {
        Play.Interception(it.fromParticipant.participant(), it.toParticipant.participant())
    }
    CALLAHAN -> (this as TwoPlayerEvent).let {
        Play.Callahan(it.fromParticipant.participant(), it.toParticipant.participant())
    }
    POINT_RESULT -> Play.PointResult(TeamId((this as TeamEvent).team.toString()))
    HALFTIME_START -> Play.HalftimeStart
    HALFTIME_END -> Play.HalftimeEnd
    PLAYER_SUBSTITUTION -> (this as TwoPlayerEvent).let {
        Play.Substitute(it.fromParticipant.participant(), it.toParticipant.participant())
    }
}
