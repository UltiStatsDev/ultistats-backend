package com.github.mihanizzm.ultistats.auth.ingress

import com.fasterxml.jackson.databind.ObjectMapper
import com.github.mihanizzm.ultistats.offline.key.OfflinePermitKeyService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "app.auth.ingress.loopback-mode=true",
    "app.auth.ingress.public-origin=http://localhost:8080",
    "app.auth.ingress.secure-origin=http://localhost:8080",
    "app.offline-preparation.app-manifest-id=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
    "spring.datasource.url=jdbc:h2:mem:offline-metadata-disabled-http;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
])
@ActiveProfiles("point-lineup-h2")
@DirtiesContext
class OfflinePreparationDisabledMetadataHttpTest {
    @LocalServerPort private var port: Int = 0
    @Autowired private lateinit var mapper: ObjectMapper
    @Autowired private lateinit var keys: OfflinePermitKeyService
    @Autowired private lateinit var clock: Clock

    @AfterEach
    fun removeSyntheticFile() { Files.deleteIfExists(keyFile) }

    @Test
    fun `explicit loopback may read disabled metadata and retained verifiers without fabricated manifest or engine`() {
        val client = HttpClient.newHttpClient()
        fun read(path: String) = client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).GET().build(), HttpResponse.BodyHandlers.ofString()).let {
            assertEquals(200, it.statusCode())
            assertEquals("no-store", it.headers().firstValue("Cache-Control").orElse(null))
            assertTrue(it.headers().allValues("Set-Cookie").isEmpty())
            mapper.readTree(it.body())
        }
        val base = read("/api/v1/installation")
        assertEquals("LOOPBACK", base["entryMode"].asText())
        val installationId = UUID.fromString(base["installationId"].asText())
        val path = "/api/v1/installation/offline-preparation-v1"
        val disabled = read(path)
        assertEquals("DISABLED", disabled["status"].asText())
        assertEquals(0L, disabled["generation"].asLong())
        assertTrue(disabled["appManifestId"].isNull)
        assertTrue(disabled["engineVersion"].isNull)
        assertFalse(disabled["metadataReady"].asBoolean())
        assertEquals("http://localhost:8080", disabled["secureOrigin"].asText())
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        Files.write(keyFile, pair.private.encoded)
        val keyId = UUID.randomUUID()
        val now = clock.instant().truncatedTo(ChronoUnit.SECONDS).minusSeconds(1)
        keys.installOrRotate(installationId, 0, keyId, pair.public.encoded, now, now.plusSeconds(3600))
        Files.delete(keyFile)
        val retained = read(path)
        assertEquals("DISABLED", retained["status"].asText())
        assertEquals(keyId.toString(), retained["activeKeyId"].asText())
        assertEquals(keyId.toString(), retained["verificationKeys"].single()["keyId"].asText())
        assertFalse(retained["metadataReady"].asBoolean())
        assertEquals(base, read("/api/v1/installation"))
    }

    companion object {
        private val keyFile = Files.createTempDirectory("offline-metadata-disabled-").apply { toFile().deleteOnExit() }.resolve("synthetic.pkcs8")
        @JvmStatic @DynamicPropertySource
        fun config(registry: DynamicPropertyRegistry) {
            registry.add("app.offline-permit.key-file") { keyFile.toString() }
        }
    }
}
