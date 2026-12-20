package com.github.mihanizzm.ultistats.shadow

import com.github.mihanizzm.ultistats.model.PointLineupTemporary
import com.github.mihanizzm.ultistats.model.events.PointTimeline
import com.github.mihanizzm.ultistats.model.events.StoredEvent
import com.github.mihanizzm.ultistats.repository.jpa.IntroducedPointSlot
import com.github.mihanizzm.ultistats.service.PilotBatch
import com.github.mihanizzm.ultistats.service.PilotOpening
import com.github.mihanizzm.ultistats.service.PilotRules
import com.github.mihanizzm.ultistats.service.PilotVerdict
import org.springframework.stereotype.Component
import org.ultistats.engine.Command
import org.ultistats.engine.EventId
import org.ultistats.engine.LineupRead
import org.ultistats.engine.LineupSnapshot
import org.ultistats.engine.Phase
import org.ultistats.engine.Play
import org.ultistats.engine.RallyBoundary
import org.ultistats.engine.TeamId
import org.ultistats.engine.TemporarySlot
import org.ultistats.engine.Transition
import org.ultistats.engine.apply
import org.ultistats.engine.eligible
import com.github.mihanizzm.ultistats.service.VoiceRoleEligibility
import com.github.mihanizzm.ultistats.service.VoiceMentionRole
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import org.ultistats.engine.applyLegacyAnnouncement
import org.ultistats.engine.applyPointResult
import org.ultistats.engine.startMatch
import java.util.UUID

@Component
internal class JvmMatchEnginePilot : PilotRules {
    override fun open(input: PilotOpening, committed: List<StoredEvent>): PilotBatch? {
        val batch = LockedRallies(input)
        return batch.takeIf { committed.all(it::replay) }
    }
}

/** A single reconstruction and staged state, confined to one locked write command. */
private class LockedRallies(private val input: PilotOpening) : PilotBatch {
    private val pulling = TeamId(input.pullingTeam.toString())
    private val roster = input.roster.engineTeams()
    private var state = startMatch(TeamId(input.receivingTeam.toString()), pulling, roster, pulling,
        input.startedAt.engineTime(), unknownParticipants = input.unknownTeams.engineTeams())
    private val committedIntroductions = input.introductions.associateBy { it.slot.introducedByEventId }
    private val appliedIntroductions = mutableMapOf<UUID, MutableList<IntroducedPointSlot>>()
    private val stagedClosers = mutableSetOf<UUID>()

    fun replay(stored: StoredEvent): Boolean {
        if (!observeLineup(committedIntroductions[stored.id])) return false
        val event = stored.engineEvent(state)
        val result = if (input.fullMatch) replayStoredEvent(state, event).transition else record(stored)
        state = (result as? Transition.Applied)?.state ?: return false
        return true
    }

    override fun append(candidate: StoredEvent, introduction: IntroducedPointSlot?): PilotVerdict? =
        append(candidate, introduction, null)

    override fun appendVoice(candidate: StoredEvent, introduction: IntroducedPointSlot?, inspect: (VoiceRoleEligibility) -> Unit): PilotVerdict? =
        append(candidate, introduction, inspect)

    private fun append(candidate: StoredEvent, introduction: IntroducedPointSlot?, inspect: ((VoiceRoleEligibility) -> Unit)?): PilotVerdict? {
        if (!observeLineup(introduction)) return null
        if (inspect != null) inspect(voiceRoles(candidate))
        return verdict(record(candidate)).also {
            if (it is PilotVerdict.Accepted && candidate.event.type.closesPoint) stagedClosers += candidate.id
        }
    }

    private fun voiceRoles(candidate: StoredEvent): VoiceRoleEligibility {
        val available = eligible(state)
        fun Set<org.ultistats.engine.ParticipantId>.ids() = map { UUID.fromString(it.value) }.toSet()
        val holder = setOfNotNull(state.holder).ids()
        val roles = when (candidate.event.type) {
            EventType.PULL -> mapOf(VoiceMentionRole.PARTICIPANT to available.pullers.ids())
            EventType.PICKUP -> mapOf(VoiceMentionRole.PARTICIPANT to available.pickers.ids())
            EventType.POSSESSION_SET -> mapOf(VoiceMentionRole.PARTICIPANT to available.possessionTargets.ids())
            EventType.BRICK -> mapOf(VoiceMentionRole.PARTICIPANT to available.brickPlayers.ids())
            EventType.INCOMPLETE_PASS -> mapOf(VoiceMentionRole.PARTICIPANT to holder)
            EventType.PASS, EventType.GOAL -> mapOf(VoiceMentionRole.FROM to holder, VoiceMentionRole.TO to available.eligibleReceivers.ids())
            EventType.BLOCK, EventType.INTERCEPTION, EventType.CALLAHAN -> mapOf(VoiceMentionRole.FROM to holder, VoiceMentionRole.TO to available.eligibleDefenders.ids())
            EventType.PLAYER_SUBSTITUTION -> {
                val event = candidate.event as TwoPlayerEvent
                mapOf(VoiceMentionRole.FROM to available.substitutions.keys.ids(),
                    VoiceMentionRole.TO to available.substitutions[event.fromParticipant.participant()].orEmpty().ids())
            }
            else -> emptyMap()
        }
        val derived = when (candidate.event.type) {
            EventType.BRICK, EventType.INCOMPLETE_PASS -> setOf(VoiceMentionRole.PARTICIPANT)
            EventType.PASS, EventType.GOAL, EventType.BLOCK, EventType.INTERCEPTION, EventType.CALLAHAN -> setOf(VoiceMentionRole.FROM)
            else -> emptySet()
        }
        return VoiceRoleEligibility(roles, derived)
    }

    override fun pointEnded(): Boolean = state.pointEnded

    override fun undo(tail: StoredEvent): PilotVerdict =
        verdict(apply(state, Command.UndoLast(EventId(tail.id.toString()), state.journalRevision)))

    private fun observeLineup(introduction: IntroducedPointSlot?): Boolean {
        if (state.phase != Phase.AWAITING_PULL && introduction == null) return true
        val boundary = state.boundary
        val closing = (boundary as? RallyBoundary.AfterGoal)?.goal?.value?.let(UUID::fromString)
        val point = PointTimeline.pointId(input.matchId, closing)
        if (introduction != null) {
            if (introduction.pointId != point) return false
            appliedIntroductions.getOrPut(point, ::mutableListOf).add(introduction)
        }
        val slots = appliedIntroductions[point].orEmpty()
        val lineup = input.lineups[point]
        val read = when {
            lineup != null -> LineupRead.Confirmed(LineupSnapshot(boundary, lineup.revision, lineup.teams.activeActors(),
                lineup.teams.flatMap { team ->
                    team.entries.filterIsInstance<PointLineupTemporary>().map { entry ->
                        TemporarySlot(entry.slotId.participant(), TeamId(team.teamId.toString()), entry.number,
                            boundary, entry.resolvedParticipantId?.participant())
                    }
                } + slots.map { (_, slot) ->
                    TemporarySlot(slot.slotId.participant(), TeamId(slot.teamId.toString()), slot.number, boundary,
                        slot.resolvedParticipantId?.participant(), EventId(slot.introducedByEventId.toString()))
                }))
            slots.isNotEmpty() -> return false
            closing in stagedClosers -> LineupRead.Local
            else -> LineupRead.Absent
        }
        val result = apply(state, Command.ObserveLineup(boundary, read))
        state = (result as? Transition.Applied)?.state ?: return false
        return true
    }

    private fun record(stored: StoredEvent): Transition {
        val event = stored.engineEvent(state)
        return when (event.play) {
            is Play.LegacyAnnouncement -> applyLegacyAnnouncement(state, event)
            is Play.PointResult -> applyPointResult(state, event)
            else -> apply(state, Command.Record(event.id, event.boundary, event.lineupVersion, event.play, occurredAt = event.occurredAt))
        }
    }

    private fun verdict(result: Transition): PilotVerdict = when (result) {
        is Transition.Rejected -> PilotVerdict.Rejected(result.reason.name)
        is Transition.Applied -> {
            state = result.state
            PilotVerdict.Accepted(state.score.mapKeys { (team, _) -> UUID.fromString(team.value) })
        }
    }

    private fun Map<UUID, UUID>.engineTeams() =
        map { (actor, team) -> actor.participant() to TeamId(team.toString()) }.toMap()
}
