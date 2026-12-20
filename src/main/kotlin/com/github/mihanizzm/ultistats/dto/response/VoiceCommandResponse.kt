package com.github.mihanizzm.ultistats.dto.response

import com.github.mihanizzm.ultistats.service.VoiceMentionResolution
import com.github.mihanizzm.ultistats.service.VoiceMentionRole
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant
import java.util.UUID

/** Public schema for the protected voice API's immutable stored receipt. */
data class VoiceBatchReceiptResponse(
    val captureId: UUID,
    @field:Schema(allowableValues = ["EVENT_BATCH"]) val actionKind: String,
    val result: EventLogResponse,
)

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
)

data class VoiceCommandReadResponse(
    val captureId: UUID,
    val actorAccountId: UUID,
    val transcript: String,
    val utteranceStartedAt: Instant,
    val acceptedOrder: Long,
    @field:Schema(description = "Lowercase SHA-256 of the exact accepted UTF-8 POST body", pattern = "[a-f0-9]{64}")
    val requestSha256: String,
    val receipt: VoiceBatchReceiptResponse,
    val mentions: List<VoiceMentionLinkResponse>,
    val events: List<VoiceEventLinkResponse>,
)
