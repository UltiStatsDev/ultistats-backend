package com.github.mihanizzm.ultistats.controller

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.mihanizzm.ultistats.UltistatsApplication
import com.github.mihanizzm.ultistats.auth.model.AuthLoginResult
import com.github.mihanizzm.ultistats.auth.model.AuthRole
import com.github.mihanizzm.ultistats.auth.model.CreateAccountRequest
import com.github.mihanizzm.ultistats.auth.service.AuthService
import com.github.mihanizzm.ultistats.exception.AnnouncementConflictCode
import com.github.mihanizzm.ultistats.exception.AnnouncementConflictException
import com.github.mihanizzm.ultistats.model.Match
import com.github.mihanizzm.ultistats.model.Team
import com.github.mihanizzm.ultistats.service.MatchAnnouncementService
import com.github.mihanizzm.ultistats.service.MatchService
import com.github.mihanizzm.ultistats.service.TeamService
import com.github.mihanizzm.ultistats.service.result.MatchCommandResult
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext
import org.springframework.dao.InvalidDataAccessApiUsageException
import org.springframework.jdbc.core.JdbcTemplate
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Runs against an isolated database and a loopback server with the real security chain. */
@EnabledIfEnvironmentVariable(named = "TEST_POSTGRES_URL", matches = ".+")
class AnnouncementCancellationPostgresTest {
    private val schema = "announcement_cancel_" + UUID.randomUUID().toString().replace("-", "")
    private val at = Instant.parse("2026-07-28T12:00:00.123456789Z")
    private val future = Instant.now().plusSeconds(86_400)
    private val matchId = UUID.randomUUID()
    private val old = UUID.randomUUID()
    private val mistaken = UUID.randomUUID()
    private val next = UUID.randomUUID()
    private val route = "/api/v1/matches/$matchId/announcements"
    private val cancel = "$route/$mistaken/cancel"
    private val teamIds = listOf(UUID.randomUUID(), UUID.randomUUID())

    @Test
    fun `V31 upgrade preserves rows and cancel is atomic authenticated and replayable after disabled restart`() {
        val (admin, organizer) = start(enabled = false, target = "31").use { app ->
            val teams = app.getBean(TeamService::class.java)
            teamIds.forEachIndexed { index, id -> teams.create(Team(id, "Synthetic Team ${index + 1}")) }
            app.getBean(MatchService::class.java).create(Match(matchId, teamIds, startedAt = at))
            val jdbc = app.getBean(JdbcTemplate::class.java)
            assertEquals("31", migratedTo(jdbc))
            jdbc.update(
                """INSERT INTO match_announcements
                   (match_id, id, team_id, started_second, started_nano, ended_second, ended_nano)
                   VALUES (?, ?, ?, ?, ?, ?, ?)""",
                matchId, old, teamIds[1], at.epochSecond, at.nano, at.epochSecond + 1, at.nano,
            )
            jdbc.update(
                "INSERT INTO match_announcements (match_id, id, team_id, started_second, started_nano) VALUES (?, ?, ?, ?, ?)",
                matchId, mistaken, teamIds[0], future.epochSecond, future.nano,
            )
            val auth = app.getBean(AuthService::class.java)
            auth.ownerBootstrap("bc-admin", "Synthetic Admin", "test-bc-initial-admin-password")
            val tempAdmin = auth.login("bc-admin", "test-bc-initial-admin-password", null)
            val admin = auth.changePassword(auth.principal(tempAdmin.credential),
                "test-bc-initial-admin-password", "test-bc-permanent-admin-password")
            val operator = auth.createAccount(auth.principal(admin.credential),
                CreateAccountRequest("bc-organizer", "Synthetic Organizer", AuthRole.ORGANIZER))
            val tempOperator = auth.login(operator.account.login, operator.temporaryPassword, null)
            val organizer = auth.changePassword(auth.principal(tempOperator.credential),
                operator.temporaryPassword, "test-bc-permanent-organizer-password")
            admin to organizer
        }

        val receipt = start(enabled = true).use { app ->
            val jdbc = app.getBean(JdbcTemplate::class.java)
            val http = Client(app)
            assertEquals("32", migratedTo(jdbc))
            val original = http.call("GET", route, 200, capability = "true", evidence = "list-before")
            assertEquals(listOf(old.toString(), mistaken.toString()), original.map { it["id"].asText() })
            assertEquals(at.toString(), original[0]["startedAt"].asText())
            assertEquals(at.plusSeconds(1).toString(), original[0]["endedAt"].asText())
            assertEquals("AUTH_REQUIRED", http.call("POST", cancel, 401, evidence = "guest")["code"].asText())
            assertEquals("CSRF_INVALID", http.call("POST", cancel, 403, organizer, csrf = false,
                evidence = "csrf")["code"].asText())
            assertEquals("AUTH_IDENTITY_MISMATCH", http.call("POST", cancel, 403, organizer,
                expectedAccountId = admin.context.account!!.id)["code"].asText())
            assertEquals(0, auditCount(jdbc, mistaken))

            proveRollback(app, jdbc)
            val before = Instant.now()
            val receipt = http.call("POST", "$cancel?actorAccountId=${admin.context.account!!.id}",
                200, organizer, evidence = "cancel-first")
            val recorded = Instant.parse(receipt["cancelledAt"].asText())
            assertTrue(recorded >= before && recorded <= Instant.now() && recorded < future)
            assertEquals(setOf("id", "cancelledAt"), receipt.fieldNames().asSequence().toSet())
            assertEquals(mistaken.toString(), receipt["id"].asText())
            val stored = jdbc.queryForMap("SELECT * FROM match_announcement_cancellations WHERE match_id = ? AND id = ?", matchId, mistaken)
            assertEquals(organizer.context.account!!.id, stored["actor_account_id"])
            assertEquals(teamIds[0], stored["team_id"])
            assertEquals(future.epochSecond, stored["started_second"])
            assertEquals(future.nano, stored["started_nano"])
            assertEquals(recorded.epochSecond, stored["cancelled_second"])
            assertEquals(recorded.nano, stored["cancelled_nano"])
            assertEquals(original[0], http.call("GET", route, 200, capability = "true", evidence = "list-after").single())
            assertEquals(listOf(old), jdbc.queryForList(
                "SELECT id FROM match_announcements WHERE match_id = ?", UUID::class.java, matchId,
            ))

            val docs = http.call("GET", "/v3/api-docs", 200, admin, evidence = "openapi")
            val paths = docs["paths"]
            val template = "/api/v1/matches/{matchId}/announcements"
            val operation = paths["$template/{id}/cancel"]["post"]
            assertFalse(operation.has("requestBody"))
            assertTrue(operation["security"].any { it.has("staffSession") })
            assertEquals(setOf("200", "401", "403", "404", "409"), operation["responses"].fieldNames().asSequence().toSet())
            assertEquals("boolean", paths[template]["get"]["responses"]["200"]["headers"]
                .path(ANNOUNCEMENT_CANCEL_ENABLED_HEADER)["schema"]["type"].asText())
            val schema = docs["components"]["schemas"]["AnnouncementCancellationResponse"]
            assertEquals(setOf("id", "cancelledAt"), schema["required"].map { it.asText() }.toSet())
            assertEquals("uuid", schema["properties"]["id"]["format"].asText())
            assertEquals("date-time", schema["properties"]["cancelledAt"]["format"].asText())

            http.call("POST", route, 201, organizer, mapOf("id" to next, "startedAt" to at.plusSeconds(2)))
            assertEquals(receipt, http.call("POST", cancel, 200, organizer, evidence = "cancel-replay"))
            val logout = app.getBean(AuthService::class.java).logout(organizer.credential, organizer.context.sessionId!!)
            assertEquals("REVOKED", logout.status.name)
            assertEquals("AUTH_SESSION_REVOKED",
                http.call("POST", cancel, 401, organizer, evidence = "revoked-replay")["code"].asText())
            assertEquals(1, auditCount(jdbc, mistaken))
            proveEndRace(app)
            receipt
        }

        start(enabled = false).use { app ->
            val http = Client(app)
            assertEquals(receipt, http.call("POST", cancel, 200, admin, evidence = "disabled-replay"))
            assertEquals("ANNOUNCEMENT_WRITE_DISABLED", http.call("POST", "$route/$next/cancel", 409, admin,
                evidence = "disabled-fresh")["code"].asText())
            val list = http.call("GET", route, 200, capability = "false", evidence = "disabled-list")
            assertEquals(listOf(old.toString(), next.toString()), list.map { it["id"].asText() })
            assertTrue(list.last()["endedAt"].isNull)
            assertEquals(1, auditCount(app.getBean(JdbcTemplate::class.java), mistaken))
        }
    }

    private fun proveRollback(app: ServletWebServerApplicationContext, jdbc: JdbcTemplate) {
        jdbc.execute("CREATE FUNCTION bc_skip_delete() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RETURN NULL; END'")
        jdbc.execute("CREATE TRIGGER bc_skip_delete BEFORE DELETE ON match_announcements FOR EACH ROW EXECUTE FUNCTION bc_skip_delete()")
        try {
            val service = app.getBean(MatchAnnouncementService::class.java)
            val failure = assertFailsWith<InvalidDataAccessApiUsageException> { service.cancel(matchId, mistaken) }
            assertTrue(failure.cause is IllegalStateException)
            assertEquals(0, auditCount(jdbc, mistaken))
            assertTrue(service.list(matchId)!!.any { it.id == mistaken && it.endedAt == null })
        } finally {
            jdbc.execute("DROP TRIGGER bc_skip_delete ON match_announcements")
            jdbc.execute("DROP FUNCTION bc_skip_delete()")
        }
    }

    private fun proveEndRace(app: ServletWebServerApplicationContext) {
        val id = UUID.randomUUID()
        val match = Match(UUID.randomUUID(), teamIds, startedAt = at)
        app.getBean(MatchService::class.java).create(match)
        val service = app.getBean(MatchAnnouncementService::class.java)
        assertTrue(service.start(match.id, id, null, at) is MatchCommandResult.Success)
        val gate = CountDownLatch(1)
        val codes = Executors.newFixedThreadPool(2).use { executor ->
            val commands = listOf({ service.cancel(match.id, id) }, { service.end(match.id, id, at.plusSeconds(8)) })
            val futures = commands.map { command ->
                executor.submit<AnnouncementConflictCode?> {
                    check(gate.await(10, TimeUnit.SECONDS))
                    try {
                        check(command() is MatchCommandResult.Success)
                        null
                    } catch (e: AnnouncementConflictException) {
                        e.code
                    }
                }
            }
            gate.countDown()
            futures.map { it.get(20, TimeUnit.SECONDS) }
        }
        val count = auditCount(app.getBean(JdbcTemplate::class.java), id)
        if (codes[0] == null) {
            assertEquals(listOf(null, AnnouncementConflictCode.ANNOUNCEMENT_CONFLICT), codes)
            assertEquals(1, count)
            assertTrue(service.list(match.id)!!.isEmpty())
        } else {
            assertEquals(listOf(AnnouncementConflictCode.ANNOUNCEMENT_NOT_OPEN, null), codes)
            assertEquals(0, count)
            assertEquals(at.plusSeconds(8), service.list(match.id)!!.single().endedAt)
        }
    }

    private fun migratedTo(jdbc: JdbcTemplate) = jdbc.queryForObject(
        "SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1",
        String::class.java,
    )

    private fun auditCount(jdbc: JdbcTemplate, id: UUID) = jdbc.queryForObject(
        "SELECT count(*) FROM match_announcement_cancellations WHERE id = ?", Int::class.javaObjectType, id,
    )

    private fun start(enabled: Boolean, target: String = "latest"): ServletWebServerApplicationContext {
        val url = System.getenv("TEST_POSTGRES_URL")
        val separator = if ('?' in url) '&' else '?'
        return SpringApplicationBuilder(UltistatsApplication::class.java).profiles("postgres-list").run(
            "--server.port=0", "--app.auth.ingress.loopback-mode=true", "--app.auth.ingress.secure-origin=$origin",
            "--spring.datasource.url=$url${separator}currentSchema=$schema", "--spring.flyway.schemas=$schema",
            "--spring.flyway.target=$target", "--ultistats.announcements.write-enabled=$enabled",
        ) as ServletWebServerApplicationContext
    }

    private class Client(app: ServletWebServerApplicationContext) {
        private val base = "http://127.0.0.1:${app.webServer.port}"
        private val http = HttpClient.newHttpClient()
        private val json = app.getBean(ObjectMapper::class.java)

        fun call(method: String, path: String, status: Int, login: AuthLoginResult? = null, body: Any? = null,
            csrf: Boolean = true, expectedAccountId: UUID? = login?.context?.account?.id, capability: String? = null,
            evidence: String? = null): JsonNode {
            val req = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(15))
            val cookies = mutableListOf<String>()
            if (path.startsWith("/api/")) req.header("Origin", origin)
            if (login != null) {
                val context = login.context
                req.header("X-UltiStats-Installation-Id", context.installationId.toString())
                    .header("X-UltiStats-Account-Id", expectedAccountId.toString())
                    .header("X-UltiStats-Session-Id", context.sessionId.toString())
                cookies += "ULTISTATS_LOOPBACK_SESSION=${login.credential}"
                if (method == "POST" && csrf) {
                    val token = http.send(HttpRequest.newBuilder(URI.create("$base/api/v1/auth/csrf")).GET().build(),
                        HttpResponse.BodyHandlers.ofString())
                    assertEquals(200, token.statusCode())
                    cookies += token.headers().firstValue("Set-Cookie").orElseThrow().substringBefore(';')
                    val payload = json.readTree(token.body())
                    req.header(payload["headerName"].asText(), payload["token"].asText())
                }
                req.header("Cookie", cookies.joinToString("; "))
            }
            if (body != null) req.header("Content-Type", "application/json")
            val res = http.send(req.method(method, body?.let {
                HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it))
            } ?: HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(status, res.statusCode(), res.body())
            if (capability != null) {
                assertEquals(capability, res.headers().firstValue(ANNOUNCEMENT_CANCEL_ENABLED_HEADER).orElseThrow())
                assertEquals(origin, res.headers().firstValue("Access-Control-Allow-Origin").orElse(null))
                assertTrue(ANNOUNCEMENT_CANCEL_ENABLED_HEADER in
                    res.headers().firstValue("Access-Control-Expose-Headers").orElseThrow().split(",").map(String::trim))
            }
            val proof = System.getenv("ANNOUNCEMENT_CANCEL_PROOF_DIR")
            if (proof != null && evidence != null) {
                val dir = Files.createDirectories(Path.of(proof))
                Files.writeString(dir.resolve("$evidence.json"), res.body())
                val headers = res.headers().map().filterKeys { !it.equals("set-cookie", ignoreCase = true) }
                Files.writeString(dir.resolve("$evidence.headers"), "${res.statusCode()} $headers\n")
            }
            return json.readTree(res.body())
        }
    }

    private companion object {
        const val origin = "http://localhost:8080"
    }
}
