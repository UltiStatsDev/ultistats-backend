package com.github.mihanizzm.ultistats.offline.key

import com.fasterxml.jackson.databind.ObjectMapper
import com.github.mihanizzm.ultistats.auth.repository.AuthStore
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.util.HexFormat
import java.util.UUID

/**
 * Server-internal native operator and signing seam. No startup provisioning, HTTP auth or
 * issuance authority. A future prepared-match service must enforce the typed claims and ACL.
 */
@Service
class OfflinePermitKeyService(
    private val jdbc: JdbcTemplate,
    private val transactions: TransactionTemplate,
    private val auth: AuthStore,
    private val clock: Clock,
    mapper: ObjectMapper,
    @Value("\${app.offline-preparation.enabled:false}") private val enabled: Boolean,
    @Value("\${app.offline-permit.key-file:}") private val keyFile: String,
) {
    private val jws = OfflinePermitJws(mapper)

    private data class Ring(val generation: Long, val activeKeyId: UUID?)
    private class StoredKey(val verification: OfflinePermitVerificationKey, val publicKey: ECPublicKey) {
        fun validAt(time: Instant) = !verification.revoked && !time.isBefore(verification.notBefore) && time.isBefore(verification.notAfter)
    }

    /** Explicit operator call only, after independently provisioning a private PKCS#8 file. */
    fun installOrRotate(
        expectedInstallationId: UUID, expectedGeneration: Long, keyId: UUID,
        publicSpkiDer: ByteArray, notBefore: Instant, notAfter: Instant,
    ): OfflinePermitKeyMetadata = withRing(expectedInstallationId) { ring ->
        val generation = nextGeneration(ring, expectedGeneration)
        val now = clock.instant()
        // PostgreSQL TIMESTAMPTZ preserves microseconds. Never silently round a key validity boundary.
        if (notBefore.nano % 1000 != 0 || notAfter.nano % 1000 != 0 || notBefore.isAfter(now) || !notAfter.isAfter(now)) invalidKey()
        if (publicSpkiDer.size !in 1..OfflineEs256.PUBLIC_LIMIT) invalidKey()
        val publicKey = OfflineEs256.publicKey(publicSpkiDer.copyOf())
        val canonicalSpki = publicKey.encoded
        val fingerprint = fingerprint(canonicalSpki)
        if (jdbc.queryForObject(
                "SELECT COUNT(*) FROM offline_permit_keys WHERE installation_id=? AND (key_id=? OR fingerprint=?)",
                Long::class.java, expectedInstallationId, keyId, fingerprint,
            ) != 0L) conflictingKey()
        val key = StoredKey(
            OfflinePermitVerificationKey(keyId, OfflineEs256.publicJwk(publicKey), notBefore, notAfter, false, fingerprint),
            publicKey,
        )
        matchingPrivate(expectedInstallationId, key)
        jdbc.update("""INSERT INTO offline_permit_keys (installation_id,key_id,public_spki,fingerprint,not_before,not_after)
            VALUES (?,?,?,?,?,?)""", expectedInstallationId, keyId, OfflinePermitJws.encode(canonicalSpki), fingerprint,
            Timestamp.from(notBefore), Timestamp.from(notAfter))
        changeRing(expectedInstallationId, ring.generation, generation, keyId)
        val metadata = metadataLocked(expectedInstallationId, Ring(generation, keyId))
        if (enabled && metadata.status != OfflinePermitKeyStatus.READY) unavailableKey()
        metadata
    }

    /** Explicit revocation never promotes an older verifier to signing key. */
    fun revoke(expectedInstallationId: UUID, expectedGeneration: Long, keyId: UUID): OfflinePermitKeyMetadata =
        withRing(expectedInstallationId) { ring ->
            val generation = nextGeneration(ring, expectedGeneration)
            val changed = jdbc.update("UPDATE offline_permit_keys SET revoked_at=? WHERE installation_id=? AND key_id=? AND revoked_at IS NULL",
                Timestamp.from(clock.instant()), expectedInstallationId, keyId)
            if (changed != 1) conflictingKey()
            val active = ring.activeKeyId?.takeUnless { it == keyId }
            changeRing(expectedInstallationId, ring.generation, generation, active)
            metadataLocked(expectedInstallationId, Ring(generation, active))
        }

    /** Retained public metadata is available regardless of signer availability or enablement. */
    fun metadata(expectedInstallationId: UUID): OfflinePermitKeyMetadata =
        withRing(expectedInstallationId) { ring -> metadataLocked(expectedInstallationId, ring) }

    /** Caller supplies the server-produced canonical claims bytes and their exact temporal bounds. */
    fun sign(expectedInstallationId: UUID, canonicalClaimsBytes: ByteArray, issuedAt: Instant, expiresAt: Instant): OfflinePermitProof =
        withRing(expectedInstallationId) { ring ->
            if (!enabled) unavailableKey()
            val active = ring.activeKeyId ?: unavailableKey()
            val key = findKey(expectedInstallationId, active) ?: unavailableKey()
            val now = clock.instant()
            if (!key.validAt(now)) unavailableKey()
            if (!key.validAt(issuedAt) || issuedAt.isAfter(now) || !expiresAt.isAfter(now) ||
                !expiresAt.isAfter(issuedAt) || expiresAt.isAfter(key.verification.notAfter)) invalidKey()
            if (canonicalClaimsBytes.size !in 1..OfflinePermitJws.MAX_PAYLOAD_BYTES) invalidKey()
            val privateKey = matchingPrivate(expectedInstallationId, key)
            jws.sign(active, privateKey, canonicalClaimsBytes.copyOf())
        }

    /** Signature + public verifier policy only. The caller still validates all typed grant claims. */
    fun verify(expectedInstallationId: UUID, compactJws: String): VerifiedOfflinePermit =
        withRing(expectedInstallationId) {
            val parsed = jws.parse(compactJws)
            val key = findKey(expectedInstallationId, parsed.keyId) ?: invalidKey()
            if (!key.validAt(clock.instant()) || !OfflineEs256.verify(key.publicKey, parsed.signingInput, parsed.signature)) invalidKey()
            jws.validateClaimsFrame(parsed.payload)
            VerifiedOfflinePermit(key.verification, parsed.payload)
        }

    private fun metadataLocked(installationId: UUID, ring: Ring): OfflinePermitKeyMetadata {
        val keys = jdbc.query("""SELECT key_id,public_spki,fingerprint,not_before,not_after,revoked_at
            FROM offline_permit_keys WHERE installation_id=? ORDER BY key_id""", { rs, _ -> storedKey(rs) }, installationId)
        val active = keys.singleOrNull { it.verification.keyId == ring.activeKeyId }
        val status = when {
            !enabled -> OfflinePermitKeyStatus.DISABLED
            ring.generation == 0L && ring.activeKeyId == null && keys.isEmpty() -> OfflinePermitKeyStatus.UNPROVISIONED
            active == null || !active.validAt(clock.instant()) -> OfflinePermitKeyStatus.UNAVAILABLE
            else -> try {
                matchingPrivate(installationId, active)
                OfflinePermitKeyStatus.READY
            } catch (_: OfflinePermitKeyException) {
                OfflinePermitKeyStatus.UNAVAILABLE
            }
        }
        return OfflinePermitKeyMetadata(installationId, ring.generation, ring.activeKeyId, status, keys.map { it.verification })
    }

    /** Joins the original transaction when used by preparation; no auth fence upgrade. */
    private fun <T : Any> withRing(expectedInstallationId: UUID, block: (Ring) -> T): T = try {
        transactions.execute {
            if (auth.installationId() != expectedInstallationId) conflictingKey()
            val ring = jdbc.query("SELECT generation,active_key_id FROM offline_permit_keyring WHERE installation_id=? FOR UPDATE",
                { rs, _ -> Ring(rs.getLong("generation"), rs.getObject("active_key_id", UUID::class.java)) },
                expectedInstallationId).singleOrNull() ?: unavailableKey()
            block(ring)
        } ?: unavailableKey()
    } catch (_: DataAccessException) {
        unavailableKey()
    }

    private fun nextGeneration(ring: Ring, expected: Long): Long {
        if (expected != ring.generation || ring.generation !in 0 until MAX_OFFLINE_KEY_GENERATION) conflictingKey()
        return ring.generation + 1
    }

    private fun changeRing(installationId: UUID, previous: Long, generation: Long, active: UUID?) {
        val changed = jdbc.update("UPDATE offline_permit_keyring SET generation=?,active_key_id=? WHERE installation_id=? AND generation=?",
            generation, active, installationId, previous)
        if (changed != 1) conflictingKey()
    }

    private fun findKey(installationId: UUID, keyId: UUID): StoredKey? = jdbc.query(
        """SELECT key_id,public_spki,fingerprint,not_before,not_after,revoked_at
            FROM offline_permit_keys WHERE installation_id=? AND key_id=?""", { rs, _ -> storedKey(rs) }, installationId, keyId,
    ).singleOrNull()

    private fun storedKey(rs: java.sql.ResultSet): StoredKey = try {
        val spki = OfflinePermitJws.decode(rs.getString("public_spki"), OfflineEs256.PUBLIC_LIMIT)
        val key = OfflineEs256.publicKey(spki)
        val fingerprint = rs.getString("fingerprint")
        require(fingerprint == fingerprint(spki))
        val verification = OfflinePermitVerificationKey(
            rs.getObject("key_id", UUID::class.java), OfflineEs256.publicJwk(key),
            rs.getTimestamp("not_before").toInstant(), rs.getTimestamp("not_after").toInstant(), rs.getTimestamp("revoked_at") != null, fingerprint,
        )
        StoredKey(verification, key)
    } catch (_: Exception) {
        unavailableKey()
    }

    private fun matchingPrivate(installationId: UUID, key: StoredKey): ECPrivateKey {
        val bytes = try {
            if (keyFile.isBlank()) unavailableKey()
            val path = Path.of(keyFile)
            if (!Files.isRegularFile(path)) unavailableKey()
            Files.newInputStream(path).use { it.readNBytes(OfflineEs256.PRIVATE_LIMIT + 1) }
        } catch (_: Exception) {
            unavailableKey()
        }
        try {
            val privateKey = OfflineEs256.privateKey(bytes, key.publicKey)
            val challenge = "ultistats/offline-permit/key-pin/v1\u0000$installationId\u0000${key.verification.keyId}\u0000${key.verification.publicKeySHA256}"
                .toByteArray(Charsets.US_ASCII)
            if (!OfflineEs256.verify(key.publicKey, challenge, OfflineEs256.sign(privateKey, challenge))) unavailableKey()
            return privateKey
        } catch (_: Exception) {
            unavailableKey()
        } finally {
            bytes.fill(0)
        }
    }

    private fun fingerprint(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}
