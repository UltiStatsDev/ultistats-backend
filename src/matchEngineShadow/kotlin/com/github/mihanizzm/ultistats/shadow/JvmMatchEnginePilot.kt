package com.github.mihanizzm.ultistats.shadow

import com.github.mihanizzm.ultistats.model.PointLineupTemporary
import com.github.mihanizzm.ultistats.model.PointSubstitutionSlot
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
import com.github.mihanizzm.ultistats.service.VoiceRoleChange
import org.ultistats.engine.MatchState
import org.ultistats.engine.ReplayResult
import org.ultistats.engine.replayEvent
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.OnePlayerEvent
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import org.ultistats.engine.applyLegacyAnnouncement
import org.ultistats.engine.applyPointResult
import org.ultistats.engine.applyTemporarySubstitution
import org.ultistats.engine.startMatch
import java.util.UUID

@Component
internal class JvmMatchEnginePilot : PilotRules {
    override fun open(input: PilotOpening, committed: List<StoredEvent>): PilotBatch? = reconstruct(input, committed)

    override fun validatesCorrection(input: PilotOpening, original: List<StoredEvent>, proposed: List<StoredEvent>,
                                     changes: List<VoiceRoleChange>): Boolean {
        val before = trace(input, original) ?: return false
        val after = trace(input, proposed) ?: return false
        if (before.keys != after.keys) return false
        val byEvent = changes.groupBy { it.eventId }
        val anchor = changes.firstOrNull() ?: return false
        fun sameHolder(old: MatchState, new: MatchState) = old.holder == new.holder ||
            old.holder?.value == anchor.previousActorId.toString() && new.holder?.value == anchor.actorId.toString()
        return before.all { (seed, baseline) ->
            val candidate = after.getValue(seed)
            baseline.size == candidate.size && baseline.indices.all { i ->
                val a = baseline[i]
                val b = candidate[i]
                val event = original[i]
                val changed = byEvent[event.id].orEmpty()
                a.eventId == event.id && b.eventId == event.id &&
                    samePosition(a.before, b.before) && samePosition(a.result.transition.state, b.result.transition.state) &&
                    sameHolder(a.before, b.before) && sameHolder(a.result.transition.state, b.result.transition.state) &&
                    (b.result.discrepancy == null || b.result.discrepancy == a.result.discrepancy) &&
                    (b.result.warning == null || b.result.warning == a.result.warning) &&
                    changed.all { change ->
                        change.previousActorId in a.roles.candidates[change.role].orEmpty() &&
                            change.actorId in b.roles.candidates[change.role].orEmpty()
                    } && (event.event.type != EventType.PULL || changed.isNotEmpty() ||
                    ((event.event as OnePlayerEvent).participant in a.roles.candidates[VoiceMentionRole.PARTICIPANT].orEmpty()) ==
                    (event.event.participant in b.roles.candidates[VoiceMentionRole.PARTICIPANT].orEmpty()))
            }
        }
    }

    private fun trace(input: PilotOpening, rows: List<StoredEvent>): Map<UUID, List<CorrectionReplayStep>>? {
        val traces = mutableMapOf<UUID, MutableList<CorrectionReplayStep>>()
        val batch = reconstruct(input, rows) { seed, step -> traces.getOrPut(seed, ::mutableListOf).add(step) } ?: return null
        val seeds = when (batch) {
            is LockedRallies -> setOf(batch.firstPullingTeam)
            is LegacyOpeningRallies -> batch.survivingSeeds()
            else -> return null
        }
        return traces.filterKeys { it in seeds }.takeIf { it.keys == seeds }
    }

    private fun reconstruct(input: PilotOpening, committed: List<StoredEvent>,
                            observe: ((UUID, CorrectionReplayStep) -> Unit)? = null): PilotBatch? {
        val committedIds = committed.mapTo(mutableSetOf()) { it.id }
        val fixedSide = input.pullingTeam
        if (fixedSide != null) {
            val batch = LockedRallies(input, fixedSide, committedIds, observe)
            return batch.takeIf { committed.all(it::replay) }
        }
        val batch = LegacyOpeningRallies(input, committedIds, observe)
        return batch.takeIf { committed.all(it::replay) }
    }

    private fun samePosition(a: MatchState, b: MatchState): Boolean =
        a.firstPullingTeam == b.firstPullingTeam && a.boundary == b.boundary && a.phase == b.phase &&
            a.pointEnded == b.pointEnded && a.score == b.score && a.timeout == b.timeout &&
            a.receivingTeam == b.receivingTeam && a.pickupTeam == b.pickupTeam && a.possession == b.possession &&
            a.lineupStatus == b.lineupStatus && a.lineupVersion == b.lineupVersion && a.activeLineup == b.activeLineup &&
            a.temporarySlots == b.temporarySlots && a.startedAt == b.startedAt && a.latestOccurredAt == b.latestOccurredAt &&
            a.eventTimesComplete == b.eventTimesComplete && a.hasOpenStandaloneAnnouncement == b.hasOpenStandaloneAnnouncement
}

private enum class OpeningEvidence { INITIAL, HALFTIME }

/** The opening team is unknowable for some older journals until a decisive PULL. */
private class LegacyOpeningRallies(input: PilotOpening, committedIds: Set<UUID>,
                                  observe: ((UUID, CorrectionReplayStep) -> Unit)?) : PilotBatch {
    private var branches = input.teams.sorted().map { LockedRallies(input, it, committedIds, observe) }
    fun survivingSeeds(): Set<UUID> = branches.mapTo(mutableSetOf()) { it.firstPullingTeam }
    private val actorTeams = input.roster + input.unknownTeams +
        input.lineups.values.flatMap { lineup ->
            lineup.teams.flatMap { team ->
                team.entries.filterIsInstance<PointLineupTemporary>().map { it.slotId to team.teamId }
            }
        }.toMap() + input.introductions.associate { it.slot.slotId to it.slot.teamId }

    fun replay(stored: StoredEvent): Boolean {
        val selected = branchesFor(stored) ?: return false
        if (!selected.all { it.replay(stored) } || selected.map { it.replayPosition() }.distinct().size != 1) return false
        branches = selected
        return true
    }

    override fun append(candidate: StoredEvent, introduction: IntroducedPointSlot?): PilotVerdict? =
        append(candidate, introduction, null)

    override fun appendVoice(candidate: StoredEvent, introduction: IntroducedPointSlot?, inspect: (VoiceRoleEligibility) -> Unit): PilotVerdict? =
        append(candidate, introduction, inspect)

    private fun append(candidate: StoredEvent, introduction: IntroducedPointSlot?, inspect: ((VoiceRoleEligibility) -> Unit)?): PilotVerdict? {
        val selected = branchesFor(candidate) ?: return null
        val results = selected.map { branch ->
            var eligibility: VoiceRoleEligibility? = null
            val verdict = if (inspect == null) branch.append(candidate, introduction)
                else branch.appendVoice(candidate, introduction) { eligibility = it }
            verdict to eligibility
        }
        val (verdict, eligibility) = results.distinct().singleOrNull() ?: return null
        if (verdict is PilotVerdict.Accepted) {
            if (selected.map { it.replayPosition() }.distinct().size != 1) return null
            if (inspect != null) inspect(eligibility ?: return null)
            branches = selected
        }
        return verdict
    }

    override fun undo(tail: StoredEvent): PilotVerdict? {
        val verdict = branches.map { it.undo(tail) }.distinct().singleOrNull() ?: return null
        if (verdict is PilotVerdict.Accepted && branches.map { it.replayPosition() }.distinct().size != 1) return null
        return verdict
    }

    override fun pointEnded(): Boolean? =
        branches.map { it.pointEnded() }.distinct().singleOrNull()

    private fun branchesFor(stored: StoredEvent): List<LockedRallies>? {
        if (branches.size == 1 || stored.event.type != EventType.PULL) return branches
        val evidence = branches.map { it.openingEvidence() }.distinct()
        if (evidence.size != 1) return null
        val opening = evidence.single() ?: return branches
        val team = actorTeams[(stored.event as OnePlayerEvent).participant] ?: return null
        return branches.filter {
            when (opening) {
                OpeningEvidence.INITIAL -> it.firstPullingTeam == team
                OpeningEvidence.HALFTIME -> it.firstPullingTeam != team
            }
        }.takeIf { it.size == 1 }
    }
}

private data class ReplayPosition(
    val boundary: RallyBoundary,
    val phase: Phase,
    val pointEnded: Boolean,
    val score: Map<TeamId, Int>,
)

/** A single reconstruction and staged state, confined to one locked write command. */
private class LockedRallies(
    private val input: PilotOpening,
    val firstPullingTeam: UUID,
    committedIds: Set<UUID>,
    private val observeReplay: ((UUID, CorrectionReplayStep) -> Unit)? = null,
) : PilotBatch {
    private val pulling = TeamId(firstPullingTeam.toString())
    private val receiving = TeamId(input.teams.single { it != firstPullingTeam }.toString())
    private val roster = input.roster.engineTeams()
    private var state = startMatch(receiving, pulling, roster, pulling, input.startedAt.engineTime(),
        unknownParticipants = input.unknownTeams.engineTeams())
    private val committedIntroductions = input.introductions.filter { it.slot.introducedByEventId in committedIds }
        .associateBy { it.slot.introducedByEventId }
    private val archivedIntroductions = input.introductions.filter { it.slot.introducedByEventId !in committedIds }
        .groupBy { it.pointId }
    private val appliedIntroductions = mutableMapOf<UUID, MutableList<IntroducedPointSlot>>()
    private val stagedClosers = mutableSetOf<UUID>()

    fun openingEvidence(): OpeningEvidence? = when {
        state.phase != Phase.AWAITING_PULL -> null
        state.boundary == RallyBoundary.MatchStart -> OpeningEvidence.INITIAL
        state.boundary is RallyBoundary.AfterGoal && !state.pointEnded -> OpeningEvidence.HALFTIME
        else -> null
    }

    fun replayPosition() = ReplayPosition(state.boundary, state.phase, state.pointEnded, state.score)

    fun replay(stored: StoredEvent): Boolean {
        if (!observeLineup(committedIntroductions[stored.id])) return false
        val event = stored.engineEvent(state)
        val result = if (input.fullMatch) {
            val replay = replayEvent(state, event)
            observeReplay?.invoke(firstPullingTeam, CorrectionReplayStep(stored.id, state,
                voiceRoles(stored, committedIntroductions[stored.id]), replay))
            replay.transition
        } else record(stored)
        state = (result as? Transition.Applied)?.state ?: return false
        return true
    }

    override fun append(candidate: StoredEvent, introduction: IntroducedPointSlot?): PilotVerdict? =
        append(candidate, introduction, null)

    override fun appendVoice(candidate: StoredEvent, introduction: IntroducedPointSlot?, inspect: (VoiceRoleEligibility) -> Unit): PilotVerdict? =
        append(candidate, introduction, inspect)

    private fun append(candidate: StoredEvent, introduction: IntroducedPointSlot?, inspect: ((VoiceRoleEligibility) -> Unit)?): PilotVerdict? {
        if (!observeLineup(null)) return null
        if (inspect != null) inspect(voiceRoles(candidate, introduction))
        val transition = if (introduction == null) record(candidate) else recordTemporary(candidate, introduction) ?: return null
        return verdict(transition).also {
            if (it is PilotVerdict.Accepted && candidate.event.type.closesPoint) stagedClosers += candidate.id
        }
    }

    private fun voiceRoles(candidate: StoredEvent, introduction: IntroducedPointSlot?): VoiceRoleEligibility {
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
            EventType.BLOCK, EventType.BLOCK_MARKER, EventType.BLOCK_FIELD, EventType.INTERCEPTION, EventType.CALLAHAN -> mapOf(VoiceMentionRole.FROM to holder, VoiceMentionRole.TO to available.eligibleDefenders.ids())
            EventType.PLAYER_SUBSTITUTION -> {
                val event = candidate.event as TwoPlayerEvent
                val outgoing = event.fromParticipant.participant()
                val knownIncoming = available.substitutions[outgoing].orEmpty().ids()
                if (introduction == null) {
                    mapOf(VoiceMentionRole.FROM to available.substitutions.keys.ids(), VoiceMentionRole.TO to knownIncoming)
                } else {
                    val incoming = if (outgoing in available.temporaryReserveOutgoing) knownIncoming + introduction.slot.slotId
                        else knownIncoming
                    mapOf(VoiceMentionRole.FROM to available.temporaryReserveOutgoing.ids(), VoiceMentionRole.TO to incoming)
                }
            }
            else -> emptyMap()
        }
        val derived = when (candidate.event.type) {
            EventType.BRICK, EventType.INCOMPLETE_PASS -> setOf(VoiceMentionRole.PARTICIPANT)
            EventType.PASS, EventType.GOAL, EventType.BLOCK, EventType.BLOCK_MARKER, EventType.BLOCK_FIELD,
            EventType.INTERCEPTION, EventType.CALLAHAN -> setOf(VoiceMentionRole.FROM)
            else -> emptySet()
        }
        return VoiceRoleEligibility(roles, derived)
    }

    override fun pointEnded(): Boolean = state.pointEnded

    override fun undo(tail: StoredEvent): PilotVerdict =
        verdict(apply(state, Command.UndoLast(EventId(tail.id.toString()), state.journalRevision)))

    private fun pointId(boundary: RallyBoundary): UUID =
        PointTimeline.pointId(input.matchId, (boundary as? RallyBoundary.AfterGoal)?.goal?.value?.let(UUID::fromString))

    private fun observeLineup(introduction: IntroducedPointSlot?): Boolean {
        if (state.phase != Phase.AWAITING_PULL && introduction == null) return true
        val boundary = state.boundary
        val closing = (boundary as? RallyBoundary.AfterGoal)?.goal?.value?.let(UUID::fromString)
        val point = pointId(boundary)
        if (introduction != null) {
            if (introduction.pointId != point) return false
            appliedIntroductions.getOrPut(point, ::mutableListOf).add(introduction)
        }
        val slots = appliedIntroductions[point].orEmpty()
        val archived = archivedIntroductions[point].orEmpty()
        val lineup = input.lineups[point]
        val read = when {
            lineup != null -> LineupRead.Confirmed(LineupSnapshot(boundary, lineup.revision, lineup.teams.activeActors(),
                lineup.teams.flatMap { team ->
                    team.entries.filterIsInstance<PointLineupTemporary>().map { entry ->
                        TemporarySlot(entry.slotId.participant(), TeamId(team.teamId.toString()), entry.number,
                            boundary, entry.resolvedParticipantId?.participant())
                    }
                } + slots.map { it.slot.engineSlot(boundary) },
                archivedTemporarySlots = archived.map { it.slot.engineSlot(boundary) }))
            slots.isNotEmpty() || archived.isNotEmpty() -> return false
            closing in stagedClosers -> LineupRead.Local
            else -> LineupRead.Absent
        }
        val result = apply(state, Command.ObserveLineup(boundary, read))
        state = (result as? Transition.Applied)?.state ?: return false
        return true
    }

    private fun PointSubstitutionSlot.engineSlot(boundary: RallyBoundary) = TemporarySlot(
        slotId.participant(), TeamId(teamId.toString()), number, boundary,
        resolvedParticipantId?.participant(), EventId(introducedByEventId.toString()),
    )

    private fun recordTemporary(stored: StoredEvent, introduction: IntroducedPointSlot): Transition? {
        val boundary = state.boundary
        if (introduction.pointId != pointId(boundary)) return null
        val result = applyTemporarySubstitution(state, stored.engineEvent(state))
        if (result is Transition.Applied) {
            val expected = introduction.slot.engineSlot(boundary)
            if (result.state.temporarySlots.singleOrNull { it.slotId == expected.slotId } != expected) return null
            appliedIntroductions.getOrPut(introduction.pointId, ::mutableListOf).add(introduction)
        }
        return result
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

private data class CorrectionReplayStep(val eventId: UUID, val before: MatchState, val roles: VoiceRoleEligibility,
                                        val result: ReplayResult)
