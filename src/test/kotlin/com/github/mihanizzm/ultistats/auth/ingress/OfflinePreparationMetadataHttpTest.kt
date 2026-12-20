package com.github.mihanizzm.ultistats.auth.ingress

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.mihanizzm.ultistats.offline.key.OfflinePermitKeyService
import com.github.mihanizzm.ultistats.auth.service.AuthService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.HexFormat
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "app.auth.ingress.loopback-mode=false",
    "app.auth.ingress.private-port=0",
    "app.auth.ingress.public-origin=http://guest.example.test",
    "app.auth.ingress.secure-origin=https://staff.example.test",
    "app.offline-preparation.enabled=true",
    "app.offline-preparation.app-manifest-id=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    "spring.datasource.url=jdbc:h2:mem:offline-metadata-http;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
])
@ActiveProfiles("point-lineup-h2")
@DirtiesContext
open class OfflinePreparationMetadataHttpTest {
    @LocalServerPort private var publicPort: Int = 0
    @Autowired private lateinit var context: ServletWebServerApplicationContext
    @Autowired private lateinit var mapper: ObjectMapper
    @Autowired private lateinit var keys: OfflinePermitKeyService
    @Autowired private lateinit var auth: AuthService
    @Autowired private lateinit var clock: Clock
    @Autowired private lateinit var jdbc: JdbcTemplate

    protected open val expectedEngineVersion: String? = null
    private val path = "/api/v1/installation/offline-preparation-v1"
    private val client = HttpClient.newHttpClient()
    private val standardFields = setOf("contractVersion", "installationId", "entryMode", "publicOrigin", "secureOrigin")

    @AfterEach
    fun removeSyntheticFile() { Files.deleteIfExists(keyFile) }

    private fun get(port: Int, path: String, headers: Map<String, String> = emptyMap(), method: String = "GET"): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            .method(method, HttpRequest.BodyPublishers.noBody())
        headers.forEach { (name, value) -> request.header(name, value) }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun body(reply: HttpResponse<String>, status: Int = 200): JsonNode {
        assertEquals(status, reply.statusCode(), reply.body())
        assertEquals("no-store", reply.headers().firstValue("Cache-Control").orElse(null))
        return mapper.readTree(reply.body())
    }

    private fun pair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    @Test
    fun `trusted metadata preserves old installation shape rejects spoof and retains actual public pin after signer loss`() {
        val connectors = (context.webServer as TomcatWebServer).tomcat.service.findConnectors()
        val securePort = connectors.single { it.localPort != publicPort }.localPort
        val spoof = mapOf("X-Forwarded-Proto" to "https", "X-Forwarded-Port" to securePort.toString(),
            "Forwarded" to "for=127.0.0.1;proto=https;host=staff.example.test",
            "Origin" to "https://staff.example.test", "Authorization" to "Bearer forged")
        val base = body(get(publicPort, "/api/v1/installation", spoof))
        assertEquals(standardFields, base.fieldNames().asSequence().toSet())
        assertEquals("ANONYMOUS", base["entryMode"].asText())
        val installationId = UUID.fromString(base["installationId"].asText())
        val secureBase = body(get(securePort, "/api/v1/installation"))
        assertEquals(standardFields, secureBase.fieldNames().asSequence().toSet())
        assertEquals("SECURE", secureBase["entryMode"].asText())
        assertEquals("PUBLIC_TRANSPORT_READ_ONLY", body(get(publicPort, path, spoof), 403)["code"].asText())
        val deniedHead = get(publicPort, path, spoof, "HEAD")
        assertEquals(403, deniedHead.statusCode())
        assertEquals("no-store", deniedHead.headers().firstValue("Cache-Control").orElse(null))
        assertEquals("CSRF_INVALID", body(get(securePort, path, mapOf("Origin" to "http://guest.example.test")), 403)["code"].asText())
        assertEquals(403, get(securePort, path, method = "POST").statusCode())

        val empty = body(get(securePort, path))
        assertEquals(installationId.toString(), empty["installationId"].asText())
        assertEquals("https://staff.example.test", empty["secureOrigin"].asText())
        assertEquals("UNPROVISIONED", empty["status"].asText())
        assertEquals(0L, empty["generation"].asLong())
        assertTrue(empty["activeKeyId"].isNull)
        assertEquals(0, empty["verificationKeys"].size())
        assertEquals("a".repeat(64), empty["appManifestId"].asText())
        assertEquals(expectedEngineVersion, empty["engineVersion"].takeUnless { it.isNull }?.asText())
        assertEquals(1, empty["protocolVersion"].asInt())
        assertFalse(empty["metadataReady"].asBoolean())
        val head = get(securePort, path, method = "HEAD")
        assertEquals(200, head.statusCode())
        assertEquals("no-store", head.headers().firstValue("Cache-Control").orElse(null))

        val now = clock.instant().truncatedTo(ChronoUnit.SECONDS).minusSeconds(1)
        val first = pair()
        val firstId = UUID.randomUUID()
        Files.write(keyFile, first.private.encoded)
        keys.installOrRotate(installationId, 0, firstId, first.public.encoded, now, now.plusSeconds(3600))
        val readyReply = get(securePort, path)
        assertTrue(readyReply.headers().allValues("Set-Cookie").isEmpty())
        val ready = body(readyReply)
        assertEquals("READY", ready["status"].asText())
        assertEquals(firstId.toString(), ready["activeKeyId"].asText())
        assertEquals(1L, ready["generation"].asLong())
        assertFalse(ready["metadataReady"].asBoolean()) // Current 0.5.3 and disabled Engine are both interim.
        val verifier = ready["verificationKeys"].single()
        assertEquals(firstId.toString(), verifier["keyId"].asText())
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(first.public.encoded)), verifier["publicKeySHA256"].asText())
        assertEquals(setOf("kty", "crv", "x", "y"), verifier["publicJwk"].fieldNames().asSequence().toSet())
        val second = pair()
        val secondId = UUID.randomUUID()
        Files.write(keyFile, second.private.encoded)
        keys.installOrRotate(installationId, 1, secondId, second.public.encoded, now, now.plusSeconds(3600))
        keys.revoke(installationId, 2, firstId)
        Files.delete(keyFile)
        val lost = body(get(securePort, path))
        assertEquals("UNAVAILABLE", lost["status"].asText())
        assertEquals(3L, lost["generation"].asLong())
        assertEquals(secondId.toString(), lost["activeKeyId"].asText())
        assertEquals(2, lost["verificationKeys"].size())
        assertTrue(lost["verificationKeys"].single { it["keyId"].asText() == firstId.toString() }["revoked"].asBoolean())
        assertFalse(lost["verificationKeys"].single { it["keyId"].asText() == secondId.toString() }["revoked"].asBoolean())
        assertFalse(lost["metadataReady"].asBoolean())
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM auth_accounts", Long::class.java))
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM auth_sessions", Long::class.java))
        assertEquals(secureBase, body(get(securePort, "/api/v1/installation")))

        // Existing docs authority only; the metadata endpoint above required no session.
        auth.ownerBootstrap("metadata-docs", "Synthetic docs owner", "initial-fixture-password")
        val initial = auth.login("metadata-docs", "initial-fixture-password", null)
        val login = auth.changePassword(auth.principal(initial.credential), "initial-fixture-password", "changed-fixture-password")
        val api = body(get(securePort, "/v3/api-docs", mapOf(
            "Cookie" to "__Host-ULTISTATS_SESSION=${login.credential}",
            "X-UltiStats-Installation-Id" to login.context.installationId.toString(),
            "X-UltiStats-Account-Id" to login.context.account!!.id.toString(),
            "X-UltiStats-Session-Id" to login.context.sessionId.toString(),
        )))
        val operation = api["paths"][path]["get"]
        assertEquals("#/components/schemas/OfflinePreparationMetadata",
            operation["responses"]["200"]["content"].elements().next()["schema"]["\$ref"].asText())
        assertTrue(operation.path("security").isMissingNode || operation.path("security").isEmpty)
        val schemas = api["components"]["schemas"]
        assertEquals(standardFields, schemas["InstallationInfo"]["properties"].fieldNames().asSequence().toSet())
        assertEquals(setOf("installationId", "secureOrigin", "status", "generation", "activeKeyId", "verificationKeys",
            "appManifestId", "engineVersion", "protocolVersion", "metadataReady"),
            schemas["OfflinePreparationMetadata"]["properties"].fieldNames().asSequence().toSet())
        assertEquals("[a-f0-9]{64}", schemas["OfflinePermitVerificationKey"]["properties"]["publicKeySHA256"]["pattern"].asText())
    }

    companion object {
        private val keyFile = Files.createTempDirectory("offline-metadata-test-").apply { toFile().deleteOnExit() }.resolve("synthetic.pkcs8")
        @JvmStatic @DynamicPropertySource
        fun config(registry: DynamicPropertyRegistry) {
            registry.add("app.offline-permit.key-file") { keyFile.toString() }
        }
    }
}
