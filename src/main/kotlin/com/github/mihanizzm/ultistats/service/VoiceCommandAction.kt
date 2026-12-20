package com.github.mihanizzm.ultistats.service

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.github.mihanizzm.ultistats.controller.EndAnnouncementRequest
import com.github.mihanizzm.ultistats.controller.StartAnnouncementRequest
import com.github.mihanizzm.ultistats.dto.request.CreateEventBatchRequest
import com.github.mihanizzm.ultistats.dto.request.PutPointResultRequest
import com.github.mihanizzm.ultistats.dto.request.UndoEventRequest
import io.swagger.v3.oas.annotations.media.DiscriminatorMapping
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant
import java.util.UUID

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
@JsonSubTypes(
    JsonSubTypes.Type(VoiceBatchAction::class, name = "EVENT_BATCH"),
    JsonSubTypes.Type(VoiceUndoAction::class, name = "UNDO"),
    JsonSubTypes.Type(VoicePointResultAction::class, name = "POINT_RESULT"),
    JsonSubTypes.Type(VoiceAnnouncementStartAction::class, name = "ANNOUNCEMENT_START"),
    JsonSubTypes.Type(VoiceAnnouncementEndAction::class, name = "ANNOUNCEMENT_END"),
    JsonSubTypes.Type(VoiceAnnouncementCancelAction::class, name = "ANNOUNCEMENT_CANCEL"),
)
@Schema(oneOf = [VoiceBatchAction::class, VoiceUndoAction::class, VoicePointResultAction::class,
    VoiceAnnouncementStartAction::class, VoiceAnnouncementEndAction::class, VoiceAnnouncementCancelAction::class],
    discriminatorProperty = "kind", discriminatorMapping = [
        DiscriminatorMapping(value = "EVENT_BATCH", schema = VoiceBatchAction::class),
        DiscriminatorMapping(value = "UNDO", schema = VoiceUndoAction::class),
        DiscriminatorMapping(value = "POINT_RESULT", schema = VoicePointResultAction::class),
        DiscriminatorMapping(value = "ANNOUNCEMENT_START", schema = VoiceAnnouncementStartAction::class),
        DiscriminatorMapping(value = "ANNOUNCEMENT_END", schema = VoiceAnnouncementEndAction::class),
        DiscriminatorMapping(value = "ANNOUNCEMENT_CANCEL", schema = VoiceAnnouncementCancelAction::class),
    ])
sealed interface VoiceAction {
    val kind: String
}

data class VoiceBatchAction(val body: CreateEventBatchRequest) : VoiceAction {
    @get:Schema(allowableValues = ["EVENT_BATCH"]) override val kind = "EVENT_BATCH"
}
data class VoiceUndoAction(val body: UndoEventRequest) : VoiceAction {
    @get:Schema(allowableValues = ["UNDO"]) override val kind = "UNDO"
}
data class VoicePointResultAction(val pointId: UUID, val body: PutPointResultRequest) : VoiceAction {
    @get:Schema(allowableValues = ["POINT_RESULT"]) override val kind = "POINT_RESULT"
}
data class VoiceAnnouncementStartAction(val body: StartAnnouncementRequest) : VoiceAction {
    @get:Schema(allowableValues = ["ANNOUNCEMENT_START"]) override val kind = "ANNOUNCEMENT_START"
}
data class VoiceAnnouncementEndAction(val announcementId: UUID, val body: EndAnnouncementRequest) : VoiceAction {
    @get:Schema(allowableValues = ["ANNOUNCEMENT_END"]) override val kind = "ANNOUNCEMENT_END"
}
data class VoiceAnnouncementCancelAction(val announcementId: UUID) : VoiceAction {
    @get:Schema(allowableValues = ["ANNOUNCEMENT_CANCEL"]) override val kind = "ANNOUNCEMENT_CANCEL"
}

data class VoiceConfirmation(val captureId: UUID, val text: String, val startedAt: Instant)

data class VoiceActionLinks(
    val commandId: UUID? = null,
    val removedEventId: UUID? = null,
    val operationId: UUID? = null,
    val pointId: UUID? = null,
    val announcementId: UUID? = null,
)
