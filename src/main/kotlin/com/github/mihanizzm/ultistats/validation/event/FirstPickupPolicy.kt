package com.github.mihanizzm.ultistats.validation.event

import com.github.mihanizzm.ultistats.model.events.EventType.*
import com.github.mihanizzm.ultistats.model.events.OnePlayerEvent
import com.github.mihanizzm.ultistats.model.events.StoredEvent
import java.util.UUID

/** Tracks the opening pull until the point's first possession is established. */
internal object FirstPickupPolicy {
    data class PendingPull(
        val eventId: UUID,
        val participantId: UUID,
        val state: EventSequenceState = EventSequenceState.PullInFlight,
    )

    data class Violation(
        val eventId: UUID,
        val pullId: UUID,
        val pullingTeam: UUID?,
        val pickupTeam: UUID?,
        val state: EventSequenceState,
    )

    const val DETAIL = "Only a participant on the receiving team can make the first PICKUP after PULL."

    fun after(pending: PendingPull?, stored: StoredEvent): PendingPull? = when (stored.event.type) {
        PULL -> PendingPull(stored.id, (stored.event as OnePlayerEvent).participant)
        BRICK -> pending?.copy(state = EventSequenceState.PickupRequired)
        PICKUP, POSSESSION_SET, GOAL, CALLAHAN, POINT_RESULT -> null
        else -> pending
    }

    fun violation(
        pending: PendingPull?, candidate: StoredEvent, teamOf: (UUID) -> UUID?,
    ): Violation? {
        if (pending == null || candidate.event.type != PICKUP) return null
        val pullingTeam = teamOf(pending.participantId)
        val pickupTeam = teamOf((candidate.event as OnePlayerEvent).participant)
        if (pullingTeam != null && pickupTeam != null && pullingTeam != pickupTeam) return null
        return Violation(candidate.id, pending.eventId, pullingTeam, pickupTeam, pending.state)
    }

    /** Keep an existing historical violation when its pull and pickup team relationship still match. */
    fun firstNewViolation(
        before: List<StoredEvent>, proposed: List<StoredEvent>, actorTeams: Map<UUID, UUID>,
    ): Violation? {
        val existing = violations(before, actorTeams).associateBy { it.eventId }
        return violations(proposed, actorTeams).firstOrNull { candidate ->
            val prior = existing[candidate.eventId]
            prior?.pullId != candidate.pullId || prior.pullingTeam != candidate.pullingTeam ||
                prior.pickupTeam != candidate.pickupTeam
        }
    }

    private fun violations(journal: List<StoredEvent>, actorTeams: Map<UUID, UUID>): Sequence<Violation> = sequence {
        var pending: PendingPull? = null
        for (stored in journal) {
            violation(pending, stored, actorTeams::get)?.let { yield(it) }
            pending = after(pending, stored)
        }
    }
}
