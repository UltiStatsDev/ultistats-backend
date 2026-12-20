package com.github.mihanizzm.ultistats.controller

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.mihanizzm.ultistats.auth.model.AuthLoginResult
import com.github.mihanizzm.ultistats.auth.service.AuthService
import com.github.mihanizzm.ultistats.model.Match
import com.github.mihanizzm.ultistats.model.Player
import com.github.mihanizzm.ultistats.model.Team
import com.github.mihanizzm.ultistats.service.MatchService
import com.github.mihanizzm.ultistats.service.PilotBatch
import com.github.mihanizzm.ultistats.service.PilotRules
import com.github.mihanizzm.ultistats.service.PilotVerdict
import com.github.mihanizzm.ultistats.service.PlayerService
import com.github.mihanizzm.ultistats.service.TeamPlayerService
import com.github.mihanizzm.ultistats.service.TeamService
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.ActiveProfiles
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "app.auth.ingress.loopback-mode=true",
        "spring.datasource.url=jdbc:h2:mem:match-engine-pilot;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
        "ultistats.point-lineups.write-enabled=true",
        "ultistats.match.engine.shadow.enabled=false",
        "ultistats.match.engine.pilot.match-id=13000000-0000-4000-8000-000000000001",
        "ultistats.match.engine.pilot.pulling-team-id=13000000-0000-4000-8000-000000000002",
    ],
)
@ActiveProfiles("point-lineup-h2")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
abstract class MatchEnginePilotFixture {
    @LocalServerPort private var port: Int = 0
    @Autowired private lateinit var auth: AuthService
    @Autowired private lateinit var mapper: ObjectMapper
    @Autowired protected lateinit var matches: MatchService
    @Autowired private lateinit var teams: TeamService
    @Autowired private lateinit var players: PlayerService
    @Autowired private lateinit var memberships: TeamPlayerService
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired protected lateinit var beans: DefaultListableBeanFactory

    private val http = HttpClient.newHttpClient()
    protected val matchId = UUID.fromString("13000000-0000-4000-8000-000000000001")
    protected val pulling = UUID.fromString("13000000-0000-4000-8000-000000000002")
    protected val receiving = UUID.fromString("13000000-0000-4000-8000-000000000003")
    protected val at = Instant.parse("2026-10-15T09:00:00Z")
    protected val v1 = "/api/v1/matches/$matchId"
    protected val journal = "/api/v2/matches/$matchId/events"
    protected val puller = UUID.randomUUID()
    protected val pullingTeammate = UUID.randomUUID()
    protected val receiver = UUID.randomUUID()
    protected val scorer = UUID.randomUUID()
    protected val reserve = UUID.randomUUID()

    protected val login by lazy {
        auth.ownerBootstrap("pilot-owner", "Pilot owner", "initial-fixture-password")
        val first = auth.login("pilot-owner", "initial-fixture-password", null)
        auth.changePassword(auth.principal(first.credential), "initial-fixture-password", "changed-fixture-password")
    }

    @BeforeEach
    fun fixture() {
        teams.create(Team(pulling, "Pulling"))
        teams.create(Team(receiving, "Receiving"))
        for ((actor, team) in listOf(puller to pulling, receiver to receiving, scorer to receiving, reserve to receiving, pullingTeammate to pulling)) {
            players.create(Player(actor, "Pilot", "Player"))
            memberships.add(team, actor, null)
        }
        matches.create(Match(matchId, listOf(receiving, pulling), playersPerTeam = 2))
        matches.startMatch(matchId, at)
    }

    protected fun confirmLineup(
        firstTeam: List<UUID> = listOf(receiver, scorer),
        secondTeam: List<UUID> = listOf(puller),
    ) {
        val path = "$v1/point-lineups"
        val current = response(send("GET", path), 200)
        val point = current["points"].last()["pointId"].asText()
        fun team(id: UUID, players: List<UUID>) = mapOf("teamId" to id, "entries" to
            players.map { mapOf("kind" to "PLAYER", "participantId" to it) })
        response(send("PUT", "$path/$point", mapOf(
            "expectedLogRevision" to current["logRevision"].asLong(),
            "teams" to listOf(team(receiving, firstTeam), team(pulling, secondTeam)),
        ), login), 200)
    }

    protected fun scores() = jdbc.queryForList(
        "SELECT score FROM match_teams WHERE match_id = ? ORDER BY position", Int::class.java, matchId,
    )

    protected fun event(type: String, from: UUID, to: UUID? = null) =
        mapOf("type" to type, "eventId" to UUID.randomUUID(), "occurredAt" to at.toString()) +
            if (to == null) mapOf("participantId" to from) else mapOf("fromParticipantId" to from, "toParticipantId" to to)

    protected fun batch(base: JsonNode, vararg events: Map<String, Any>) =
        mapOf("expectedLastSequenceNumber" to base["lastSequenceNumber"].asInt(),
            "expectedLogRevision" to base["logRevision"].asLong(), "events" to events.toList())

    protected fun count(table: String) =
        jdbc.queryForObject("SELECT count(*) FROM $table WHERE match_id = ?", Int::class.java, matchId)

    protected fun response(reply: HttpResponse<String>, status: Int): JsonNode {
        assertEquals(status, reply.statusCode(), reply.body())
        return mapper.readTree(reply.body())
    }

    protected fun send(
        method: String, path: String, body: Any? = null, session: AuthLoginResult? = null, engineVersion: String? = null,
    ): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(15))
            .header("X-UltiStats-Point-Lineups", "4")
        engineVersion?.let { request.header("X-UltiStats-Match-Engine-Version", it) }
        if (session != null) {
            val context = session.context
            request.header("X-UltiStats-Installation-Id", context.installationId.toString())
                .header("X-UltiStats-Account-Id", context.account!!.id.toString())
                .header("X-UltiStats-Session-Id", context.sessionId.toString())
            var cookie = "ULTISTATS_LOOPBACK_SESSION=${session.credential}"
            if (method != "GET") {
                val csrf = send("GET", "/api/v1/auth/csrf", session = session)
                cookie += "; " + csrf.headers().firstValue("Set-Cookie").orElseThrow().substringBefore(';')
                request.header("X-CSRF-TOKEN", response(csrf, 200)["token"].asText())
            }
            request.header("Cookie", cookie)
        }
        val publisher = if (body == null) HttpRequest.BodyPublishers.noBody()
        else {
            request.header("Content-Type", "application/json")
            if (body is ByteArray) HttpRequest.BodyPublishers.ofByteArray(body)
            else HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))
        }
        return http.send(request.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString())
    }
}

class MatchEnginePilotHttpTest : MatchEnginePilotFixture() {
    @Test
    fun `missing confirmed lineup rejects the scoped pull before any write`() {
        val before = response(send("GET", journal), 200)
        val command = event("PULL", puller)
        val failure = response(send("POST", "$journal/batch", batch(before, command), login), 409)
        assertEquals("MATCH_ENGINE_PILOT_UNAVAILABLE", failure["code"].asText())
        assertEquals(command["eventId"].toString(), failure["eventId"].asText())
        assertEquals(0, failure["eventIndex"].asInt())
        assertEquals(before, response(send("GET", journal), 200))
        assertEquals(0, count("events"))
        assertEquals(0, count("event_batch_receipts"))
    }

    @Test
    fun `missing adapter blocks an otherwise valid pull with a confirmed lineup`() {
        assumeFalse(java.lang.Boolean.getBoolean("matchEngine.onClasspath"))
        confirmLineup()
        val before = response(send("GET", journal), 200)
        val rejected = response(send("POST", "$journal/batch", batch(before, event("PULL", puller)), login), 409)
        assertEquals("MATCH_ENGINE_PILOT_UNAVAILABLE", rejected["code"].asText())
        assertEquals(before, response(send("GET", journal), 200))
        assertEquals(0, count("events"))
        assertEquals(0, count("event_batch_receipts"))
        val otherMatch = UUID.randomUUID()
        matches.create(Match(otherMatch, listOf(receiving, pulling), playersPerTeam = 2))
        matches.startMatch(otherMatch, at)
        val other = "/api/v2/matches/$otherMatch/events"
        val otherBase = response(send("GET", other), 200)
        response(send("POST", "$other/batch", batch(otherBase, event("PULL", puller)), login), 201)
    }

    @Test
    fun `synchronous port changes HTTP before any event or receipt is inserted with shadow off`() {
        assumeFalse(java.lang.Boolean.getBoolean("matchEngine.onClasspath"))
        confirmLineup()
        val before = response(send("GET", journal), 200)
        var calls = 0
        beans.registerSingleton("pilotTestRules", PilotRules { input, committed ->
            assertEquals(pulling, input.pullingTeam)
            assertEquals(emptyList(), committed)
            PilotBatch { _, _ ->
                calls++
                assertEquals(0, count("events"))
                assertEquals(0, count("event_batch_receipts"))
                if (calls == 1) PilotVerdict.Rejected("TEST_ENGINE_REFUSAL")
                else PilotVerdict.Accepted(mapOf(receiving to 0, pulling to 0))
            }
        })
        try {
            val command = batch(before, event("PULL", puller))
            val rejected = response(send("POST", "$journal/batch", command, login), 409)
            assertEquals("MATCH_ENGINE_PILOT_REJECTED", rejected["code"].asText())
            assertEquals("TEST_ENGINE_REFUSAL", rejected["detail"].asText())
            assertEquals(before, response(send("GET", journal), 200))
            val accepted = response(send("POST", "$journal/batch", command, login), 201)
            assertEquals(accepted, response(send("POST", "$journal/batch", command, login), 200))
            assertEquals(2, calls)
        } finally {
            beans.destroySingleton("pilotTestRules")
        }
    }

    @Test
    fun `real Engine rejects a later element atomically and confirms the first point and exact retry`() {
        assumeTrue(java.lang.Boolean.getBoolean("matchEngine.onClasspath"))
        confirmLineup()
        val before = response(send("GET", journal), 200)
        val pull = event("PULL", puller)
        val wrongPickup = event("PICKUP", puller)
        val pullRequest = batch(before, pull)
        assertEquals(401, send("POST", "$journal/batch", pullRequest).statusCode())
        val alternative = response(send("POST", "$v1/events", pull, login), 409)
        assertEquals("MATCH_ENGINE_PILOT_SCOPE", alternative["code"].asText())
        val rejected = response(send("POST", "$journal/batch", batch(before, pull, wrongPickup), login), 409)
        assertEquals("MATCH_ENGINE_PILOT_REJECTED", rejected["code"].asText())
        assertEquals("INELIGIBLE_PLAYER", rejected["detail"].asText())
        assertEquals(1, rejected["eventIndex"].asInt())
        assertEquals(wrongPickup["eventId"].toString(), rejected["eventId"].asText())
        assertEquals(before, response(send("GET", journal), 200))
        assertEquals(0, count("events"))
        assertEquals(0, count("event_batch_receipts"))
        assertEquals(listOf(0, 0), scores())

        val originalPullReceipt = response(send("POST", "$journal/batch", pullRequest, login), 201)
        val afterPull = response(send("GET", journal), 200)
        val pickup = event("PICKUP", receiver)
        val pass = event("PASS", receiver, scorer)
        val goal = event("GOAL", scorer, receiver)
        val stale = response(send("POST", "$journal/batch", batch(before, pickup), login), 409)
        assertEquals("EVENT_LOG_STALE", stale["code"].asText())
        val wrongPass = event("PASS", receiver, puller)
        val passFailure = response(send("POST", "$journal/batch", batch(afterPull, pickup, wrongPass), login), 409)
        assertEquals("MATCH_ENGINE_PILOT_REJECTED", passFailure["code"].asText())
        assertEquals("INELIGIBLE_PLAYER", passFailure["detail"].asText())
        assertEquals(1, count("events"))
        assertEquals(1, count("event_batch_receipts"))
        val remaining = batch(afterPull, pickup, pass, goal)
        val accepted = response(send("POST", "$journal/batch", remaining, login), 201)
        assertEquals(accepted, response(send("POST", "$journal/batch", remaining, login), 200))
        assertEquals(originalPullReceipt, response(send("POST", "$journal/batch", pullRequest, login), 200))
        val after = response(send("GET", journal), 200)
        assertEquals(listOf(pull, pickup, pass, goal).map { it["eventId"].toString() },
            after["events"].map { it["id"].asText() })
        assertEquals(listOf(1, 0), scores())
        assertEquals(4, count("events"))
        assertEquals(2, count("event_batch_receipts"))
        val next = response(send("POST", "$journal/batch", batch(after, event("PULL", scorer)), login), 409)
        assertEquals("MATCH_ENGINE_PILOT_SCOPE", next["code"].asText())
        assertEquals(after, response(send("GET", journal), 200))
        assertEquals(4, count("events"))
        assertEquals(2, count("event_batch_receipts"))
    }

    @Test
    fun `selected match blocks legacy rewrites of accepted Engine events`() {
        assumeTrue(java.lang.Boolean.getBoolean("matchEngine.onClasspath"))
        confirmLineup()
        val before = response(send("GET", journal), 200)
        val goal = event("GOAL", scorer, receiver)
        response(send("POST", "$journal/batch", batch(before,
            event("PULL", puller), event("PICKUP", receiver), event("PASS", receiver, scorer), goal,
        ), login), 201)
        val after = response(send("GET", journal), 200)
        val points = response(send("GET", "$v1/point-lineups"), 200)
        val first = points["points"].first()
        val correction = "$v1/point-lineups/${first["pointId"].asText()}/starter-correction"
        val body = mapOf("expectedLogRevision" to after["logRevision"].asLong(),
            "expectedLineupRevision" to first["lineup"]["revision"].asLong(),
            "expectedClosingEventId" to goal.getValue("eventId"),
            "fromParticipantId" to receiver, "toParticipantId" to reserve)
        assertEquals("MATCH_ENGINE_PILOT_SCOPE", response(send("PUT", correction, body, login), 409)["code"].asText())
        assertEquals("MATCH_ENGINE_PILOT_SCOPE", response(send("DELETE", "$v1/events/${goal["eventId"]}", session = login), 409)["code"].asText())
        assertEquals("MATCH_ENGINE_PILOT_SCOPE", response(send("POST", "$v1/events/undo", session = login), 409)["code"].asText())
        assertEquals(after, response(send("GET", journal), 200))
        val undo = mapOf("commandId" to UUID.randomUUID(), "expectedLastEventId" to goal.getValue("eventId"),
            "expectedLogRevision" to after["logRevision"].asLong())
        val outcome = response(send("POST", "$journal/undo", undo, login), 200)
        assertEquals(outcome, response(send("POST", "$journal/undo", undo, login), 200))
        assertEquals(3, response(send("GET", journal), 200)["events"].size())
        assertEquals(listOf(0, 0), scores())
        assertEquals(1, count("undo_command_receipts"))
    }
}
