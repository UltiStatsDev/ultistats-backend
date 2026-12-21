package com.github.mihanizzm.ultistats.controller

import com.fasterxml.jackson.databind.JsonNode
import com.github.mihanizzm.ultistats.model.EventEntity
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.OnePlayerEvent
import com.github.mihanizzm.ultistats.model.events.TeamEvent
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataEventRepository
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestPropertySource
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

@TestPropertySource(properties = [
    "ultistats.match.engine.authoritative.enabled=true",
    "ultistats.match.engine.pilot.match-id=",
    "ultistats.match.engine.pilot.pulling-team-id=",
    "ultistats.announcements.write-enabled=true",
    "ultistats.point-results.write-enabled=true",
    "ultistats.point-substitutions.write-enabled=true",
    "ultistats.point-incoming-reserves.write-enabled=true",
    "ultistats.possession-change.write-enabled=true",
])
class MatchEngineHostedTestHttpTest : MatchEnginePilotFixture() {
    @Autowired private lateinit var storedEvents: SpringDataEventRepository
    @Autowired private lateinit var fixtureJdbc: JdbcTemplate

    @Test
    fun `resolved JVM package matches the immutable tracked pin`() {
        val location = Class.forName("org.ultistats.engine.MatchEngineKt").protectionDomain.codeSource.location.toURI()
        val sha256 = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
            .digest(java.nio.file.Files.readAllBytes(java.nio.file.Path.of(location))))
        assertEquals(System.getProperty("matchEngine.expectedSha256"), sha256)
    }

    @Test
    fun `two ordinary matches choose separate first pulling sides and enforce subsequent ones`() {
        assumeTrue(java.lang.Boolean.getBoolean("matchEngine.onClasspath"))
        val first = newMatch()
        val second = newMatch()
        assertNotEquals(first, second)
        for (id in listOf(first, second)) {
            val read = send("GET", "${journal(id)}?view=append")
            assertEquals(200, read.statusCode())
            assertEquals("authoritative", read.headers().firstValue("X-UltiStats-Match-Engine-Mode").orElse(null))
            assertEquals("0.6.1", read.headers().firstValue("X-UltiStats-Match-Engine-Version").orElse(null))
            problem("MATCH_ENGINE_CLIENT_REQUIRED", call("POST", "/api/v1/matches/$id/start", time(), null), 409)
            val side = if (id == first) receiving else pulling
            val started = response(call("POST", "/api/v1/matches/$id/start", time() + ("firstPullingTeamId" to side.toString())), 200)
            assertEquals(side.toString(), started["firstPullingTeamId"].asText())
        }
        val firstPath = journal(first)
        val firstBase = read(first)
        val opening = arrayOf(team("TIMEOUT_START", receiving), team("TIMEOUT_END", receiving), event("PULL", receiver),
            event("PICKUP", puller), event("GOAL", puller, pullingTeammate))
        val wrongSide = event("PULL", receiver)
        val wrong = problem("MATCH_ENGINE_PILOT_REJECTED", call("POST", "$firstPath/batch",
            batch(firstBase, *opening, wrongSide)), 409)
        assertEquals(5, wrong["eventIndex"].asInt())
        assertEquals(wrongSide.getValue("eventId").toString(), wrong["eventId"].asText())
        assertEquals(firstBase, read(first))
        val request = batch(firstBase, *opening)
        problem("MATCH_ENGINE_CLIENT_REQUIRED", call("POST", "$firstPath/batch", request, "0.5.3"), 409)
        problem("MATCH_ENGINE_CLIENT_REQUIRED", call("POST", "$firstPath/batch", request, "0.6.0"), 409)
        assertEquals(firstBase, read(first))
        val original = response(call("POST", "$firstPath/batch", request), 201)
        assertEquals(original, response(call("POST", "$firstPath/batch", request, null), 200))
        assertEquals(original, response(call("POST", "$firstPath/batch", request, "0.6.0"), 200))
        response(call("POST", "/api/v1/matches/$first/end", time()), 200)

        val secondPath = journal(second)
        val secondBase = read(second)
        val pull = event("PULL", puller)
        val pickup = event("PICKUP", receiver)
        problem("MATCH_ENGINE_PILOT_SCOPE", call("POST", "/api/v1/matches/$second/events", pull, null), 409)
        assertEquals(secondBase, read(second))
        val accepted = response(call("POST", "$secondPath/batch", batch(secondBase, pull, pickup)), 201)
        val undo = mapOf("commandId" to UUID.randomUUID(), "expectedLastEventId" to pickup.getValue("eventId"),
            "expectedLogRevision" to accepted["logRevision"].asLong())
        problem("MATCH_ENGINE_CLIENT_REQUIRED", call("POST", "$secondPath/undo", undo, null), 409)
        assertEquals(accepted["events"], read(second)["events"])
        val applied = response(call("POST", "$secondPath/undo", undo), 200)
        assertEquals(applied, response(call("POST", "$secondPath/undo", undo, null), 200))
        assertEquals(listOf(pull.getValue("eventId").toString()), read(second)["events"].map { it["id"].asText() })
    }

    @Test
    fun `declared first pulling team is validated persisted and enforced`() {
        val id = newMatch()
        val path = "/api/v1/matches/$id"
        val invalid = problem("INVALID_REQUEST", call("POST", "$path/start", time() +
            ("firstPullingTeamId" to UUID.randomUUID().toString())), 400)
        assertEquals("First pulling team must belong to the match", invalid["detail"].asText())
        val planned = response(send("GET", path), 200)
        assertEquals("PLANNED", planned["status"].asText())
        assertEquals(true, planned.path("firstPullingTeamId").isNull)
        val request = time() + ("firstPullingTeamId" to pulling.toString())
        assertEquals(pulling.toString(), response(call("POST", "$path/start", request), 200)["firstPullingTeamId"].asText())
        assertEquals(pulling.toString(), response(send("GET", path), 200)["firstPullingTeamId"].asText())
        problem("MATCH_ALREADY_STARTED", call("POST", "$path/start", time() + ("firstPullingTeamId" to receiving.toString())), 409)
        val base = read(id)
        problem("MATCH_ENGINE_PILOT_REJECTED", call("POST", "${journal(id)}/batch", batch(base, event("PULL", receiver))), 409)
        assertEquals(base, read(id))
        response(call("POST", "${journal(id)}/batch", batch(base, event("PULL", puller))), 201)
        assertEquals(pulling.toString(), response(send("GET", path), 200)["firstPullingTeamId"].asText())
    }

    @Test
    fun `authoritative start requires a side and halftime uses the opposite initial side`() {
        val id = newMatch()
        val path = "/api/v1/matches/$id"
        problem("INVALID_REQUEST", call("POST", "$path/start", time()), 400)
        assertEquals("PLANNED", response(send("GET", path), 200)["status"].asText())
        response(call("POST", "$path/start", time() + ("firstPullingTeamId" to pulling.toString())), 200)
        val before = read(id)
        val played = arrayOf(event("PULL", puller), event("PICKUP", receiver), event("GOAL", receiver, scorer),
            system("HALFTIME_START"), system("HALFTIME_END"),
            team("TIMEOUT_START", receiving), team("TIMEOUT_END", receiving))
        response(call("POST", "${journal(id)}/batch", batch(before, *played)), 201)
        val after = read(id)
        problem("MATCH_ENGINE_PILOT_REJECTED", call("POST", "${journal(id)}/batch", batch(after, event("PULL", puller))), 409)
        assertEquals(after, read(id))
        response(call("POST", "${journal(id)}/batch", batch(after, event("PULL", receiver), event("PICKUP", puller))), 201)
    }

    @Test
    fun `turnover pickup is strict and ordinary possession correction still allows either team`() {
        val id = newMatch()
        val path = "/api/v1/matches/$id"
        response(call("POST", "$path/start", time() + ("firstPullingTeamId" to pulling.toString())), 200)
        val opening = arrayOf(event("PULL", puller), event("PICKUP", receiver), event("INCOMPLETE_PASS", receiver))
        val before = read(id)
        problem("MATCH_ENGINE_PILOT_REJECTED", call("POST", "${journal(id)}/batch",
            batch(before, *opening, event("PICKUP", receiver))), 409)
        assertEquals(before, read(id))
        response(call("POST", "${journal(id)}/batch",
            batch(before, *opening, event("PICKUP", puller), event("POSSESSION_SET", receiver))), 201)
    }

    @Test
    fun `legacy seed stays undecided after quick result and ordinary pull until halftime opening`() {
        for ((afterHalf, ordinaryBeforeHalf) in listOf(receiver, puller).flatMap { actor ->
            listOf(actor to false, actor to true)
        }) {
            val id = newMatch()
            val path = "/api/v1/matches/$id"
            response(call("POST", "$path/start", time() + ("firstPullingTeamId" to pulling.toString())), 200)
            fixtureJdbc.update("UPDATE matches SET first_pulling_team_id = NULL WHERE id = ?", id)
            val point = response(send("GET", "$path/point-lineups"), 200)["points"].single()["pointId"].asText()
            val marker = response(call("PUT", "$path/point-lineups/$point/result", mapOf(
                "operationId" to UUID.randomUUID(), "scoringTeamId" to receiving,
                "expectedLogRevision" to 0, "expectedLastSequenceNumber" to 0,
            )), 200)["marker"]
            val timestamp = marker["occurredAt"].asText()
            fun Map<String, Any>.atMarker() = this + ("occurredAt" to timestamp)
            val ordinary = if (ordinaryBeforeHalf)
                listOf(event("PULL", receiver), event("PICKUP", puller), event("GOAL", puller, pullingTeammate))
            else emptyList()
            val halftime = listOf(system("HALFTIME_START"), system("HALFTIME_END"),
                team("TIMEOUT_START", pulling), team("TIMEOUT_END", pulling))
            val paused = response(call("POST", "${journal(id)}/batch",
                batch(read(id), *(ordinary + halftime).map { it.atMarker() }.toTypedArray())), 201)
            response(call("POST", "${journal(id)}/undo", mapOf(
                "commandId" to UUID.randomUUID(), "expectedLastEventId" to halftime.last()["eventId"],
                "expectedLogRevision" to paused["logRevision"].asLong())), 200)
            response(call("POST", "${journal(id)}/batch",
                batch(read(id), team("TIMEOUT_END", pulling).atMarker())), 201)
            val base = read(id)
            val pull = event("PULL", afterHalf).atMarker()
            response(call("POST", "${journal(id)}/batch", batch(base, pull)), 201)
            val receiverAfter = if (afterHalf == receiver) puller else receiver
            response(call("POST", "${journal(id)}/batch", batch(read(id), event("PICKUP", receiverAfter).atMarker())), 201)
            assertEquals(true, response(send("GET", path), 200).path("firstPullingTeamId").isNull)
        }
    }

    @Test
    fun `legacy opening undo removes its evidence and replay binds the new actual opening before halftime`() {
        val id = newMatch()
        val path = "/api/v1/matches/$id"
        response(call("POST", "$path/start", time() + ("firstPullingTeamId" to pulling.toString())), 200)
        fixtureJdbc.update("UPDATE matches SET first_pulling_team_id = NULL WHERE id = ?", id)
        val oldPull = event("PULL", receiver)
        val accepted = response(call("POST", "${journal(id)}/batch", batch(read(id), oldPull)), 201)
        response(call("POST", "${journal(id)}/undo", mapOf(
            "commandId" to UUID.randomUUID(), "expectedLastEventId" to oldPull["eventId"],
            "expectedLogRevision" to accepted["logRevision"].asLong())), 200)
        val opening = arrayOf(event("PULL", puller), event("PICKUP", receiver), event("GOAL", receiver, scorer))
        response(call("POST", "${journal(id)}/batch", batch(read(id), *opening)), 201)
        response(call("POST", "${journal(id)}/batch", batch(read(id), system("HALFTIME_START"), system("HALFTIME_END"))), 201)
        val boundary = read(id)
        problem("MATCH_ENGINE_PILOT_REJECTED", call("POST", "${journal(id)}/batch", batch(boundary, event("PULL", puller))), 409)
        assertEquals(boundary, read(id))
        response(call("POST", "${journal(id)}/batch", batch(boundary, event("PULL", receiver))), 201)
    }

    @Test
    fun `legacy same team pickup after loss is replayable but a fresh pickup must follow the turnover side`() {
        for (defensiveBlock in listOf(false, true)) {
            val id = newMatch()
            val path = "/api/v1/matches/$id"
            response(call("POST", "$path/start", time() + ("firstPullingTeamId" to pulling.toString())), 200)
            val loss = if (defensiveBlock) TwoPlayerEvent(receiver, puller, at, EventType.BLOCK)
                else OnePlayerEvent(receiver, at, EventType.INCOMPLETE_PASS)
            val saved = listOf(OnePlayerEvent(puller, at, EventType.PULL), OnePlayerEvent(receiver, at, EventType.PICKUP),
                loss, OnePlayerEvent(receiver, at, EventType.PICKUP))
            storedEvents.saveAllAndFlush(saved.mapIndexed { index, event ->
                EventEntity.fromDomain(UUID.randomUUID(), id, index + 1, event)
            })
            fixtureJdbc.update("UPDATE matches SET event_log_revision = 4 WHERE id = ?", id)
            val before = read(id)
            val freshLoss = if (defensiveBlock) event("BLOCK", receiver, puller) else event("INCOMPLETE_PASS", receiver)
            problem("MATCH_ENGINE_PILOT_REJECTED", call("POST", "${journal(id)}/batch", batch(before, freshLoss, event("PICKUP", receiver))), 409)
            assertEquals(before, read(id))
            response(call("POST", "${journal(id)}/batch", batch(before, freshLoss, event("PICKUP", puller))), 201)
            assertEquals(before["events"].toList(), read(id)["events"].take(4))
        }
    }

    @Test
    fun `confirmed lineup permits match wide unknown pull brick and possession targets on their teams`() {
        val id = newMatch()
        val path = "/api/v1/matches/$id"
        val card = response(send("GET", path), 200)
        fun unknown(team: UUID) = UUID.fromString(card["teams"].single { it["teamId"].asText() == team.toString() }["participants"]
            .first { it["kind"].asText() == "UNKNOWN" }["participantId"].asText())
        val unknownPuller = unknown(pulling)
        val unknownReceiver = unknown(receiving)
        response(call("POST", "$path/start", time() + ("firstPullingTeamId" to pulling.toString())), 200)
        val point = response(send("GET", "$path/point-lineups"), 200)["points"].single()["pointId"].asText()
        fun selection(team: UUID, vararg players: UUID) = mapOf("teamId" to team,
            "entries" to players.map { mapOf("kind" to "PLAYER", "participantId" to it) })
        response(call("PUT", "$path/point-lineups/$point", mapOf("expectedLogRevision" to 0,
            "teams" to listOf(selection(receiving, receiver, scorer), selection(pulling, puller, pullingTeammate)))), 200)
        val before = read(id)
        problem("MATCH_ENGINE_PILOT_REJECTED", call("POST", "${journal(id)}/batch", batch(before, event("PULL", unknownReceiver))), 409)
        assertEquals(before, read(id))
        val actions = arrayOf(event("PULL", unknownPuller), event("BRICK", unknownPuller), event("PICKUP", unknownReceiver),
            event("POSSESSION_SET", unknownPuller), event("PASS", unknownPuller, puller))
        response(call("POST", "${journal(id)}/batch", batch(before, *actions)), 201)
        val temporary = UUID.randomUUID()
        // The pulling team has no known reserve in this confirmed lineup.
        response(call("POST", "${journal(id)}/batch", batch(read(id),
            event("PLAYER_SUBSTITUTION", puller, temporary) + ("createIncomingReserve" to true))), 201)
        val snapshot = response(send("GET", "$path/point-lineups"), 200)["points"].single()
        assertEquals(temporary.toString(), snapshot["substitutionSlots"].single()["slotId"].asText())
    }

    @Test
    fun `announcements require a compatible new request and replay their exact receipts without it`() {
        assumeTrue(java.lang.Boolean.getBoolean("matchEngine.onClasspath"))
        val id = newMatch()
        response(call("POST", "/api/v1/matches/$id/start", time() + ("firstPullingTeamId" to pulling.toString())), 200)
        val path = "/api/v1/matches/$id/announcements"
        val announcement = UUID.randomUUID()
        val start = mapOf("id" to announcement, "startedAt" to at.toString())
        problem("MATCH_ENGINE_CLIENT_REQUIRED", call("POST", path, start, null), 409)
        val started = response(call("POST", path, start), 201)
        assertEquals(started, response(call("POST", path, start, null), 200))
        val cancellation = "$path/$announcement/cancel"
        problem("MATCH_ENGINE_CLIENT_REQUIRED", call("POST", cancellation, null, null), 409)
        val saved = response(call("POST", cancellation), 200)
        assertEquals(saved, response(call("POST", cancellation, null, null), 200))
    }

    @Test
    fun `retained point result and pull keep their identity when engine resumes the live journal`() {
        val id = newMatch()
        response(call("POST", "/api/v1/matches/$id/start", time() + ("firstPullingTeamId" to pulling.toString())), 200)
        fixtureJdbc.update("UPDATE matches SET first_pulling_team_id = NULL WHERE id = ?", id)
        val marker = UUID.randomUUID()
        val savedPull = UUID.randomUUID()
        storedEvents.saveAllAndFlush(listOf(
            EventEntity.fromDomain(marker, id, 1, TeamEvent(receiving, at, EventType.POINT_RESULT)),
            EventEntity.fromDomain(savedPull, id, 2, OnePlayerEvent(puller, at, EventType.PULL)),
        ))
        fixtureJdbc.update("UPDATE matches SET event_log_revision = 2 WHERE id = ?", id)
        fixtureJdbc.update("UPDATE match_teams SET score = 1 WHERE match_id = ? AND team_id = ?", id, receiving)
        val before = read(id)
        val played = batch(before, event("PICKUP", receiver), event("GOAL", receiver, scorer))
        response(call("POST", "${journal(id)}/batch", played), 201)
        val after = read(id)
        assertEquals(before["events"].toList(), after["events"].take(2))
        problem("MATCH_ENGINE_PILOT_REJECTED", call("POST", "${journal(id)}/batch",
            batch(after, event("PULL", puller))), 409)
        assertEquals(after, read(id))
    }

    @Test
    fun `legacy brick assigned to a different player remains readable and blocks a fresh write`() {
        val id = newMatch()
        response(call("POST", "/api/v1/matches/$id/start", time() + ("firstPullingTeamId" to pulling.toString())), 200)
        fixtureJdbc.update("UPDATE matches SET first_pulling_team_id = NULL WHERE id = ?", id)
        val pullId = UUID.randomUUID()
        val brickId = UUID.randomUUID()
        storedEvents.saveAllAndFlush(listOf(
            EventEntity.fromDomain(pullId, id, 1, OnePlayerEvent(puller, at, EventType.PULL)),
            EventEntity.fromDomain(brickId, id, 2, OnePlayerEvent(pullingTeammate, at, EventType.BRICK)),
        ))
        fixtureJdbc.update("UPDATE matches SET event_log_revision = 2 WHERE id = ?", id)
        val before = read(id)
        assertEquals(listOf(pullId.toString(), brickId.toString()), before["events"].map { it["id"].asText() })
        problem("MATCH_ENGINE_PILOT_UNAVAILABLE", call("POST", "${journal(id)}/batch",
            batch(before, event("PICKUP", receiver))), 409)
        assertEquals(before, read(id))
    }

    @Test
    fun `approved completion preserves its history and append discovery without a write version`() {
        val id = newMatch()
        val matchPath = "/api/v1/matches/$id"
        response(call("POST", "$matchPath/start", time() + ("firstPullingTeamId" to pulling.toString())), 200)
        val lineups = response(send("GET", "$matchPath/point-lineups"), 200)
        assertEquals(false, lineups["starterCorrectionsWriteEnabled"].asBoolean())
        assertEquals(false, lineups["unknownEventCorrectionsWriteEnabled"].asBoolean())
        val pointPath = "$matchPath/point-lineups/${lineups["points"].last()["pointId"].asText()}"
        fun teamSelection(team: UUID, vararg players: UUID) = mapOf("teamId" to team, "entries" to
            players.map { mapOf("kind" to "PLAYER", "participantId" to it) })
        val selection = mapOf("expectedLogRevision" to 0, "teams" to listOf(
            teamSelection(receiving, receiver, scorer), teamSelection(pulling, puller, pullingTeammate),
        ))
        problem("MATCH_ENGINE_CLIENT_REQUIRED", call("PUT", pointPath, selection, null), 409)
        val lineup = response(call("PUT", pointPath, selection), 200)
        assertEquals(lineup, response(call("PUT", pointPath, selection, null), 200))
        val pull = event("PULL", puller)
        val pickup = event("PICKUP", receiver)
        val played = response(call("POST", "${journal(id)}/batch", batch(read(id), pull, pickup)), 201)
        val marker = UUID.randomUUID()
        val result = mapOf("operationId" to marker, "scoringTeamId" to receiving,
            "expectedLogRevision" to played["logRevision"], "expectedLastSequenceNumber" to played["lastSequenceNumber"])
        problem("MATCH_ENGINE_CLIENT_REQUIRED", call("PUT", "$pointPath/result", result, null), 409)
        response(call("PUT", "$pointPath/result", result), 200)
        response(call("PUT", "$pointPath/result", result, null), 200)
        val finish = mapOf("timestamp" to java.time.Instant.now().plusSeconds(5).toString())
        problem("MATCH_ENGINE_CLIENT_REQUIRED", call("POST", "$matchPath/end", finish, null), 409)
        response(call("POST", "$matchPath/end", finish), 200)
        val finished = response(send("GET", "$matchPath/point-lineups"), 200)
        assertEquals(true, finished["starterCorrectionsWriteEnabled"].asBoolean())
        assertEquals(true, finished["unknownEventCorrectionsWriteEnabled"].asBoolean())

        val draftPath = "$pointPath/completion-draft"
        val draftBase = mapOf("expectedClosingEventId" to marker, "expectedLogRevision" to read(id)["logRevision"],
            "expectedLineupRevision" to 1, "expectedDraftRevision" to 0)
        val goal = UUID.randomUUID()
        val draft = response(call("PUT", draftPath, draftBase + ("insertions" to listOf(
            mapOf("id" to goal, "type" to "GOAL", "fromActorId" to receiver, "toActorId" to scorer,
                "afterEventId" to pickup["eventId"], "elapsedOffsetMs" to 1000),
        )), null), 200)
        assertEquals(0, draft["diagnostics"].size(), draft.toString())
        response(call("PUT", "$draftPath/approval", draftBase + mapOf(
            "operationId" to UUID.randomUUID(), "expectedDraftRevision" to draft["draftRevision"],
        ), null), 200)
        problem("POINT_COMPLETION_HISTORY_REQUIRED", send("GET", journal(id)), 409)
        val append = send("GET", "${journal(id)}?view=append")
        val appendJournal = response(append, 200)
        assertEquals("authoritative", append.headers().firstValue(MATCH_ENGINE_MODE_HEADER).orElse(null))
        assertEquals("0.6.1", append.headers().firstValue(MATCH_ENGINE_VERSION_HEADER).orElse(null))
        assertEquals(3, appendJournal["events"].size())
        response(send("GET", journal(id).replace("/v2/", "/v3/")), 200)
    }

    private fun newMatch(): UUID = UUID.fromString(response(call("POST", "/api/v1/matches",
        mapOf("teamIds" to listOf(receiving, pulling), "playersPerTeam" to 2)), 201)["id"].asText())

    @Test
    fun `match wide unknown can give and receive passes and goals with or without a confirmed lineup`() {
        val id = newMatch()
        val matchPath = "/api/v1/matches/$id"
        val card = response(send("GET", matchPath), 200)
        val unknowns = card["teams"].single { it["teamId"].asText() == receiving.toString() }["participants"]
            .filter { it["kind"].asText() == "UNKNOWN" }.map { UUID.fromString(it["participantId"].asText()) }
        val unknown = unknowns.first()
        response(call("POST", "$matchPath/start", time() + ("firstPullingTeamId" to pulling.toString())), 200)
        val lineups = response(send("GET", "$matchPath/point-lineups"), 200)
        val selection = mapOf("expectedLogRevision" to 0, "teams" to listOf(
            mapOf("teamId" to receiving, "entries" to listOf(receiver, scorer).map { mapOf("kind" to "PLAYER", "participantId" to it) }),
            mapOf("teamId" to pulling, "entries" to listOf(puller, pullingTeammate).map { mapOf("kind" to "PLAYER", "participantId" to it) }),
        ))
        response(call("PUT", "$matchPath/point-lineups/${lineups["points"].last()["pointId"].asText()}", selection), 200)
        val opening = arrayOf(event("PULL", puller), event("PICKUP", receiver),
            event("PASS", receiver, unknown), event("PASS", unknown, scorer), event("GOAL", scorer, unknown))
        val accepted = response(call("POST", "${journal(id)}/batch", batch(read(id), *opening)), 201)
        assertEquals(opening.map { it.getValue("eventId").toString() }, accepted["events"].map { it["id"].asText() })
        val next = response(send("GET", "$matchPath/point-lineups"), 200)["points"].last()
        assertEquals(true, next["lineup"].isNull)
        val nextPlay = arrayOf(event("PULL", receiver), event("PICKUP", puller), event("INCOMPLETE_PASS", puller),
            event("PICKUP", unknown), event("PASS", unknown, receiver), event("PASS", receiver, unknown),
            event("GOAL", unknown, scorer))
        response(call("POST", "${journal(id)}/batch", batch(read(id), *nextPlay)), 201)
        val finalCard = response(send("GET", matchPath), 200)
        assertEquals(2, finalCard["teams"].single { it["teamId"].asText() == receiving.toString() }["teamScore"].asInt())
        assertEquals(unknowns, finalCard["teams"].single { it["teamId"].asText() == receiving.toString() }["participants"]
            .filter { it["kind"].asText() == "UNKNOWN" }.map { UUID.fromString(it["participantId"].asText()) })
        val base = read(id)
        val third = arrayOf(event("PULL", receiver), event("PICKUP", puller))
        problem("MATCH_ENGINE_PILOT_REJECTED", call("POST", "${journal(id)}/batch",
            batch(base, *third, event("PASS", puller, unknown))), 409)
        problem("INVALID_REQUEST", call("POST", "${journal(id)}/batch",
            batch(base, *third, event("GOAL", puller, puller))), 400)
        assertEquals(base, read(id))
        response(call("POST", "$matchPath/end", mapOf("timestamp" to at.plusSeconds(1).toString())), 200)
        val statistics = response(send("GET", "$matchPath/statistics"), 200)
        val attack = statistics["teams"].single { it["teamId"].asText() == receiving.toString() }
        assertEquals(2, attack["attack"]["score"].asInt())
        val unknownStats = attack["participants"].single { it["participantId"].asText() == unknown.toString() }["attack"]
        assertEquals(3, unknownStats["passes"].asInt())
        assertEquals(3, unknownStats["catches"].asInt())
        assertEquals(1, unknownStats["goals"].asInt())
        assertEquals(1, unknownStats["assists"].asInt())
    }

    @Test
    fun `open standalone interval permits gameplay and undo preserves the original high water`() {
        val id = newMatch()
        val path = journal(id)
        response(call("POST", "/api/v1/matches/$id/start", time() + ("firstPullingTeamId" to pulling.toString())), 200)
        val pull = event("PULL", puller)
        val pickup = event("PICKUP", receiver)
        val pass = event("PASS", receiver, scorer)
        response(call("POST", "$path/batch", batch(read(id), pull, pickup, pass)), 201)
        val base = read(id)
        val announcement = UUID.randomUUID()
        val announcements = "/api/v1/matches/$id/announcements"
        val start = mapOf("id" to announcement, "startedAt" to at.toString())
        response(call("POST", announcements, start), 201)
        val pending = batch(base, event("BLOCK", scorer, puller) + ("occurredAt" to at.plusSeconds(2).toString()))
        problem("MATCH_ENGINE_CLIENT_REQUIRED", call("POST", "$path/batch", pending, "0.5.3"), 409)
        assertEquals(base, read(id))
        val applied = response(call("POST", "$path/batch", pending), 201)
        assertEquals(applied, response(call("POST", "$path/batch", pending, null), 200))
        val canonical = read(id)
        val command = UUID.randomUUID()
        val undo = mapOf("commandId" to command, "expectedLastEventId" to canonical["events"].last()["id"].asText(),
            "expectedLogRevision" to canonical["logRevision"].asLong())
        val receipt = response(call("POST", "$path/undo", undo), 200)
        assertEquals("APPLIED", receipt["outcome"].asText())
        assertEquals(receipt, response(call("GET", "$path/undo/$command", null, null), 200))
        val next = read(id)
        assertEquals(canonical["lastSequenceNumber"], next["lastSequenceNumber"])
        assertEquals(receipt["resultLogRevision"], next["logRevision"])
        val goal = event("GOAL", scorer, receiver) + ("occurredAt" to at.plusSeconds(3).toString())
        val frozen = mapOf("expectedLastSequenceNumber" to canonical["lastSequenceNumber"].asInt(),
            "expectedLogRevision" to receipt["resultLogRevision"].asLong(), "events" to listOf(goal))
        response(call("POST", "$path/batch", frozen), 201)
        val nextRally = arrayOf(event("PULL", receiver), event("PICKUP", puller), event("CALLAHAN", puller, scorer))
            .map { it + ("occurredAt" to at.plusSeconds(4).toString()) }.toTypedArray()
        response(call("POST", "$path/batch", batch(read(id), *nextRally)), 201)
        assertEquals(true, response(send("GET", announcements), 200).single()["endedAt"].isNull)
        val end = mapOf("endedAt" to at.plusSeconds(5).toString())
        val ended = response(call("POST", "$announcements/$announcement/end", end), 200)
        assertEquals(ended, response(call("POST", "$announcements/$announcement/end", end, null), 200))
        val statistics = response(call("GET", "/api/v1/matches/$id/statistics", null, null), 200)
        assertEquals(2, statistics["teams"].single { it["teamId"].asText() == receiving.toString() }["attack"]["score"].asInt())
        assertEquals(1, statistics["announcements"]["count"].asInt())
        assertEquals(5_000, statistics["announcements"]["durationMs"].asInt())
    }

    @Test
    fun `point result while standalone is open leaves it open until finish`() {
        val id = newMatch()
        val matchPath = "/api/v1/matches/$id"
        response(call("POST", "$matchPath/start", time() + ("firstPullingTeamId" to pulling.toString())), 200)
        val announcements = "$matchPath/announcements"
        val announcement = UUID.randomUUID()
        response(call("POST", announcements, mapOf("id" to announcement, "startedAt" to at.toString())), 201)
        val point = response(send("GET", "$matchPath/point-lineups"), 200)["points"].last()["pointId"].asText()
        val path = "$matchPath/point-lineups/$point/result"
        val marker = UUID.randomUUID()
        val result = mapOf("operationId" to marker, "scoringTeamId" to receiving,
            "expectedLogRevision" to 0, "expectedLastSequenceNumber" to 0)
        response(call("PUT", path, result), 200)
        response(call("PUT", path, result, null), 200)
        assertEquals(true, response(send("GET", announcements), 200).single()["endedAt"].isNull)
        val finish = java.time.Instant.now().plusSeconds(5).toString()
        response(call("POST", "$matchPath/end", mapOf("timestamp" to finish)), 200)
        val interval = response(send("GET", announcements), 200).single()
        assertEquals(announcement.toString(), interval["id"].asText())
        assertEquals(finish, interval["endedAt"].asText())
        assertEquals(listOf(marker.toString()), read(id)["events"].map { it["id"].asText() })
    }

    private fun journal(id: UUID) = "/api/v2/matches/$id/events"
    private fun read(id: UUID) = response(send("GET", journal(id)), 200)
    private fun time() = mapOf("timestamp" to at.toString())
    private fun system(type: String) = mapOf("type" to type, "eventId" to UUID.randomUUID(), "occurredAt" to at.toString())
    private fun team(type: String, id: UUID) =
        mapOf("type" to type, "eventId" to UUID.randomUUID(), "teamId" to id, "occurredAt" to at.toString())

    private fun call(method: String, path: String, body: Any? = null, version: String? = "0.6.1") =
        send(method, path, body, login, engineVersion = version)

    private fun problem(code: String, reply: java.net.http.HttpResponse<String>, status: Int): JsonNode =
        response(reply, status).also { assertEquals(code, it["code"].asText()) }
}
