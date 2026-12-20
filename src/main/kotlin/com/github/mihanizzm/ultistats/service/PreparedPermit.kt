package com.github.mihanizzm.ultistats.service

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.mihanizzm.ultistats.auth.ingress.AuthOriginConfiguration
import com.github.mihanizzm.ultistats.auth.model.AuthPrincipal
import com.github.mihanizzm.ultistats.auth.security.AuthProblem
import com.github.mihanizzm.ultistats.model.MatchStatus
import com.github.mihanizzm.ultistats.offline.PreparedCanonicalJson
import com.github.mihanizzm.ultistats.offline.key.OfflinePermitKeyException
import com.github.mihanizzm.ultistats.offline.key.OfflinePermitKeyService
import com.github.mihanizzm.ultistats.offline.key.OfflinePermitProof
import jakarta.servlet.http.HttpServletRequest
import io.swagger.v3.oas.annotations.media.Schema
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.beans.factory.ObjectProvider
import org.springframework.core.env.Environment
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.HexFormat
import java.util.UUID

internal object PreparedPermitProtocol {
    const val VERSION = 1
    const val ENGINE_VERSION = "0.6.0"
    const val POINT_LINEUP_CAPABILITY = 4
    fun approvedManifestId(environment: Environment): String? =
        environment.getProperty("app.offline-preparation.app-manifest-id", "").takeIf { it.matches(Regex("[a-f0-9]{64}")) }
}

internal enum class PreparedActionKind {
    START, END, EVENT_BATCH, LINEUP_CONFIRM, POINT_RESULT, ANNOUNCEMENT_START,
    ANNOUNCEMENT_END, ANNOUNCEMENT_CANCEL, UNDO, VOICE, VOICE_CORRECTION,
}

/** Exposes actual complete typed delivery and current domain capability gates, independent of permit issuance. */
internal fun interface PreparedDeliverySupport { fun supportedActions(): Set<PreparedActionKind> }

@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
internal class CompletePreparedDeliverySupport(
    private val lineups: PointLineupService,
    private val announcements: MatchAnnouncementService,
    private val possession: PossessionChangeWrites,
    private val engine: MatchEnginePilot,
) : PreparedDeliverySupport {
    override fun supportedActions(): Set<PreparedActionKind> =
        if (engine.authoritativeVersion() == PreparedPermitProtocol.ENGINE_VERSION && lineups.supportsPreparedDelivery() &&
            announcements.startEnabled && possession.enabled) PreparedActionKind.entries.toSet() else emptySet()
}

internal data class PreparedPermitRequest(
    val requestId: UUID,
    val engineVersion: String,
    val protocolVersion: Int,
    val browserProfileId: UUID,
    @field:Schema(pattern = "[a-f0-9]{64}")
    val appManifestId: String,
    val pointLineupCapability: Int,
    @field:Schema(description = "Explicitly acknowledge the latest preparation by this owner for this match; omit when none exists.")
    val acknowledgedPreviousPreparationId: UUID? = null,
)

internal data class PreparedGrantV1(
    @field:Schema(allowableValues = ["1"], requiredMode = Schema.RequiredMode.REQUIRED)
    val contractVersion: Int = 1,
    @field:Schema(allowableValues = ["ULTISTATS_LOCAL_CAPTURE"], requiredMode = Schema.RequiredMode.REQUIRED)
    val purpose: String = "ULTISTATS_LOCAL_CAPTURE",
    @field:Schema(allowableValues = ["1"], requiredMode = Schema.RequiredMode.REQUIRED)
    val protocolVersion: Int = PreparedPermitProtocol.VERSION,
    val preparationId: UUID,
    val installationId: UUID,
    val ownerAccountId: UUID,
    val expectedSessionId: UUID,
    val browserProfileId: UUID,
    val matchId: UUID,
    val secureOrigin: String,
    val appManifestId: String,
    val engineVersion: String,
    @field:Schema(allowableValues = ["4"], requiredMode = Schema.RequiredMode.REQUIRED)
    val pointLineupCapability: Int = PreparedPermitProtocol.POINT_LINEUP_CAPABILITY,
    val issuedAt: Instant,
    val expiresAt: Instant,
    @field:Schema(pattern = "[a-f0-9]{64}")
    val snapshotDigest: String,
    val allowed: List<PreparedActionKind>,
)

internal data class PreparedPermitReceipt(
    val grant: PreparedGrantV1,
    val proof: OfflinePermitProof,
    @field:Schema(description = "Unpadded base64url of the exact signed-digest RFC8785 UTF-8 snapshot bytes.")
    val snapshotBytes: String,
    val serverNow: Instant,
)

internal data class PreparedPermitResult(val receipt: JsonNode, val replayed: Boolean)
internal class PreparedPermitProblem(
    val status: HttpStatus, val code: String, val detail: String, val latestPreparationId: UUID? = null,
) : RuntimeException(code)

@Service
internal class PreparedPermitService(
    private val matches: MatchService,
    private val engine: MatchEnginePilot,
    private val snapshots: PreparedMatchSnapshotService,
    private val keys: OfflinePermitKeyService,
    private val delivery: ObjectProvider<PreparedDeliverySupport>,
    private val origins: AuthOriginConfiguration,
    private val environment: Environment,
    private val jdbc: JdbcTemplate,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
    private val canonicalMapper = mapper.copy().setSerializationInclusion(JsonInclude.Include.ALWAYS)

    fun decode(raw: ByteArray): PreparedPermitRequest = try {
        require(raw.size in 1..8192)
        val node = PreparedCanonicalJson.parse(raw)
        val required = setOf("requestId", "engineVersion", "protocolVersion", "browserProfileId", "appManifestId", "pointLineupCapability")
        val keys = node.fieldNames().asSequence().toSet()
        require(node.isObject && keys.containsAll(required) && keys.all { it in required || it == "acknowledgedPreviousPreparationId" })
        fun JsonNode.uuid(): UUID = UUID.fromString(textValue()).also { require(it.toString() == textValue()) }
        fun JsonNode.number(): Int { require(isIntegralNumber && canConvertToInt()); return intValue() }
        fun JsonNode.text(): String = requireNotNull(textValue())
        PreparedPermitRequest(node["requestId"].uuid(), node["engineVersion"].text().also { require(it.length in 1..32) },
            node["protocolVersion"].number(), node["browserProfileId"].uuid(),
            node["appManifestId"].text().also { require(it.matches(Regex("[a-f0-9]{64}"))) },
            node["pointLineupCapability"].number(), node.get("acknowledgedPreviousPreparationId")?.uuid())
    } catch (_: Exception) {
        throw PreparedPermitProblem(HttpStatus.BAD_REQUEST, "PREPARED_REQUEST_INVALID", "Invalid prepared match request")
    }

    /** The existing domain transaction advisor obtains the shared authority fence before this method. */
    @Transactional
    fun prepare(matchId: UUID, request: PreparedPermitRequest, fingerprint: String, servlet: HttpServletRequest): PreparedPermitResult? {
        // Read after the transaction advisor has refreshed the actual current principal under the fence.
        val principal = servlet.getAttribute(AuthPrincipal::class.java.name) as? AuthPrincipal
            ?: throw AuthProblem(403, "AUTH_PERMISSION_DENIED")
        val match = matches.getForUpdate(matchId) ?: return null
        val prior = jdbc.query("""SELECT match_id,request_sha256,receipt_json FROM offline_preparations
            WHERE installation_id=? AND owner_account_id=? AND request_id=?""", { row, _ ->
            if (row.getObject("match_id", UUID::class.java) != matchId || row.getString("request_sha256") != fingerprint)
                conflict("PREPARED_REQUEST_CONFLICT", "The request ID already identifies a different preparation request")
            mapper.readTree(row.getString("receipt_json"))
        }, principal.installationId, principal.accountId, request.requestId).singleOrNull()
        if (prior != null) return PreparedPermitResult(prior, replayed = true)
        if (match.status == MatchStatus.FINISHED) conflict("PREPARED_SCOPE_MISMATCH", "A finished match cannot receive a new capture permit")
        val latest = jdbc.query("""SELECT preparation_id,accepted_order FROM offline_preparations
            WHERE installation_id=? AND owner_account_id=? AND match_id=? ORDER BY accepted_order DESC LIMIT 1""",
            { row, _ -> row.getObject("preparation_id", UUID::class.java) to row.getLong("accepted_order") },
            principal.installationId, principal.accountId, matchId).singleOrNull()
        if (request.acknowledgedPreviousPreparationId != latest?.first) {
            throw PreparedPermitProblem(HttpStatus.CONFLICT, "PREPARED_PREVIOUS_PREPARATION_CONFLICT",
                "Acknowledge the latest preparation before creating an independent grant", latest?.first)
        }
        val supported = delivery.ifAvailable?.supportedActions().orEmpty()
        val allowed = PreparedActionKind.entries
        val captureHours = environment.getProperty("app.offline-preparation.capture-hours", "24").toIntOrNull()
        if (!environment.getProperty("app.offline-preparation.enabled", "false").equals("true", ignoreCase = true) ||
            supported != allowed.toSet() || captureHours == null || captureHours !in 1..168) unavailable()
        if (request.engineVersion != PreparedPermitProtocol.ENGINE_VERSION || engine.authoritativeVersion() != request.engineVersion ||
            servlet.getHeaders("X-UltiStats-Match-Engine-Version").toList() != listOf(request.engineVersion))
            conflict("PREPARED_ENGINE_REQUIRED", "The current authoritative Match Engine and matching client are required")
        val manifest = PreparedPermitProtocol.approvedManifestId(environment) ?: unavailable()
        if (request.appManifestId != manifest || request.protocolVersion != PreparedPermitProtocol.VERSION ||
            request.pointLineupCapability != PreparedPermitProtocol.POINT_LINEUP_CAPABILITY ||
            servlet.getHeaders("X-UltiStats-Point-Lineups").toList() != listOf(request.pointLineupCapability.toString()))
            conflict("PREPARED_SCOPE_MISMATCH", "The client app manifest, protocol or point lineup capability does not match")
        val snapshot = try { requireNotNull(snapshots.read(matchId)) } catch (_: IllegalArgumentException) { unsupportedCounter() }
        val capabilities = snapshot.snapshot.capabilities
        val lineups = snapshot.snapshot.pointLineups.canonical
        if (snapshot.snapshot.installationId != principal.installationId) throw AuthProblem(403, "AUTH_IDENTITY_MISMATCH")
        if (!lineups.writesEnabled || !lineups.substitutionsWriteEnabled || !lineups.incomingReservesWriteEnabled ||
            !lineups.pointResultsWriteEnabled || !capabilities.standaloneAnnouncementsWriteEnabled || !capabilities.possessionChangeWriteEnabled)
            unavailable()
        val order = (latest?.second ?: 0L).also { if (it !in 0 until 9007199254740991L) unsupportedCounter() } + 1
        val issuedAt = clock.instant()
        val expiresAt = issuedAt.plus(captureHours.toLong(), ChronoUnit.HOURS)
        val grant = PreparedGrantV1(preparationId = UUID.randomUUID(), installationId = principal.installationId,
            ownerAccountId = principal.accountId, expectedSessionId = principal.sessionId, browserProfileId = request.browserProfileId,
            matchId = matchId, secureOrigin = origins.secureOrigin(), appManifestId = manifest, engineVersion = request.engineVersion,
            issuedAt = issuedAt, expiresAt = expiresAt, snapshotDigest = snapshot.snapshotDigest, allowed = allowed.toList())
        val claims = canonical(grant)
        val proof = try { keys.sign(principal.installationId, claims, issuedAt, expiresAt) } catch (_: OfflinePermitKeyException) {
            throw PreparedPermitProblem(HttpStatus.SERVICE_UNAVAILABLE, "OFFLINE_PERMIT_KEY_UNAVAILABLE", "The configured signer cannot issue this capture window")
        }
        val receipt = canonical(PreparedPermitReceipt(grant, proof, Base64.getUrlEncoder().withoutPadding().encodeToString(snapshot.snapshotBytes), issuedAt))
        val basis = canonical(snapshot.basis).toString(Charsets.UTF_8)
        jdbc.update("""INSERT INTO offline_preparations (preparation_id,installation_id,match_id,owner_account_id,request_id,request_sha256,
            accepted_order,browser_profile_id,original_session_id,delivery_session_id,issued_at,expires_at,receipt_json,initial_basis_json,head_basis_json)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""", grant.preparationId, principal.installationId, matchId, principal.accountId,
            request.requestId, fingerprint, order, request.browserProfileId, principal.sessionId, principal.sessionId,
            issuedAt.toString(), expiresAt.toString(), receipt.toString(Charsets.UTF_8), basis, basis)
        return PreparedPermitResult(mapper.readTree(receipt), replayed = false)
    }

    private fun canonical(value: Any): ByteArray = try {
        PreparedCanonicalJson.encode(canonicalMapper.valueToTree<JsonNode>(value))
    } catch (_: IllegalArgumentException) { unsupportedCounter() }

    private fun unavailable(): Nothing = throw PreparedPermitProblem(HttpStatus.SERVICE_UNAVAILABLE, "PREPARED_DELIVERY_UNAVAILABLE",
        "Complete prepared delivery and configured capture prerequisites are required")
    private fun conflict(code: String, detail: String): Nothing = throw PreparedPermitProblem(HttpStatus.CONFLICT, code, detail)
    private fun unsupportedCounter(): Nothing = conflict("PREPARED_COUNTER_UNSUPPORTED", "The canonical match state cannot be represented losslessly in prepared v1")
}

internal fun preparedRequestSha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
