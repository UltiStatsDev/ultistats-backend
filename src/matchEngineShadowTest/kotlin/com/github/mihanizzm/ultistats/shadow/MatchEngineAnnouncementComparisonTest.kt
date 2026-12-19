package com.github.mihanizzm.ultistats.shadow

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.github.mihanizzm.ultistats.model.events.AnnouncementStartEvent
import com.github.mihanizzm.ultistats.model.events.EventType.*
import com.github.mihanizzm.ultistats.model.events.OnePlayerEvent
import com.github.mihanizzm.ultistats.model.events.StoredEvent
import com.github.mihanizzm.ultistats.model.events.SystemEvent
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import org.junit.jupiter.api.Test
import org.ultistats.engine.AnnouncementId
import org.ultistats.engine.AnnouncementInterval
import org.ultistats.engine.CancelledAnnouncement
import org.ultistats.engine.Command
import org.ultistats.engine.Event
import org.ultistats.engine.EventId
import org.ultistats.engine.LineupVersion
import org.ultistats.engine.MatchState
import org.ultistats.engine.Phase
import org.ultistats.engine.Play
import org.ultistats.engine.RallyBoundary
import org.ultistats.engine.Rejection
import org.ultistats.engine.TeamId
import org.ultistats.engine.Transition
import org.ultistats.engine.apply
import org.ultistats.engine.applyLegacyAnnouncement
import org.ultistats.engine.eligible
import org.ultistats.engine.startMatch
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame

class MatchEngineAnnouncementComparisonTest {
    private val w = id(1)
    private val n = id(2)
    private val w22 = id(22)
    private val w10 = id(10)
    private val n11 = id(11)
    private val roster = mapOf(w22 to w, w10 to w, n11 to n)
    private val at = SHADOW_START.plusSeconds(9).plusNanos(123_456_789)
    private val prefix = listOf(
        StoredEvent(id(101), 1, OnePlayerEvent(n11, SHADOW_START.plusSeconds(1), PULL)),
        StoredEvent(id(102), 2, OnePlayerEvent(n11, SHADOW_START.plusSeconds(2), BRICK)),
        StoredEvent(id(103), 3, OnePlayerEvent(w22, SHADOW_START.plusSeconds(3), PICKUP)),
    )
    private val start = StoredEvent(id(104), 4, AnnouncementStartEvent(null, at))
    private val end = StoredEvent(id(105), 5, SystemEvent(at.plusSeconds(8), ANNOUNCEMENT_END))

    @Test
    fun `strict Record rejects both marker types even when the legacy command accepts them`() {
        val picked = possession()
        val open = start.engineEvent(picked)
        val paused = assertIs<Transition.Applied>(applyLegacyAnnouncement(picked, open)).state
        val close = end.engineEvent(paused)
        val resumed = assertIs<Transition.Applied>(applyLegacyAnnouncement(paused, close)).state
        assertEquals(Phase.ANNOUNCEMENT, paused.phase)
        assertEquals(Phase.IN_POSSESSION, resumed.phase)
        assertEquals(w22.participant(), resumed.holder)
        assertEquals(listOf(open, close), resumed.journal.takeLast(2))
        assertEquals(emptyList(), resumed.announcements)
        val rows = listOf(picked to open, paused to close).map { (before, event) ->
            val strict = assertIs<Transition.Rejected>(
                apply(before, Command.Record(event.id, event.boundary, event.lineupVersion, event.play)),
            )
            assertEquals(Rejection.ACTION_NOT_ALLOWED, strict.reason)
            assertSame(before, strict.state)
            mapOf("marker" to event, "strictReason" to strict.reason, "legacy" to "ACCEPTED")
        }
        emit("strict-legacy", rows)
    }

    @Test
    fun `compatibility command rejects reused ID and stale event context`() {
        val picked = possession()
        val open = start.engineEvent(picked)
        val paused = assertIs<Transition.Applied>(applyLegacyAnnouncement(picked, open)).state
        val close = end.engineEvent(paused)
        val controls = mapOf(
            Rejection.EVENT_ID_USED to close.copy(id = open.id),
            Rejection.WRONG_BOUNDARY to close.copy(boundary = RallyBoundary.AfterGoal(EventId("synthetic-stale-goal"))),
            Rejection.LINEUP_VERSION_CHANGED to close.copy(lineupVersion = LineupVersion(2)),
            Rejection.ANNOUNCEMENT_END_BEFORE_START to close.copy(play = Play.AnnouncementEnd(at.minusNanos(1).engineTime())),
        )
        for ((reason, candidate) in controls) {
            val rejected = assertIs<Transition.Rejected>(applyLegacyAnnouncement(paused, candidate))
            assertEquals(reason, rejected.reason)
            assertSame(paused, rejected.state)
        }
        emit("legacy-context", controls)
    }

    @Test
    fun `committed comparison detects changed raw marker team or time independently from journal IDs`() {
        val pass = StoredEvent(id(106), 6, TwoPlayerEvent(w22, w10, at.plusSeconds(10), PASS))
        val history = ShadowPrefix(id(0), roster, emptyMap(), prefix + start + end, startedAt = SHADOW_START)
        val comparator = JvmMatchShadowComparator()
        val attempt = ShadowAttempt(pass, CurrentDecision.ACCEPTED)
        val actual = comparator.compare(history, attempt)
        assertEquals("MATCH", actual.outcome)
        val markerList = listOf(
            ShadowAnnouncementMarker(start.id, ANNOUNCEMENT_START, null, at),
            ShadowAnnouncementMarker(end.id, ANNOUNCEMENT_END, null, at.plusSeconds(8)),
        )
        assertEquals(markerList, actual.currentAnnouncementJournal)
        assertEquals(markerList, actual.engineAnnouncementJournal)

        val substitutions = listOf(
            start.id to Play.AnnouncementStart(TeamId(n.toString()), at.engineTime()),
            start.id to Play.AnnouncementStart(null, at.plusNanos(1).engineTime()),
            end.id to Play.AnnouncementEnd(at.plusSeconds(8).plusNanos(1).engineTime()),
        )
        for ((id, play) in substitutions) {
            val changed = comparator.compare(history, attempt) { state, event ->
                replayStoredEvent(state, if (event.id.value == id.toString()) event.copy(play = play) else event)
            }
            assertEquals("ACCEPTED", changed.engine)
            assertEquals("LEGACY_ANNOUNCEMENT_JOURNAL", changed.reason)
            assertEquals(markerList, changed.currentAnnouncementJournal)
        }
    }

    @Test
    fun `START checks the prefix maximum even when its own timestamp is later`() {
        val history = ShadowPrefix(id(0), roster, emptyMap(), prefix, startedAt = SHADOW_START)
        val attempt = ShadowAttempt(start, CurrentDecision.ACCEPTED)
        val comparator = JvmMatchShadowComparator()

        assertNull(start.engineEvent(possession()).occurredAt)
        assertEquals("MATCH", comparator.compare(history, attempt).outcome)
        for ((time, outcome, reason) in listOf(
            Triple(null, "GAP", "EVENT_TIMES_INCOMPLETE"),
            Triple(prefix.last().event.occurredAt.minusNanos(1).engineTime(), "DIFFERENCE", "LATEST_OCCURRED_AT"),
        )) {
            val changed = comparator.compare(history, attempt) { state, event ->
                val replayed = if (event.play is Play.Pickup) event.copy(occurredAt = time) else event
                replayStoredEvent(state, replayed)
            }
            assertEquals(outcome, changed.outcome)
            assertEquals(reason, changed.reason)
        }
    }

    @Test
    fun `accepted reverse marker warning matches independent history`() {
        val earlierEnd = end.copy(event = SystemEvent(at.minusNanos(1), ANNOUNCEMENT_END))
        val history = ShadowPrefix(id(0), roster, emptyMap(), prefix + start + earlierEnd, startedAt = SHADOW_START)
        val laterStart = start.copy(id = id(106), sequenceNumber = 6)
        val comparator = JvmMatchShadowComparator()
        val attempt = ShadowAttempt(laterStart, CurrentDecision.ACCEPTED)
        val result = comparator.compare(history, attempt)
        assertEquals("MATCH", result.outcome)
        assertNull(result.reason)
        assertEquals(listOf("LEGACY_ANNOUNCEMENT_ORDER"), result.historyReasons)
        assertEquals(true, result.historyEqual)
        val expected = ShadowLegacyAnnouncementOrder(earlierEnd.id, start.id, "ANNOUNCEMENT_END_BEFORE_START",
            at, earlierEnd.event.occurredAt)
        assertEquals(listOf(expected), result.currentReplayDiscrepancies)
        assertEquals(listOf(expected), result.replayDiscrepancies)

        val changedWarnings = listOf(null, expected.copy(eventId = id(999)), expected.copy(startEventId = id(999)),
            expected.copy(reason = "EVENT_OUT_OF_ORDER"), expected.copy(startedAt = at.plusNanos(1)),
            expected.copy(endedAt = at.minusNanos(2)))
        for (warning in changedWarnings) {
            val changed = comparator.compare(history, attempt) { state, event ->
                val replay = replayStoredEvent(state, event)
                if (event.id.value == earlierEnd.id.toString()) replay.copy(announcementOrder = warning) else replay
            }
            assertEquals("DIFFERENCE", changed.outcome, warning.toString())
            assertEquals("HISTORICAL_DISCREPANCY", changed.reason)
            assertEquals(false, changed.historyEqual)
            assertEquals(listOf(expected), changed.currentReplayDiscrepancies)
            assertEquals(listOfNotNull(warning), changed.replayDiscrepancies)
            assertEquals(result.engineAnnouncementJournal, changed.engineAnnouncementJournal)
        }

        val ordered = history.copy(events = prefix + start + end)
        val later = start.copy(event = AnnouncementStartEvent(null, end.event.occurredAt), id = id(106), sequenceNumber = 6)
        val extra = comparator.compare(ordered, ShadowAttempt(later, CurrentDecision.ACCEPTED)) { state, event ->
            val replay = replayStoredEvent(state, event)
            if (event.id.value == end.id.toString()) replay.copy(announcementOrder = expected) else replay
        }
        assertEquals("DIFFERENCE", extra.outcome)
        assertEquals("HISTORICAL_DISCREPANCY", extra.reason)
        assertEquals(emptyList(), extra.currentReplayDiscrepancies)
        assertEquals(listOf(expected), extra.replayDiscrepancies)
    }

    @Test
    fun `modern commands preserve interval across gameplay Undo and audit reversed clock on cancellation`() {
        val picked = possession()
        val id = AnnouncementId("synthetic-call")
        val announcedAt = at.engineTime()
        val cancelAt = at.minusSeconds(4).plusNanos(2).engineTime()
        val opening = Command.StartAnnouncement(id, TeamId(n.toString()), announcedAt)
        val opened = picked.run(opening)
        assertEquals(listOf(AnnouncementInterval(id, opening.teamId, announcedAt, null)), opened.announcements)
        assertEquals(eligible(picked).copy(openAnnouncementId = id), eligible(opened))
        assertEquals(picked.journal, opened.journal)
        assertEquals(picked.journalRevision, opened.journalRevision)
        assertSame(opened, opened.run(opening))
        val conflicting = assertIs<Transition.Rejected>(apply(opened, opening.copy(teamId = null)))
        assertEquals(Rejection.ANNOUNCEMENT_ID_CONFLICT, conflicting.reason)
        val illegalEnd = assertIs<Transition.Rejected>(apply(opened, Command.EndAnnouncement(id, cancelAt)))
        assertEquals(Rejection.ANNOUNCEMENT_END_BEFORE_START, illegalEnd.reason)

        val pass = EventId("synthetic-pass")
        val passed = opened.run(Command.Record(pass, opened.boundary, opened.lineupVersion,
            Play.Pass(w22.participant(), w10.participant())))
        val undo = Command.UndoLast(pass, passed.journalRevision)
        val undone = passed.run(undo)
        assertEquals(w22.participant(), undone.holder)
        assertEquals(opened.announcements, undone.announcements)
        assertEquals(picked.journal, undone.journal)
        assertSame(undone, undone.run(undo))
        val endedAt = at.plusSeconds(8).engineTime()
        val ended = undone.run(Command.EndAnnouncement(id, endedAt))
        assertEquals(endedAt, ended.announcements.single().endedAt)
        assertEquals(null, eligible(ended).openAnnouncementId)

        val cancel = Command.CancelAnnouncement(id, cancelAt)
        val cancelled = undone.run(cancel)
        assertEquals(undone.journal, cancelled.journal)
        assertEquals(undone.journalRevision, cancelled.journalRevision)
        assertEquals(emptyList(), cancelled.announcements)
        assertEquals(null, eligible(cancelled).openAnnouncementId)
        val audit = CancelledAnnouncement(id, opening.teamId, announcedAt, cancelAt)
        assertEquals(listOf(audit), cancelled.cancelledAnnouncements)
        assertSame(cancelled, cancelled.run(cancel.copy(cancelledAt = announcedAt)))
        val stale = apply(cancelled, Command.EndAnnouncement(id, endedAt))
        assertEquals(Rejection.ANNOUNCEMENT_CANCELLED, assertIs<Transition.Rejected>(stale).reason)
        emit("modern-interval", mapOf("ended" to ended.announcements, "activeAfterCancel" to cancelled.announcements,
            "audit" to cancelled.cancelledAnnouncements, "conflictingStart" to conflicting.reason,
            "earlyEnd" to illegalEnd.reason, "undoRestoredHolder" to undone.holder))
    }

    private fun possession(): MatchState =
        prefix.fold(startMatch(TeamId(w.toString()), TeamId(n.toString()),
            roster.map { (id, team) -> id.participant() to TeamId(team.toString()) }.toMap(),
            TeamId(n.toString()), SHADOW_START.engineTime())) { state, record ->
            val event = record.engineEvent(state)
            state.run(Command.Record(event.id, event.boundary, event.lineupVersion, event.play))
        }

    private fun MatchState.run(command: Command) = assertIs<Transition.Applied>(apply(this, command)).state

    private fun emit(scenario: String, data: Any) =
        println("match-engine-legacy-control " + jacksonObjectMapper().writeValueAsString(mapOf("scenario" to scenario, "data" to data)))

    private fun id(number: Long) = UUID(0, number)
}
