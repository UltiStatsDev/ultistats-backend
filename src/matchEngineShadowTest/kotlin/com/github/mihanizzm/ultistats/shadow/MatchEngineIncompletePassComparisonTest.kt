package com.github.mihanizzm.ultistats.shadow

import com.github.mihanizzm.ultistats.model.MatchStatus
import com.github.mihanizzm.ultistats.model.PointLineup
import com.github.mihanizzm.ultistats.model.PointLineupTeam
import com.github.mihanizzm.ultistats.model.PointLineupPlayer
import com.github.mihanizzm.ultistats.model.PointLineupTemporary
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.EventType.*
import com.github.mihanizzm.ultistats.model.events.OnePlayerEvent
import com.github.mihanizzm.ultistats.model.events.PointTimeline
import com.github.mihanizzm.ultistats.model.events.StoredEvent
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import org.junit.jupiter.api.Test
import org.ultistats.engine.Command
import org.ultistats.engine.MatchTime
import org.ultistats.engine.Play
import org.ultistats.engine.ReplayWarning
import org.ultistats.engine.TeamId
import org.ultistats.engine.Transition
import org.ultistats.engine.apply
import org.ultistats.engine.replayEvent
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class MatchEngineIncompletePassComparisonTest {
    private val w = id(1)
    private val n = id(2)
    private val w22 = id(22)
    private val w10 = id(10)
    private val n11 = id(11)
    private val n10 = id(110)
    private val roster = mapOf(w22 to w, w10 to w, n11 to n, n10 to n)
    private val opening = listOf(one(1, PULL, n11), one(2, BRICK, n11))
    private val held = opening + one(3, PICKUP, w22)
    private val loss = one(4, INCOMPLETE_PASS, w22)
    private val comparator = JvmMatchShadowComparator()

    @Test
    fun `loss compares strict and staged input and committed replay without inventing a receiver`() {
        val wrong = compare(held, one(4, INCOMPLETE_PASS, w10), CurrentDecision.WRITE_REJECTED)
        assertEquals("MATCH", wrong.outcome)
        assertEquals("HOLDER_MISMATCH", wrong.reason)
        assertEquals("IN_POSSESSION", wrong.enginePhase)

        val strict = compare(held, loss)
        assertEquals("MATCH", strict.outcome)
        assertEquals("AWAITING_PICKUP", strict.enginePhase)
        assertNull(strict.enginePossession)
        assertEquals("NONE", strict.engineHolder)
        assertEquals(listOf(0, 0), strict.engineScore)
        assertEquals(listOf(ShadowIncompletePass(loss.id, w22)), strict.engineIncompletePasses)
        assertEquals(strict.currentIncompletePasses, strict.engineIncompletePasses)
        assertEquals("FIRST_PULLING", strict.pickupHint)
        assertEquals(strict.pickupHint, strict.enginePickupHint)
        assertEquals("FIRST_RECEIVING", strict.engineReceivingTeam)

        val sameSide = compare(held + loss, one(5, PICKUP, w10), stagedCount = 1)
        val otherSide = compare(held + loss, one(5, PICKUP, n10))
        // The legacy recorder still permits either team, while Engine 0.6 requires the turnover team.
        assertEquals("DIFFERENCE", sameSide.outcome)
        assertEquals("INELIGIBLE_PLAYER", sameSide.reason)
        assertEquals("AWAITING_PICKUP", sameSide.enginePhase)
        assertEquals("MATCH", otherSide.outcome)

        val committed = comparator.compare(prefix(held + loss), ShadowAttempt(one(5, POSSESSION_SET, n10),
            CurrentDecision.ACCEPTED)) { state, event ->
            if (event.id.value == loss.id.toString()) assertEquals(w22.participant(),
                assertIs<Play.IncompletePass>(event.play).player)
            replayStoredEvent(state, event)
        }
        assertEquals("MATCH", committed.outcome)
    }

    @Test
    fun `a thrower can lose possession without another receiver on that team`() {
        val noReceiver = prefix(held).copy(roster = roster - w10)
        val actual = comparator.compare(noReceiver, ShadowAttempt(loss, CurrentDecision.ACCEPTED))
        assertEquals("MATCH", actual.outcome)
        assertEquals(listOf(ShadowIncompletePass(loss.id, w22)), actual.engineIncompletePasses)
    }

    @Test
    fun `a replayed historical first pickup preserves warning holder and possession`() {
        val historicalPickup = one(3, PICKUP, n10)
        val candidate = one(4, INCOMPLETE_PASS, n10)
        val expected = ShadowFirstPickupTeam(historicalPickup.id, "FIRST_PICKUP_WRONG_TEAM", n10, w, n)
        val decision = comparator.compare(prefix(opening + historicalPickup), ShadowAttempt(candidate, CurrentDecision.ACCEPTED)) { state, event ->
            val replayed = replayStoredEvent(state, event)
            if (event.id.value == historicalPickup.id.toString()) {
                val raw = replayEvent(state, event)
                val warning = assertIs<ReplayWarning.FirstPickupTeam>(raw.warning)
                assertEquals(event.id, warning.eventId)
                assertEquals("FIRST_PICKUP_WRONG_TEAM", warning.reason.name)
                assertEquals(n10.participant(), warning.player)
                assertEquals(TeamId(w.toString()), warning.expectedTeam)
                assertEquals(TeamId(n.toString()), warning.actualTeam)
                val after = assertIs<Transition.Applied>(replayed.transition).state
                assertEquals(n10.participant(), after.holder)
                assertEquals(TeamId(n.toString()), after.possession)
                assertNull(replayed.discrepancy)
                assertEquals(expected, replayed.firstPickupTeam)

                val strict = apply(state, Command.Record(event.id, event.boundary, event.lineupVersion,
                    event.play, occurredAt = event.occurredAt))
                assertEquals("INELIGIBLE_PLAYER", assertIs<Transition.Rejected>(strict).reason.name)
            }
            replayed
        }
        assertEquals("MATCH", decision.outcome)
        assertEquals(listOf(expected), decision.currentReplayDiscrepancies)
        assertEquals(listOf(expected), decision.replayDiscrepancies)
        assertEquals((opening + historicalPickup).map { it.id }, decision.retainedHistoryIds)
    }

    @Test
    fun `missing extra and changed first pickup warning fields are differences`() {
        val pickup = one(3, PICKUP, n10)
        val history = prefix(opening + pickup)
        val attempt = ShadowAttempt(one(4, INCOMPLETE_PASS, n10), CurrentDecision.ACCEPTED)
        val expected = ShadowFirstPickupTeam(pickup.id, "FIRST_PICKUP_WRONG_TEAM", n10, w, n)
        val altered = listOf(
            null,
            expected.copy(eventId = opening.first().id),
            expected.copy(reason = "INELIGIBLE_PLAYER"),
            expected.copy(player = n11),
            expected.copy(expectedTeam = n),
            expected.copy(actualTeam = w),
        )
        for (warning in altered) {
            val decision = comparator.compare(history, attempt) { state, event ->
                val replay = replayStoredEvent(state, event)
                if (event.id.value == pickup.id.toString()) replay.copy(firstPickupTeam = warning) else replay
            }
            assertEquals("DIFFERENCE", decision.outcome)
            assertEquals("HISTORICAL_DISCREPANCY", decision.reason)
            assertEquals(listOf(expected), decision.currentReplayDiscrepancies)
            assertEquals(listOfNotNull(warning), decision.replayDiscrepancies)
        }

        val extra = comparator.compare(history, attempt) { state, event ->
            val replay = replayStoredEvent(state, event)
            if (event.id.value == opening.first().id.toString()) replay.copy(firstPickupTeam = expected) else replay
        }
        assertEquals("DIFFERENCE", extra.outcome)
        assertEquals("HISTORICAL_DISCREPANCY", extra.reason)
        assertEquals(listOf(expected, expected), extra.replayDiscrepancies)

        val changedTime = comparator.compare(history, attempt) { state, event ->
            val shifted = pickup.event.occurredAt.plusNanos(1)
            replayStoredEvent(state, if (event.id.value == pickup.id.toString()) {
                event.copy(occurredAt = MatchTime(shifted.epochSecond, shifted.nano))
            } else event)
        }
        assertEquals("DIFFERENCE", changedTime.outcome)
        assertEquals("HISTORICAL_PICKUP_JOURNAL", changedTime.reason)
        assertEquals(true, changedTime.historyEqual)
    }

    @Test
    fun `historical warning uses the next rally pull and raw temporary slot ID`() {
        val goal = StoredEvent(id(104), 4, TwoPlayerEvent(w22, w10, SHADOW_START.plusSeconds(4), GOAL))
        val pull = one(5, PULL, w22)
        val slot = id(201)
        val pickup = one(6, PICKUP, slot)
        val release = one(7, INCOMPLETE_PASS, slot)
        val journal = held + goal + pull + pickup
        val point = PointTimeline.from(id(0), MatchStatus.IN_PROGRESS, journal).last().pointId
        val lineup = PointLineup(1, listOf(
            PointLineupTeam(w, listOf(PointLineupPlayer(w22), PointLineupTemporary(slot, 1, w10))),
            PointLineupTeam(n, listOf(PointLineupPlayer(n11))),
        ))
        val frame = prefix(journal).copy(lineups = mapOf(point to lineup),
            eventSlotIds = mapOf(pickup.id to setOf(slot), release.id to setOf(slot)))
        val decision = comparator.compare(frame, ShadowAttempt(release, CurrentDecision.ACCEPTED))
        val expected = ShadowFirstPickupTeam(pickup.id, "FIRST_PICKUP_WRONG_TEAM", slot, n, w)
        assertEquals("MATCH", decision.outcome)
        assertEquals(listOf(expected), decision.currentReplayDiscrepancies)
        assertEquals(listOf(expected), decision.replayDiscrepancies)
        assertEquals(journal.map { it.id }, decision.retainedHistoryIds)
    }

    @Test
    fun `historical first pickup exception does not admit off-lineup actors or an invalid phase`() {
        val pickup = one(3, PICKUP, n10)
        val history = opening + pickup
        val point = PointTimeline.from(id(0), MatchStatus.IN_PROGRESS, history).single().pointId
        val lineup = PointLineup(1, listOf(
            PointLineupTeam(w, listOf(PointLineupPlayer(w22), PointLineupPlayer(w10))),
            PointLineupTeam(n, listOf(PointLineupPlayer(n11))),
        ))
        val frame = prefix(history).copy(lineups = mapOf(point to lineup))
        val offLineup = comparator.compare(frame, ShadowAttempt(one(4, INCOMPLETE_PASS, n10), CurrentDecision.ACCEPTED))
        val wrongPhase = compare(held + one(4, PICKUP, n10), one(5, INCOMPLETE_PASS, n10))
        for (decision in listOf(offLineup, wrongPhase)) {
            assertEquals("GAP", decision.outcome)
            assertEquals("PREFIX_REJECTED", decision.reason)
            assertEquals(emptyList(), decision.replayDiscrepancies)
        }
    }

    @Test
    fun `a historical wrong thrower stays rejected and cannot borrow the PASS and GOAL compatibility path`() {
        val wrong = one(4, INCOMPLETE_PASS, w10)
        val candidate = one(5, PICKUP, n10)
        val historical = compare(held + wrong, candidate)
        assertEquals("GAP", historical.outcome)
        assertEquals("PREFIX_INCOMPLETE_PASS_HOLDER_MISMATCH", historical.reason)
        val staged = compare(held + wrong, candidate, stagedCount = 1)
        assertEquals("GAP", staged.outcome)
        assertEquals("STAGED_PREFIX_REJECTED", staged.reason)
    }

    @Test
    fun `only proven raw UNKNOWN IDs can pick up and lose while unsupported roles and collisions stay gaps`() {
        val first = id(201)
        val second = id(202)
        val history = opening + one(3, PICKUP, first)
        val frame = prefix(history).copy(unknownTeams = mapOf(first to w, second to w))
        val real = one(4, INCOMPLETE_PASS, first)
        val wrong = one(4, INCOMPLETE_PASS, second)
        val replay = comparator.compare(frame.copy(events = history + real), ShadowAttempt(real, CurrentDecision.ACCEPTED, undo = true))
        assertEquals("MATCH", replay.outcome)
        assertEquals(first, replay.engineHolderId)
        assertEquals(emptyList(), replay.engineIncompletePasses)
        val refusal = comparator.compare(frame, ShadowAttempt(wrong, CurrentDecision.WRITE_REJECTED))
        assertEquals("MATCH", refusal.outcome)
        assertEquals("HOLDER_MISMATCH", refusal.reason)
        assertEquals(first, refusal.engineHolderId)
        val unsupported = comparator.compare(frame, ShadowAttempt(one(4, POSSESSION_SET, second), CurrentDecision.ACCEPTED))
        assertEquals("GAP", unsupported.outcome)
        assertEquals("UNKNOWN_ACTOR", unsupported.reason)
        val noProof = comparator.compare(frame.copy(unknownTeams = mapOf(second to w)), ShadowAttempt(real, CurrentDecision.ACCEPTED))
        assertEquals("GAP", noProof.outcome)
        assertEquals("UNSUPPORTED_PREFIX_ACTOR", noProof.reason)
        val collision = comparator.compare(frame.copy(unknownTeams = frame.unknownTeams + (w22 to w)),
            ShadowAttempt(real, CurrentDecision.ACCEPTED))
        assertEquals("GAP", collision.outcome)
        assertEquals("UNKNOWN_ACTOR_COLLISION", collision.reason)
        val point = PointTimeline.from(frame.matchId, MatchStatus.IN_PROGRESS, history).single().pointId
        val slot = PointLineup(1, listOf(PointLineupTeam(w, listOf(PointLineupTemporary(first, 1)))))
        val slotCollision = comparator.compare(frame.copy(lineups = mapOf(point to slot)),
            ShadowAttempt(real, CurrentDecision.ACCEPTED))
        assertEquals("GAP", slotCollision.outcome)
        assertEquals("UNKNOWN_ACTOR_COLLISION", slotCollision.reason)
        val wrongTeam = comparator.compare(frame.copy(unknownTeams = mapOf(first to id(3))),
            ShadowAttempt(real, CurrentDecision.ACCEPTED))
        assertEquals("GAP", wrongTeam.outcome)
        assertEquals("UNKNOWN_TEAM_UNAVAILABLE", wrongTeam.reason)
    }

    private fun compare(history: List<StoredEvent>, candidate: StoredEvent,
                        decision: CurrentDecision = CurrentDecision.ACCEPTED, stagedCount: Int = 0) =
        comparator.compare(prefix(history), ShadowAttempt(candidate, decision, stagedCount = stagedCount))

    private fun prefix(history: List<StoredEvent>) = ShadowPrefix(id(0), roster, emptyMap(), history)

    private fun one(index: Int, type: EventType, player: UUID) =
        StoredEvent(id(100L + index), index, OnePlayerEvent(player, SHADOW_START.plusSeconds(index.toLong()), type))

    private fun id(number: Long) = UUID(0, number)
}
