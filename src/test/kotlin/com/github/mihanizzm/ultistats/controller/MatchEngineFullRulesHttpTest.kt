package com.github.mihanizzm.ultistats.controller

import com.github.mihanizzm.ultistats.model.EventEntity
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.OnePlayerEvent
import com.github.mihanizzm.ultistats.model.events.TeamEvent
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataEventRepository
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestPropertySource
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals

@TestPropertySource(properties = [
    "ultistats.match.engine.pilot.mode=full-match",
    "ultistats.point-results.write-enabled=true",
])
class MatchEngineFullRulesHttpTest : MatchEnginePilotFixture() {
    @Autowired private lateinit var storedEvents: SpringDataEventRepository
    @Autowired private lateinit var fixtureJdbc: JdbcTemplate

    @Test
    fun `defense counts correctly and halftime requires the opposite initial pulling side`() {
        assumeTrue(java.lang.Boolean.getBoolean("matchEngine.onClasspath"))
        confirmLineup(firstTeam = listOf(receiver, scorer), secondTeam = listOf(puller, pullingTeammate))
        val before = response(send("GET", journal), 200)
        val played = arrayOf(event("PULL", puller), event("PICKUP", receiver), event("BLOCK", receiver, puller),
            event("PICKUP", puller), event("INTERCEPTION", puller, receiver))
        val wrongDefender = event("BLOCK", receiver, scorer)
        val invalidBlock = response(send("POST", "$journal/batch",
            batch(before, *played.take(2).toTypedArray(), wrongDefender), login), 409)
        assertEquals("MATCH_ENGINE_PILOT_REJECTED", invalidBlock["code"].asText())
        assertEquals("INELIGIBLE_PLAYER", invalidBlock["detail"].asText())
        assertEquals(wrongDefender.getValue("eventId").toString(), invalidBlock["eventId"].asText())
        assertEquals(before, response(send("GET", journal), 200))
        assertEquals(0, count("events"))
        assertEquals(0, count("event_batch_receipts"))
        val firstGoal = event("CALLAHAN", receiver, puller)
        val accepted = response(send("POST", "$journal/batch", batch(before, *played, firstGoal), login), 201)
        assertEquals(listOf(0, 1), scores())
        val undo = mapOf("commandId" to UUID.randomUUID(), "expectedLastEventId" to firstGoal.getValue("eventId"),
            "expectedLogRevision" to accepted["logRevision"].asLong())
        val undone = response(send("POST", "$journal/undo", undo, login), 200)
        assertEquals(undone, response(send("POST", "$journal/undo", undo, login), 200))
        assertEquals(listOf(0, 0), scores())
        val resumed = response(send("GET", journal), 200)

        val next = response(send("POST", "$journal/batch", batch(resumed, event("CALLAHAN", receiver, puller),
            system("HALFTIME_START"), system("HALFTIME_END")), login), 201)
        assertEquals(listOf(0, 1), scores())
        val finish = mapOf("timestamp" to Instant.now().plusSeconds(5))
        val premature = response(send("POST", "$v1/end", finish, login), 409)
        assertEquals("MATCH_NOT_AT_POINT_END", premature["code"].asText())
        val halfBoundary = response(send("GET", journal), 200)
        val wrongSide = event("PULL", puller)
        val wrongPull = response(send("POST", "$journal/batch", batch(halfBoundary, wrongSide), login), 409)
        assertEquals("MATCH_ENGINE_PILOT_REJECTED", wrongPull["code"].asText())
        assertEquals(halfBoundary, response(send("GET", journal), 200))
        val tentative = event("PULL", receiver)
        val afterTentative = response(send("POST", "$journal/batch", batch(next, tentative), login), 201)
        response(send("POST", "$journal/undo", mapOf(
            "commandId" to UUID.randomUUID(), "expectedLastEventId" to tentative.getValue("eventId"),
            "expectedLogRevision" to afterTentative["logRevision"].asLong(),
        ), login), 200)
        val afterUndo = response(send("GET", journal), 200)
        val second = arrayOf(event("PULL", receiver), event("PICKUP", puller), event("GOAL", puller, pullingTeammate))
        response(send("POST", "$journal/batch", batch(afterUndo, *second), login), 201)
        assertEquals(listOf(0, 2), scores())
        val finished = response(send("POST", "$v1/end", finish, login), 200)
        assertEquals("FINISHED", finished["status"].asText())
    }

    @Test
    fun `team-only result retains the dedicated command and canonical receipt`() {
        assumeTrue(java.lang.Boolean.getBoolean("matchEngine.onClasspath"))
        val before = response(send("GET", journal), 200)
        val firstPoint = response(send("GET", "$v1/point-lineups"), 200)["points"].single()["pointId"].asText()
        val path = "$v1/point-lineups/$firstPoint/result"
        val id = UUID.randomUUID()
        val body = mapOf("operationId" to id, "scoringTeamId" to receiving,
            "expectedLogRevision" to before["logRevision"].asLong(),
            "expectedLastSequenceNumber" to before["lastSequenceNumber"].asInt())
        assertEquals(401, send("PUT", path, body).statusCode())
        val stale = response(send("PUT", path, body + ("expectedLogRevision" to 1), login), 409)
        assertEquals("EVENT_LOG_STALE", stale["code"].asText())
        val marker = system("POINT_RESULT") + ("teamId" to receiving)
        response(send("POST", "$journal/batch", batch(before, marker), login), 400)
        val result = response(send("PUT", path, body, login), 200)
        assertEquals(id.toString(), result["marker"]["id"].asText())
        assertEquals("POINT_RESULT", result["marker"]["type"].asText())
        assertEquals(firstPoint, result["pointId"].asText())
        val replay = response(send("PUT", path, body, login), 200)
        assertEquals(true, replay["replayed"].asBoolean())
        assertEquals(result["marker"], replay["marker"])
        assertEquals(result["nextPointId"], replay["nextPointId"])
        assertEquals(listOf(1, 0), scores())
        assertEquals(1, count("events"))
        assertEquals(0, count("event_batch_receipts"))
        response(send("POST", "$v1/end", mapOf("timestamp" to Instant.now().plusSeconds(5)), login), 200)
    }

    @Test
    fun `stored opposite-side pull after a result is replayed without relaxing a new pull`() {
        assumeTrue(java.lang.Boolean.getBoolean("matchEngine.onClasspath"))
        val resultId = UUID.randomUUID()
        val savedPullId = UUID.randomUUID()
        val resultAt = at.plusSeconds(1)
        val pullAt = at.plusSeconds(2)
        storedEvents.saveAllAndFlush(listOf(
            EventEntity.fromDomain(resultId, matchId, 1, TeamEvent(receiving, resultAt, EventType.POINT_RESULT)),
            EventEntity.fromDomain(savedPullId, matchId, 2, OnePlayerEvent(puller, pullAt, EventType.PULL)),
        ))
        fixtureJdbc.update("UPDATE matches SET event_log_revision = 2 WHERE id = ?", matchId)
        fixtureJdbc.update("UPDATE match_teams SET score = 1 WHERE match_id = ? AND team_id = ?", matchId, receiving)

        val before = response(send("GET", journal), 200)
        val pickup = event("PICKUP", receiver) + ("occurredAt" to pullAt.plusSeconds(1).toString())
        val goal = event("GOAL", receiver, scorer) + ("occurredAt" to pullAt.plusSeconds(2).toString())
        response(send("POST", "$journal/batch", batch(before, pickup, goal), login), 201)
        val after = response(send("GET", journal), 200)
        val prefix = after["events"].take(2)
        assertEquals(listOf(resultId.toString(), savedPullId.toString()), prefix.map { it["id"].asText() })
        assertEquals(listOf(resultAt.toString(), pullAt.toString()), prefix.map { it["occurredAt"].asText() })
        assertEquals(listOf(2, 0), scores())

        val newWrongSide = event("PULL", puller) + ("occurredAt" to pullAt.plusSeconds(3).toString())
        val refused = response(send("POST", "$journal/batch", batch(after, newWrongSide), login), 409)
        assertEquals("MATCH_ENGINE_PILOT_REJECTED", refused["code"].asText())
        assertEquals("INELIGIBLE_PLAYER", refused["detail"].asText())
        assertEquals(after, response(send("GET", journal), 200))
        assertEquals(1, count("event_batch_receipts"))
        val newScoringSide = event("PULL", receiver) + ("occurredAt" to pullAt.plusSeconds(3).toString())
        response(send("POST", "$journal/batch", batch(after, newScoringSide), login), 201)
    }

    private fun system(type: String) = mapOf("type" to type, "eventId" to UUID.randomUUID(), "occurredAt" to at.toString())
}
