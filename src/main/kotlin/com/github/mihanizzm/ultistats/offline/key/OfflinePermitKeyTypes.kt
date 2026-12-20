package com.github.mihanizzm.ultistats.offline.key

import com.fasterxml.jackson.annotation.JsonInclude
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant
import java.util.UUID

internal const val MAX_OFFLINE_KEY_GENERATION = 9007199254740991L

enum class OfflinePermitKeyStatus { DISABLED, UNPROVISIONED, UNAVAILABLE, READY }

enum class OfflinePermitKeyCode {
    OFFLINE_PERMIT_KEY_UNAVAILABLE,
    OFFLINE_PERMIT_KEY_CONFLICT,
    OFFLINE_PERMIT_KEY_INVALID,
}

class OfflinePermitKeyException(val code: OfflinePermitKeyCode) : RuntimeException(code.name)

data class OfflinePermitPublicJwk(
    val kty: String = "EC",
    val crv: String = "P-256",
    val x: String,
    val y: String,
)

data class OfflinePermitVerificationKey(
    val keyId: UUID,
    val publicJwk: OfflinePermitPublicJwk,
    val notBefore: Instant,
    val notAfter: Instant,
    val revoked: Boolean,
    @field:Schema(description = "Lowercase SHA-256 of the approved canonical DER SubjectPublicKeyInfo", pattern = "[a-f0-9]{64}")
    val publicKeySHA256: String,
)

@JsonInclude(JsonInclude.Include.ALWAYS)
data class OfflinePermitKeyMetadata(
    val installationId: UUID,
    val generation: Long,
    val activeKeyId: UUID?,
    val status: OfflinePermitKeyStatus,
    val verificationKeys: List<OfflinePermitVerificationKey>,
)

class OfflinePermitProof(val keyId: UUID, val compactJws: String) {
    @field:Schema(allowableValues = ["ES256"], requiredMode = Schema.RequiredMode.REQUIRED)
    val algorithm: String = "ES256"
}

/** Verified signed bytes only. The caller must validate the typed grant and scope separately. */
class VerifiedOfflinePermit(val verificationKey: OfflinePermitVerificationKey, val payload: ByteArray)

internal fun invalidKey(): Nothing = throw OfflinePermitKeyException(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_INVALID)
internal fun unavailableKey(): Nothing = throw OfflinePermitKeyException(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_UNAVAILABLE)
internal fun conflictingKey(): Nothing = throw OfflinePermitKeyException(OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_CONFLICT)
