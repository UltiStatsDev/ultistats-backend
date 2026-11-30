package com.github.mihanizzm.ultistats.dto.request

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.JsonDeserializer
import com.fasterxml.jackson.databind.annotation.JsonDeserialize
import com.github.mihanizzm.ultistats.dto.response.PointStarterCorrectionSide
import io.swagger.v3.oas.annotations.media.Schema
import java.util.UUID

data class UnknownEventCorrectionRequest(
    @field:JsonDeserialize(using = PointLineupUuidDeserializer::class)
    val eventId: UUID,
    @field:JsonDeserialize(using = CorrectionRoleDeserializer::class)
    val role: PointStarterCorrectionSide,
    @field:JsonDeserialize(using = PointLineupUuidDeserializer::class)
    val expectedUnknownParticipantId: UUID,
    @field:JsonDeserialize(using = PointLineupUuidDeserializer::class)
    val targetParticipantId: UUID,
    @field:JsonDeserialize(using = PointLineupUuidDeserializer::class)
    val expectedClosingEventId: UUID,
    @param:JsonProperty(required = true)
    @param:JsonSetter(nulls = Nulls.FAIL)
    @field:JsonDeserialize(using = UndoLogRevisionDeserializer::class)
    @field:Schema(minimum = "0")
    val expectedLogRevision: Long,
    @param:JsonProperty(required = true)
    @param:JsonSetter(nulls = Nulls.FAIL)
    @field:JsonDeserialize(using = UndoLogRevisionDeserializer::class)
    @field:Schema(minimum = "0")
    val expectedLineupRevision: Long,
    @field:JsonDeserialize(using = PointLineupUuidDeserializer::class)
    val wrongStarterId: UUID? = null,
)

class CorrectionRoleDeserializer : JsonDeserializer<PointStarterCorrectionSide>() {
    override fun deserialize(parser: JsonParser, context: DeserializationContext): PointStarterCorrectionSide {
        if (parser.currentToken() == JsonToken.VALUE_STRING) {
            PointStarterCorrectionSide.entries.firstOrNull { it.name == parser.text }?.let { return it }
        }
        return context.reportInputMismatch(PointStarterCorrectionSide::class.java, "role must be FROM or TO")
    }
}
