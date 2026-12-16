package com.github.mihanizzm.ultistats.obs

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.mihanizzm.ultistats.auth.model.AuthEntryMode
import com.github.mihanizzm.ultistats.auth.principal
import com.github.mihanizzm.ultistats.auth.security.AuthEntryClassifier
import com.github.mihanizzm.ultistats.auth.service.AuthService
import com.github.mihanizzm.ultistats.model.EventEntity
import com.github.mihanizzm.ultistats.model.MatchAnnouncement
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.repository.jpa.MatchAnnouncementRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataEventRepository
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import javax.sql.DataSource
import org.springframework.http.HttpMethod
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request
import java.nio.file.Files
import java.security.MessageDigest
import java.sql.Timestamp
import java.time.Instant
import java.util.HexFormat
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@SpringBootTest(properties = ["spring.datasource.url=jdbc:h2:mem:obs-keys;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE"])
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import(ObsSourceKeysIntegrationTest.Config::class)
class ObsSourceKeysIntegrationTest {
    companion object {
        private val fixtureKey = ByteArray(32) { (it + 1).toByte() }
        private val fixtureFile = Files.createTempFile("obs-rotation-test", ".bin").apply {
            toFile().deleteOnExit()
            Files.write(this, fixtureKey)
        }

        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("app.obs.source-key-file") { fixtureFile.toString() }
        }
    }

    @TestConfiguration
    class Config {
        @Bean @Primary
        fun testConnector(): AuthEntryClassifier = object : AuthEntryClassifier {
            override fun classify(request: jakarta.servlet.http.HttpServletRequest): AuthEntryMode =
                AuthEntryMode.valueOf(request.getAttribute("testConnector")?.toString() ?: "SECURE")
        }
    }

    @Autowired private lateinit var mvc: MockMvc
    @Autowired private lateinit var json: ObjectMapper
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var auth: AuthService
    @Autowired private lateinit var dataSource: DataSource
    @Autowired private lateinit var scoreboard: ObsScoreboardService
    @Autowired private lateinit var events: SpringDataEventRepository
    @Autowired private lateinit var announcements: MatchAnnouncementRepository

    private val keys = "/api/v1/obs/source-keys"
    private fun source(matchId: UUID) = "/api/v1/obs/sources/scoreboard/$matchId"

    @Test
    fun `approved Manrope font is available as a single public read only asset`() {
        val path = "/obs/Manrope-Variable.woff2"
        val font = mvc.perform(request(HttpMethod.GET, path)).andReturn().response
        assertEquals(200, font.status)
        assertEquals("font/woff2", font.contentType)
        assertEquals(53_792, font.contentAsByteArray.size)
        assertEquals(
            "01506598f0f453400a7fb8296387c391f66927f721561610d6c6055fcb749755",
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(font.contentAsByteArray)),
        )
        val metadata = mvc.perform(request(HttpMethod.HEAD, path)).andReturn().response
        assertEquals(200, metadata.status)
        assertEquals(font.contentType, metadata.contentType)
        assertEquals(0, metadata.contentAsByteArray.size)

        assertEquals(403, mvc.perform(request(HttpMethod.POST, path)).andReturn().response.status)
        for (otherPath in listOf("/obs/manrope-variable.woff2", "/obs/Manrope-OFL.txt", "$path/")) {
            assertEquals(403, mvc.perform(request(HttpMethod.GET, otherPath)).andReturn().response.status, otherPath)
        }

        val protectedSource = mvc.perform(request(HttpMethod.GET, "/api/v1/obs/sources/infographics/auto"))
            .andReturn().response
        assertEquals(401, protectedSource.status)
        assertEquals("Bearer", protectedSource.getHeader("WWW-Authenticate"))
        for (staffPath in listOf("/obs/leaders.css", "/api/v1/obs/infographics/leaders/auto", keys)) {
            assertEquals(401, mvc.perform(request(HttpMethod.GET, staffPath)).andReturn().response.status, staffPath)
        }
    }

    @Test
    fun `exact scoreboard exposes committed pauses while public scoreboard keeps its shape`() {
        val match = UUID.randomUUID()
        val team = UUID.randomUUID()
        val otherTeam = UUID.randomUUID()
        val timeout = UUID.randomUUID()
        val announcement = UUID.randomUUID()
        val startedAt = Instant.parse("2026-01-01T00:00:00Z")
        val timeoutAt = startedAt.plusSeconds(1)
        val announcementAt = timeoutAt.plusNanos(123)
        jdbc.update("INSERT INTO matches(id, players_per_team) VALUES (?, 7)", match)
        jdbc.update("INSERT INTO teams(id, name) VALUES (?, 'Fixture')", team)
        jdbc.update(
            "INSERT INTO match_teams(match_id, team_id, position, score, team_name) VALUES (?, ?, 1, 3, 'Fixture')",
            match, team,
        )
        jdbc.update("INSERT INTO teams(id, name) VALUES (?, 'Other')", otherTeam)
        jdbc.update(
            "INSERT INTO match_teams(match_id, team_id, position, score, team_name) VALUES (?, ?, 2, 0, 'Other')",
            match, otherTeam,
        )
        val secret = "A".repeat(43)
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret.toByteArray()))
        jdbc.update(
            "INSERT INTO obs_source_keys(key_id, match_id, scope, secret_digest, created_at) VALUES (?, ?, 'EXACT_SCOREBOARD', ?, CURRENT_TIMESTAMP)",
            UUID.randomUUID(), match, digest,
        )

        fun snapshot(): JsonNode {
            val response = mvc.perform(request(HttpMethod.GET, source(match)).header("Authorization", "Bearer $secret"))
                .andReturn().response
            assertEquals(200, response.status)
            return json.readTree(response.contentAsString)
        }

        val planned = snapshot()
        assertEquals("PLANNED", planned["status"].asText())
        assertEquals(json.createArrayNode(), planned["activePauses"])

        jdbc.update("UPDATE matches SET started_at = ? WHERE id = ?", java.sql.Timestamp.from(startedAt), match)
        events.save(EventEntity(
            timeout, match, 1, EventType.TIMEOUT_START, timeoutAt,
            teamId = team,
        ))
        announcements.insert(match, MatchAnnouncement(announcement, null, announcementAt))
        val paused = snapshot()
        assertEquals("IN_PROGRESS", paused["status"].asText())
        assertEquals(3, paused["teams"][0]["score"].asInt())
        assertEquals(json.readTree("""
            [
              {"id":"$timeout","type":"TIMEOUT","startedAt":"$timeoutAt","teamId":"$team"},
              {"id":"$announcement","type":"ANNOUNCEMENT","startedAt":"$announcementAt"}
            ]
        """.trimIndent()), paused["activePauses"])

        fun timeoutPause() = snapshot()["activePauses"].single { it["type"].asText() == "TIMEOUT" }
        jdbc.update("UPDATE events SET team_id = ? WHERE id = ?", otherTeam, timeout)
        assertEquals(otherTeam.toString(), timeoutPause()["teamId"].asText())
        jdbc.update("UPDATE events SET team_id = NULL WHERE id = ?", timeout)
        assertFalse(timeoutPause().has("teamId"))
        events.save(EventEntity(
            UUID.randomUUID(), match, 2, EventType.TIMEOUT_END, timeoutAt.plusSeconds(1),
            teamId = otherTeam,
        ))
        assertEquals(listOf("ANNOUNCEMENT"), snapshot()["activePauses"].map { it["type"].asText() })
        jdbc.update("UPDATE events SET deleted_at = CURRENT_TIMESTAMP WHERE match_id = ?", match)
        assertEquals(listOf("ANNOUNCEMENT"), snapshot()["activePauses"].map { it["type"].asText() })
        jdbc.update("UPDATE events SET deleted_at = NULL, team_id = ? WHERE id = ?", team, timeout)
        assertEquals(team.toString(), timeoutPause()["teamId"].asText())
        events.save(EventEntity(
            UUID.randomUUID(), match, 3, EventType.TIMEOUT_START, timeoutAt.plusSeconds(2),
            teamId = otherTeam,
        ))
        assertEquals(listOf("ANNOUNCEMENT"), snapshot()["activePauses"].map { it["type"].asText() })

        val legacyPath = "/api/v1/obs/scoreboard/$match"
        assertEquals(401, mvc.perform(request(HttpMethod.GET, legacyPath)).andReturn().response.status)
        val legacySnapshot: JsonNode = json.valueToTree(scoreboard.snapshot(match))
        assertEquals(planned.fieldNames().asSequence().toSet() - setOf("activePauses", "goalMotion"),
            legacySnapshot.fieldNames().asSequence().toSet())

        jdbc.update("UPDATE matches SET ended_at = ? WHERE id = ?", java.sql.Timestamp.from(startedAt.plusSeconds(2)), match)
        jdbc.update("UPDATE match_teams SET score = 4 WHERE match_id = ?", match)
        val finished = snapshot()
        assertEquals("FINISHED", finished["status"].asText())
        assertEquals(4, finished["teams"][0]["score"].asInt())
        assertEquals(json.createArrayNode(), finished["activePauses"])
    }

    @Test
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
    fun `only an active exact scoreboard key authorizes the bound scoreboard`() {
        ResourceDatabasePopulator(ClassPathResource("db/migration/V11__accounts_and_sessions.sql")).execute(dataSource)
        val match = UUID.randomUUID()
        val other = UUID.randomUUID()
        jdbc.update("INSERT INTO matches(id, players_per_team) VALUES (?, 7), (?, 7)", match, other)
        auth.ownerBootstrap("obs-owner", "OBS Owner", "synthetic-temporary")
        val initial = auth.login("obs-owner", "synthetic-temporary", null)
        val account = initial.context.account!!.id
        val installation = initial.context.installationId
        val login = auth.changePassword(
            initial.context.principal(),
            "synthetic-temporary", "synthetic-permanent",
        )
        val staff = Cookie("__Host-ULTISTATS_SESSION", login.credential)
        val csrf = mvc.perform(request(HttpMethod.GET, "/api/v1/auth/csrf").cookie(staff)).andReturn().response
        val csrfCookie = csrf.getCookie("__Host-ULTISTATS_CSRF")!!
        val csrfToken = json.readTree(csrf.contentAsString)["token"].asText()

        fun mutation(
            method: HttpMethod, path: String, withCsrf: Boolean = true, withIdentity: Boolean = true,
            operation: UUID = UUID.randomUUID(), matchId: UUID = match, scope: String? = null,
        ): MockHttpServletRequestBuilder =
            request(method, path).cookie(staff, csrfCookie).apply {
                if (withIdentity) {
                    header("X-UltiStats-Installation-Id", installation)
                    header("X-UltiStats-Account-Id", account)
                    header("X-UltiStats-Session-Id", login.context.sessionId!!)
                }
                if (withCsrf) header("X-CSRF-TOKEN", csrfToken)
                if (method == HttpMethod.POST) {
                    val body = json.createObjectNode().put("matchId", matchId.toString()).put("operationId", operation.toString())
                    scope?.let { body.put("scope", it) }
                    contentType("application/json").content(body.toString())
                }
            }
        fun expect(builder: MockHttpServletRequestBuilder, status: Int): JsonNode {
            val response = mvc.perform(builder).andReturn().response
            assertEquals(status, response.status)
            assertEquals("no-store", response.getHeader("Cache-Control"))
            assertFalse(response.containsHeader("Location"))
            return json.readTree(response.contentAsString)
        }
        expect(mutation(HttpMethod.POST, keys, withIdentity = false), 403)
        expect(mutation(HttpMethod.POST, keys, withCsrf = false), 403)
        val current = "$keys/current/$match"
        fun current() = request(HttpMethod.GET, current).cookie(staff)
        expect(request(HttpMethod.GET, current), 401)
        expect(current().requestAttr("testConnector", "LOOPBACK"), 403)
        assertEquals("NO_ACTIVE_LINK", expect(current(), 200)["status"].asText())

        fun rotate(operation: UUID = UUID.randomUUID(), status: Int = 201, matchId: UUID = match) =
            expect(mutation(HttpMethod.POST, keys, operation = operation, matchId = matchId), status)
        val firstOperation = UUID.randomUUID()
        val first = rotate(firstOperation)
        assertTrue(first == rotate(firstOperation), "Exact retry must recover the original response")
        assertTrue(first == expect(current().header("Host", "untrusted.example"), 200), "Request Host must not affect the URL")
        val token = first["url"].asText().substringAfter("#key=")
        assertTrue(token.matches(Regex("[A-Za-z0-9_-]{43}")))
        assertTrue(first["url"].asText() == "https://localhost:8443/obs-sources/scoreboard.html?matchId=$match#key=$token")
        assertEquals("EXACT_SCOREBOARD", first["key"]["scope"].asText())
        assertEquals("OBS_SOURCE_OPERATION_CONFLICT", rotate(firstOperation, 409, other)["code"].asText())

        fun read(secret: String, id: UUID = match) = request(HttpMethod.GET, source(id)).header("Authorization", "Bearer $secret")
        val missing = mvc.perform(request(HttpMethod.GET, source(match)).cookie(staff)).andReturn().response
        assertEquals(401, missing.status)
        assertEquals("Bearer", missing.getHeader("WWW-Authenticate"))
        assertEquals("no-store", missing.getHeader("Cache-Control"))
        assertEquals(json.readTree(missing.contentAsString), expect(read("malformed"), 401))
        assertEquals(json.readTree(missing.contentAsString), expect(read("B".repeat(43)), 401))
        expect(read(token).header("Authorization", "Bearer " + "B".repeat(43)), 401)
        expect(read(token, other), 403)
        expect(read(token).requestAttr("testConnector", "ANONYMOUS").header("X-Forwarded-Proto", "https"), 403)
        expect(read(token).requestAttr("testConnector", "LOOPBACK"), 403)
        expect(request(HttpMethod.GET, keys).header("Authorization", "Bearer $token"), 401)
        expect(request(HttpMethod.HEAD, source(match)).header("Authorization", "Bearer $token"), 403)
        assertEquals("PLANNED", expect(read(token), 200)["status"].asText())

        try {
            Files.write(fixtureFile, ByteArray(32) { 33 })
            assertEquals("OBS_SOURCE_KEY_MATERIAL_UNAVAILABLE", expect(current(), 503)["code"].asText())
            rotate(status = 503)
            Files.delete(fixtureFile)
            expect(current(), 503)
            rotate(status = 503)
            expect(read(token), 200)
        } finally {
            Files.write(fixtureFile, fixtureKey)
        }
        assertTrue(first == expect(current(), 200), "Restoring the key file must recover the original response")
        val secondOperation = UUID.randomUUID()
        val second = rotate(secondOperation)
        val secondToken = second["url"].asText().substringAfter("#key=")
        assertTrue(token != secondToken)
        assertEquals("ACTIVE", second["status"].asText())
        rotate(firstOperation, 409)
        val metadata = expect(request(HttpMethod.GET, keys).cookie(staff), 200).filter { it["matchId"].asText() == match.toString() }
        assertEquals(2, metadata.size)
        assertTrue(metadata.all {
            it.fieldNames().asSequence().toSet() - "revokedAt" == setOf("keyId", "matchId", "scope", "createdAt")
        })

        val revoke = "$keys/${first["key"]["keyId"].asText()}"
        expect(mutation(HttpMethod.DELETE, revoke, withCsrf = false), 403)
        val revokedAt = metadata.first { it["keyId"] == first["key"]["keyId"] }["revokedAt"]
        assertTrue(revokedAt.isTextual)
        repeat(2) { expect(mutation(HttpMethod.DELETE, revoke), 204) }
        assertEquals(revokedAt, expect(request(HttpMethod.GET, keys).cookie(staff), 200)
            .first { it["keyId"] == first["key"]["keyId"] }["revokedAt"])
        assertEquals(json.readTree(missing.contentAsString), expect(read(token), 401))
        assertEquals(match.toString(), expect(read(secondToken), 200)["matchId"].asText())
        val thirdOperation = UUID.randomUUID()
        val third = rotate(thirdOperation, matchId = other)
        expect(mutation(HttpMethod.DELETE, "$keys/${third["key"]["keyId"].asText()}"), 204)
        rotate(thirdOperation, 409, other)
        assertTrue(second == expect(current(), 200), "Revoking another scope must not change the current link")
        val journal = "/api/v1/obs/sources/event-log/$match"
        fun journalCurrent() = current().param("scope", "EXACT_EVENT_LOG")
        val journalOperation = UUID.randomUUID()
        fun rotateJournal(operation: UUID) =
            mutation(HttpMethod.POST, keys, operation = operation, scope = "EXACT_EVENT_LOG")
        fun readJournal(secret: String) = request(HttpMethod.GET, journal).header("Authorization", "Bearer $secret")

        assertEquals("NO_ACTIVE_LINK", expect(journalCurrent(), 200)["status"].asText())
        assertEquals("OBS_SOURCE_OPERATION_CONFLICT", expect(rotateJournal(secondOperation), 409)["code"].asText())
        val journalKey = expect(rotateJournal(journalOperation), 201)
        val journalToken = journalKey["url"].asText().substringAfter("#key=")
        assertTrue(journalKey["url"].asText() == "https://localhost:8443/obs-sources/event-log.html?matchId=$match#key=$journalToken")
        assertEquals("EXACT_EVENT_LOG", journalKey["key"]["scope"].asText())
        assertTrue(journalKey == expect(rotateJournal(journalOperation), 201))
        assertTrue(journalKey == expect(journalCurrent(), 200))
        assertTrue(second == expect(current(), 200))
        assertEquals("OBS_SOURCE_SCOPE_DENIED", expect(read(journalToken), 403)["code"].asText())
        assertEquals("OBS_SOURCE_SCOPE_DENIED", expect(readJournal(secondToken), 403)["code"].asText())
        expect(request(HttpMethod.GET, journal).cookie(staff), 401)
        expect(readJournal(journalToken).requestAttr("testConnector", "LOOPBACK"), 403)

        val activeId = UUID.randomUUID()
        val cancelledId = UUID.randomUUID()
        val expiredId = UUID.randomUUID()
        val futureId = UUID.randomUUID()
        val occurred = Instant.parse("2026-01-01T00:00:00.123456789Z")
        val cancelledAt = Instant.now().minusSeconds(2).truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        listOf(null, cancelledAt, cancelledAt.minusSeconds(60), cancelledAt.plusSeconds(60))
            .zip(listOf(activeId, cancelledId, expiredId, futureId))
            .forEachIndexed { i, (removedAt, eventId) ->
                events.save(EventEntity(eventId, match, i + 1, EventType.HALFTIME_START, occurred, deletedAt = removedAt))
            }
        jdbc.update("UPDATE matches SET event_log_revision = 7 WHERE id = ?", match)
        val snapshot = expect(readJournal(journalToken), 200)
        assertEquals(7L, snapshot["logRevision"].asLong())
        assertEquals(listOf(activeId.toString()), snapshot["events"].map { it["id"].asText() })
        val cancelled = snapshot["retractions"].single()
        assertEquals(cancelledId.toString(), cancelled["event"]["id"].asText())
        assertEquals(occurred, Instant.parse(cancelled["event"]["occurredAt"].asText()))
        assertEquals(cancelledAt, Instant.parse(cancelled["cancelledAt"].asText()))
        assertEquals(cancelled, expect(readJournal(journalToken), 200)["retractions"].single())

        val preview = "/api/v1/obs/previews/event-log/$match"
        expect(request(HttpMethod.GET, preview).header("Authorization", "Bearer $journalToken"), 401)
        checkEventLogPalette(match) {
            val exact = expect(readJournal(journalToken), 200)
            val staffPreview = expect(request(HttpMethod.GET, preview).cookie(staff), 200)
            listOf(exact, staffPreview)
        }

        val freshJournal = expect(rotateJournal(UUID.randomUUID()), 201)
        val freshJournalToken = freshJournal["url"].asText().substringAfter("#key=")
        expect(readJournal(journalToken), 401)
        expect(read(secondToken), 200)

        jdbc.update("UPDATE matches SET deleted_at = ? WHERE id = ?", Timestamp.from(Instant.now()), match)
        expect(readJournal(freshJournalToken), 404)
        expect(read(secondToken), 404)
        expect(mutation(HttpMethod.POST, keys), 404)
    }
    @Test
    fun `auto sources share deterministic actual start selection and explicit empty envelopes`() {
        jdbc.update("UPDATE matches SET deleted_at = CURRENT_TIMESTAMP")
        val secret = "Z".repeat(43)
        val logSecret = "Y".repeat(43)
        val digest = { value: String -> HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray())) }
        listOf("AUTO_SCOREBOARD" to secret, "AUTO_EVENT_LOG" to logSecret).forEach { (scope, value) ->
            jdbc.update("INSERT INTO obs_source_keys(key_id, scope, secret_digest, created_at) VALUES (?, ?, ?, CURRENT_TIMESTAMP)",
                UUID.randomUUID(), scope, digest(value))
        }
        fun read(page: String, value: String, status: Int = 200): JsonNode {
            val response = mvc.perform(request(HttpMethod.GET, "/api/v1/obs/sources/$page/auto")
                .header("Authorization", "Bearer $value")).andReturn().response
            assertEquals(status, response.status)
            assertEquals("no-store", response.getHeader("Cache-Control"))
            return json.readTree(response.contentAsString)
        }
        assertEquals(json.readTree("{\"snapshot\":null}"), read("scoreboard", secret))
        assertEquals(json.readTree("{\"snapshot\":null}"), read("event-log", logSecret))
        read("scoreboard", logSecret, 403)
        read("event-log", secret, 403)
        read("event-log", "X".repeat(43), 401)
        val low = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val high = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff")
        val started = Instant.parse("2026-01-01T00:00:00.123456789Z")
        listOf(high, low).forEach { id ->
            jdbc.update("INSERT INTO matches(id, players_per_team, started_at, original_started_at_second, original_started_at_nano) VALUES (?, 7, ?, ?, ?)",
                id, Timestamp.from(started), started.epochSecond, started.nano)
        }
        fun selected(id: UUID) {
            assertEquals(id.toString(), read("scoreboard", secret)["snapshot"]["matchId"].asText())
            assertEquals(id.toString(), read("event-log", logSecret)["snapshot"]["matchId"].asText())
        }
        selected(low)
        checkEventLogPalette(low) { listOf(read("event-log", logSecret)["snapshot"]) }
        jdbc.update("UPDATE matches SET original_started_at_nano = ? WHERE id = ?", started.nano + 1, high)
        selected(high)
        jdbc.update("UPDATE matches SET ended_at = CURRENT_TIMESTAMP WHERE id = ?", high)
        selected(low)
        jdbc.update("UPDATE matches SET ended_at = CURRENT_TIMESTAMP WHERE id = ?", low)
        selected(high)
        jdbc.update("UPDATE matches SET deleted_at = CURRENT_TIMESTAMP WHERE id = ?", high)
        selected(low)
        jdbc.update("UPDATE matches SET started_at = NULL WHERE id = ?", low)
        assertTrue(read("scoreboard", secret)["snapshot"].isNull)
    }

    @Autowired private lateinit var sharedPalette: ObsSharedPaletteService
    @Autowired private lateinit var eventLogConfig: ObsConfigService

    private fun checkEventLogPalette(match: UUID, snapshots: () -> List<JsonNode>) {
        val first = UUID.fromString("eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee")
        val second = UUID.fromString("00000000-0000-0000-0000-000000000010")
        val outside = UUID.randomUUID()
        val previousPalette = sharedPalette.get()
        val previousConfig = eventLogConfig.get()
        val colors = ObsPaletteColors("#ABCDEF", "#012345", "#654321", "#FF8000", "#12CCDD")
        val legacy = ObsConfig(backgroundColor = "#123456", textColor = "#F0F0F0", ttlSeconds = 13,
            teamColors = mapOf(first to "#EE7788", outside to "#AABBCC"))
        try {
            // Insert in reverse order. UUID text also sorts opposite to match_teams.position.
            listOf(second to 2, first to 1).forEach { (id, position) ->
                jdbc.update("INSERT INTO teams(id, name) VALUES (?, 'Synthetic')", id)
                jdbc.update("INSERT INTO match_teams(match_id, team_id, position, score, team_name) VALUES (?, ?, ?, 0, 'Synthetic')",
                    match, id, position)
            }
            eventLogConfig.save(legacy)
            val expectedConfig = legacy.copy(teamColors = mapOf(first to "#EE7788"))
            fun verify(active: Boolean, expected: ObsMatchPalette?) {
                sharedPalette.save(json.valueToTree(ObsSharedPalette(active, colors)))
                snapshots().forEach { snapshot ->
                    assertEquals(expectedConfig, json.treeToValue(snapshot["config"], ObsConfig::class.java))
                    assertEquals(listOf(first.toString(), second.toString()), snapshot["teams"].map { it["teamId"].asText() })
                    if (expected == null) {
                        assertFalse(snapshot.has("palette"))
                    } else {
                        assertEquals(json.valueToTree<JsonNode>(expected), snapshot["palette"])
                    }
                }
            }
            val expected = ObsMatchPalette("#ABCDEF", "#012345", "#654321", mapOf(first to "#FF8000", second to "#12CCDD"))
            verify(false, null)
            verify(true, expected)
            verify(false, null)
            assertEquals(legacy, eventLogConfig.get())
        } finally {
            eventLogConfig.save(previousConfig)
            sharedPalette.save(json.valueToTree(previousPalette))
            jdbc.update("DELETE FROM match_teams WHERE match_id = ? AND team_id IN (?, ?)", match, first, second)
            jdbc.update("DELETE FROM teams WHERE id IN (?, ?)", first, second)
        }
    }

    @Autowired private lateinit var sourceKeys: ObsSourceKeyService

    @Test
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
    fun `infographics keys isolate match snapshot roster and first pull with undo`() {
        jdbc.update("UPDATE matches SET deleted_at = CURRENT_TIMESTAMP")
        val match = UUID.randomUUID()
        val teams = listOf(UUID.randomUUID(), UUID.randomUUID())
        val player = UUID.randomUUID()
        jdbc.update("INSERT INTO matches(id, players_per_team) VALUES (?, 7)", match)
        teams.forEachIndexed { index, team ->
            jdbc.update("INSERT INTO teams(id, name) VALUES (?, 'Live changed name')", team)
            jdbc.update("INSERT INTO match_teams(match_id, team_id, position, score, team_name) VALUES (?, ?, ?, 0, 'Snapshot team')", match, team, index + 1)
        }
        jdbc.update("INSERT INTO match_participants(match_id, participant_id, team_id, kind, first_name, last_name, number) VALUES (?, ?, ?, 'PLAYER', 'Snapshot', 'Player', 42)", match, player, teams[0])
        jdbc.update("INSERT INTO match_participants(match_id, participant_id, team_id, kind, unknown_slot) VALUES (?, ?, ?, 'UNKNOWN', 1)", match, UUID.randomUUID(), teams[0])
        fun issue(scope: String, id: UUID? = match): String = sourceKeys.rotate(id, UUID.randomUUID(), ObsSourceKeyScope.valueOf(scope)).url!!.substringAfter("#key=")
        fun read(target: String, token: String?, status: Int = 200, method: HttpMethod = HttpMethod.GET): JsonNode {
            val request = request(method, "/api/v1/obs/sources/infographics/$target")
            token?.let { request.header("Authorization", "Bearer $it") }
            val response = mvc.perform(request).andReturn().response
            assertEquals(status, response.status)
            assertEquals("no-store", response.getHeader("Cache-Control"))
            return if (response.contentAsString.isBlank()) json.nullNode() else json.readTree(response.contentAsString)
        }
        ResourceDatabasePopulator(ClassPathResource("db/migration/V11__accounts_and_sessions.sql")).execute(dataSource)
        auth.ownerBootstrap("infographic-owner", "Infographic Owner", "synthetic-temporary")
        val token = issue("EXACT_INFOGRAPHICS")
        val auto = issue("AUTO_INFOGRAPHICS", null)
        assertTrue(read("auto", auto)["snapshot"].isNull)
        assertEquals("HIDDEN", read("$match", token)["phase"]["kind"].asText())
        read("$match", null, 401)
        read("$match", issue("EXACT_SCOREBOARD"), 403)
        read("$match", auto, 403)
        read("auto", token, 403)
        read("$match", token, 403, HttpMethod.HEAD)
        val started = Instant.now().minusSeconds(1).truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
        jdbc.update("UPDATE matches SET started_at = ? WHERE id = ?", Timestamp.from(started), match)
        val snapshot = read("$match", token)
        assertEquals("ROSTER", snapshot["phase"]["kind"].asText())
        assertEquals(started, Instant.parse(snapshot["playerPresentation"]["enterStartedAt"].asText()))
        assertEquals(started.plusMillis(350), Instant.parse(snapshot["phase"]["startedAt"].asText()))
        assertEquals(teams.map(UUID::toString), snapshot["teams"].map { it["teamId"].asText() })
        assertEquals("Snapshot team", snapshot["teams"][0]["name"].asText())
        assertEquals(1, snapshot["teams"][0]["roster"].size())
        assertEquals("Snapshot Player", snapshot["teams"][0]["roster"][0]["name"].asText())
        assertEquals(42, snapshot["teams"][0]["roster"][0]["number"].asInt())
        assertEquals(match.toString(), read("auto", auto)["snapshot"]["matchId"].asText())
        val pull = UUID.randomUUID()
        events.save(EventEntity(pull, match, 1, EventType.PULL, started.plusMillis(500), fromParticipantId = player, teamId = teams[0]))
        assertEquals("HIDDEN", read("$match", token)["phase"]["kind"].asText())
        jdbc.update("UPDATE events SET deleted_at = CURRENT_TIMESTAMP WHERE id = ?", pull)
        assertEquals("ROSTER", read("$match", token)["phase"]["kind"].asText())
        val replacement = issue("EXACT_INFOGRAPHICS")
        read("$match", token, 401)
        read("$match", replacement)
        jdbc.update("UPDATE matches SET deleted_at = CURRENT_TIMESTAMP WHERE id = ?", match)
        read("$match", replacement, 404)
        assertTrue(read("auto", auto)["snapshot"].isNull)
    }

}
