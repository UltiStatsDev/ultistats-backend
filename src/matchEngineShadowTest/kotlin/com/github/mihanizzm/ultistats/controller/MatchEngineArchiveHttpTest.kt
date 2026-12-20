package com.github.mihanizzm.ultistats.controller

import com.fasterxml.jackson.databind.JsonNode
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestPropertySource
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@TestPropertySource(properties = [
    "ultistats.match.engine.authoritative.enabled=true",
    "ultistats.match.engine.pilot.match-id=",
    "ultistats.match.engine.pilot.pulling-team-id=",
    "ultistats.point-substitutions.write-enabled=true",
    "ultistats.point-incoming-reserves.write-enabled=true",
])
open class MatchEngineArchiveHttpTest : MatchEnginePilotFixture() {
    @Test
    fun `cold reload after reserve undo consumes archived number and rejects archived actor`() {
        val location = Class.forName("org.ultistats.engine.MatchEngineKt").protectionDomain.codeSource.location.toURI()
        val sha256 = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
            .digest(java.nio.file.Files.readAllBytes(java.nio.file.Path.of(location))))
        assertEquals(System.getProperty("matchEngine.expectedSha256"), sha256)
        response(call("POST", "$v1/start", mapOf("timestamp" to at.toString(), "firstPullingTeamId" to pulling.toString())), 200)
        val point = response(send("GET", "$v1/point-lineups"), 200)["points"].single()["pointId"].asText()
        fun selection(team: UUID, vararg players: UUID) = mapOf("teamId" to team,
            "entries" to players.map { mapOf("kind" to "PLAYER", "participantId" to it) })
        response(call("PUT", "$v1/point-lineups/$point", mapOf("expectedLogRevision" to 0,
            "teams" to listOf(selection(receiving, receiver, scorer), selection(pulling, puller, pullingTeammate)))), 200)
        val archived = UUID.randomUUID()
        val intro = event("PLAYER_SUBSTITUTION", receiver, archived) + ("createIncomingReserve" to true)
        val committed = response(call("POST", "$journal/batch", batch(read(),
            event("PULL", puller), event("PICKUP", receiver), intro)), 201)
        response(call("POST", "$journal/undo", mapOf(
            "commandId" to UUID.randomUUID(), "expectedLastEventId" to intro["eventId"],
            "expectedLogRevision" to committed["logRevision"].asLong())), 200)
        val cold = response(send("GET", "$v1/point-lineups"), 200)["points"].single()
        assertTrue(cold["substitutionSlots"].isEmpty)
        assertEquals(archived.toString(), cold["archivedSubstitutionSlots"].single()["slotId"].asText())
        val base = read()
        problem("POINT_SUBSTITUTION_CONFLICT", call("POST", "$journal/batch", batch(base,
            event("PLAYER_SUBSTITUTION", receiver, archived) + ("createIncomingReserve" to true))), 409)
        assertEquals(base, read())
        val fresh = UUID.randomUUID()
        response(call("POST", "$journal/batch", batch(base,
            event("PLAYER_SUBSTITUTION", receiver, fresh) + ("createIncomingReserve" to true),
            event("PASS", fresh, scorer))), 201)
        val snapshot = response(send("GET", "$v1/point-lineups"), 200)["points"].single()
        assertEquals(cold["archivedSubstitutionSlots"], snapshot["archivedSubstitutionSlots"])
        assertEquals(fresh.toString(), snapshot["substitutionSlots"].single()["slotId"].asText())
        assertEquals(2, snapshot["substitutionSlots"].single()["number"].asInt())
    }

    private fun read(): JsonNode = response(send("GET", journal), 200)

    private fun call(method: String, path: String, body: Any? = null) =
        send(method, path, body, login, engineVersion = "0.6.0")

    private fun problem(code: String, reply: java.net.http.HttpResponse<String>, status: Int) =
        response(reply, status).also { assertEquals(code, it["code"].asText()) }
}

@ActiveProfiles("postgres-list", inheritProfiles = false)
@TestPropertySource(properties = ["spring.datasource.url=\${TEST_POSTGRES_URL}"])
@EnabledIfEnvironmentVariable(named = "TEST_POSTGRES_URL", matches = ".+")
class MatchEngineArchivePostgresTest : MatchEngineArchiveHttpTest()
