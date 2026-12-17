package com.github.mihanizzm.ultistats.controller

import com.fasterxml.jackson.databind.JsonNode
import com.github.mihanizzm.ultistats.model.events.StoredEvent
import com.github.mihanizzm.ultistats.repository.jpa.IntroducedPointSlot
import com.github.mihanizzm.ultistats.service.AnnouncementPilotCommand
import com.github.mihanizzm.ultistats.service.AnnouncementPilotRules
import com.github.mihanizzm.ultistats.service.AnnouncementPilotVerdict
import com.github.mihanizzm.ultistats.service.PilotBatch
import com.github.mihanizzm.ultistats.service.PilotRules
import com.github.mihanizzm.ultistats.service.PilotVerdict
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Import(MatchEngineAnnouncementHttpTest.FixedClock::class)
@TestPropertySource(properties = [
    "ultistats.match.engine.pilot.mode=full-match",
    "ultistats.announcements.write-enabled=true",
])
class MatchEngineAnnouncementHttpTest : MatchEnginePilotFixture() {
    private val route = "$v1/announcements"

    @Test
    fun `standalone pause guards new input and preserves receipts and a two-clock cancellation`() {
        assumeTrue(java.lang.Boolean.getBoolean("matchEngine.onClasspath"))
        confirmLineup()
        val before = response(send("GET", journal), 200)
        val opening = batch(before, event("PULL", puller), event("PICKUP", receiver))
        val receipt = response(send("POST", "$journal/batch", opening, login), 201)
        val afterPickup = response(send("GET", journal), 200)

        val first = UUID(0, 2)
        val startedAt = at.plusNanos(123_456_789)
        val start = mapOf("id" to first, "teamId" to receiving, "startedAt" to startedAt)
        assertEquals(401, send("POST", route, start).statusCode())
        val open = response(send("POST", route, start, login), 201)
        assertEquals(open, response(send("POST", route, start, login), 200))
        val overlapping = start + ("id" to UUID.randomUUID())
        problem("ANNOUNCEMENT_ALREADY_OPEN", response(send("POST", route, overlapping, login), 409))
        val pass = event("PASS", receiver, scorer) + ("occurredAt" to at.plusSeconds(5).toString())
        val command = batch(afterPickup, pass)
        problem("EVENT_LOG_STALE", response(send("POST", "$journal/batch", batch(before, pass), login), 409))
        val paused = response(send("POST", "$journal/batch", command, login), 409)
        problem("ANNOUNCEMENT_ALREADY_OPEN", paused)
        assertEquals(pass.getValue("eventId").toString(), paused["eventId"].asText())
        assertEquals(0, paused["eventIndex"].asInt())
        assertEquals(receipt, response(send("POST", "$journal/batch", opening, login), 200))
        assertEquals(afterPickup, response(send("GET", journal), 200))
        assertEquals(1, count("event_batch_receipts"))

        val tooEarly = mapOf("endedAt" to startedAt.minusNanos(1))
        problem("INVALID_REQUEST", response(send("POST", "$route/$first/end", tooEarly, login), 400))
        val end = mapOf("endedAt" to startedAt)
        val closed = response(send("POST", "$route/$first/end", end, login), 200)
        assertEquals(closed, response(send("POST", "$route/$first/end", end, login), 200))
        assertEquals(startedAt.toString(), closed["endedAt"].asText())
        assertEquals(afterPickup, response(send("GET", journal), 200))

        // Same start time as the preceding zero-length interval, but sorts before it by ID.
        val cancelled = UUID(0, 1)
        val secondStart = mapOf("id" to cancelled, "startedAt" to startedAt)
        response(send("POST", route, secondStart, login), 201)
        assertEquals(401, send("POST", "$route/$cancelled/cancel").statusCode())
        val correction = response(send("POST", "$route/$cancelled/cancel", session = login), 200)
        val cancelledAt = Instant.parse(correction["cancelledAt"].asText())
        assertEquals(serverTime, cancelledAt)
        assertTrue(cancelledAt.isBefore(startedAt))
        assertEquals(correction, response(send("POST", "$route/$cancelled/cancel", session = login), 200))
        problem("ANNOUNCEMENT_CONFLICT", response(send("POST", route, secondStart, login), 409))
        assertEquals(1, count("match_announcement_cancellations"))
        assertEquals(listOf(closed), response(send("GET", route), 200).toList())
        assertEquals(afterPickup, response(send("GET", journal), 200))
        response(send("POST", "$journal/batch", command, login), 201)
        assertEquals(1, response(send("GET", "$v1/statistics", session = login), 200)["announcements"]["count"].asInt())
    }

    @Test
    fun `finish closes a standalone interval without adding a marker to the gameplay log`() {
        assumeTrue(java.lang.Boolean.getBoolean("matchEngine.onClasspath"))
        val before = response(send("GET", journal), 200)
        val legacy = mapOf("type" to "ANNOUNCEMENT_START", "eventId" to UUID.randomUUID(), "occurredAt" to at)
        val closeLegacy = legacy + mapOf("type" to "ANNOUNCEMENT_END", "eventId" to UUID.randomUUID())
        response(send("POST", "$journal/batch", batch(before, event("PULL", puller), event("PICKUP", receiver),
            legacy, closeLegacy, event("GOAL", receiver, scorer)), login), 201)
        val journalAtGoal = response(send("GET", journal), 200)
        assertEquals(listOf("PULL", "PICKUP", "ANNOUNCEMENT_START", "ANNOUNCEMENT_END", "GOAL"),
            journalAtGoal["events"].map { it["type"].asText() })
        assertTrue(response(send("GET", route), 200).isEmpty)
        val announcement = UUID.randomUUID()
        val start = mapOf("id" to announcement, "startedAt" to at.plusSeconds(6))
        response(send("POST", route, start, login), 201)
        val finishAt = at.plusSeconds(8).plusNanos(987_654_321)
        response(send("POST", "$v1/end", mapOf("timestamp" to finishAt), login), 200)
        val interval = response(send("GET", route), 200).single()
        assertEquals(announcement.toString(), interval["id"].asText())
        assertEquals(finishAt.toString(), interval["endedAt"].asText())
        assertEquals(journalAtGoal, response(send("GET", journal), 200))
    }

    @Test
    fun `a full-match profile with no linked announcement adapter refuses new writes`() {
        assumeFalse(java.lang.Boolean.getBoolean("matchEngine.onClasspath"))
        val start = mapOf("id" to UUID.randomUUID(), "startedAt" to at)
        problem("MATCH_ENGINE_PILOT_UNAVAILABLE", response(send("POST", route, start, login), 409))
        assertTrue(response(send("GET", route), 200).isEmpty)
    }

    @Test
    fun `the typed decision runs before writes and a finish rejection leaves both records open`() {
        assumeFalse(java.lang.Boolean.getBoolean("matchEngine.onClasspath"))
        val announcement = UUID.randomUUID()
        val seen = mutableListOf<String>()
        beans.registerSingleton("b3GameRules", PilotRules { _, committed ->
            object : PilotBatch {
                override fun append(candidate: StoredEvent, introduction: IntroducedPointSlot?): PilotVerdict =
                    PilotVerdict.Accepted(mapOf(receiving to 1, pulling to 0))

                override fun pointEnded(): Boolean = committed.lastOrNull()?.event?.type?.closesPoint == true
            }
        })
        beans.registerSingleton("b3AnnouncementRules", AnnouncementPilotRules { _, _, committed, command ->
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive())
            assertEquals(announcement, command.id)
            assertEquals(0, count("match_announcement_cancellations"))
            seen += command.action
            when (command) {
                is AnnouncementPilotCommand.Start -> {
                    assertEquals(0, count("match_announcements"))
                    assertTrue(committed.isEmpty())
                    AnnouncementPilotVerdict.Accepted
                }
                is AnnouncementPilotCommand.End -> {
                    assertNull(committed.single().endedAt)
                    AnnouncementPilotVerdict.Rejected("TEST_ENGINE_REFUSAL")
                }
                is AnnouncementPilotCommand.Cancel -> {
                    assertNull(committed.single().endedAt)
                    AnnouncementPilotVerdict.Accepted
                }
            }
        })
        try {
            val before = response(send("GET", journal), 200)
            response(send("POST", "$journal/batch", batch(before, event("PULL", puller), event("PICKUP", receiver),
                event("GOAL", receiver, scorer)), login), 201)
            val start = mapOf("id" to announcement, "startedAt" to at)
            val interval = response(send("POST", route, start, login), 201)
            assertEquals(interval, response(send("POST", route, start, login), 200))
            val denied = response(send("POST", "$v1/end", mapOf("timestamp" to at.plusSeconds(5)), login), 409)
            problem("MATCH_ENGINE_PILOT_REJECTED", denied)
            assertEquals("TEST_ENGINE_REFUSAL", denied["detail"].asText())
            assertEquals(interval, response(send("GET", route), 200).single())
            assertNull(matches.getOrThrow(matchId).effectiveEndedAt)

            val receipt = response(send("POST", "$route/$announcement/cancel", session = login), 200)
            assertEquals(receipt, response(send("POST", "$route/$announcement/cancel", session = login), 200))
            assertEquals(1, count("match_announcement_cancellations"))
            assertEquals(listOf("ANNOUNCEMENT_START", "ANNOUNCEMENT_END", "ANNOUNCEMENT_CANCEL"), seen)
        } finally {
            beans.destroySingleton("b3AnnouncementRules")
            beans.destroySingleton("b3GameRules")
        }
    }

    private fun problem(code: String, result: JsonNode) = assertEquals(code, result["code"].asText())

    @TestConfiguration
    class FixedClock {
        @Bean
        @Primary
        fun b3Clock(): Clock = Clock.fixed(serverTime, ZoneOffset.UTC)
    }

    private companion object {
        val serverTime: Instant = Instant.parse("2026-10-15T08:59:59.987654321Z")
    }
}
