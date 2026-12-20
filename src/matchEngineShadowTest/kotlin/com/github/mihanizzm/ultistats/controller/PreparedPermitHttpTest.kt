package com.github.mihanizzm.ultistats.controller

import com.fasterxml.jackson.databind.ObjectMapper
import com.github.mihanizzm.ultistats.auth.model.AuthLoginResult
import com.github.mihanizzm.ultistats.auth.model.AuthRole
import com.github.mihanizzm.ultistats.auth.model.CreateAccountRequest
import com.github.mihanizzm.ultistats.auth.service.AuthService
import com.github.mihanizzm.ultistats.dto.request.PutPointResultRequest
import com.github.mihanizzm.ultistats.model.events.PointTimeline
import com.github.mihanizzm.ultistats.model.Match
import com.github.mihanizzm.ultistats.model.Team
import com.github.mihanizzm.ultistats.offline.PreparedCanonicalJson
import com.github.mihanizzm.ultistats.offline.key.OfflinePermitKeyService
import com.github.mihanizzm.ultistats.service.PreparedActionKind
import com.github.mihanizzm.ultistats.service.PreparedDeliverySupport
import com.github.mihanizzm.ultistats.service.MatchService
import com.github.mihanizzm.ultistats.service.EventService
import com.github.mihanizzm.ultistats.service.PointLineupClient
import com.github.mihanizzm.ultistats.service.result.MatchCommandResult
import com.github.mihanizzm.ultistats.service.TeamService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestPropertySource
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "app.auth.ingress.loopback-mode=false", "app.auth.ingress.private-port=0",
    "app.auth.ingress.public-origin=http://guest.example.test", "app.auth.ingress.secure-origin=https://staff.example.test",
    "app.offline-preparation.enabled=true", "app.offline-preparation.app-manifest-id=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    "ultistats.match.engine.authoritative.enabled=true", "ultistats.point-lineups.write-enabled=true",
    "ultistats.point-substitutions.write-enabled=true", "ultistats.point-incoming-reserves.write-enabled=true",
    "ultistats.point-results.write-enabled=true", "ultistats.announcements.write-enabled=true", "ultistats.possession-change.write-enabled=true",
    "spring.datasource.url=jdbc:h2:mem:offline-permit-http;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
])
@ActiveProfiles("point-lineup-h2")
@Import(PreparedPermitHttpTest.SyntheticDelivery::class)
@DirtiesContext
open class PreparedPermitHttpTest {
    @TestConfiguration
    class SyntheticDelivery {
        @Bean internal fun preparedDeliverySupport() = PreparedDeliverySupport { PreparedActionKind.entries.toSet() }
        @Primary @Bean fun preparedFixtureClock() = FixtureClock()
    }

    class FixtureClock : Clock() {
        var now: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        override fun instant() = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = fixed(now, zone)
    }

    @LocalServerPort private var publicPort = 0
    @Autowired private lateinit var context: ServletWebServerApplicationContext
    @Autowired private lateinit var mapper: ObjectMapper
    @Autowired private lateinit var keys: OfflinePermitKeyService
    @Autowired private lateinit var auth: AuthService
    @Autowired private lateinit var clock: FixtureClock
    @Autowired private lateinit var environment: ConfigurableEnvironment
    @Autowired private lateinit var events: EventService
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var matches: MatchService
    @Autowired private lateinit var teams: TeamService
    private val securePort get() = (context.webServer as TomcatWebServer).tomcat.service.findConnectors().single { it.localPort != publicPort }.localPort
    private val client = HttpClient.newHttpClient()

    @Test
    fun `signed exact preparation replay is owner private and reprepare explicitly acknowledges independent prior grant`() {
        val matchId = UUID.randomUUID()
        val sides = List(2) { Team(UUID.randomUUID(), "Permit side $it") }
        sides.forEach(teams::create)
        matches.create(Match(matchId, sides.map(Team::id)))
        val path = "/api/v1/matches/$matchId/offline-preparations"
        auth.ownerBootstrap("permit-owner", "Permit owner", "initial-fixture-password")
        val first = auth.login("permit-owner", "initial-fixture-password", null)
        val owner = auth.changePassword(auth.principal(first.credential), "initial-fixture-password", "changed-fixture-password")
        val account = auth.createAccount(auth.principal(owner.credential), CreateAccountRequest("permit-organizer", "Permit organizer", AuthRole.ORGANIZER))
        val temporary = auth.login("permit-organizer", account.temporaryPassword, null)
        val other = auth.changePassword(auth.principal(temporary.credential), account.temporaryPassword, "changed-organizer-password")
        val docsReply = client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$securePort/v3/api-docs"))
            .header("Cookie", "__Host-ULTISTATS_SESSION=${owner.credential}").GET().build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, docsReply.statusCode())
        val docs = mapper.readTree(docsReply.body())
        val prepareRoute = docs["paths"]["/api/v1/matches/{matchId}/offline-preparations"]["post"]
        assertEquals("#/components/schemas/PreparedPermitRequest", prepareRoute["requestBody"]["content"]["application/json"]["schema"]["\$ref"].asText())
        assertTrue(prepareRoute["responses"].has("201") && prepareRoute["responses"].has("200") && prepareRoute["responses"].has("503"))
        val schemas = docs["components"]["schemas"]
        assertEquals(setOf("grant", "proof", "snapshotBytes", "serverNow"), schemas["PreparedPermitReceipt"]["properties"].fieldNames().asSequence().toSet())
        assertTrue(schemas["PreparedPermitProblemDetail"]["properties"].has("latestPreparationId"))
        val requestId = UUID.randomUUID(); val profileId = UUID.randomUUID()
        val request = mapOf("requestId" to requestId, "engineVersion" to "0.6.0", "protocolVersion" to 1,
            "browserProfileId" to profileId, "appManifestId" to "a".repeat(64), "pointLineupCapability" to 4)
        val frozen = mapper.writeValueAsBytes(request)
        assertEquals(403, send(publicPort, path, frozen, owner).statusCode())
        assertEquals(401, send(securePort, path, frozen, null).statusCode())
        assertEquals(403, send(securePort, path, frozen, owner, csrf = false).statusCode())
        assertEquals("PREPARED_REQUEST_INVALID", response(send(securePort, path,
            mapper.writeValueAsBytes(request + ("extra" to true)), owner), 400)["code"].asText())
        assertEquals(400, send(securePort, path, frozen + "{}".toByteArray(), owner).statusCode())
        assertEquals(400, send(securePort, path, ("{\"requestId\":\"$requestId\"," + frozen.toString(Charsets.UTF_8).drop(1)).toByteArray(), owner).statusCode())
        assertEquals("OFFLINE_PERMIT_KEY_UNAVAILABLE", response(send(securePort, path, frozen, owner), 503)["code"].asText())
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        Files.write(keyFile, pair.private.encoded)
        val now = clock.instant().truncatedTo(ChronoUnit.SECONDS)
        keys.installOrRotate(auth.installationId(), 0, UUID.randomUUID(), pair.public.encoded, now.minusSeconds(1), now.plusSeconds(172800))
        val initialReply = send(securePort, path, frozen, owner)
        val accepted = response(initialReply, 201)
        System.getenv("TEST_PREPARED_PERMIT_FIXTURE_FILE")?.let { output ->
            Files.write(Path.of(output), mapper.writeValueAsBytes(mapOf("receipt" to accepted,
                "verificationKeys" to keys.metadata(auth.installationId()).verificationKeys)))
        }
        val grant = accepted["grant"]
        val payload = keys.verify(auth.installationId(), accepted["proof"]["compactJws"].asText()).payload
        assertEquals(grant, PreparedCanonicalJson.parse(payload))
        assertEquals(owner.context.account!!.id.toString(), grant["ownerAccountId"].asText())
        assertEquals(owner.context.sessionId.toString(), grant["expectedSessionId"].asText())
        assertEquals("https://staff.example.test", grant["secureOrigin"].asText())
        assertEquals(86400, java.time.Duration.between(Instant.parse(grant["issuedAt"].asText()), Instant.parse(grant["expiresAt"].asText())).seconds)
        assertEquals(PreparedActionKind.entries.map { it.name }, grant["allowed"].map { it.asText() })
        val snapshot = Base64.getUrlDecoder().decode(accepted["snapshotBytes"].asText())
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(snapshot)), grant["snapshotDigest"].asText())
        val snapshotTree = PreparedCanonicalJson.parse(snapshot)
        assertEquals("PLANNED", snapshotTree["position"]["status"].asText())
        val persisted = jdbc.queryForMap("SELECT * FROM offline_preparations WHERE preparation_id=?", UUID.fromString(grant["preparationId"].asText()))
        assertEquals(0L, (persisted["head_ordinal"] as Number).toLong())
        assertEquals(null, persisted["head_command_id"])
        assertEquals(persisted["initial_basis_json"], persisted["head_basis_json"])
        val storedBasis = mapper.readTree(persisted["initial_basis_json"] as String)
        assertEquals(snapshotTree["position"], storedBasis["position"])
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(frozen)), persisted["request_sha256"])
        assertEquals(owner.context.sessionId, persisted["delivery_session_id"])
        val exactReplay = send(securePort, path, frozen, owner, engineHeader = null)
        assertEquals(accepted, response(exactReplay, 200))
        assertEquals(initialReply.body(), exactReplay.body())
        assertEquals("PREPARED_REQUEST_CONFLICT", response(send(securePort, path, byteArrayOf(32) + frozen, owner), 409)["code"].asText())
        val anotherMatch = UUID.randomUUID()
        matches.create(Match(anotherMatch, sides.map(Team::id)))
        val anotherPath = "/api/v1/matches/$anotherMatch/offline-preparations"
        assertEquals("PREPARED_REQUEST_CONFLICT", response(send(securePort, anotherPath, frozen, owner), 409)["code"].asText())
        environment.propertySources.addFirst(MapPropertySource("synthetic-capture-window", mapOf("app.offline-preparation.capture-hours" to "168")))
        try {
            assertEquals("OFFLINE_PERMIT_KEY_UNAVAILABLE", response(send(securePort, anotherPath,
                mapper.writeValueAsBytes(request + ("requestId" to UUID.randomUUID())), owner), 503)["code"].asText())
            environment.propertySources.replace("synthetic-capture-window", MapPropertySource("synthetic-capture-window", mapOf("app.offline-preparation.capture-hours" to "0")))
            assertEquals("PREPARED_DELIVERY_UNAVAILABLE", response(send(securePort, anotherPath,
                mapper.writeValueAsBytes(request + ("requestId" to UUID.randomUUID())), owner), 503)["code"].asText())
        } finally { environment.propertySources.remove("synthetic-capture-window") }
        jdbc.update("UPDATE matches SET event_log_revision=? WHERE id=?", 9007199254740992L, anotherMatch)
        assertEquals("PREPARED_COUNTER_UNSUPPORTED", response(send(securePort, anotherPath,
            mapper.writeValueAsBytes(request + ("requestId" to UUID.randomUUID())), owner), 409)["code"].asText())
        val newProfile = UUID.randomUUID()
        val fresh = request + ("requestId" to UUID.randomUUID()) + ("browserProfileId" to newProfile)
        val prior = response(send(securePort, path, mapper.writeValueAsBytes(fresh), owner), 409)
        assertEquals("PREPARED_PREVIOUS_PREPARATION_CONFLICT", prior["code"].asText())
        assertEquals(grant["preparationId"], prior["latestPreparationId"])
        val mismatch = response(send(securePort, path, mapper.writeValueAsBytes(fresh +
            ("acknowledgedPreviousPreparationId" to UUID.randomUUID())), owner), 409)
        assertEquals(grant["preparationId"], mismatch["latestPreparationId"])
        assertIs<MatchCommandResult.Success<*>>(matches.startMatch(matchId, now, PointLineupClient.POINT_RESULTS, "0.6.0", sides.first().id))
        val second = response(send(securePort, path, mapper.writeValueAsBytes(fresh + ("acknowledgedPreviousPreparationId" to grant["preparationId"].asText())), owner), 201)
        assertNotEquals(grant["preparationId"], second["grant"]["preparationId"])
        assertEquals(newProfile.toString(), second["grant"]["browserProfileId"].asText())
        assertEquals("IN_PROGRESS", PreparedCanonicalJson.parse(Base64.getUrlDecoder().decode(second["snapshotBytes"].asText()))["position"]["status"].asText())
        val failureId = UUID.randomUUID()
        val next = request + ("requestId" to failureId) + ("acknowledgedPreviousPreparationId" to second["grant"]["preparationId"].asText())
        jdbc.execute("ALTER TABLE offline_preparations ADD CONSTRAINT force_prepared_rollback CHECK (request_id <> '$failureId')")
        try {
            assertEquals(500, send(securePort, path, mapper.writeValueAsBytes(next), owner).statusCode())
            assertEquals(2L, jdbc.queryForObject("SELECT COUNT(*) FROM offline_preparations", Long::class.java))
        } finally { jdbc.execute("ALTER TABLE offline_preparations DROP CONSTRAINT force_prepared_rollback") }
        val isolated = response(send(securePort, path, frozen, other), 201)
        assertEquals(other.context.account!!.id.toString(), isolated["grant"]["ownerAccountId"].asText())
        assertEquals(3L, jdbc.queryForObject("SELECT COUNT(*) FROM offline_preparations", Long::class.java))
        Files.delete(keyFile)
        assertEquals(accepted, response(send(securePort, path, frozen, owner, engineHeader = null), 200))
        val current = request + ("requestId" to UUID.randomUUID()) + ("acknowledgedPreviousPreparationId" to second["grant"]["preparationId"].asText())
        assertEquals("OFFLINE_PERMIT_KEY_UNAVAILABLE", response(send(securePort, path, mapper.writeValueAsBytes(current), owner), 503)["code"].asText())
        assertEquals(3L, jdbc.queryForObject("SELECT COUNT(*) FROM offline_preparations", Long::class.java))
        assertIs<MatchCommandResult.Success<*>>(events.putPointResult(matchId, PointTimeline.pointId(matchId, null),
            PutPointResultRequest(UUID.randomUUID(), sides.first().id, 0, 0), PointLineupClient.POINT_RESULTS, "0.6.0", now))
        assertIs<MatchCommandResult.Success<*>>(matches.endMatch(matchId, now.plusSeconds(1), PointLineupClient.POINT_RESULTS, "0.6.0"))
        assertEquals("PREPARED_SCOPE_MISMATCH", response(send(securePort, path, mapper.writeValueAsBytes(current), owner), 409)["code"].asText())
        clock.now = now.plusSeconds(90000)
        val returnedOwner = auth.login("permit-owner", "changed-fixture-password", null)
        assertNotEquals(owner.context.sessionId, returnedOwner.context.sessionId)
        environment.propertySources.addFirst(MapPropertySource("synthetic-preparation-disabled", mapOf("app.offline-preparation.enabled" to "false")))
        assertTrue(clock.instant().isAfter(Instant.parse(grant["expiresAt"].asText())))
        assertEquals(accepted, response(send(securePort, path, frozen, returnedOwner, engineHeader = null), 200))
        assertEquals(3L, jdbc.queryForObject("SELECT COUNT(*) FROM offline_preparations", Long::class.java))
        assertFalse(grant.toString().contains(returnedOwner.credential))
    }

    private fun response(reply: HttpResponse<String>, status: Int) = mapper.readTree(reply.body()).also {
        assertEquals(status, reply.statusCode(), reply.body())
        assertEquals("no-store", reply.headers().firstValue("Cache-Control").orElse(null))
    }

    private fun send(port: Int, path: String, bytes: ByteArray, login: AuthLoginResult?, csrf: Boolean = true, engineHeader: String? = "0.6.0"): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            .header("Content-Type", "application/json").header("X-UltiStats-Point-Lineups", "4")
            .header("Origin", "https://staff.example.test")
        engineHeader?.let { request.header("X-UltiStats-Match-Engine-Version", it) }
        if (login != null) {
            val identity = login.context
            val cookie = "__Host-ULTISTATS_SESSION=${login.credential}"
            request.header("X-UltiStats-Installation-Id", identity.installationId.toString())
                .header("X-UltiStats-Account-Id", identity.account!!.id.toString()).header("X-UltiStats-Session-Id", identity.sessionId.toString())
            if (csrf && port != publicPort) {
                val token = client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/v1/auth/csrf"))
                    .header("Cookie", cookie).GET().build(), HttpResponse.BodyHandlers.ofString())
                request.header("X-CSRF-TOKEN", mapper.readTree(token.body())["token"].asText())
                request.header("Cookie", "$cookie; ${token.headers().firstValue("Set-Cookie").orElseThrow().substringBefore(';')}")
            } else request.header("Cookie", cookie)
        }
        return client.send(request.POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(), HttpResponse.BodyHandlers.ofString())
    }

    @AfterEach fun cleanup() { Files.deleteIfExists(keyFile) }
    companion object {
        private val keyFile = Files.createTempDirectory("prepared-permit-http").resolve("synthetic.pkcs8")
        @JvmStatic @DynamicPropertySource fun keyPath(registry: DynamicPropertyRegistry) {
            registry.add("app.offline-permit.key-file") { keyFile.toString() }
        }
    }
}

@ActiveProfiles("postgres-list", inheritProfiles = false)
@TestPropertySource(properties = ["spring.datasource.url=\${TEST_POSTGRES_URL}", "spring.datasource.driver-class-name=org.postgresql.Driver"])
@EnabledIfEnvironmentVariable(named = "TEST_POSTGRES_URL", matches = ".+")
class PreparedPermitPostgresTest : PreparedPermitHttpTest() {
    @Autowired private lateinit var actualJdbc: JdbcTemplate
    @BeforeEach fun verifyMigration() {
        assertEquals("PostgreSQL", actualJdbc.dataSource!!.connection.use { it.metaData.databaseProductName })
        assertEquals("39", actualJdbc.queryForObject("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank DESC LIMIT 1", String::class.java))
    }
}
