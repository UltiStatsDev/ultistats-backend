package com.github.mihanizzm.ultistats.controller

import com.fasterxml.jackson.databind.JsonNode
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestPropertySource
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals

@TestPropertySource(properties = [
    "ultistats.match.engine.authoritative.enabled=true",
    "ultistats.match.engine.pilot.match-id=",
    "ultistats.match.engine.pilot.pulling-team-id=",
    "ultistats.point-results.write-enabled=true",
    "ultistats.announcements.write-enabled=true",
])
class VoiceActionsHttpTest : MatchEnginePilotFixture() {
    @Autowired private lateinit var fixtureJdbc: JdbcTemplate
    private val path get() = "$v1/voice-commands"
    private fun read() = response(send("GET", journal), 200)
    private fun post(body: Any, version: String? = "0.5.3") = send("POST", path, body, login, version)
    private fun start() = response(send("POST", "$v1/start",
        mapOf("timestamp" to at.toString(), "firstPullingTeamId" to pulling), login, "0.5.3"), 200)
    private fun capture(action: Map<String, Any>, time: Instant = at) = mapOf(
        "captureId" to UUID.randomUUID(), "transcript" to "Исходная фраза", "utteranceStartedAt" to time.toString(), "action" to action,
    )
    private fun receipt(envelope: Map<String, Any>): JsonNode {
        val first = response(post(envelope), 201)
        assertEquals(first, response(post(envelope, null), 200))
        assertEquals(first, response(send("GET", "$path/${envelope.getValue("captureId")}", session = login), 200)["receipt"])
        assertEquals(409, post(envelope + ("transcript" to "Другая фраза")).statusCode())
        return first["result"]
    }

    @Test
    fun `standalone actions retain ordinary bodies and cannot be reattached`() {
        start()
        val id = UUID.randomUUID()
        val start = capture(mapOf("kind" to "ANNOUNCEMENT_START", "body" to mapOf("id" to id, "startedAt" to at.toString())))
        assertEquals(id.toString(), receipt(start)["id"].asText())
        val end = at.plusSeconds(5)
        val ending = capture(mapOf("kind" to "ANNOUNCEMENT_END", "announcementId" to id, "body" to mapOf("endedAt" to end.toString())), end)
        assertEquals(end.toString(), receipt(ending)["endedAt"].asText())
        assertEquals(409, post(ending + ("captureId" to UUID.randomUUID())).statusCode())
        val open = UUID.randomUUID()
        val openTime = end.plusSeconds(1)
        val ordinary = mapOf("id" to open, "startedAt" to openTime.toString())
        response(send("POST", "$v1/announcements", ordinary, login, "0.5.3"), 201)
        val attach = capture(mapOf("kind" to "ANNOUNCEMENT_START", "body" to ordinary), openTime)
        assertEquals("VOICE_CAPTURE_CONFLICT", response(post(attach), 409)["code"].asText())
        val cancelling = capture(mapOf("kind" to "ANNOUNCEMENT_CANCEL", "announcementId" to open), openTime)
        assertEquals(open.toString(), receipt(cancelling)["id"].asText())
        assertEquals(409, post(cancelling + ("captureId" to UUID.randomUUID())).statusCode())
        assertEquals(3, count("voice_commands"))
    }

    @Test
    fun `applied undo and dedicated point result preserve receipts and original speech timestamp`() {
        start()
        val pull = event("PULL", puller)
        val pickup = event("PICKUP", receiver)
        val opening = response(send("POST", "$journal/batch", batch(read(), pull, pickup), login, "0.5.3"), 201)
        val undoBody = mapOf("commandId" to UUID.randomUUID(), "expectedLastEventId" to pickup.getValue("eventId"),
            "expectedLogRevision" to opening["logRevision"].asLong())
        val undo = capture(mapOf("kind" to "UNDO", "body" to undoBody))
        assertEquals(pickup.getValue("eventId").toString(), receipt(undo)["removedEventId"].asText())
        assertEquals("VOICE_CAPTURE_CONFLICT", response(post(undo + ("captureId" to UUID.randomUUID())), 409)["code"].asText())
        val rejected = capture(mapOf("kind" to "UNDO", "body" to (undoBody + ("commandId" to UUID.randomUUID()))))
        val rejection = response(post(rejected), 409)["commandResult"]
        assertEquals("REJECTED", rejection["outcome"].asText())
        assertEquals(rejection, response(post(rejected), 409)["commandResult"])
        assertEquals(rejection, response(send("GET", "$journal/undo/${rejection["commandId"].asText()}", session = login), 200))
        assertEquals(404, send("GET", "$path/${rejected.getValue("captureId")}", session = login).statusCode())
        assertEquals(1, count("voice_commands"))
        assertEquals(2, count("undo_command_receipts"))
        val point = response(send("GET", "$v1/point-lineups"), 200)["points"].last()["pointId"].asText()
        val base = read()
        val body = mapOf("operationId" to UUID.randomUUID(), "scoringTeamId" to receiving,
            "expectedLogRevision" to base["logRevision"].asLong(), "expectedLastSequenceNumber" to base["lastSequenceNumber"].asLong())
        val speech = at.plusNanos(123456789)
        val confirmation = mapOf("captureId" to UUID.randomUUID(), "text" to "Да", "startedAt" to speech.plusSeconds(2).toString())
        val closing = capture(mapOf("kind" to "POINT_RESULT", "pointId" to point, "body" to body), speech) + ("confirmation" to confirmation)
        assertEquals(400, post(closing + ("confirmation" to confirmation + ("captureId" to closing.getValue("captureId")))).statusCode())
        val result = receipt(closing)
        assertEquals(speech.toString(), result["marker"]["occurredAt"].asText())
        assertEquals(409, post(closing + ("captureId" to UUID.randomUUID()) + ("confirmation" to confirmation + ("captureId" to UUID.randomUUID()))).statusCode())
        val metadata = response(send("GET", "$path/${closing.getValue("captureId")}", session = login), 200)
        assertEquals(confirmation.getValue("captureId").toString(), metadata["confirmation"]["captureId"].asText())
        assertEquals(body.getValue("operationId").toString(), metadata["actionLinks"]["operationId"].asText())
        assertEquals(point, metadata["actionLinks"]["pointId"].asText())
        assertEquals(body.getValue("operationId").toString(), metadata["events"].single()["eventId"].asText())
        val nextPull = event("PULL", receiver) + ("occurredAt" to speech.plusSeconds(1).toString())
        response(send("POST", "$journal/batch", batch(read(), nextPull), login, "0.5.3"), 201)
        assertEquals(result, response(post(closing, null), 200)["result"])
        val nextBase = read()
        val late = capture(mapOf("kind" to "POINT_RESULT", "pointId" to result["nextPointId"].asText(), "body" to
            (body + mapOf("operationId" to UUID.randomUUID(), "expectedLogRevision" to nextBase["logRevision"].asLong(),
                "expectedLastSequenceNumber" to nextBase["lastSequenceNumber"].asLong()))), speech)
        assertEquals(409, post(late).statusCode())
        assertEquals(nextBase, read())
        assertEquals(2, count("voice_commands"))
    }

    @Test
    fun `metadata failure rolls back accepted inner undo receipt and event removal`() {
        start()
        val pull = event("PULL", puller)
        val pickup = event("PICKUP", receiver)
        val opening = response(send("POST", "$journal/batch", batch(read(), pull, pickup), login, "0.5.3"), 201)
        val commandId = UUID.randomUUID()
        val body = mapOf("commandId" to commandId, "expectedLastEventId" to pickup.getValue("eventId"),
            "expectedLogRevision" to opening["logRevision"].asLong())
        val envelope = capture(mapOf("kind" to "UNDO", "body" to body))
        assertEquals(409, post(envelope, null).statusCode())
        fixtureJdbc.execute("ALTER TABLE voice_commands ADD CONSTRAINT force_action_metadata_failure CHECK (accepted_order < 0)")
        assertEquals(500, post(envelope).statusCode())
        assertEquals(opening, read())
        assertEquals(0, count("undo_command_receipts"))
        assertEquals(0, count("voice_commands"))
        assertEquals(404, send("GET", "$journal/undo/$commandId", session = login).statusCode())
        fixtureJdbc.execute("ALTER TABLE voice_commands DROP CONSTRAINT force_action_metadata_failure")
        val applied = receipt(envelope)
        val metadata = response(send("GET", "$path/${envelope.getValue("captureId")}", session = login), 200)
        assertEquals(commandId.toString(), metadata["actionLinks"]["commandId"].asText())
        assertEquals(applied["removedEventId"], metadata["actionLinks"]["removedEventId"])
        assertEquals(1, count("voice_commands"))
        assertEquals(1, count("undo_command_receipts"))
    }
}
