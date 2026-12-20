package com.github.mihanizzm.ultistats.service

import com.fasterxml.jackson.annotation.JsonInclude

import com.github.mihanizzm.ultistats.repository.jpa.MatchAnnouncementRepository
import com.github.mihanizzm.ultistats.repository.jpa.PointLineupRepository
import com.github.mihanizzm.ultistats.repository.jpa.RetainedPointSlot
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataEventRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataMatchRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Persisted reservation facts, separate from the current effective lineup and journal. */
internal data class SlotReservationsV1(
    val usedSlotIds: List<UUID>,
    val usedEventIds: List<UUID>,
    val usedIntroductionEventIds: List<UUID>,
    val protectedSlotIds: List<UUID>,
    val canceledAnnouncementIds: List<UUID>,
    val reservedNumbers: List<ReservedSlotNumbersV1>,
    val introductions: List<SlotIntroductionV1>,
)

internal data class ReservedSlotNumbersV1(val pointId: UUID, val teamId: UUID, val numbers: List<Int>)

internal data class SlotIntroductionV1(
    val slotId: UUID,
    val pointId: UUID,
    val teamId: UUID,
    val number: Int,
    val introducedByEventId: UUID,
    @get:JsonInclude(JsonInclude.Include.ALWAYS)
    val resolvedParticipantId: UUID?,
)

@Service
internal class PreparedSlotReservationsReader(
    private val matches: SpringDataMatchRepository,
    private val lineups: PointLineupRepository,
    private val events: SpringDataEventRepository,
    private val announcements: MatchAnnouncementRepository,
    private val completionHistory: PointCompletionHistoryService,
) {
    // Query-only operation; PostgreSQL requires a non-read-only transaction for the existing match FOR UPDATE lock.
    @Transactional
    fun read(matchId: UUID): SlotReservationsV1? {
        matches.findByIdForUpdate(matchId) ?: return null
        val slots = lineups.retainedSlots(matchId).sortedWith(
            compareBy<RetainedPointSlot>({ it.pointId.toString() }, { it.teamId.toString() }, { it.number }, { it.slotId.toString() }),
        )
        val introductions = slots.mapNotNull { slot ->
            slot.introducedByEventId?.let { eventId ->
                SlotIntroductionV1(slot.slotId, slot.pointId, slot.teamId, slot.number, eventId, slot.resolvedParticipantId)
            }
        }
        val reservedNumbers = slots.groupBy { it.pointId to it.teamId }.map { (key, entries) ->
            ReservedSlotNumbersV1(key.first, key.second, entries.map { it.number }.distinct().sorted())
        }
        return SlotReservationsV1(
            usedSlotIds = slots.map { it.slotId }.sortedBy(UUID::toString),
            usedEventIds = (events.usedIds(matchId) + completionHistory.restoredIds(matchId)).distinct().sortedBy(UUID::toString),
            usedIntroductionEventIds = introductions.map { it.introducedByEventId }.sortedBy(UUID::toString),
            protectedSlotIds = slots.filter { it.isProtected }.map { it.slotId }.sortedBy(UUID::toString),
            canceledAnnouncementIds = announcements.cancelledIds(matchId).sortedBy(UUID::toString),
            reservedNumbers = reservedNumbers,
            introductions = introductions,
        )
    }
}
