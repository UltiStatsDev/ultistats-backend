package com.github.mihanizzm.ultistats.auth.ingress

import com.fasterxml.jackson.annotation.JsonInclude
import com.github.mihanizzm.ultistats.auth.security.AuthProblem
import com.github.mihanizzm.ultistats.auth.service.AuthService
import com.github.mihanizzm.ultistats.offline.key.OfflinePermitKeyCode
import com.github.mihanizzm.ultistats.offline.key.OfflinePermitKeyException
import com.github.mihanizzm.ultistats.offline.key.OfflinePermitKeyService
import com.github.mihanizzm.ultistats.offline.key.OfflinePermitKeyStatus
import com.github.mihanizzm.ultistats.offline.key.OfflinePermitVerificationKey
import com.github.mihanizzm.ultistats.service.MatchEnginePilot
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import org.springframework.core.env.Environment
import org.springframework.dao.DataAccessException
import org.springframework.http.CacheControl
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@JsonInclude(JsonInclude.Include.ALWAYS)
data class OfflinePreparationMetadata(
    val installationId: UUID,
    val secureOrigin: String,
    val status: OfflinePermitKeyStatus,
    val generation: Long,
    @field:Schema(types = ["string", "null"], format = "uuid", requiredMode = Schema.RequiredMode.REQUIRED)
    val activeKeyId: UUID?,
    val verificationKeys: List<OfflinePermitVerificationKey>,
    @field:Schema(types = ["string", "null"], pattern = "[a-f0-9]{64}", requiredMode = Schema.RequiredMode.REQUIRED)
    val appManifestId: String?,
    @field:Schema(types = ["string", "null"], requiredMode = Schema.RequiredMode.REQUIRED)
    val engineVersion: String?,
    val protocolVersion: Int,
    @field:Schema(description = "Key, manifest and supported authoritative Engine metadata prerequisites only; does not establish permit issuance or HTTP authorization.")
    val metadataReady: Boolean,
)

@RestController
class OfflinePreparationMetadataController(
    private val auth: AuthService,
    private val origins: AuthOriginConfiguration,
    private val keys: OfflinePermitKeyService,
    private val engine: MatchEnginePilot,
    private val environment: Environment,
) {
    @GetMapping("/api/v1/installation/offline-preparation-v1")
    @Operation(summary = "Read installation offline preparation verification metadata",
        description = "Trusted secure entry (or explicitly configured loopback development) only. No staff session or bearer. Historical public verifiers are retained when the active signer is unavailable or disabled.")
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Public verifier and metadata prerequisites",
            content = [Content(schema = Schema(implementation = OfflinePreparationMetadata::class))]),
        ApiResponse(responseCode = "403", description = "Untrusted transport or origin",
            content = [Content(schema = Schema(implementation = ProblemDetail::class))]),
        ApiResponse(responseCode = "503", description = "Installation key metadata unavailable",
            content = [Content(schema = Schema(implementation = ProblemDetail::class))]),
    )
    fun metadata(): ResponseEntity<OfflinePreparationMetadata> {
        val keyring = try {
            keys.metadata(auth.installationId())
        } catch (_: OfflinePermitKeyException) {
            throw AuthProblem(503, OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_UNAVAILABLE.name)
        } catch (_: DataAccessException) {
            throw AuthProblem(503, OfflinePermitKeyCode.OFFLINE_PERMIT_KEY_UNAVAILABLE.name)
        }
        val manifestId = environment.getProperty("app.offline-preparation.app-manifest-id", "").takeIf { it.matches(Regex("[a-f0-9]{64}")) }
        val engineVersion = engine.authoritativeVersion()
        val ready = keyring.status == OfflinePermitKeyStatus.READY && manifestId != null && engineVersion == PREPARED_ENGINE_VERSION
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
            OfflinePreparationMetadata(keyring.installationId, origins.secureOrigin(), keyring.status, keyring.generation,
                keyring.activeKeyId, keyring.verificationKeys, manifestId, engineVersion, PROTOCOL_VERSION, ready),
        )
    }

    private companion object {
        const val PROTOCOL_VERSION = 1
        const val PREPARED_ENGINE_VERSION = "0.6.0"
    }
}
