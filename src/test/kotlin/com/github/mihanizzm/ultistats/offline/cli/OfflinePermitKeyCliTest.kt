package com.github.mihanizzm.ultistats.offline.cli

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.github.mihanizzm.ultistats.auth.repository.AuthStore
import com.github.mihanizzm.ultistats.offline.key.OfflinePermitKeyCode
import com.github.mihanizzm.ultistats.offline.key.OfflinePermitKeyException
import com.github.mihanizzm.ultistats.offline.key.OfflinePermitKeyService
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import org.springframework.transaction.support.TransactionTemplate
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.HexFormat
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class OfflinePermitKeyCliTest {
    @TempDir lateinit var directory: Path
    private val id = UUID.fromString("12345678-9abc-4def-8123-456789abcdef")
    private val keyId = UUID.fromString("12345678-9abc-4def-8123-456789abcdea")
    private val now = Instant.parse("2026-12-20T09:00:00Z")

    private fun status(installationId: UUID = id) =
        listOf("offline-permit-key", "status", "--installation-id=$installationId")

    private fun install(installationId: UUID = id, generation: String = "0", key: UUID = keyId, publicFile: Path = directory.resolve("public.der")) =
        listOf("offline-permit-key", "install-or-rotate", "--installation-id=$installationId", "--expected-generation=$generation",
            "--key-id=$key", "--public-spki-file=$publicFile", "--not-before=$now", "--not-after=${now.plusSeconds(86400)}")

    private fun revoke(installationId: UUID, generation: String, key: UUID) =
        listOf("offline-permit-key", "revoke", "--installation-id=$installationId", "--expected-generation=$generation", "--key-id=$key")

    @Test
    fun `strict parser rejects unknown and duplicate options and malformed canonical fields before startup`() {
        assertEquals(id, assertIs<OfflinePermitKeyCommand.Status>(OfflinePermitKeyCli.parse(status())).installationId)
        val command = assertIs<OfflinePermitKeyCommand.InstallOrRotate>(OfflinePermitKeyCli.parse(install()))
        assertEquals(keyId, command.keyId)
        assertEquals(0L, command.expectedGeneration)
        assertEquals(now, command.notBefore)
        assertEquals(directory.resolve("public.der"), command.publicSpkiFile)
        assertEquals(1L, assertIs<OfflinePermitKeyCommand.Revoke>(OfflinePermitKeyCli.parse(revoke(id, "1", keyId))).expectedGeneration)

        val invalid = listOf(
            emptyList(), listOf("offline-permit-key"), listOf("offline-permit-key", "generate"),
            status() + "--installation-id=$id", status() + "--secret=sentinel", status() + "--private-key-file=/private/sentinel",
            status() + "--spring.datasource.url=jdbc:bad", status().dropLast(1),
            status().replaceLast("--installation-id=${id.toString().uppercase()}"),
            install().filterNot { it.startsWith("--public-spki-file=") },
            install().replaceLast("--not-after=not-an-instant"),
            install() + "--public-spki-file=duplicate", revoke(id, "1", keyId) + "--public-spki-file=unexpected",
        ) + listOf("-1", "+1", "01", "1.0", "9007199254740992", "999999999999999999999").map { install(generation = it) }
        invalid.forEach { args ->
            assertEquals(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_INVALID,
                assertFailsWith<OfflinePermitKeyException> { OfflinePermitKeyCli.parse(args) }.code)
        }
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val result = OfflinePermitKeyEntrypoint.run(status() + "--password=sentinel", PrintStream(out), PrintStream(err))
        assertEquals(2, result)
        assertEquals("", out.toString())
        assertEquals("OFFLINE_PERMIT_KEY_INVALID", err.toString().trim())
        assertFalse(err.toString().contains("sentinel"))
    }

    @Test
    fun `real service CLI returns only public compact metadata and refuses stale generation`() {
        val ds = DriverManagerDataSource("jdbc:h2:mem:offline_cli_${UUID.randomUUID()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "")
        ResourceDatabasePopulator(ClassPathResource("db/migration/V11__accounts_and_sessions.sql"),
            ClassPathResource("db/migration/V36__offline_permit_keys.sql")).execute(ds)
        val jdbc = JdbcTemplate(ds)
        val tx = TransactionTemplate(DataSourceTransactionManager(ds))
        val auth = AuthStore(jdbc, tx)
        val installationId = auth.installationId()
        val privateFile = directory.resolve("synthetic-private.pkcs8")
        val publicFile = directory.resolve("public.der")
        val mapper = jacksonObjectMapper().findAndRegisterModules()
        val cli = OfflinePermitKeyCli(OfflinePermitKeyService(jdbc, tx, auth, Clock.fixed(now, ZoneOffset.UTC), mapper, true, privateFile.toString()), mapper)
        val empty = mapper.readTree(cli.execute(OfflinePermitKeyCli.parse(status(installationId))))
        assertEquals("UNPROVISIONED", empty["status"].asText())
        assertTrue(empty["activeKeyId"].isNull)

        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        Files.write(privateFile, pair.private.encoded)
        Files.write(publicFile, ByteArray(513))
        assertEquals(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_INVALID,
            assertFailsWith<OfflinePermitKeyException> { cli.execute(OfflinePermitKeyCli.parse(install(installationId, publicFile = publicFile))) }.code)
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM offline_permit_keys", Long::class.java))
        Files.write(publicFile, pair.public.encoded)
        val receipt = cli.execute(OfflinePermitKeyCli.parse(install(installationId, publicFile = publicFile)))
        assertFalse(receipt.contains('\n'))
        assertFalse(receipt.contains(privateFile.toString()))
        assertFalse(receipt.contains(publicFile.toString()))
        val metadata = mapper.readTree(receipt)
        assertEquals("READY", metadata["status"].asText())
        assertEquals(1L, metadata["generation"].asLong())
        val verifier = metadata["verificationKeys"].single()
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(pair.public.encoded)), verifier["publicKeySHA256"].asText())
        assertEquals(setOf("kty", "crv", "x", "y"), verifier["publicJwk"].fieldNames().asSequence().toSet())
        assertEquals(receipt, cli.execute(OfflinePermitKeyCli.parse(status(installationId))))
        assertEquals(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_CONFLICT, assertFailsWith<OfflinePermitKeyException> {
            cli.execute(OfflinePermitKeyCli.parse(install(installationId, publicFile = publicFile)))
        }.code)
        Files.delete(privateFile)
        val missing = mapper.readTree(cli.execute(OfflinePermitKeyCli.parse(status(installationId))))
        assertEquals("UNAVAILABLE", missing["status"].asText())
        assertEquals(metadata["verificationKeys"], missing["verificationKeys"])
        val revoked = mapper.readTree(cli.execute(OfflinePermitKeyCli.parse(revoke(installationId, "1", keyId))))
        assertEquals(2L, revoked["generation"].asLong())
        assertTrue(revoked["activeKeyId"].isNull)
        assertTrue(revoked["verificationKeys"].single()["revoked"].asBoolean())
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM auth_accounts", Long::class.java))
    }

    private fun List<String>.replaceLast(value: String) = dropLast(1) + value
}
