package com.github.mihanizzm.ultistats.shadow

import com.github.mihanizzm.ultistats.model.MatchStatus
import com.github.mihanizzm.ultistats.model.PointLineupTeam
import com.github.mihanizzm.ultistats.model.PointLineupTemporary
import com.github.mihanizzm.ultistats.model.events.EventType.INCOMPLETE_PASS
import com.github.mihanizzm.ultistats.model.events.EventType.PICKUP
import com.github.mihanizzm.ultistats.model.events.EventType.PLAYER_SUBSTITUTION
import com.github.mihanizzm.ultistats.model.events.PointTimeline
import com.github.mihanizzm.ultistats.model.events.StoredEvent
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import com.github.mihanizzm.ultistats.model.events.actorId
import com.github.mihanizzm.ultistats.repository.jpa.IntroducedPointSlot
import org.ultistats.engine.EventId
import org.ultistats.engine.LineupRead
import org.ultistats.engine.LineupSnapshot
import org.ultistats.engine.ParticipantId
import org.ultistats.engine.RallyBoundary
import org.ultistats.engine.TeamId
import org.ultistats.engine.TemporarySlot
import java.util.UUID

/** Per-comparison view built from the locked match capture, including each event's canonical point. */
internal class ShadowPointSlots(private val prefix: ShadowPrefix, trial: List<StoredEvent>) {
    private val points = PointTimeline.from(prefix.matchId, MatchStatus.IN_PROGRESS, trial)
    private val pointByOpening = points.associateBy { it.openingEventId?.toString() }
    private val pointByEvent = PointTimeline.eventsByPoint(points, trial).flatMap { (point, events) ->
        events.map { it.id to point }
    }.toMap()
    private val starters = prefix.lineups.mapValues { (_, saved) ->
        saved.teams.flatMap { team ->
            team.entries.filterIsInstance<PointLineupTemporary>().map { team.teamId to it }
        }
    }
    private val reservesByEvent = prefix.introducedSlots.groupBy { it.slot.introducedByEventId }
    private val reserveIds = prefix.introducedSlots.map { it.slot.slotId }.toSet()
    private val slotsById = (
        starters.flatMap { (point, entries) -> entries.map { (team, entry) -> entry.slotId to (point to team) } } +
            prefix.introducedSlots.map { it.slot.slotId to (it.pointId to it.slot.teamId) }
        ).groupBy({ it.first }, { it.second })

    val hasUnknownCollision: Boolean =
        prefix.unknownTeams.keys.any { it in prefix.roster || it in slotsById }

    private fun point(boundary: RallyBoundary): UUID? =
        pointByOpening[(boundary as? RallyBoundary.AfterGoal)?.goal?.value]?.pointId

    fun teamAt(pointId: UUID?, actor: UUID): UUID? =
        prefix.roster[actor] ?: prefix.unknownTeams[actor] ?: slotsById[actor]?.singleOrNull()?.takeIf { it.first == pointId }?.second

    fun teamAt(record: StoredEvent, actor: UUID): UUID? = teamAt(pointByEvent[record.id], actor)

    fun introduction(record: StoredEvent): IntroducedPointSlot? {
        val slot = reservesByEvent[record.id]?.singleOrNull() ?: return null
        val substitution = record.event as? TwoPlayerEvent ?: return null
        return slot.takeIf {
            record.event.type == PLAYER_SUBSTITUTION && substitution.toParticipant == it.slot.slotId &&
                prefix.eventSlotIds[record.id]?.contains(it.slot.slotId) == true &&
                it.pointId == pointByEvent[record.id] && teamAt(record, substitution.fromParticipant) == it.slot.teamId
        }
    }

    fun gapFor(
        record: StoredEvent, committed: Boolean, accepted: Boolean, createsReserve: Boolean = false,
    ): String? {
        val actors = record.event.actorIds()
        val slotIds = prefix.eventSlotIds[record.id].orEmpty()
        val knownUnknownAllowed = record.event.type == PICKUP || record.event.type == INCOMPLETE_PASS
        if (!knownUnknownAllowed && actors.any(prefix.unknownTeams::containsKey)) {
            return if (committed) "PREFIX_UNKNOWN_ACTOR" else "UNKNOWN_ACTOR"
        }
        if (slotIds.any { slotsById[it]?.size != 1 || it in prefix.roster } ||
            actors.any { it in slotsById && it !in slotIds }) return "SLOT_METADATA_UNAVAILABLE"
        if (createsReserve && record.id !in prefix.validatedIntroductions) return "RESERVE_INTRODUCTION_UNVALIDATED"
        if (actors.any { it !in slotIds && it !in prefix.roster && it !in prefix.unknownTeams }) {
            return if (committed) "UNSUPPORTED_PREFIX_ACTOR" else "UNSUPPORTED_ACTOR"
        }
        val needsIntroduction = (committed && record.id in reservesByEvent) || record.id in prefix.validatedIntroductions
        if (needsIntroduction && introduction(record) == null) {
            return "RESERVE_INTRODUCTION_MISMATCH"
        }
        if (accepted && slotIds.any { slotsById.getValue(it).single().first != pointByEvent[record.id] }) {
            return "SLOT_BOUNDARY_MISMATCH"
        }
        return null
    }

    fun introductionsSeen(record: StoredEvent, visible: List<IntroducedPointSlot>): Boolean =
        prefix.eventSlotIds[record.id].orEmpty().none { actor ->
            actor in reserveIds &&
                visible.none { it.slot.slotId == actor && it.pointId == pointByEvent[record.id] }
        }

    fun read(boundary: RallyBoundary, introductions: List<IntroducedPointSlot>): LineupRead? {
        val point = point(boundary) ?: return null
        val saved = prefix.lineups[point] ?: return if (introductions.isEmpty()) LineupRead.Absent else null
        val active = saved.teams.activeActors()
        if (active.size != saved.teams.sumOf { it.entries.size } ||
            saved.teams.any { team -> team.entries.any { it.actorId in prefix.unknownTeams } } ||
            starters[point].orEmpty().any { (_, slot) ->
                slotsById[slot.slotId]?.size != 1 || slot.resolvedParticipantId in prefix.unknownTeams
            } ||
            introductions.any { it.pointId != point || slotsById[it.slot.slotId]?.size != 1 || it.slot.resolvedParticipantId in prefix.unknownTeams }
        ) return null
        return LineupRead.Confirmed(LineupSnapshot(boundary, saved.revision, active, slots(point, boundary, introductions)))
    }

    fun slots(point: UUID, boundary: RallyBoundary, introductions: List<IntroducedPointSlot>): List<TemporarySlot> =
        starters[point].orEmpty().map { (team, slot) ->
            TemporarySlot(slot.slotId.participant(), TeamId(team.toString()), slot.number, boundary,
                slot.resolvedParticipantId?.participant())
        } + introductions.map { (_, slot) ->
            TemporarySlot(slot.slotId.participant(), TeamId(slot.teamId.toString()), slot.number, boundary,
                slot.resolvedParticipantId?.participant(), EventId(slot.introducedByEventId.toString()))
        }
}

internal fun List<PointLineupTeam>.activeActors(): Map<ParticipantId, TeamId> = flatMap { team ->
    team.entries.map { it.actorId.participant() to TeamId(team.teamId.toString()) }
}.toMap()

internal fun UUID.participant() = ParticipantId(toString())
