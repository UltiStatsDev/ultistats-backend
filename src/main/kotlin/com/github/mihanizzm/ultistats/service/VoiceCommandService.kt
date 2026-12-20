package com.github.mihanizzm.ultistats.service

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.mihanizzm.ultistats.dto.request.OnePlayerEventRequest
import com.github.mihanizzm.ultistats.dto.request.TwoPlayerEventRequest
import com.github.mihanizzm.ultistats.dto.request.TeamEventRequest
import com.github.mihanizzm.ultistats.dto.request.AnnouncementStartRequest
import com.github.mihanizzm.ultistats.service.result.EventBatchResult
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataMatchRepository
import com.github.mihanizzm.ultistats.validation.match.MatchProblem
import com.github.mihanizzm.ultistats.validation.match.MatchProblemCode
import com.github.mihanizzm.ultistats.dto.response.UndoCommandResponse
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

data class VoiceBatchEnvelope(
    val captureId: UUID,
    val transcript: String,
    val utteranceStartedAt: Instant,
    val action: VoiceAction,
    val mentions: List<VoiceMention> = emptyList(),
    val confirmation: VoiceConfirmation? = null,
)

sealed interface VoiceCommandResult {
    data class Accepted(val receipt: JsonNode, val replayed: Boolean) : VoiceCommandResult
    data class Rejected(val rejection: EventBatchResult.Rejected) : VoiceCommandResult
    data class ActionRejected(val problem: MatchProblem, val badRequest: Boolean = false, val commandResult: UndoCommandResponse? = null) : VoiceCommandResult
    data object NotFound : VoiceCommandResult
}

@Service
class VoiceCommandService(
    private val matches: MatchService,
    private val matchRepository: SpringDataMatchRepository,
    private val events: EventService,
    private val engine: MatchEnginePilot,
    private val nonEvents: VoiceNonEventExecutor,
    private val jdbc: JdbcTemplate,
    private val mapper: ObjectMapper,
) {
    fun decode(bytes: ByteArray): VoiceBatchEnvelope {
        require(bytes.size in 1..262144) { "Invalid voice command size" }
        val raw = try {
            val text = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
            mapper.readerFor(JsonNode::class.java)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readValue<JsonNode>(text)
        } catch (_: Exception) {
            throw IllegalArgumentException("Invalid voice command JSON")
        }
        fun JsonNode.only(vararg names: String) {
            require(isObject && fieldNames().asSequence().all { it in names }) { "Invalid voice command fields" }
        }
        raw.only("captureId", "transcript", "utteranceStartedAt", "action", "mentions", "confirmation")
        require(listOf("captureId", "transcript", "utteranceStartedAt").all { raw.path(it).isTextual })
        val action = raw.path("action")
        require(action.path("kind").isTextual)
        val kind = action.path("kind").asText()
        val body = action.path("body")
        when (kind) {
            "EVENT_BATCH" -> {
                action.only("kind", "body")
                body.only("expectedLastSequenceNumber", "expectedLogRevision", "events")
                require(body.path("events").isArray && body.path("events").size() in 1..100 && body.path("events").all { it.isObject })
            }
            "UNDO" -> {
                action.only("kind", "body")
                body.only("commandId", "expectedLastEventId", "expectedLogRevision")
            }
            "POINT_RESULT" -> {
                action.only("kind", "pointId", "body")
                require(action.path("pointId").isTextual)
                body.only("operationId", "scoringTeamId", "expectedLogRevision", "expectedLastSequenceNumber")
            }
            "ANNOUNCEMENT_START" -> {
                action.only("kind", "body")
                body.only("id", "teamId", "startedAt")
            }
            "ANNOUNCEMENT_END" -> {
                action.only("kind", "announcementId", "body")
                require(action.path("announcementId").isTextual)
                body.only("endedAt")
            }
            "ANNOUNCEMENT_CANCEL" -> {
                action.only("kind", "announcementId")
                require(action.path("announcementId").isTextual)
            }
            else -> throw IllegalArgumentException("Unsupported voice action")
        }
        if (raw.has("confirmation")) {
            require(kind == "POINT_RESULT")
            val confirmation = raw.path("confirmation")
            confirmation.only("captureId", "text", "startedAt")
            require(listOf("captureId", "text", "startedAt").all { confirmation.path(it).isTextual })
        }
        if (raw.has("mentions")) {
            val mentions = raw.path("mentions")
            require(mentions.isArray && mentions.size() <= 100)
            for (mention in mentions) {
                mention.only("mentionId", "rawText", "resolution", "eventId", "role", "candidateParticipantIds")
                require(listOf("mentionId", "rawText", "resolution", "eventId", "role").all { mention.path(it).isTextual })
                val ids = mention.path("candidateParticipantIds")
                require(ids.isArray && ids.size() <= 32 && ids.all { it.isTextual })
            }
        }
        val envelope = try {
            mapper.treeToValue(raw, VoiceBatchEnvelope::class.java)
        } catch (_: Exception) {
            throw IllegalArgumentException("Invalid voice command")
        }
        require(envelope.transcript.isNotBlank() && envelope.transcript.length <= 4096) { "Invalid transcript length" }
        envelope.confirmation?.let {
            require(it.captureId != envelope.captureId && it.text.isNotBlank() && it.text.length <= 4096 &&
                !it.startedAt.isBefore(envelope.utteranceStartedAt))
        }
        when (val command = envelope.action) {
            is VoiceBatchAction -> validateBatch(envelope, command, body)
            is VoiceAnnouncementStartAction -> require(command.body.startedAt == envelope.utteranceStartedAt)
            is VoiceAnnouncementEndAction -> require(command.body.endedAt == envelope.utteranceStartedAt)
            else -> Unit
        }
        if (envelope.action !is VoiceBatchAction) require(envelope.mentions.isEmpty())
        return envelope
    }

    private fun validateBatch(envelope: VoiceBatchEnvelope, action: VoiceBatchAction, body: JsonNode) {
        fun JsonNode.only(vararg names: String) {
            require(isObject && fieldNames().asSequence().all { it in names }) { "Invalid voice command fields" }
        }
        val candidates = action.body.events
        require(candidates.size in 1..100 && candidates.all { it != null && it.eventId != null && it.occurredAt == envelope.utteranceStartedAt }) {
            "Voice events require stable IDs and exact utterance times"
        }
        candidates.forEachIndexed { index, event ->
            val base = arrayOf("eventId", "type", "occurredAt")
            val fields = when (event) {
                is OnePlayerEventRequest -> arrayOf("participantId")
                is TwoPlayerEventRequest -> arrayOf("fromParticipantId", "toParticipantId", "createIncomingReserve")
                is TeamEventRequest, is AnnouncementStartRequest -> arrayOf("teamId")
                else -> emptyArray()
            }
            body.path("events")[index].only(*base, *fields)
        }
        val mentions = envelope.mentions
        val ids = candidates.mapNotNull { it?.eventId }.toSet()
        require(mentions.size <= 100 && mentions.map { it.mentionId }.distinct().size == mentions.size &&
            mentions.map { it.eventId to it.role }.distinct().size == mentions.size) { "Duplicate or excessive voice mentions" }
        for (mention in mentions) {
            require(mention.eventId in ids && mention.rawText.isNotBlank() && mention.rawText.length <= 256 &&
                mention.candidateParticipantIds.size <= 32 &&
                mention.candidateParticipantIds.distinct().size == mention.candidateParticipantIds.size) { "Invalid voice mention" }
        }
    }

    @Transactional(rollbackFor = [Exception::class])
    fun append(matchId: UUID, accountId: UUID, envelope: VoiceBatchEnvelope, client: PointLineupClient, version: String?, fingerprint: String): VoiceCommandResult {
        val match = matches.getForUpdate(matchId) ?: return VoiceCommandResult.NotFound
        if (match.deletedAt != null) return VoiceCommandResult.NotFound
        fun reject(code: MatchProblemCode, detail: String): VoiceCommandResult {
            val position = checkNotNull(events.snapshot(matchId, PointLineupClient.POINT_RESULTS, appendOnly = true))
            return VoiceCommandResult.Rejected(EventBatchResult.Rejected(
                MatchProblem(code, "Voice command conflict", detail), position.lastSequenceNumber, position.logRevision,
            ))
        }
        val previous = jdbc.query("SELECT fingerprint, receipt_json FROM voice_commands WHERE match_id=? AND capture_id=?",
            { rs, _ -> rs.getString(1) to rs.getString(2) }, matchId, envelope.captureId).singleOrNull()
        if (previous != null) {
            return if (previous.first == fingerprint) VoiceCommandResult.Accepted(mapper.readTree(previous.second), true)
            else reject(MatchProblemCode.VOICE_CAPTURE_CONFLICT, "The capture ID already belongs to a different command")
        }
        if (engine.discoveryMode(matchId) != "authoritative")
            return reject(MatchProblemCode.MATCH_ENGINE_PILOT_SCOPE, "Voice capture requires authoritative Match Engine")
        if (envelope.action !is VoiceBatchAction) engine.clientProblem(version)?.let { return reject(it.code, it.detail) }
        if (envelope.mentions.any { mention ->
                jdbc.queryForObject("SELECT COUNT(*) FROM voice_command_mentions WHERE match_id=? AND mention_id=?", Int::class.java, matchId, mention.mentionId) != 0
            }) return reject(MatchProblemCode.VOICE_CAPTURE_CONFLICT, "A mention ID was already accepted")
        val captureIds = listOfNotNull(envelope.captureId, envelope.confirmation?.captureId)
        if (captureIds.any { captureIdentityUsed(matchId, it) }) return reject(MatchProblemCode.VOICE_CAPTURE_CONFLICT, "A capture ID was already accepted")
        val context = VoiceBatchValidation(envelope.mentions)
        val action = envelope.action
        val actionLinks: VoiceActionLinks?
        val result: Any
        if (action is VoiceBatchAction) {
            result = when (val outcome = events.appendBatch(matchId, action.body, client, version, context)) {
                EventBatchResult.NotFound -> return VoiceCommandResult.NotFound
                is EventBatchResult.Rejected -> return VoiceCommandResult.Rejected(outcome)
                is EventBatchResult.Success -> {
                    if (outcome.replayed) return reject(MatchProblemCode.VOICE_CAPTURE_CONFLICT, "The event action was already accepted")
                    outcome.response
                }
            }
            actionLinks = null
            check(context.eventLinks.size == action.body.events.size && context.mentionLinks.size == envelope.mentions.size)
        } else {
            when (val outcome = nonEvents.execute(matchId, accountId, action, envelope.utteranceStartedAt, client, version)) {
                is VoiceActionExecution.Rejected -> return outcome.result
                is VoiceActionExecution.Accepted -> {
                    result = outcome.result
                    actionLinks = outcome.links
                }
            }
            if (action is VoicePointResultAction) {
                context.eventLinks.add(VoiceEventLink(requireNotNull(actionLinks.operationId), requireNotNull(actionLinks.pointId), emptySet()))
            }
        }
        val receipt = mapper.valueToTree<JsonNode>(mapOf("captureId" to envelope.captureId, "actionKind" to action.kind, "result" to result))
        insertAcceptedCapture(matchId, accountId, envelope.captureId, envelope.transcript, envelope.utteranceStartedAt,
            action.kind, fingerprint, receipt, envelope.confirmation, actionLinks)
        context.eventLinks.forEachIndexed { index, link ->
            jdbc.update("""INSERT INTO voice_command_events (match_id,capture_id,event_id,point_id,ordinal,derived_roles)
                VALUES (?,?,?,?,?,?)""", matchId, envelope.captureId, link.eventId, link.pointId, index, mapper.writeValueAsString(link.derivedRoles))
        }
        val originalOrder = envelope.mentions.map { it.mentionId }
        context.mentionLinks.forEach { link ->
            val mention = link.mention
            jdbc.update("""INSERT INTO voice_command_mentions (match_id,capture_id,mention_id,event_id,point_id,ordinal,raw_text,resolution,role,actor_id,team_id,candidates_json,introduced_slot_id)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)""", matchId, envelope.captureId, mention.mentionId, mention.eventId, link.pointId,
                originalOrder.indexOf(mention.mentionId), mention.rawText, mention.resolution.name, mention.role.name, link.actorId, link.teamId,
                mapper.writeValueAsString(mention.candidateParticipantIds), link.introducedSlotId)
        }
        return VoiceCommandResult.Accepted(receipt, false)
    }

    /** Callers hold the match lock; capture and confirmation IDs share one identity namespace. */
    internal fun captureIdentityUsed(matchId: UUID, id: UUID): Boolean = jdbc.queryForObject(
        "SELECT COUNT(*) FROM voice_commands WHERE match_id=? AND (capture_id=? OR confirmation_capture_id=?)",
        Int::class.java, matchId, id, id,
    ) != 0

    /** The accepted typed action, provenance and receipt commit in the caller's locked transaction. */
    internal fun insertAcceptedCapture(matchId: UUID, accountId: UUID, captureId: UUID, transcript: String, utteranceStartedAt: Instant,
                                       kind: String, fingerprint: String, receipt: JsonNode,
                                       confirmation: VoiceConfirmation? = null, actionLinks: VoiceActionLinks? = null) {
        val order = checkNotNull(jdbc.queryForObject("SELECT COALESCE(MAX(accepted_order),0)+1 FROM voice_commands WHERE match_id=?", Long::class.java, matchId))
        jdbc.update("""INSERT INTO voice_commands (match_id,capture_id,account_id,transcript,utterance_started_at,action_kind,accepted_order,fingerprint,receipt_json,confirmation_capture_id,confirmation_json,action_links_json)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?)""", matchId, captureId, accountId, transcript, utteranceStartedAt.toString(),
            kind, order, fingerprint, mapper.writeValueAsString(receipt), confirmation?.captureId,
            confirmation?.let(mapper::writeValueAsString), actionLinks?.let(mapper::writeValueAsString))
    }

    @Transactional(readOnly = true)
    fun find(matchId: UUID, captureId: UUID): Map<String, Any?>? {
        if (matchRepository.findByIdAndDeletedAtIsNull(matchId) == null) return null
        return readCapture(matchId, captureId)
    }

    private fun readCapture(matchId: UUID, captureId: UUID): Map<String, Any?>? {
        return jdbc.query("""SELECT capture_id, account_id, transcript, utterance_started_at, accepted_order, fingerprint, receipt_json, confirmation_json, action_links_json FROM voice_commands
            WHERE match_id=? AND capture_id=?""", { rs, _ ->
            mapOf("captureId" to rs.getObject("capture_id"), "actorAccountId" to rs.getObject("account_id"),
                "transcript" to rs.getString("transcript"), "utteranceStartedAt" to rs.getString("utterance_started_at"),
                "acceptedOrder" to rs.getLong("accepted_order"), "requestSha256" to rs.getString("fingerprint"), "receipt" to mapper.readTree(rs.getString("receipt_json")),
                "confirmation" to rs.getString("confirmation_json")?.let(mapper::readTree),
                "actionLinks" to rs.getString("action_links_json")?.let(mapper::readTree))
        }, matchId, captureId).singleOrNull()?.let { row ->
            val mentions = jdbc.query("""SELECT m.*, e.id AS active_id, r.correction_id, r.target_participant_id,
                    CASE WHEN m.role='TO' THEN COALESCE(e.to_slot_id,e.to_participant_id)
                        ELSE COALESCE(e.from_slot_id,e.from_participant_id) END AS current_actor_id
                FROM voice_command_mentions m
                LEFT JOIN events e ON e.match_id=m.match_id AND e.id=m.event_id AND e.deleted_at IS NULL
                LEFT JOIN voice_mention_corrections r ON r.match_id=m.match_id AND r.mention_id=m.mention_id
                WHERE m.match_id=? AND m.capture_id=? ORDER BY m.ordinal""", { rs, _ ->
                val correctionId = rs.getObject("correction_id", UUID::class.java)
                val currentActor = rs.getObject("current_actor_id", UUID::class.java)
                val originalActor = rs.getObject("actor_id", UUID::class.java)
                val resolution = VoiceMentionResolution.valueOf(rs.getString("resolution"))
                val status = when {
                    rs.getObject("active_id") == null -> VoiceMentionStatus.VOID
                    resolution !in setOf(VoiceMentionResolution.AMBIGUOUS, VoiceMentionResolution.EXPLICIT_UNKNOWN) -> VoiceMentionStatus.NOT_APPLICABLE
                    currentActor != (rs.getObject("target_participant_id", UUID::class.java) ?: originalActor) -> VoiceMentionStatus.VOID
                    correctionId != null -> VoiceMentionStatus.RESOLVED
                    else -> VoiceMentionStatus.UNRESOLVED
                }
                mapOf("mentionId" to rs.getObject("mention_id"), "eventId" to rs.getObject("event_id"), "pointId" to rs.getObject("point_id"),
                    "rawText" to rs.getString("raw_text"), "resolution" to resolution.name, "role" to rs.getString("role"),
                    "actorId" to originalActor, "teamId" to rs.getObject("team_id"), "introducedSlotId" to rs.getObject("introduced_slot_id"),
                    "candidateParticipantIds" to mapper.readTree(rs.getString("candidates_json")), "currentStatus" to status.name,
                    "correctionId" to (correctionId ?: com.fasterxml.jackson.databind.node.NullNode.instance))
            }, matchId, captureId)
            val links = jdbc.query("""SELECT * FROM voice_command_events WHERE match_id=? AND capture_id=? ORDER BY ordinal""", { rs, _ ->
                mapOf("eventId" to rs.getObject("event_id"), "pointId" to rs.getObject("point_id"),
                    "derivedRoles" to mapper.readTree(rs.getString("derived_roles")))
            }, matchId, captureId)
            row + mapOf("mentions" to mentions, "events" to links)
        }
    }

    @Transactional(readOnly = true)
    fun list(matchId: UUID, limit: Int, offset: Int): List<Map<String, Any?>>? {
        if (matchRepository.findByIdAndDeletedAtIsNull(matchId) == null) return null
        return jdbc.query("""SELECT capture_id FROM voice_commands WHERE match_id=? ORDER BY accepted_order DESC LIMIT ? OFFSET ?""",
            { rs, _ -> rs.getObject("capture_id", UUID::class.java) }, matchId, limit, offset).mapNotNull { readCapture(matchId, it) }
    }
}
