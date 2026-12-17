package com.github.mihanizzm.ultistats.controller

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.springframework.test.context.TestPropertySource
import java.util.UUID
import kotlin.test.assertEquals

@TestPropertySource(properties = ["ultistats.match.engine.pilot.mode=full-match", "ultistats.point-substitutions.write-enabled=true"])
class MatchEngineFullMatchHttpTest : MatchEnginePilotFixture() {
    @Test
    fun `a batch carries accepted state across a new point and rejects a bad successor atomically`() {
        assumeTrue(java.lang.Boolean.getBoolean("matchEngine.onClasspath"))
        confirmLineup()
        val before = response(send("GET", journal), 200)
        val opening = arrayOf(event("PULL", puller), event("PICKUP", receiver),
            event("PASS", receiver, scorer), event("GOAL", scorer, receiver))
        val badPull = event("PULL", puller)
        val rejected = response(send("POST", "$journal/batch", batch(before, *opening, badPull), login), 409)
        assertEquals("MATCH_ENGINE_PILOT_REJECTED", rejected["code"].asText())
        assertEquals("INELIGIBLE_PLAYER", rejected["detail"].asText())
        assertEquals(4, rejected["eventIndex"].asInt())
        assertEquals(badPull.getValue("eventId").toString(), rejected["eventId"].asText())
        assertEquals(before, response(send("GET", journal), 200))
        assertEquals(0, count("events"))
        assertEquals(0, count("event_batch_receipts"))
        assertEquals(listOf(0, 0), scores())

        val second = arrayOf(event("PULL", receiver), event("PICKUP", puller),
            event("GOAL", puller, pullingTeammate))
        val request = batch(before, *opening, *second)
        val accepted = response(send("POST", "$journal/batch", request, login), 201)
        assertEquals(accepted, response(send("POST", "$journal/batch", request, login), 200))
        val after = response(send("GET", journal), 200)
        assertEquals((opening + second).map { it.getValue("eventId").toString() },
            after["events"].map { it["id"].asText() })
        assertEquals(listOf(1, 1), scores())
        assertEquals(7, count("events"))
        assertEquals(1, count("event_batch_receipts"))

        // Undo replays both committed points, including the absent lineup of point two.
        val undo = mapOf("commandId" to UUID.randomUUID(), "expectedLastEventId" to second.last().getValue("eventId"),
            "expectedLogRevision" to after["logRevision"].asLong())
        val outcome = response(send("POST", "$journal/undo", undo, login), 200)
        assertEquals(outcome, response(send("POST", "$journal/undo", undo, login), 200))
        assertEquals(listOf(1, 0), scores())
        assertEquals(1, count("undo_command_receipts"))
        val afterUndo = response(send("GET", journal), 200)
        response(send("POST", "$journal/batch", batch(afterUndo, event("GOAL", puller, pullingTeammate),
            event("PULL", puller)), login), 201)
        assertEquals(listOf(1, 1), scores())
    }

    @Test
    fun `the next committed point observes its own confirmed lineup and accepts a known substitution`() {
        assumeTrue(java.lang.Boolean.getBoolean("matchEngine.onClasspath"))
        confirmLineup()
        val before = response(send("GET", journal), 200)
        val first = arrayOf(event("PULL", puller), event("PICKUP", receiver), event("GOAL", receiver, scorer))
        response(send("POST", "$journal/batch", batch(before, *first), login), 201)

        confirmLineup(firstTeam = listOf(scorer, reserve), secondTeam = listOf(puller, pullingTeammate))
        val next = response(send("GET", journal), 200)
        val absentPuller = response(send("POST", "$journal/batch", batch(next, event("PULL", receiver)), login), 409)
        assertEquals("POINT_LINEUP_CONFLICT", absentPuller["code"].asText())
        val wrongSide = event("PULL", puller)
        val rejected = response(send("POST", "$journal/batch", batch(next, wrongSide), login), 409)
        assertEquals("MATCH_ENGINE_PILOT_REJECTED", rejected["code"].asText())
        assertEquals("INELIGIBLE_PLAYER", rejected["detail"].asText())
        assertEquals(wrongSide.getValue("eventId").toString(), rejected["eventId"].asText())
        assertEquals(0, rejected["eventIndex"].asInt())
        assertEquals(next, response(send("GET", journal), 200))
        assertEquals(listOf(1, 0), scores())
        assertEquals(1, count("event_batch_receipts"))
        val actions = arrayOf(event("PULL", scorer), event("PICKUP", puller),
            event("PLAYER_SUBSTITUTION", scorer, receiver), event("GOAL", puller, pullingTeammate))
        response(send("POST", "$journal/batch", batch(next, *actions), login), 201)
        assertEquals(listOf(1, 1), scores())
    }
}
