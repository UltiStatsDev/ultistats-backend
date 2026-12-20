package com.github.mihanizzm.ultistats.service

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.mihanizzm.ultistats.dto.response.realtime.MatchRealtimeOperation
import com.github.mihanizzm.ultistats.factory.EventFactory
import com.github.mihanizzm.ultistats.model.EventEntity
import com.github.mihanizzm.ultistats.model.MatchStatus
import com.github.mihanizzm.ultistats.model.events.EventCategory
import com.github.mihanizzm.ultistats.model.events.EventType.*
import com.github.mihanizzm.ultistats.model.events.PointStatus
import com.github.mihanizzm.ultistats.model.events.PointTimeline
import com.github.mihanizzm.ultistats.model.events.StoredEvent
import com.github.mihanizzm.ultistats.realtime.MatchRealtimePublisher
import com.github.mihanizzm.ultistats.repository.jpa.PointCompletionApprovalRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataEventRepository
import com.github.mihanizzm.ultistats.validation.match.MatchProblem
import com.github.mihanizzm.ultistats.validation.match.MatchProblemCode
import com.github.mihanizzm.ultistats.validation.match.MatchProblemCode.*
import io.swagger.v3.oas.annotations.media.Schema
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.nio.ByteBuffer
import java.time.Instant
import java.util.UUID

@JsonInclude(JsonInclude.Include.ALWAYS)
data class VoiceMentionCorrectionRequest(
    val correctionId: UUID,
    val targetParticipantId: UUID,
    val expectedLogRevision: Long,
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED, types = ["integer", "null"], format = "int64", minimum = "0")
    val expectedLineupRevision: Long?,
    val voiceCapture: CorrectionVoiceCapture? = null,
)
data class CorrectionVoiceCapture(val captureId: UUID, val transcript: String, val utteranceStartedAt: Instant)
data class VoiceRoleChange(val eventId: UUID, val role: VoiceMentionRole, val previousActorId: UUID, val actorId: UUID)

@JsonInclude(JsonInclude.Include.ALWAYS)
data class VoiceMentionCorrectionResponse(
    val correctionId: UUID, val mentionId: UUID, val pointId: UUID, val targetParticipantId: UUID,
    val expectedLogRevision: Long,
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED, types = ["integer", "null"], format = "int64")
    val expectedLineupRevision: Long?, val logRevision: Long,
    val lastSequenceNumber: Int,
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED, types = ["integer", "null"], format = "int64")
    val lineupRevision: Long?, val changes: List<VoiceRoleChange>,
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED, types = ["string", "null"], format = "uuid")
    val voiceCaptureId: UUID?,
)

enum class VoiceMentionStatus { UNRESOLVED, RESOLVED, VOID, NOT_APPLICABLE }
internal fun currentVoiceMentionStatus(
    eventActive: Boolean, resolution: VoiceMentionResolution, originalActor: UUID,
    currentActor: UUID?, correctionId: UUID?, correctedActor: UUID?,
): VoiceMentionStatus = when {
    !eventActive -> VoiceMentionStatus.VOID
    resolution !in setOf(VoiceMentionResolution.AMBIGUOUS, VoiceMentionResolution.EXPLICIT_UNKNOWN) -> VoiceMentionStatus.NOT_APPLICABLE
    currentActor != (correctedActor ?: originalActor) -> VoiceMentionStatus.VOID
    correctionId != null -> VoiceMentionStatus.RESOLVED
    else -> VoiceMentionStatus.UNRESOLVED
}

internal class VoiceCorrectionRejected(val problem: MatchProblem) : RuntimeException(problem.detail)

@Service
class VoiceMentionCorrectionService(
    private val matches: MatchService,
    private val events: SpringDataEventRepository,
    private val factory: EventFactory,
    private val lineups: PointLineupEventPolicy,
    private val approvals: PointCompletionApprovalRepository,
    private val engine: MatchEnginePilot,
    private val possessionWrites: PossessionChangeWrites,
    private val voice: VoiceCommandService,
    private val jdbc: JdbcTemplate,
    private val mapper: ObjectMapper,
    private val realtime: MatchRealtimePublisher,
    @Value("\${ultistats.point-lineups.write-enabled:false}") private val lineupWritesEnabled: Boolean,
) {
    fun decode(bytes: ByteArray): VoiceMentionCorrectionRequest {
        require(bytes.size in 1..262144)
        val raw = try {
            mapper.readerFor(JsonNode::class.java).with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue<JsonNode>(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString())
        } catch (_: Exception) { throw IllegalArgumentException("Invalid voice correction") }
        fun JsonNode.requireFields(required: Set<String>, optional: Set<String> = emptySet()) {
            val fields = fieldNames().asSequence().toSet()
            require(isObject && fields.containsAll(required) && fields.all { it in required || it in optional })
        }
        fun JsonNode.uuid(): UUID = UUID.fromString(textValue()).also { require(it.toString() == textValue()) }
        fun JsonNode.revision(): Long { require(isIntegralNumber && canConvertToLong() && longValue() >= 0); return longValue() }
        return try {
            raw.requireFields(setOf("correctionId", "targetParticipantId", "expectedLogRevision", "expectedLineupRevision"), setOf("voiceCapture"))
            val capture = raw.get("voiceCapture")?.let {
                it.requireFields(setOf("captureId", "transcript", "utteranceStartedAt"))
                val transcript = it.path("transcript").textValue()
                require(transcript != null && transcript.isNotBlank() && transcript.length <= 4096)
                CorrectionVoiceCapture(it.path("captureId").uuid(), transcript, Instant.parse(it.path("utteranceStartedAt").textValue()))
            }
            val id = raw.path("correctionId").uuid()
            require(capture?.captureId != id)
            VoiceMentionCorrectionRequest(id, raw.path("targetParticipantId").uuid(), raw.path("expectedLogRevision").revision(),
                raw.path("expectedLineupRevision").takeUnless { it.isNull }?.revision(), capture)
        } catch (_: Exception) { throw IllegalArgumentException("Invalid voice correction") }
    }

    /** The caller already owns the match lock; a new prepared wrapper cannot adopt an accepted correction. */
    internal fun correctionIdentityUsed(matchId: UUID, correctionId: UUID): Boolean = jdbc.queryForObject(
        "SELECT COUNT(*) FROM voice_mention_corrections WHERE match_id=? AND correction_id=?",
        Int::class.java, matchId, correctionId,
    ) != 0

    @Transactional(rollbackFor = [Exception::class])
    fun correct(matchId: UUID, mentionId: UUID, accountId: UUID, request: VoiceMentionCorrectionRequest,
                fingerprint: String, client: PointLineupClient, version: String?): JsonNode? {
        val match = matches.getForUpdate(matchId) ?: return null
        // The historic receipt proves the exact command, even when state or Engine version later changed.
        jdbc.query("SELECT mention_id, account_id, fingerprint, receipt_json FROM voice_mention_corrections WHERE match_id=? AND correction_id=?",
            { rs, _ ->
                if (rs.getObject("mention_id", UUID::class.java) != mentionId || rs.getObject("account_id", UUID::class.java) != accountId ||
                    rs.getString("fingerprint") != fingerprint) conflict("The correction ID already identifies a different command")
                mapper.readTree(rs.getString("receipt_json"))
            }, matchId, request.correctionId).singleOrNull()?.let { return it }
        if (engine.discoveryMode(matchId) != "authoritative") reject(engine.scopeProblem())
        engine.clientProblem(version)?.let(::reject)
        if (match.status == MatchStatus.PLANNED) conflict("The match has not started")
        if (match.eventLogRevision != request.expectedLogRevision) conflict("The expected event log revision has changed", EVENT_LOG_STALE)
        lineups.requireWriteClient(matchId, client)
        if (jdbc.queryForObject("SELECT COUNT(*) FROM voice_mention_corrections WHERE match_id=? AND mention_id=?", Int::class.java, matchId, mentionId) != 0)
            conflict("The voice mention has already been corrected")
        if (request.voiceCapture?.let { voice.captureIdentityUsed(matchId, it.captureId) } == true)
            conflict("The clarification capture ID was already accepted", VOICE_CAPTURE_CONFLICT)
        val mention = anchor(matchId, mentionId) ?: return null
        if (mention.resolution !in setOf(VoiceMentionResolution.AMBIGUOUS, VoiceMentionResolution.EXPLICIT_UNKNOWN))
            conflict("The mention is not an unresolved match UNKNOWN")
        val rows = events.findAllByMatchIdAndDeletedAtIsNullOrderBySequenceNumber(matchId)
        val original = rows.map { StoredEvent(it.id, it.sequenceNumber, it.toDomain()) }
        val points = PointTimeline.from(matchId, match.status, original)
        val point = points.singleOrNull { it.pointId == mention.pointId && it.status != PointStatus.NEXT }
            ?: conflict("The mention point is no longer canonical")
        if (approvals.exists(matchId, point.pointId)) reject(approvedMutationProblem())
        val pointEvents = PointTimeline.eventsByPoint(points, original)[point.pointId].orEmpty().map { it.id }.toSet()
        val pointRows = rows.filter { it.id in pointEvents }
        val journal = lineups.journal(matchId)
        val lineupRevision = journal?.shadowLineups?.get(point.pointId)?.revision
        if (lineupRevision != request.expectedLineupRevision) conflict("The expected lineup revision has changed")
        if (lineupRevision != null && !lineupWritesEnabled) throw PointLineupRejectedException(
            PointLineupProblemCode.POINT_LINEUP_WRITE_DISABLED, "Point lineup writes are disabled")
        val actors = factory.actorSnapshot(matchId)
        val target = request.targetParticipantId
        if (actors.unknownTeams[mention.actorId] != mention.teamId || actors.playerTeams(Int.MAX_VALUE)?.get(target) != mention.teamId ||
            mention.candidates.isNotEmpty() && target !in mention.candidates) conflict("The target is not an eligible same-team match PLAYER candidate")
        val changes = plan(pointRows, mention, target) { eventId, role ->
            val derived = jdbc.query("SELECT derived_roles FROM voice_command_events WHERE match_id=? AND event_id=?",
                { rs, _ -> mapper.readTree(rs.getString("derived_roles")).map { VoiceMentionRole.valueOf(it.asText()) } }, matchId, eventId).singleOrNull()
            (derived == null || role in derived) && jdbc.queryForObject(
                "SELECT COUNT(*) FROM voice_command_mentions WHERE match_id=? AND event_id=? AND role=?",
                Int::class.java, matchId, eventId, role.name,
            ) == 0
        }
        val byId = changes.associateBy { it.eventId }
        val changedRows = pointRows.filter { it.id in byId }.map { row ->
            possessionWrites.rejection(row.eventType)?.let(::reject)
            row.withActor(byId.getValue(row.id)).also { changed ->
                if (changed.eventType.category == EventCategory.TWO_PLAYER && changed.fromParticipantId == changed.toParticipantId &&
                    changed.fromSlotId == null && changed.toSlotId == null) conflict("The corrected roles must identify different participants")
            }
        }.associateBy { it.id }
        val proposed = rows.map { row -> (changedRows[row.id] ?: row).let { StoredEvent(it.id, it.sequenceNumber, it.toDomain()) } }
        when (engine.validatesCorrection(match, journal, original, proposed, actors, changes)) {
            null -> reject(engine.unavailableProblem())
            false -> conflict("Match Engine rejected the linked role correction", MATCH_ENGINE_PILOT_REJECTED)
            true -> Unit
        }
        events.saveAll(changedRows.values)
        match.eventLogRevision++
        match.lastEventLogInvalidationRevision = match.eventLogRevision
        val result = VoiceMentionCorrectionResponse(request.correctionId, mentionId, point.pointId, target,
            request.expectedLogRevision, request.expectedLineupRevision, match.eventLogRevision,
            requireNotNull(events.findFirstByMatchIdOrderBySequenceNumberDesc(matchId)).sequenceNumber,
            lineupRevision, changes, request.voiceCapture?.captureId)
        val receipt = mapper.valueToTree<JsonNode>(result)
        jdbc.update("""INSERT INTO voice_mention_corrections (match_id,correction_id,mention_id,account_id,target_participant_id,fingerprint,receipt_json)
            VALUES (?,?,?,?,?,?,?)""", matchId, request.correctionId, mentionId, accountId, target, fingerprint, mapper.writeValueAsString(receipt))
        request.voiceCapture?.let { capture ->
            voice.insertAcceptedCapture(matchId, accountId, capture.captureId, capture.transcript, capture.utteranceStartedAt,
                "MENTION_CORRECTION", fingerprint, mapper.valueToTree(mapOf("captureId" to capture.captureId,
                    "actionKind" to "MENTION_CORRECTION", "result" to result)))
        }
        realtime.eventLogChanged(matchId, MatchRealtimeOperation.UPDATED, mention.eventId)
        return receipt
    }

    private fun anchor(matchId: UUID, mentionId: UUID): CorrectionAnchor? = jdbc.query(
        """SELECT m.*, e.derived_roles FROM voice_command_mentions m JOIN voice_command_events e
            ON m.match_id=e.match_id AND m.capture_id=e.capture_id AND m.event_id=e.event_id
            WHERE m.match_id=? AND m.mention_id=?""", { rs, _ ->
            val role = VoiceMentionRole.valueOf(rs.getString("role"))
            if (mapper.readTree(rs.getString("derived_roles")).any { it.asText() == role.name }) conflict("A derived role is not a voice anchor")
            CorrectionAnchor(rs.getObject("event_id", UUID::class.java), rs.getObject("point_id", UUID::class.java),
                rs.getObject("actor_id", UUID::class.java), rs.getObject("team_id", UUID::class.java), role,
                VoiceMentionResolution.valueOf(rs.getString("resolution")), mapper.readTree(rs.getString("candidates_json")).map { UUID.fromString(it.asText()) })
        }, matchId, mentionId).singleOrNull()
}

private data class CorrectionAnchor(val eventId: UUID, val pointId: UUID, val actorId: UUID, val teamId: UUID,
                                    val role: VoiceMentionRole, val resolution: VoiceMentionResolution, val candidates: List<UUID>)

private fun plan(rows: List<EventEntity>, anchor: CorrectionAnchor, target: UUID,
                 derived: (UUID, VoiceMentionRole) -> Boolean): List<VoiceRoleChange> {
    val index = rows.indexOfFirst { it.id == anchor.eventId }
    if (index < 0) conflict("The voice event is no longer active")
    val row = rows[index]
    val role = anchor.role
    val puller = row.eventType == PULL && role == VoiceMentionRole.PARTICIPANT
    val holder = when (row.eventType) {
        PICKUP, POSSESSION_SET -> role == VoiceMentionRole.PARTICIPANT
        PASS, INTERCEPTION -> role == VoiceMentionRole.TO
        else -> false
    }
    val singleRole = row.eventType in setOf(GOAL, BLOCK, BLOCK_MARKER, BLOCK_FIELD, CALLAHAN) && role == VoiceMentionRole.TO
    if (!puller && !holder && !singleRole) conflict("The mention role cannot be corrected")
    fun change(event: EventEntity, side: VoiceMentionRole): VoiceRoleChange {
        if (event.rawParticipant(side) != anchor.actorId) conflict("The linked role no longer contains the original UNKNOWN")
        return VoiceRoleChange(event.id, side, anchor.actorId, target)
    }
    val changes = mutableListOf(change(row, role))
    if (singleRole) return changes
    for (next in rows.drop(index + 1)) {
        val dependent = if (puller && next.eventType == BRICK) VoiceMentionRole.PARTICIPANT else if (holder) when (next.eventType) {
            PASS, GOAL, BLOCK, BLOCK_MARKER, BLOCK_FIELD, INTERCEPTION, CALLAHAN -> VoiceMentionRole.FROM
            INCOMPLETE_PASS -> VoiceMentionRole.PARTICIPANT
            else -> null
        } else null
        if (dependent != null) {
            if (next.rawParticipant(dependent) == anchor.actorId) {
                if (!derived(next.id, dependent)) conflict("The dependent role has independent voice provenance")
                changes.add(change(next, dependent))
            }
            break
        }
        if (next.eventType in setOf(PULL, PICKUP, POSSESSION_SET, INCOMPLETE_PASS, BLOCK, BLOCK_MARKER, BLOCK_FIELD,
                INTERCEPTION, GOAL, CALLAHAN, POINT_RESULT, HALFTIME_START, HALFTIME_END) ||
            next.eventType == PLAYER_SUBSTITUTION && next.rawParticipant(VoiceMentionRole.FROM) == anchor.actorId) break
    }
    return changes
}

private fun EventEntity.rawParticipant(role: VoiceMentionRole): UUID? = when (role) {
    VoiceMentionRole.PARTICIPANT -> fromParticipantId.takeIf { eventType.category == EventCategory.ONE_PLAYER && fromSlotId == null }
    VoiceMentionRole.FROM -> fromParticipantId.takeIf { eventType.category == EventCategory.TWO_PLAYER && fromSlotId == null }
    VoiceMentionRole.TO -> toParticipantId.takeIf { eventType.category == EventCategory.TWO_PLAYER && toSlotId == null }
}

private fun EventEntity.withActor(change: VoiceRoleChange): EventEntity = when (change.role) {
    VoiceMentionRole.PARTICIPANT, VoiceMentionRole.FROM -> copy(fromParticipantId = change.actorId, creationFingerprint = null)
    VoiceMentionRole.TO -> copy(toParticipantId = change.actorId, creationFingerprint = null)
}

private fun conflict(detail: String, code: MatchProblemCode = VOICE_CORRECTION_CONFLICT): Nothing =
    reject(MatchProblem(code, "Voice correction conflict", detail))
private fun reject(problem: MatchProblem): Nothing = throw VoiceCorrectionRejected(problem)
