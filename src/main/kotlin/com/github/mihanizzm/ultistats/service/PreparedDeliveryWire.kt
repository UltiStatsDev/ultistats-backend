package com.github.mihanizzm.ultistats.service

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.mihanizzm.ultistats.dto.request.*
import com.github.mihanizzm.ultistats.controller.AnnouncementCancellationResponse
import com.github.mihanizzm.ultistats.controller.AnnouncementResponse
import com.github.mihanizzm.ultistats.controller.EndAnnouncementRequest
import com.github.mihanizzm.ultistats.controller.StartAnnouncementRequest
import com.github.mihanizzm.ultistats.dto.response.EventLogResponse
import com.github.mihanizzm.ultistats.dto.response.MatchResponse
import com.github.mihanizzm.ultistats.dto.response.PointLineupResponse
import com.github.mihanizzm.ultistats.dto.response.PointResultResponse
import com.github.mihanizzm.ultistats.dto.response.UndoCommandResponse
import com.github.mihanizzm.ultistats.dto.response.VoiceCommandReceiptResponse
import com.github.mihanizzm.ultistats.model.MatchStatus
import com.github.mihanizzm.ultistats.offline.PreparedCanonicalJson
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.media.DiscriminatorMapping
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.UUID

internal const val PREPARED_MAX_COUNTER = 9007199254740991L

internal data class PreparedCommandV1(
    val preparationId: UUID, val commandId: UUID, val ordinal: Long,
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED, types = ["string", "null"], format = "uuid") val predecessor: UUID?,
    val expected: PreparedPositionV1, val capturedAt: Instant, val protocolVersion: Int,
    val engineVersion: String, val pointLineupCapability: Int, val action: PreparedDeliveryAction,
)

@Schema(oneOf = [PreparedStart::class, PreparedBatch::class, PreparedEnd::class, PreparedLineupConfirm::class,
    PreparedPointResult::class, PreparedUndo::class, PreparedAnnouncementStart::class, PreparedAnnouncementEnd::class,
    PreparedAnnouncementCancel::class, PreparedVoice::class, PreparedVoiceCorrection::class], discriminatorProperty = "kind", discriminatorMapping = [
    DiscriminatorMapping(value = "START", schema = PreparedStart::class), DiscriminatorMapping(value = "EVENT_BATCH", schema = PreparedBatch::class),
    DiscriminatorMapping(value = "END", schema = PreparedEnd::class),
    DiscriminatorMapping(value = "LINEUP_CONFIRM", schema = PreparedLineupConfirm::class),
    DiscriminatorMapping(value = "POINT_RESULT", schema = PreparedPointResult::class),
    DiscriminatorMapping(value = "UNDO", schema = PreparedUndo::class),
    DiscriminatorMapping(value = "ANNOUNCEMENT_START", schema = PreparedAnnouncementStart::class),
    DiscriminatorMapping(value = "ANNOUNCEMENT_END", schema = PreparedAnnouncementEnd::class),
    DiscriminatorMapping(value = "ANNOUNCEMENT_CANCEL", schema = PreparedAnnouncementCancel::class),
    DiscriminatorMapping(value = "VOICE", schema = PreparedVoice::class),
    DiscriminatorMapping(value = "VOICE_CORRECTION", schema = PreparedVoiceCorrection::class),
])
internal sealed interface PreparedDeliveryAction { val kind: PreparedActionKind }
internal data class PreparedStart(val timestamp: Instant, val firstPullingTeamId: UUID) : PreparedDeliveryAction {
    @get:Schema(allowableValues = ["START"]) override val kind = PreparedActionKind.START
}
internal data class PreparedBatch(val body: CreateEventBatchRequest) : PreparedDeliveryAction {
    @get:Schema(allowableValues = ["EVENT_BATCH"]) override val kind = PreparedActionKind.EVENT_BATCH
}
internal data class PreparedEnd(val timestamp: Instant) : PreparedDeliveryAction {
    @get:Schema(allowableValues = ["END"]) override val kind = PreparedActionKind.END
}

internal sealed interface PreparedControlAction : PreparedDeliveryAction
internal data class PreparedLineupConfirm(
    val pointId: UUID,
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED, types = ["integer", "null"], format = "int64", minimum = "0", maximum = "9007199254740991")
    val expectedLineupRevision: Long?,
    val selection: List<ConfirmPointLineupTeam>,
) : PreparedControlAction {
    @get:Schema(allowableValues = ["LINEUP_CONFIRM"]) override val kind = PreparedActionKind.LINEUP_CONFIRM
}
internal data class PreparedPointResultBody(
    val operationId: UUID,
    val scoringTeamId: UUID,
    @field:Schema(minimum = "0", maximum = "9007199254740991") val expectedLogRevision: Long,
    @field:Schema(type = "integer", format = "int32", minimum = "0", maximum = "2147483647") val expectedLastSequenceNumber: Long,
    val occurredAt: Instant,
)
internal data class PreparedPointResult(val pointId: UUID, val body: PreparedPointResultBody) : PreparedControlAction {
    @get:Schema(allowableValues = ["POINT_RESULT"]) override val kind = PreparedActionKind.POINT_RESULT
}
internal data class PreparedUndo(val body: UndoEventRequest) : PreparedControlAction {
    @get:Schema(allowableValues = ["UNDO"]) override val kind = PreparedActionKind.UNDO
}
internal data class PreparedAnnouncementStart(val body: StartAnnouncementRequest) : PreparedControlAction {
    @get:Schema(allowableValues = ["ANNOUNCEMENT_START"]) override val kind = PreparedActionKind.ANNOUNCEMENT_START
}
internal data class PreparedAnnouncementEnd(val announcementId: UUID, val body: EndAnnouncementRequest) : PreparedControlAction {
    @get:Schema(allowableValues = ["ANNOUNCEMENT_END"]) override val kind = PreparedActionKind.ANNOUNCEMENT_END
}
internal data class PreparedAnnouncementCancel(val announcementId: UUID) : PreparedControlAction {
    @get:Schema(allowableValues = ["ANNOUNCEMENT_CANCEL"]) override val kind = PreparedActionKind.ANNOUNCEMENT_CANCEL
}

internal data class PreparedVoice(
    @field:Schema(description = "Exact frozen UTF-8 JSON string for the existing voice command body") val wire: String,
) : PreparedDeliveryAction {
    @get:Schema(allowableValues = ["VOICE"]) override val kind = PreparedActionKind.VOICE
}
internal data class PreparedVoiceCorrection(
    val mentionId: UUID,
    @field:Schema(description = "Exact frozen UTF-8 JSON string for the existing linked correction body") val wire: String,
) : PreparedDeliveryAction {
    @get:Schema(allowableValues = ["VOICE_CORRECTION"]) override val kind = PreparedActionKind.VOICE_CORRECTION
}

@JsonInclude(JsonInclude.Include.NON_NULL)
internal data class PreparedCanonicalLinks(
    val eventIds: List<UUID>? = null, val pointId: UUID? = null, val nextPointId: UUID? = null,
    val startTimestamp: Instant? = null, val endTimestamp: Instant? = null,
    val announcementId: UUID? = null, val announcementEndedAt: Instant? = null,
    val removedEventId: UUID? = null, val lineupRevision: Long? = null,
    val captureId: UUID? = null, val correctionId: UUID? = null,
)
internal data class PreparedReceiptV1(
    val preparationId: UUID, val commandId: UUID, val ordinal: Long,
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED, types = ["string", "null"], format = "uuid") val predecessor: UUID?,
    val actionKind: PreparedActionKind, val requestFingerprint: String, val committedAt: Instant,
    @field:Schema(oneOf = [MatchResponse::class, EventLogResponse::class, PointLineupResponse::class, PointResultResponse::class,
        UndoCommandResponse::class, AnnouncementResponse::class, AnnouncementCancellationResponse::class,
        VoiceCommandReceiptResponse::class, VoiceMentionCorrectionResponse::class]) val result: Any,
    val after: PreparedPositionV1, val canonicalLinks: PreparedCanonicalLinks,
)
internal data class PreparedHeadV1(val ordinal: Long,
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED, types = ["string", "null"], format = "uuid") val commandId: UUID?, val stateFingerprint: String)
internal data class PreparedResumeRequest(val requestId: UUID, val preparationId: UUID, val browserProfileId: UUID, val expectedHead: PreparedHeadV1)
internal data class PreparedResumeResponse(val preparationId: UUID, val head: PreparedHeadV1, val position: PreparedPositionV1)

@Component
internal class PreparedDeliveryWire(private val mapper: ObjectMapper) {
    fun command(bytes: ByteArray): PreparedCommandV1 = decode(bytes) { root ->
        root.fieldsExactly("preparationId", "commandId", "ordinal", "predecessor", "expected", "capturedAt",
            "protocolVersion", "engineVersion", "pointLineupCapability", "action")
        val expected = root["expected"]
        expected.fieldsExactly("status", "logRevision", "lastSequenceNumber", "activeTailId", "pointId", "lineupRevision", "stateFingerprint")
        val position = PreparedPositionV1(MatchStatus.valueOf(expected["status"].text()), expected["logRevision"].number(),
            expected["lastSequenceNumber"].int(), expected["activeTailId"].uuidOrNull(), expected["pointId"].uuidOrNull(),
            expected["lineupRevision"].takeUnless(JsonNode::isNull)?.number(), expected["stateFingerprint"].digest())
        PreparedCommandV1(root["preparationId"].uuid(), root["commandId"].uuid(), root["ordinal"].number().also { require(it > 0) },
            root["predecessor"].uuidOrNull(), position, root["capturedAt"].instant(), root["protocolVersion"].int(),
            root["engineVersion"].text().also { require(it.length in 1..32) }, root["pointLineupCapability"].int(), action(root["action"]))
    }

    fun resume(bytes: ByteArray): PreparedResumeRequest = decode(bytes) { root ->
        root.fieldsExactly("requestId", "preparationId", "browserProfileId", "expectedHead")
        val head = root["expectedHead"]
        head.fieldsExactly("ordinal", "commandId", "stateFingerprint")
        val expected = PreparedHeadV1(head["ordinal"].number(), head["commandId"].uuidOrNull(), head["stateFingerprint"].digest())
        require((expected.ordinal == 0L) == (expected.commandId == null))
        PreparedResumeRequest(root["requestId"].uuid(), root["preparationId"].uuid(), root["browserProfileId"].uuid(), expected)
    }

    private fun action(node: JsonNode): PreparedDeliveryAction = when (PreparedActionKind.valueOf(node.path("kind").text())) {
        PreparedActionKind.START -> {
            node.fieldsExactly("kind", "timestamp", "firstPullingTeamId")
            PreparedStart(node["timestamp"].instant(), node["firstPullingTeamId"].uuid())
        }
        PreparedActionKind.END -> {
            node.fieldsExactly("kind", "timestamp")
            PreparedEnd(node["timestamp"].instant())
        }
        PreparedActionKind.EVENT_BATCH -> {
            node.fieldsExactly("kind", "body")
            PreparedBatch(batch(node["body"]))
        }
        PreparedActionKind.LINEUP_CONFIRM -> {
            node.fieldsExactly("kind", "pointId", "expectedLineupRevision", "selection")
            val selection = node["selection"]
            require(selection.isArray)
            val teams = selection.map { team ->
                team.fieldsExactly("teamId", "entries")
                require(team["entries"].isArray)
                ConfirmPointLineupTeam(team["teamId"].uuid(), team["entries"].map { entry ->
                    when (entry.path("kind").text()) {
                        "PLAYER" -> { entry.fieldsExactly("kind", "participantId"); ConfirmPointLineupPlayer(entry["participantId"].uuid()) }
                        "TEMPORARY" -> { entry.fieldsExactly("kind", "slotId", "number"); ConfirmPointLineupTemporary(entry["slotId"].uuid(), entry["number"].int()) }
                        else -> error("Unknown lineup entry")
                    }
                })
            }
            PreparedLineupConfirm(node["pointId"].uuid(), node["expectedLineupRevision"].takeUnless(JsonNode::isNull)?.number(), teams)
        }
        PreparedActionKind.POINT_RESULT -> {
            node.fieldsExactly("kind", "pointId", "body")
            val body = node["body"]
            body.fieldsExactly("operationId", "scoringTeamId", "expectedLogRevision", "expectedLastSequenceNumber", "occurredAt")
            PreparedPointResult(node["pointId"].uuid(), PreparedPointResultBody(body["operationId"].uuid(), body["scoringTeamId"].uuid(),
                body["expectedLogRevision"].number(), body["expectedLastSequenceNumber"].int().toLong(), body["occurredAt"].instant()))
        }
        PreparedActionKind.UNDO -> {
            node.fieldsExactly("kind", "body")
            val body = node["body"]
            body.fieldsExactly("commandId", "expectedLastEventId", "expectedLogRevision")
            PreparedUndo(UndoEventRequest(body["commandId"].uuid(), body["expectedLastEventId"].uuid(), body["expectedLogRevision"].number()))
        }
        PreparedActionKind.ANNOUNCEMENT_START -> {
            node.fieldsExactly("kind", "body")
            val body = node["body"]
            body.fieldsExactly("id", "startedAt", optional = setOf("teamId"))
            PreparedAnnouncementStart(StartAnnouncementRequest(body["id"].uuid(), body.get("teamId")?.uuidOrNull(), body["startedAt"].instant()))
        }
        PreparedActionKind.ANNOUNCEMENT_END -> {
            node.fieldsExactly("kind", "announcementId", "body")
            node["body"].fieldsExactly("endedAt")
            PreparedAnnouncementEnd(node["announcementId"].uuid(), EndAnnouncementRequest(node["body"]["endedAt"].instant()))
        }
        PreparedActionKind.ANNOUNCEMENT_CANCEL -> {
            node.fieldsExactly("kind", "announcementId")
            PreparedAnnouncementCancel(node["announcementId"].uuid())
        }
        PreparedActionKind.VOICE -> {
            node.fieldsExactly("kind", "wire")
            PreparedVoice(node["wire"].innerWire())
        }
        PreparedActionKind.VOICE_CORRECTION -> {
            node.fieldsExactly("kind", "mentionId", "wire")
            PreparedVoiceCorrection(node["mentionId"].uuid(), node["wire"].innerWire())
        }
    }

    private fun batch(node: JsonNode, decoded: CreateEventBatchRequest? = null): CreateEventBatchRequest {
        node.fieldsExactly("expectedLastSequenceNumber", "expectedLogRevision", "events")
        node["expectedLastSequenceNumber"].int(); node["expectedLogRevision"].number()
        require(node["events"].isArray && node["events"].size() in 1..100)
        val body = decoded ?: mapper.treeToValue(node, CreateEventBatchRequest::class.java)
        body.events.forEachIndexed { index, event ->
            val raw = node["events"][index]
            val fields = when (event) {
                is OnePlayerEventRequest -> setOf("participantId")
                is TwoPlayerEventRequest -> setOf("fromParticipantId", "toParticipantId")
                is TeamEventRequest -> setOf("teamId")
                is AnnouncementStartRequest, is SystemEventRequest -> emptySet()
                null -> error("Missing event")
            }
            val optional = when (event) {
                is TwoPlayerEventRequest -> setOf("createIncomingReserve")
                is AnnouncementStartRequest -> setOf("teamId")
                else -> emptySet()
            }
            raw.fieldsExactly(*(setOf("eventId", "type", "occurredAt") + fields).toTypedArray(), optional = optional)
            raw["eventId"].uuid(); raw["type"].text(); raw["occurredAt"].instant()
            fields.forEach { raw[it].uuid() }
            raw.get("teamId")?.let { if (event is AnnouncementStartRequest) it.uuidOrNull() }
            raw.get("createIncomingReserve")?.let { require(it.isBoolean) }
        }
        return body
    }

    /** Additional prepared-v1 raw scalar validation; the ordinary decoder owns the actual voice contract. */
    fun voice(bytes: ByteArray, service: VoiceCommandService): VoiceBatchEnvelope = decode(bytes) { root ->
        val typed = service.decode(bytes)
        root.fieldsExactly("captureId", "transcript", "utteranceStartedAt", "action", optional = setOf("mentions", "confirmation"))
        root["captureId"].uuid(); root["transcript"].text(); root["utteranceStartedAt"].instant()
        root.get("mentions")?.forEach { mention ->
            mention.fieldsExactly("mentionId", "rawText", "resolution", "eventId", "role", "candidateParticipantIds")
            mention["mentionId"].uuid(); mention["eventId"].uuid(); mention["rawText"].text(); mention["resolution"].text(); mention["role"].text()
            require(mention["candidateParticipantIds"].isArray); mention["candidateParticipantIds"].forEach { it.uuid() }
        }
        root.get("confirmation")?.let { confirmation ->
            confirmation.fieldsExactly("captureId", "text", "startedAt")
            confirmation["captureId"].uuid(); confirmation["text"].text(); confirmation["startedAt"].instant()
        }
        val action = root["action"]; val body = action.get("body")
        when (val operation = typed.action) {
            is VoiceBatchAction -> batch(body, operation.body)
            is VoiceUndoAction -> {
                body.fieldsExactly("commandId", "expectedLastEventId", "expectedLogRevision")
                body["commandId"].uuid(); body["expectedLastEventId"].uuid(); body["expectedLogRevision"].number()
            }
            is VoicePointResultAction -> {
                action["pointId"].uuid(); body.fieldsExactly("operationId", "scoringTeamId", "expectedLogRevision", "expectedLastSequenceNumber")
                body["operationId"].uuid(); body["scoringTeamId"].uuid(); body["expectedLogRevision"].number(); body["expectedLastSequenceNumber"].int()
            }
            is VoiceAnnouncementStartAction -> {
                body.fieldsExactly("id", "startedAt", optional = setOf("teamId"))
                body["id"].uuid(); body["startedAt"].instant(); body.get("teamId")?.uuidOrNull()
            }
            is VoiceAnnouncementEndAction -> { action["announcementId"].uuid(); body.fieldsExactly("endedAt"); body["endedAt"].instant() }
            is VoiceAnnouncementCancelAction -> action["announcementId"].uuid()
        }
        typed
    }

    fun correction(bytes: ByteArray, service: VoiceMentionCorrectionService): VoiceMentionCorrectionRequest = decode(bytes) { root ->
        val typed = service.decode(bytes)
        root.get("voiceCapture")?.get("utteranceStartedAt")?.instant()
        typed
    }

    private fun JsonNode.innerWire(): String = text().also { require(it.toByteArray(Charsets.UTF_8).size in 1..262144) }

    private fun <T> decode(bytes: ByteArray, convert: (JsonNode) -> T): T = try {
        require(bytes.size in 1..524288)
        convert(PreparedCanonicalJson.parse(bytes))
    } catch (problem: PreparedPermitProblem) { throw problem }
    catch (_: Exception) { throw PreparedPermitProblem(HttpStatus.BAD_REQUEST, "PREPARED_REQUEST_INVALID", "Invalid prepared command request") }

    private fun JsonNode.fieldsExactly(vararg required: String, optional: Set<String> = emptySet()) {
        val fields = fieldNames().asSequence().toSet()
        require(isObject && fields.containsAll(required.toSet()) && fields.all { it in required || it in optional })
    }
    private fun JsonNode.text(): String = requireNotNull(textValue())
    private fun JsonNode.uuid(): UUID = UUID.fromString(text()).also { require(it.toString() == text()) }
    private fun JsonNode.uuidOrNull() = takeUnless(JsonNode::isNull)?.uuid()
    private fun JsonNode.number(): Long = longValue().also { require(isIntegralNumber && canConvertToLong() && it in 0..PREPARED_MAX_COUNTER) }
    private fun JsonNode.int(): Int = number().also { require(it <= Int.MAX_VALUE) }.toInt()
    private fun JsonNode.instant(): Instant = Instant.parse(text()).also { require(text().endsWith("Z")) }
    private fun JsonNode.digest(): String = text().also { require(it.matches(Regex("[a-f0-9]{64}"))) }
}
