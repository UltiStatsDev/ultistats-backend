package com.github.mihanizzm.ultistats.dto.response

import com.github.mihanizzm.ultistats.controller.AnnouncementResponse
import com.github.mihanizzm.ultistats.controller.AnnouncementCancellationResponse
import com.github.mihanizzm.ultistats.service.VoiceActionLinks
import com.github.mihanizzm.ultistats.service.VoiceConfirmation
import com.github.mihanizzm.ultistats.service.VoiceMentionResolution
import com.github.mihanizzm.ultistats.service.VoiceMentionCorrectionResponse
import com.github.mihanizzm.ultistats.service.VoiceMentionStatus
import io.swagger.v3.oas.annotations.media.DiscriminatorMapping
import com.github.mihanizzm.ultistats.service.VoiceMentionRole
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant
import java.util.UUID

/** Public schema for the protected voice API's immutable stored receipt. */
@Schema(oneOf = [VoiceBatchReceiptResponse::class, VoiceUndoReceiptResponse::class, VoicePointResultReceiptResponse::class,
    VoiceAnnouncementReceiptResponse::class, VoiceAnnouncementCancelReceiptResponse::class, VoiceMentionCorrectionReceiptResponse::class],
    discriminatorProperty = "actionKind", discriminatorMapping = [
        DiscriminatorMapping(value = "EVENT_BATCH", schema = VoiceBatchReceiptResponse::class),
        DiscriminatorMapping(value = "UNDO", schema = VoiceUndoReceiptResponse::class),
        DiscriminatorMapping(value = "POINT_RESULT", schema = VoicePointResultReceiptResponse::class),
        DiscriminatorMapping(value = "ANNOUNCEMENT_START", schema = VoiceAnnouncementReceiptResponse::class),
        DiscriminatorMapping(value = "ANNOUNCEMENT_END", schema = VoiceAnnouncementReceiptResponse::class),
        DiscriminatorMapping(value = "ANNOUNCEMENT_CANCEL", schema = VoiceAnnouncementCancelReceiptResponse::class),
        DiscriminatorMapping(value = "MENTION_CORRECTION", schema = VoiceMentionCorrectionReceiptResponse::class),
    ])
sealed interface VoiceCommandReceiptResponse

data class VoiceBatchReceiptResponse(
    val captureId: UUID,
    @field:Schema(allowableValues = ["EVENT_BATCH"]) val actionKind: String,
    val result: EventLogResponse,
) : VoiceCommandReceiptResponse

data class VoiceUndoReceiptResponse(
    val captureId: UUID,
    @field:Schema(allowableValues = ["UNDO"]) val actionKind: String,
    val result: UndoCommandResponse,
) : VoiceCommandReceiptResponse

data class VoicePointResultReceiptResponse(
    val captureId: UUID,
    @field:Schema(allowableValues = ["POINT_RESULT"]) val actionKind: String,
    val result: PointResultResponse,
) : VoiceCommandReceiptResponse

data class VoiceAnnouncementReceiptResponse(
    val captureId: UUID,
    @field:Schema(allowableValues = ["ANNOUNCEMENT_START", "ANNOUNCEMENT_END"]) val actionKind: String,
    val result: AnnouncementResponse,
) : VoiceCommandReceiptResponse

data class VoiceAnnouncementCancelReceiptResponse(
    val captureId: UUID,
    @field:Schema(allowableValues = ["ANNOUNCEMENT_CANCEL"]) val actionKind: String,
    val result: AnnouncementCancellationResponse,
) : VoiceCommandReceiptResponse

data class VoiceMentionCorrectionReceiptResponse(
    val captureId: UUID,
    @field:Schema(allowableValues = ["MENTION_CORRECTION"]) val actionKind: String,
    val result: VoiceMentionCorrectionResponse,
) : VoiceCommandReceiptResponse

data class VoiceEventLinkResponse(val eventId: UUID, val pointId: UUID, val derivedRoles: Set<VoiceMentionRole>)

data class VoiceMentionLinkResponse(
    val mentionId: UUID,
    val eventId: UUID,
    val pointId: UUID,
    val rawText: String,
    val resolution: VoiceMentionResolution,
    val role: VoiceMentionRole,
    val actorId: UUID,
    val teamId: UUID,
    val introducedSlotId: UUID?,
    val candidateParticipantIds: List<UUID>,
    val currentStatus: VoiceMentionStatus,
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED, types = ["string", "null"], format = "uuid")
    val correctionId: UUID?,
)

data class VoiceCommandReadResponse(
    val captureId: UUID,
    val actorAccountId: UUID,
    val transcript: String,
    val utteranceStartedAt: Instant,
    val acceptedOrder: Long,
    @field:Schema(description = "Lowercase SHA-256 of the exact accepted UTF-8 command body", pattern = "[a-f0-9]{64}")
    val requestSha256: String,
    val receipt: VoiceCommandReceiptResponse,
    val confirmation: VoiceConfirmation?,
    val actionLinks: VoiceActionLinks?,
    val mentions: List<VoiceMentionLinkResponse>,
    val events: List<VoiceEventLinkResponse>,
)
