package com.github.mihanizzm.ultistats.dto.response

import com.fasterxml.jackson.annotation.JsonInclude
import com.github.mihanizzm.ultistats.model.PointLineup
import io.swagger.v3.oas.annotations.media.Schema
import java.util.UUID

@JsonInclude(JsonInclude.Include.ALWAYS)
data class UnknownEventCorrectionPreview(
    val pointId: UUID,
    val teamId: UUID,
    val eventId: UUID,
    @field:Schema(description = "FROM denotes participantId on a one-player event.")
    val role: PointStarterCorrectionSide,
    val expectedUnknownParticipantId: UUID,
    val targetParticipantId: UUID,
    val lineup: PointLineup,
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true)
    val starterCorrection: PointStarterCorrectionPreview?,
    val changedEvents: List<PointStarterCorrectionEvent>,
)

data class UnknownEventCorrectionResponse(
    val logRevision: Long,
    val point: PointLineupResponse,
    val correction: UnknownEventCorrectionPreview,
)
