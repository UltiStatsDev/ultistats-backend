package com.github.mihanizzm.ultistats.service

import com.github.mihanizzm.ultistats.dto.request.UnknownEventCorrectionRequest
import com.github.mihanizzm.ultistats.dto.response.PointStarterCorrectionEvent
import com.github.mihanizzm.ultistats.dto.response.PointStarterCorrectionSide
import com.github.mihanizzm.ultistats.dto.response.PointStarterCorrectionSide.FROM
import com.github.mihanizzm.ultistats.dto.response.PointStarterCorrectionSide.TO
import com.github.mihanizzm.ultistats.dto.response.UnknownEventCorrectionPreview
import com.github.mihanizzm.ultistats.model.EventEntity
import com.github.mihanizzm.ultistats.model.PointLineup
import com.github.mihanizzm.ultistats.model.PointLineupPlayer
import com.github.mihanizzm.ultistats.model.PointLineupTemporary
import com.github.mihanizzm.ultistats.model.events.EventCategory
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.PointBoundary
import com.github.mihanizzm.ultistats.model.events.StoredEvent
import com.github.mihanizzm.ultistats.repository.jpa.IntroducedPointSlot
import java.util.UUID

internal data class UnknownEventCorrection(
    val preview: UnknownEventCorrectionPreview,
    val changedRows: Map<UUID, EventEntity>,
) {
    companion object {
        fun propose(
            point: PointBoundary,
            rows: List<EventEntity>,
            lineup: PointLineup,
            effectiveJournal: ConfirmedJournal,
            rosterTeams: Map<UUID, UUID>,
            unknownTeams: Map<UUID, UUID>,
            introduced: List<IntroducedPointSlot>,
            capacity: Int,
            request: UnknownEventCorrectionRequest,
        ): UnknownEventCorrection {
            val target = request.targetParticipantId
            val unknown = request.expectedUnknownParticipantId
            val team = unknownTeams[unknown]
            if (team == null || rosterTeams[target] != team) {
                conflict("The expected UNKNOWN and target PLAYER must belong to the same match snapshot team")
            }
            val index = rows.indexOfFirst { it.id == request.eventId }
            if (index < 0) conflict("The selected event is outside the active journal segment for this point")
            val selected = rows[index]
            if (selected.eventType == EventType.PLAYER_SUBSTITUTION || selected.actor(request.role) != unknown) {
                conflict("The selected event role does not contain the expected UNKNOWN in an editable action")
            }
            val effective = effectiveJournal.effectiveTeamsBefore(
                point.pointId, rows.take(index).map { StoredEvent(it.id, it.sequenceNumber, it.toDomain()) },
            ).first { it.teamId == team }

            val wrongStarter = request.wrongStarterId
            val starter = if (PointLineupPlayer(target) in effective.entries) {
                if (wrongStarter != null) conflict("The target is already active for the selected event")
                null
            } else {
                if (effective.entries.filterIsInstance<PointLineupTemporary>().any { it.resolvedParticipantId == target }) {
                    conflict("The target is already represented by a TEMPORARY slot for the selected event")
                }
                if (wrongStarter == null) conflict("An off-field target requires an explicit wrong starter")
                val confirmedTeam = lineup.teams.first { it.teamId == team }
                if (confirmedTeam.entries.size != capacity || PointLineupPlayer(wrongStarter) !in effective.entries) {
                    conflict("The wrong starter must still be active for this event on a team with a full confirmed lineup")
                }
                if (introduced.any { it.slot.resolvedParticipantId == target }) {
                    conflict("The target is already identified as an incoming reserve in this point")
                }
                val proposed = PointStarterCorrection.propose(point, rows, lineup, wrongStarter, target, rosterTeams)
                val pullIndex = rows.indexOfFirst { it.id == point.pullEventId }
                val boundaryIndex = rows.indexOfFirst { it.id == proposed.preview.boundary.eventId }
                if (pullIndex < 0 || index !in pullIndex..boundaryIndex) {
                    conflict("The selected event is outside the wrong starter's initial period")
                }
                proposed
            }

            val fromStarterCorrection = starter?.changedRows?.get(selected.id) ?: selected
            val oppositeActor = fromStarterCorrection.actor(if (request.role == FROM) TO else FROM)
            val oppositeResolvedIdentity = lineup.teams.flatMap { it.entries }.filterIsInstance<PointLineupTemporary>()
                .firstOrNull { it.slotId == oppositeActor }?.resolvedParticipantId
                ?: introduced.firstOrNull { it.slot.slotId == oppositeActor }?.slot?.resolvedParticipantId
            if (oppositeActor == target || oppositeResolvedIdentity == target) {
                conflict("The correction would put the target player on both sides of the event")
            }
            val identified = when (request.role) {
                FROM -> fromStarterCorrection.copy(fromParticipantId = target, creationFingerprint = null)
                TO -> fromStarterCorrection.copy(toParticipantId = target, creationFingerprint = null)
            }
            val changed = starter?.changedRows.orEmpty() + (selected.id to identified)
            val starterEvents = starter?.preview?.changedEvents.orEmpty().associateBy { it.eventId }
            val changes = rows.mapNotNull { row ->
                if (row.id != selected.id) starterEvents[row.id]
                else PointStarterCorrectionEvent(row.id, row.eventType, PointStarterCorrectionSide.entries.filter {
                    it == request.role || it in starterEvents[row.id]?.sides.orEmpty()
                })
            }
            val preview = UnknownEventCorrectionPreview(point.pointId, team, selected.id, request.role, unknown,
                target, starter?.lineup ?: lineup, starter?.preview, changes)
            return UnknownEventCorrection(preview, changed)
        }

        private fun EventEntity.actor(side: PointStarterCorrectionSide): UUID? = when (eventType.category) {
            EventCategory.TWO_PLAYER ->
                if (side == FROM) fromSlotId ?: fromParticipantId else toSlotId ?: toParticipantId
            EventCategory.ONE_PLAYER -> if (side == FROM) fromSlotId ?: fromParticipantId else null
            else -> null
        }

        private fun conflict(detail: String): Nothing =
            throw PointLineupRejectedException(PointLineupProblemCode.POINT_LINEUP_CONFLICT, detail)
    }
}
