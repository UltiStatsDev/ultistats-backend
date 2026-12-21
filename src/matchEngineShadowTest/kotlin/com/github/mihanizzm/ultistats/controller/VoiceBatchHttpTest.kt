package com.github.mihanizzm.ultistats.controller

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import com.fasterxml.jackson.databind.ObjectMapper
import java.security.MessageDigest
import java.util.HexFormat
import org.springframework.test.context.TestPropertySource
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@TestPropertySource(properties = [
    "ultistats.match.engine.authoritative.enabled=true",
    "ultistats.match.engine.pilot.match-id=",
    "ultistats.match.engine.pilot.pulling-team-id=",
    "ultistats.point-substitutions.write-enabled=true",
    "ultistats.point-incoming-reserves.write-enabled=true",
])
class VoiceBatchHttpTest : MatchEnginePilotFixture() {
    @Autowired private lateinit var fixtureJdbc: JdbcTemplate
    @Autowired private lateinit var mapper: ObjectMapper
    private val path get() = "$v1/voice-commands"
    private fun read() = response(send("GET", journal), 200)
    private fun post(body: Any, version: String? = "0.6.1") =
        send("POST", path, body, login, version)

    private fun start() {
        response(send("POST", "$v1/start", mapOf("timestamp" to at.toString(), "firstPullingTeamId" to pulling), login, "0.6.1"), 200)
    }

    @Test
    fun `capture is committed with events and immutable after undo`() {
        start()
        val capture = UUID.randomUUID()
        val pull = event("PULL", puller)
        val pickup = event("PICKUP", receiver)
        val base = read()
        val envelope = mapOf(
            "captureId" to capture,
            "transcript" to " Пулл. Подбор ",
            "utteranceStartedAt" to at.toString(),
            "action" to mapOf("kind" to "EVENT_BATCH", "body" to batch(base, pull, pickup)),
            "mentions" to listOf(mapOf(
                "mentionId" to UUID.randomUUID(), "rawText" to "Подбор", "resolution" to "RESOLVED",
                "eventId" to pickup.getValue("eventId"), "role" to "PARTICIPANT",
                "candidateParticipantIds" to listOf(receiver),
            )),
        )
        assertEquals(401, send("POST", path, envelope, engineVersion = "0.6.1").statusCode())
        assertEquals("MATCH_ENGINE_CLIENT_REQUIRED", response(post(envelope, null), 409)["code"].asText())
        assertEquals(400, post(envelope + ("actorAccountId" to UUID.randomUUID())).statusCode())
        assertEquals(400, post(envelope + ("mentions" to listOf(null))).statusCode())
        assertEquals(0, count("voice_commands"))
        val accepted = response(post(envelope), 201)
        assertEquals(capture.toString(), accepted["captureId"].asText())
        assertEquals("EVENT_BATCH", accepted["actionKind"].asText())
        assertEquals(2, accepted["result"]["events"].size())
        assertEquals(accepted, response(post(envelope, null), 200))
        assertEquals(409, post(envelope + ("transcript" to "changed")).statusCode())
        assertEquals(409, post(envelope + ("captureId" to UUID.randomUUID())).statusCode())
        val staff = response(send("GET", "$path/$capture", session = login), 200)
        assertEquals(" Пулл. Подбор ", staff["transcript"].asText())
        val expectedSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(envelope)))
        assertEquals(expectedSha, staff["requestSha256"].asText())
        assertEquals(accepted, staff["receipt"])
        assertEquals(login.context.account!!.id.toString(), staff["actorAccountId"].asText())
        assertEquals(1, staff["acceptedOrder"].asInt())
        assertEquals(2, staff["events"].size())
        assertEquals(receiver.toString(), staff["mentions"].single()["actorId"].asText())
        assertEquals(1, response(send("GET", path, session = login), 200).size())
        assertEquals(401, send("GET", "$path/$capture").statusCode())
        assertFalse(read().toString().contains("Подбор"))
        val undo = mapOf("commandId" to UUID.randomUUID(), "expectedLastEventId" to pickup.getValue("eventId"),
            "expectedLogRevision" to accepted["result"]["logRevision"].asLong())
        response(send("POST", "$journal/undo", undo, login, "0.6.1"), 200)
        assertEquals(accepted, response(post(envelope, null), 200))
        assertEquals(1, count("voice_commands"))
        assertEquals(1, read()["events"].size())
        val api = response(send("GET", "/v3/api-docs", session = login), 200)
        val route = "/api/v1/matches/{matchId}/voice-commands"
        val post = api["paths"][route]["post"]
        assertEquals("#/components/schemas/VoiceBatchEnvelope",
            post["requestBody"]["content"]["application/json"]["schema"]["\$ref"].asText())
        val created = post["responses"]["201"]["content"].elements().next()["schema"]["\$ref"]
        assertEquals("#/components/schemas/VoiceCommandReceiptResponse", created.asText())
        val schemas = api["components"]["schemas"]
        val actionKinds = setOf("EVENT_BATCH", "UNDO", "POINT_RESULT", "ANNOUNCEMENT_START", "ANNOUNCEMENT_END", "ANNOUNCEMENT_CANCEL")
        assertEquals(actionKinds, schemas["VoiceAction"]["discriminator"]["mapping"].fieldNames().asSequence().toSet())
        assertEquals(actionKinds + "MENTION_CORRECTION", schemas["VoiceCommandReceiptResponse"]["discriminator"]["mapping"].fieldNames().asSequence().toSet())
        val readSchema = api["paths"]["$route/{captureId}"]["get"]["responses"]["200"]["content"].elements().next()["schema"]["\$ref"]
        assertEquals("#/components/schemas/VoiceCommandReadResponse", readSchema.asText())
        assertEquals("[a-f0-9]{64}", api["components"]["schemas"]["VoiceCommandReadResponse"]["properties"]["requestSha256"]["pattern"].asText())
    }

    @Test
    fun `candidate validation and metadata rollback use one append transaction`() {
        start()
        val base = read()
        val unknown = fixtureJdbc.queryForObject(
            "SELECT participant_id FROM match_participants WHERE match_id=? AND team_id=? AND kind='UNKNOWN' LIMIT 1",
            UUID::class.java, matchId, receiving,
        )!!
        val pull = event("PULL", puller)
        val pickup = event("PICKUP", receiver)
        val pass = event("PASS", receiver, unknown)
        val mentionId = UUID.randomUUID()
        val capture = UUID.randomUUID()
        val mention = mapOf(
            "mentionId" to mentionId, "rawText" to "Саша", "resolution" to "AMBIGUOUS",
            "eventId" to pass.getValue("eventId"), "role" to "TO", "candidateParticipantIds" to listOf(scorer),
        )
        val envelope = mapOf("captureId" to capture, "transcript" to "Пулл подбор пас Саша", "utteranceStartedAt" to at.toString(),
            "action" to mapOf("kind" to "EVENT_BATCH", "body" to batch(base, pull, pickup, pass)), "mentions" to listOf(mention))
        val bad = post(envelope + ("mentions" to listOf(mention + ("candidateParticipantIds" to listOf(puller)))))
        assertEquals("VOICE_CAPTURE_INVALID", response(bad, 409)["code"].asText())
        assertEquals(base, read())
        assertEquals(0, count("voice_commands"))
        assertEquals(0, count("voice_command_mentions"))
        fixtureJdbc.execute("ALTER TABLE voice_command_mentions ADD CONSTRAINT force_metadata_rejection CHECK (ordinal < 0)")
        assertEquals(500, post(envelope).statusCode())
        assertEquals(base, read())
        assertEquals(0, count("voice_commands"))
        assertEquals(0, count("voice_command_events"))
        fixtureJdbc.execute("ALTER TABLE voice_command_mentions DROP CONSTRAINT force_metadata_rejection")
        response(post(envelope), 201)
        assertEquals(3, read()["events"].size())
        assertEquals(1, count("voice_commands"))
        assertEquals(1, count("voice_command_mentions"))
    }

    @Test
    fun `actual temporary introduction and stale ordinary action cannot be attached again`() {
        start()
        val point = response(send("GET", "$v1/point-lineups"), 200)["points"].last()["pointId"].asText()
        fun selection(team: UUID, vararg players: UUID) = mapOf("teamId" to team,
            "entries" to players.map { mapOf("kind" to "PLAYER", "participantId" to it) })
        response(send("PUT", "$v1/point-lineups/$point", mapOf("expectedLogRevision" to 0,
            "teams" to listOf(selection(receiving, receiver, scorer), selection(pulling, puller, pullingTeammate))), login, "0.6.1"), 200)
        val ordinary = batch(read(), event("PULL", puller), event("PICKUP", receiver))
        response(send("POST", "$journal/batch", ordinary, login, "0.6.1"), 201)
        val capture = UUID.randomUUID()
        val base = mapOf("captureId" to capture, "transcript" to "Замена", "utteranceStartedAt" to at.toString())
        assertEquals("VOICE_CAPTURE_CONFLICT", response(post(base + ("action" to mapOf("kind" to "EVENT_BATCH", "body" to ordinary))), 409)["code"].asText())
        val slot = UUID.randomUUID()
        val sub = event("PLAYER_SUBSTITUTION", scorer, slot) + ("createIncomingReserve" to true)
        val mention = mapOf("mentionId" to UUID.randomUUID(), "rawText" to "неизвестный", "resolution" to "TEMPORARY_INCOMING",
            "eventId" to sub.getValue("eventId"), "role" to "TO", "candidateParticipantIds" to listOf(reserve))
        val voice = base + mapOf("action" to mapOf("kind" to "EVENT_BATCH", "body" to batch(read(), sub)), "mentions" to listOf(mention))
        response(post(voice), 201)
        val committed = response(send("GET", "$path/$capture", session = login), 200)["mentions"].single()
        assertEquals(slot.toString(), committed["actorId"].asText())
        assertEquals(slot.toString(), committed["introducedSlotId"].asText())
        assertEquals(point, committed["pointId"].asText())
        assertEquals(sub.getValue("eventId").toString(), committed["eventId"].asText())
        assertEquals(1, count("voice_commands"))

        val newSlot = UUID.randomUUID()
        val noKnownReserveSub = event("PLAYER_SUBSTITUTION", puller, newSlot) + ("createIncomingReserve" to true)
        val outgoingMention = mapOf("mentionId" to UUID.randomUUID(), "rawText" to "Замена", "resolution" to "RESOLVED",
            "eventId" to noKnownReserveSub.getValue("eventId"), "role" to "FROM", "candidateParticipantIds" to listOf(puller))
        val incomingMention = mapOf("mentionId" to UUID.randomUUID(), "rawText" to "неизвестный", "resolution" to "TEMPORARY_INCOMING",
            "eventId" to noKnownReserveSub.getValue("eventId"), "role" to "TO", "candidateParticipantIds" to emptyList<UUID>())
        val newVoice = base + mapOf("captureId" to UUID.randomUUID(), "action" to mapOf("kind" to "EVENT_BATCH",
            "body" to batch(read(), noKnownReserveSub)), "mentions" to listOf(outgoingMention, incomingMention))
        response(post(newVoice), 201)
        assertEquals(2, count("voice_commands"))
    }
}
