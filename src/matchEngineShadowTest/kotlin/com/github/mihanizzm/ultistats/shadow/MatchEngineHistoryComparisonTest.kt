package com.github.mihanizzm.ultistats.shadow

import com.github.mihanizzm.ultistats.model.events.Event
import com.github.mihanizzm.ultistats.model.events.EventType.*
import com.github.mihanizzm.ultistats.model.events.OnePlayerEvent
import com.github.mihanizzm.ultistats.model.events.StoredEvent
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import org.junit.jupiter.api.Test
import org.ultistats.engine.Event as EngineEvent
import org.ultistats.engine.EventId
import org.ultistats.engine.MatchState
import org.ultistats.engine.Play
import org.ultistats.engine.Transition
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class MatchEngineHistoryComparisonTest {
    private val w = id(1)
    private val n = id(2)
    private val holder = id(22)
    private val author = id(10)
    private val scorer = id(7)
    private val newPuller = id(5)
    private val oldPuller = id(11)
    private val alternateReceiver = id(12)
    private val opening = listOf(
        stored(1, OnePlayerEvent(oldPuller, SHADOW_START, PULL)),
        stored(2, OnePlayerEvent(holder, SHADOW_START, PICKUP)),
    )
    private val goal = stored(4, TwoPlayerEvent(author, scorer, SHADOW_START, GOAL))
    private val nextPull = stored(5, OnePlayerEvent(newPuller, SHADOW_START, PULL))
    private val attempt = ShadowAttempt(nextPull, CurrentDecision.ACCEPTED)
    private val expected = ShadowHistoryDiscrepancy(goal.id, "HOLDER_MISMATCH", holder, author)
    private val comparator = JvmMatchShadowComparator()

    @Test
    fun `warning compares event ID reason and both raw actors independently from the new decision`() {
        val history = prefix(opening + goal)
        val matching = comparator.compare(history, attempt)
        assertEquals("MATCH", matching.outcome)
        assertEquals(listOf(expected), matching.currentReplayDiscrepancies)
        assertEquals(listOf(expected), matching.replayDiscrepancies)
        assertEquals(true, matching.historyEqual)

        val wrongWarnings = mapOf(
            "missing" to null,
            "wrong event" to expected.copy(eventId = opening.last().id),
            "wrong reason" to expected.copy(reason = "INELIGIBLE_PLAYER"),
            "wrong holder" to expected.copy(holder = scorer),
            "wrong thrower" to expected.copy(thrower = scorer),
        )
        for ((control, wrong) in wrongWarnings) {
            val report = comparator.compare(history, attempt) { state, event ->
                val (transition, warning) = replayStoredEvent(state, event)
                transition to if (event.id == EventId(goal.id.toString())) wrong else warning
            }
            assertEquals("ACCEPTED", report.engine, control)
            assertEquals(true, report.scoreEqual, control)
            assertEquals(false, report.historyEqual, control)
            assertEquals("HISTORICAL_DISCREPANCY", report.reason, control)
        }

        // Repeating the same four-field warning is also an extra warning.
        val duplicate = comparator.compare(history, attempt) { state, event ->
            val (transition, warning) = replayStoredEvent(state, event)
            transition to if (event.play is Play.Pickup) expected else warning
        }
        assertEquals(false, duplicate.historyEqual)
        assertEquals("HISTORICAL_DISCREPANCY", duplicate.reason)
        assertEquals(listOf(expected, expected), duplicate.replayDiscrepancies)
    }

    @Test
    fun `a compatible pass and goal prefix has no warning and rejects an invented one`() {
        val pass = stored(3, TwoPlayerEvent(holder, author, SHADOW_START, PASS))
        val history = prefix(opening + pass + goal)
        val compatible = comparator.compare(history, attempt)
        assertEquals("MATCH", compatible.outcome)
        assertEquals(true, compatible.historyEqual)
        assertEquals(emptyList(), compatible.historyReasons)
        val extra = comparator.compare(history, attempt) { state, event ->
            val (transition, warning) = replayStoredEvent(state, event)
            transition to if (event.play is Play.Goal) expected else warning
        }
        assertEquals("ACCEPTED", extra.engine)
        assertEquals(false, extra.historyEqual)
        assertEquals("HISTORICAL_DISCREPANCY", extra.reason)
    }

    @Test
    fun `the old warning cannot mask differences in the recorded goal or projected state`() {
        val history = prefix(opening + goal)
        val changedJournal = comparator.compare(history, attempt) { state, event ->
            val raw = event.play
            if (raw is Play.Goal) {
                val pass = replay(state, 200, Play.Pass(holder.participant(), author.participant()))
                replayStoredEvent(pass.state, event).first to expected
            } else replayStoredEvent(state, event)
        }
        assertEquals("ACCEPTED", changedJournal.engine)
        assertEquals(true, changedJournal.historyEqual)
        assertEquals("ACTIVE_JOURNAL", changedJournal.reason)

        for (changeAuthor in listOf(false, true)) {
            val changedAttribution = comparator.compare(history, attempt) { state, event ->
                val raw = event.play
                if (raw is Play.Goal) {
                    val altered = if (changeAuthor) raw.copy(from = holder.participant()) else raw.copy(scorer = newPuller.participant())
                    replayStoredEvent(state, event.copy(play = altered)).first to expected
                } else replayStoredEvent(state, event)
            }
            assertEquals("ACCEPTED", changedAttribution.engine)
            assertEquals(true, changedAttribution.historyEqual)
            assertEquals("HISTORICAL_EVENT_ATTRIBUTION", changedAttribution.reason)
        }

        val boundary = comparator.compare(history, attempt) { state, event ->
            if (event.play is Play.Goal) {
                val (transition, _) = replayStoredEvent(state, event.copy(id = EventId(id(999).toString())))
                transition to expected
            } else replayStoredEvent(state, event)
        }
        assertEquals("GAP", boundary.outcome)
        assertEquals("LINEUP_UNAVAILABLE", boundary.reason)
        assertEquals(listOf(expected), boundary.replayDiscrepancies)

        val badGoal = ShadowAttempt(stored(6, TwoPlayerEvent(author, scorer, SHADOW_START, GOAL)),
            CurrentDecision.WRITE_REJECTED)
        val changedScore = comparator.compare(history, badGoal) { state, event ->
            if (event.play is Play.Goal) {
                val loose = replay(state, 200, Play.IncompletePass(holder.participant()))
                val nHold = replay(loose.state, 201, Play.Pickup(oldPuller.participant()))
                replayStoredEvent(nHold.state, event.copy(play = Play.Goal(oldPuller.participant(), alternateReceiver.participant())))
                    .first to expected
            } else replayStoredEvent(state, event)
        }
        assertEquals("REJECTED", changedScore.engine)
        assertEquals(true, changedScore.historyEqual)
        assertEquals("SCORE", changedScore.reason)

        val phase = comparator.compare(history, badGoal) { state, event ->
            val raw = event.play
            if (raw is Play.Goal) {
                val (transition, _) = replayStoredEvent(state, event.copy(play = Play.Pass(holder.participant(), raw.scorer)))
                transition to expected
            } else replayStoredEvent(state, event)
        }
        assertEquals("REJECTED", phase.engine)
        assertEquals(true, phase.historyEqual)
        assertEquals("PHASE", phase.reason)

        val nextPickup = stored(6, OnePlayerEvent(oldPuller, SHADOW_START, PICKUP))
        val denied = ShadowAttempt(stored(7, TwoPlayerEvent(alternateReceiver, oldPuller, SHADOW_START, GOAL)),
            CurrentDecision.WRITE_REJECTED)
        val actual = comparator.compare(prefix(opening + listOf(goal, nextPull, nextPickup)), denied)
        assertEquals("MATCH", actual.outcome)
        assertEquals("REJECTED", actual.engine)
        assertEquals(true, actual.historyEqual)
        val otherHolder = comparator.compare(prefix(opening + listOf(goal, nextPull, nextPickup)), denied) { state, event ->
            val replayed = if (event.id == EventId(nextPickup.id.toString())) {
                event.copy(play = Play.Pickup(alternateReceiver.participant()))
            } else event
            replayStoredEvent(state, replayed)
        }
        assertEquals(true, otherHolder.historyEqual)
        assertEquals("DECISION", otherHolder.reason)

        val alsoDenied = denied.copy(candidate = stored(7, TwoPlayerEvent(holder, oldPuller, SHADOW_START, GOAL)))
        val holderMismatch = comparator.compare(prefix(opening + listOf(goal, nextPull, nextPickup)), alsoDenied) { state, event ->
            val replayed = if (event.id == EventId(nextPickup.id.toString())) {
                event.copy(play = Play.Pickup(alternateReceiver.participant()))
            } else event
            replayStoredEvent(state, replayed)
        }
        assertEquals("REJECTED", holderMismatch.engine)
        assertEquals(true, holderMismatch.historyEqual)
        assertEquals("HOLDER", holderMismatch.reason)
    }

    @Test
    fun `undo of a later pull cannot erase a misplaced warning on the retained goal`() {
        val report = comparator.compare(prefix(opening + listOf(goal, nextPull)),
            ShadowAttempt(nextPull, CurrentDecision.ACCEPTED, undo = true)) { state, event ->
            val (transition, warning) = replayStoredEvent(state, event)
            transition to warning?.copy(eventId = nextPull.id)
        }
        assertEquals("ACCEPTED", report.engine)
        assertEquals(false, report.historyEqual)
        assertEquals("HISTORICAL_DISCREPANCY", report.reason)
        assertEquals(nextPull.id, assertNotNull(report.replayDiscrepancies.singleOrNull()).eventId)
    }

    private fun replay(state: MatchState, event: Long, play: Play): Transition.Applied {
        val record = EngineEvent(EventId(id(event).toString()), state.boundary, state.lineupVersion, play)
        return replayStoredEvent(state, record).first as Transition.Applied
    }

    private fun prefix(events: List<StoredEvent>) = ShadowPrefix(
        id(0), mapOf(holder to w, author to w, scorer to w, newPuller to w, oldPuller to n, alternateReceiver to n),
        emptyMap(), events,
    )

    private fun stored(seq: Int, event: Event) = StoredEvent(id(100L + seq), seq, event)

    private fun id(number: Long) = UUID(0, number)
}
