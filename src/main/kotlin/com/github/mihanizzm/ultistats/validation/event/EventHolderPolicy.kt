package com.github.mihanizzm.ultistats.validation.event

import com.github.mihanizzm.ultistats.model.events.Event
import com.github.mihanizzm.ultistats.model.events.EventType.*
import com.github.mihanizzm.ultistats.model.events.OnePlayerEvent
import com.github.mihanizzm.ultistats.model.events.StoredEvent
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import java.util.UUID

/** Folds the recorded journal in sequence order using stable participant and slot IDs. */
internal object EventHolderPolicy {
    fun holderAfter(holder: UUID?, event: Event): UUID? = when (event.type) {
        PICKUP, POSSESSION_SET -> (event as OnePlayerEvent).participant
        PASS, INTERCEPTION -> (event as TwoPlayerEvent).toParticipant
        PLAYER_SUBSTITUTION -> (event as TwoPlayerEvent).let {
            if (holder == it.fromParticipant) it.toParticipant else holder
        }
        PULL, INCOMPLETE_PASS, BLOCK, BLOCK_MARKER, BLOCK_FIELD, GOAL, CALLAHAN, POINT_RESULT -> null
        BRICK, TIMEOUT_START, TIMEOUT_END, HALFTIME_START, HALFTIME_END, ANNOUNCEMENT_START, ANNOUNCEMENT_END -> holder
    }

    data class Mismatch(val holder: UUID, val thrower: UUID)

    fun mismatch(holder: UUID?, event: Event): Mismatch? {
        if (holder == null) return null
        val thrower = when (event.type) {
            PASS, GOAL, BLOCK, BLOCK_MARKER, BLOCK_FIELD, INTERCEPTION, CALLAHAN ->
                (event as TwoPlayerEvent).fromParticipant
            INCOMPLETE_PASS -> (event as OnePlayerEvent).participant
            else -> return null
        }
        return if (thrower == holder) null else Mismatch(holder, thrower)
    }

    /** Legacy mismatches are carried forward by event identity and exact actor pair. */
    fun firstNewMismatch(before: List<StoredEvent>, proposed: List<StoredEvent>): StoredEvent? {
        val existing = mismatchesIn(before).associate { (event, mismatch) -> event.id to mismatch }
        return mismatchesIn(proposed).firstOrNull { (event, mismatch) -> existing[event.id] != mismatch }?.first
    }

    private fun mismatchesIn(journal: List<StoredEvent>): Sequence<Pair<StoredEvent, Mismatch>> = sequence {
        var holder: UUID? = null
        for (stored in journal) {
            mismatch(holder, stored.event)?.let { yield(stored to it) }
            holder = holderAfter(holder, stored.event)
        }
    }
}
