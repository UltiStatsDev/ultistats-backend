package com.github.mihanizzm.ultistats.offline.key

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.github.mihanizzm.ultistats.auth.repository.AuthStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import org.bouncycastle.asn1.ASN1Encoding
import org.bouncycastle.asn1.DERBitString
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers
import java.security.interfaces.ECPrivateKey
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

open class OfflinePermitKeyServiceTest {
    @TempDir lateinit var directory: Path
    private val now = Instant.parse("2026-12-20T09:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val until = now.plusSeconds(86400)
    private val payload = """{"v":1,"purpose":"LOCAL_MATCH_CAPTURE"}""".toByteArray()

    private fun ec(curve: String = "secp256r1"): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec(curve)) }.generateKeyPair()

    private class Fixture(val jdbc: JdbcTemplate, val transactions: TransactionTemplate, val installation: UUID)
    protected open fun dataSource(): DriverManagerDataSource =
        DriverManagerDataSource("jdbc:h2:mem:key_${UUID.randomUUID()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "")

    private fun fixture(): Fixture {
        val ds = dataSource()
        ResourceDatabasePopulator(ClassPathResource("db/migration/V11__accounts_and_sessions.sql"),
            ClassPathResource("db/migration/V36__offline_permit_keys.sql")).execute(ds)
        val jdbc = JdbcTemplate(ds)
        return Fixture(jdbc, TransactionTemplate(DataSourceTransactionManager(ds)),
            jdbc.queryForObject("SELECT installation_id FROM auth_installation WHERE singleton=1", UUID::class.java)!!)
    }

    private fun service(f: Fixture, file: Path, enabled: Boolean = true, at: Clock = clock) =
        OfflinePermitKeyService(f.jdbc, f.transactions, AuthStore(f.jdbc, f.transactions), at, jacksonObjectMapper(), enabled, file.toString())

    private fun reject(code: OfflinePermitKeyCode, block: () -> Unit) =
        assertEquals(code, assertFailsWith<OfflinePermitKeyException>(block = block).code)

    @Test
    fun `default off and empty installation do not provision key material`() {
        val f = fixture()
        val path = directory.resolve("missing.pkcs8")
        val disabled = service(f, path, false)
        val enabled = service(f, path)
        assertEquals(OfflinePermitKeyStatus.DISABLED, disabled.metadata(f.installation).status)
        assertEquals(OfflinePermitKeyStatus.UNPROVISIONED, enabled.metadata(f.installation).status)
        reject(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_UNAVAILABLE) { disabled.sign(f.installation, payload, now, until) }
        reject(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_UNAVAILABLE) { enabled.sign(f.installation, payload, now, until) }
        assertFalse(Files.exists(path))
        assertEquals(0L, f.jdbc.queryForObject("SELECT COUNT(*) FROM offline_permit_keys", Long::class.java))
        assertEquals(0L, f.jdbc.queryForObject("SELECT COUNT(*) FROM auth_accounts", Long::class.java))
    }

    @Test
    fun `explicit pin restart missing signer rotation and revocation preserve public verifiers`() {
        val f = fixture()
        val path = directory.resolve("key.pkcs8")
        val first = ec()
        Files.write(path, first.private.encoded)
        val service = service(f, path)
        val kid1 = UUID.randomUUID()
        val installed = service.installOrRotate(f.installation, 0, kid1, first.public.encoded, now, until)
        assertEquals(1L, installed.generation)
        assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(first.public.encoded),
            f.jdbc.queryForObject("SELECT public_spki FROM offline_permit_keys WHERE key_id=?", String::class.java, kid1))
        assertEquals(kid1, installed.activeKeyId)
        assertEquals(OfflinePermitKeyStatus.READY, installed.status)
        val signed = service.sign(f.installation, payload, now, until)
        assertEquals(kid1, signed.keyId)
        assertEquals(64, Base64.getUrlDecoder().decode(signed.compactJws.substringAfterLast('.')).size)
        assertContentEquals(payload, service(f, path).verify(f.installation, signed.compactJws).payload)
        assertEquals(installed, service(f, path).metadata(f.installation))
        Files.delete(path)
        val missing = service(f, path).metadata(f.installation)
        assertEquals(OfflinePermitKeyStatus.UNAVAILABLE, missing.status)
        assertEquals(installed.verificationKeys, missing.verificationKeys)
        reject(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_UNAVAILABLE) { service.sign(f.installation, payload, now, until) }
        assertContentEquals(payload, service.verify(f.installation, signed.compactJws).payload)

        val second = ec()
        Files.write(path, second.private.encoded)
        assertEquals(OfflinePermitKeyStatus.UNAVAILABLE, service.metadata(f.installation).status)
        val kid2 = UUID.randomUUID()
        reject(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_CONFLICT) {
            service.installOrRotate(f.installation, 0, kid2, second.public.encoded, now, until)
        }
        val rotated = service.installOrRotate(f.installation, 1, kid2, second.public.encoded, now, until)
        assertEquals(2L, rotated.generation)
        assertEquals(kid2, rotated.activeKeyId)
        assertEquals(setOf(kid1, kid2), rotated.verificationKeys.map { it.keyId }.toSet())
        assertContentEquals(payload, service.verify(f.installation, signed.compactJws).payload)
        val next = service.sign(f.installation, payload, now, until)
        assertEquals(kid2, next.keyId)
        val revoked = service.revoke(f.installation, 2, kid1)
        assertEquals(3L, revoked.generation)
        assertTrue(revoked.verificationKeys.single { it.keyId == kid1 }.revoked)
        reject(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_INVALID) { service.verify(f.installation, signed.compactJws) }
        assertContentEquals(payload, service.verify(f.installation, next.compactJws).payload)
        assertEquals(null, service.revoke(f.installation, 3, kid2).activeKeyId)
        reject(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_UNAVAILABLE) { service.sign(f.installation, payload, now, until) }
        reject(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_CONFLICT) {
            service.installOrRotate(f.installation, 4, UUID.randomUUID(), second.public.encoded, now, until)
        }
        assertEquals(2L, f.jdbc.queryForObject("SELECT COUNT(*) FROM offline_permit_keys", Long::class.java))
    }

    @Test
    fun `wrong identity noncanonical malformed mismatch and wrong curve never pin a key`() {
        val f = fixture()
        val path = directory.resolve("key.pkcs8")
        val p256 = ec()
        val other = ec()
        val p384 = ec("secp384r1")
        val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val service = service(f, path)
        val id = UUID.randomUUID()
        Files.write(path, p256.private.encoded)
        reject(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_CONFLICT) {
            service.installOrRotate(UUID.randomUUID(), 0, id, p256.public.encoded, now, until)
        }
        for (invalid in listOf(other.public.encoded, p384.public.encoded, rsa.public.encoded, p256.public.encoded + byteArrayOf(0))) {
            assertFailsWith<OfflinePermitKeyException> { service.installOrRotate(f.installation, 0, id, invalid, now, until) }
        }
        for (invalid in listOf(p384.private.encoded, rsa.private.encoded, p256.private.encoded + byteArrayOf(0), ByteArray(4097))) {
            Files.write(path, invalid)
            reject(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_UNAVAILABLE) {
                service.installOrRotate(f.installation, 0, id, p256.public.encoded, now, until)
            }
        }
        assertEquals(0L, f.jdbc.queryForObject("SELECT COUNT(*) FROM offline_permit_keys", Long::class.java))
        assertEquals(0L, service.metadata(f.installation).generation)
    }

    @Test
    fun `concurrent provisioning compares generation under the keyring lock`() {
        val f = fixture()
        val pair = ec()
        val path = directory.resolve("key.pkcs8")
        Files.write(path, pair.private.encoded)
        val service = service(f, path)
        val gate = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val attempts = List(2) {
                pool.submit<Boolean> {
                    assertTrue(gate.await(5, TimeUnit.SECONDS))
                    try {
                        service.installOrRotate(f.installation, 0, UUID.randomUUID(), pair.public.encoded, now, until)
                        true
                    } catch (problem: OfflinePermitKeyException) {
                        assertEquals(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_CONFLICT, problem.code)
                        false
                    }
                }
            }
            gate.countDown()
            assertEquals(1, attempts.count { it.get(10, TimeUnit.SECONDS) })
            assertEquals(1L, service.metadata(f.installation).generation)
            assertEquals(1L, f.jdbc.queryForObject("SELECT COUNT(*) FROM offline_permit_keys", Long::class.java))
        } finally { pool.shutdownNow() }
    }

    @Test
    fun `strict compact framing and key bounds reject tamper without requiring signer for verification`() {
        val f = fixture()
        val pair = ec()
        val path = directory.resolve("key.pkcs8")
        Files.write(path, pair.private.encoded)
        val service = service(f, path)
        val id = UUID.randomUUID()
        service.installOrRotate(f.installation, 0, id, pair.public.encoded, now, until)
        reject(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_INVALID) { service.sign(f.installation, payload, now, until.plusSeconds(1)) }
        reject(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_INVALID) { service.sign(f.installation, payload, now.minusNanos(1), until) }
        val proof = service.sign(f.installation, payload, now, until)
        val (header, body, signature) = proof.compactJws.split('.')
        fun b64(value: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray())
        val typ = "ultistats-offline-permit+jwt"
        val headers = listOf(
            """{"alg":"none","kid":"$id","typ":"$typ"}""",
            """{"alg":"ES256","kid":"$id","typ":"wrong"}""",
            """{"alg":"ES256","kid":"$id","typ":"$typ","kid":"$id"}""",
            """{"alg":"ES256","kid":"$id","typ":"$typ","jku":"https://untrusted.invalid"}""",
            """{"alg":"ES256","kid":"$id","typ":"$typ"} {}""",
            """{"alg":"ES256","kid":"${id.toString().uppercase()}","typ":"$typ"}""",
            """{"alg":"ES256","kid":"${UUID.randomUUID()}","typ":"$typ"}""",
        )
        for (invalid in headers.map { "${b64(it)}.$body.$signature" } + listOf(
            "$header=.$body.$signature", "$header.${b64("{}") }.$signature", "$header.$body.$signature.extra",
            "$header.$body.${Base64.getUrlEncoder().withoutPadding().encodeToString(Base64.getUrlDecoder().decode(signature).also { it[0] = (it[0].toInt() xor 1).toByte() })}",
            "_w.$body.$signature",
            "$header.$body.${Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(63))}",
            "$header.$body.${Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(64))}",
        )) reject(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_INVALID) { service.verify(f.installation, invalid) }
        // Even a cryptographically valid signature cannot carry malformed/duplicate/trailing JSON.
        for (invalidClaims in listOf("""{"v":1,"v":2}""", """{"v":1} {}""", """[]""")) {
            reject(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_INVALID) {
                service.sign(f.installation, invalidClaims.toByteArray(), now, until)
            }
            val malformedInput = "$header.${b64(invalidClaims)}"
            val malformedSignature = Signature.getInstance("SHA256withECDSAinP1363Format").apply {
                initSign(pair.private)
                update(malformedInput.toByteArray(Charsets.US_ASCII))
            }.sign()
            val malformedJws = "$malformedInput.${Base64.getUrlEncoder().withoutPadding().encodeToString(malformedSignature)}"
            reject(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_INVALID) { service.verify(f.installation, malformedJws) }
        }
        reject(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_CONFLICT) { service.verify(UUID.randomUUID(), proof.compactJws) }
        Files.delete(path)
        assertContentEquals(payload, service.verify(f.installation, proof.compactJws).payload)
        reject(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_INVALID) {
            service(f, path, at = Clock.fixed(until, ZoneOffset.UTC)).verify(f.installation, proof.compactJws)
        }
    }

    @Test
    fun `native style PKCS8 embedded point can be staged explicitly while issuance disabled`() {
        val f = fixture()
        val pair = ec()
        val unrelated = ec()
        val path = directory.resolve("native-format.pkcs8")
        fun nativeEncoding(embedded: KeyPair): ByteArray {
            val publicPoint = SubjectPublicKeyInfo.getInstance(embedded.public.encoded).publicKeyData.bytes
            val inner = org.bouncycastle.asn1.sec.ECPrivateKey(256, (pair.private as ECPrivateKey).s,
                DERBitString(publicPoint), X9ObjectIdentifiers.prime256v1)
            return PrivateKeyInfo(AlgorithmIdentifier(X9ObjectIdentifiers.id_ecPublicKey, X9ObjectIdentifiers.prime256v1), inner)
                .getEncoded(ASN1Encoding.DER)
        }
        Files.write(path, nativeEncoding(unrelated))
        val disabled = service(f, path, false)
        val id = UUID.randomUUID()
        reject(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_UNAVAILABLE) {
            disabled.installOrRotate(f.installation, 0, id, pair.public.encoded, now, until)
        }
        assertEquals(0L, disabled.metadata(f.installation).generation)
        Files.write(path, nativeEncoding(pair))
        val explicit = disabled.installOrRotate(f.installation, 0, id, pair.public.encoded, now, until)
        assertEquals(OfflinePermitKeyStatus.DISABLED, explicit.status)
        assertEquals(id, explicit.activeKeyId)
        val publicJson = jacksonObjectMapper().valueToTree<com.fasterxml.jackson.databind.JsonNode>(explicit.verificationKeys.single().publicJwk)
        assertEquals(setOf("kty", "crv", "x", "y"), publicJson.fieldNames().asSequence().toSet())
        assertEquals(32, Base64.getUrlDecoder().decode(publicJson["x"].asText()).size)
        assertEquals(32, Base64.getUrlDecoder().decode(publicJson["y"].asText()).size)
        reject(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_UNAVAILABLE) { disabled.sign(f.installation, payload, now, until) }
        val enabled = service(f, path)
        assertEquals(OfflinePermitKeyStatus.READY, enabled.metadata(f.installation).status)
        val proof = enabled.sign(f.installation, payload, now, until)
        assertContentEquals(payload, disabled.verify(f.installation, proof.compactJws).payload)
        assertEquals(1L, enabled.metadata(f.installation).generation)
    }
}
