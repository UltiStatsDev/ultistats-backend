package com.github.mihanizzm.ultistats.controller

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.mihanizzm.ultistats.auth.model.AuthRole
import com.github.mihanizzm.ultistats.auth.model.CreateAccountRequest
import com.github.mihanizzm.ultistats.auth.service.AuthService
import com.github.mihanizzm.ultistats.service.MatchEnginePilot
import com.github.mihanizzm.ultistats.service.PreparedMatchSnapshotService
import com.github.mihanizzm.ultistats.service.VoiceMentionStatus
import org.springframework.test.util.ReflectionTestUtils
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestPropertySource
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@TestPropertySource(properties = [
    "ultistats.match.engine.authoritative.enabled=true", "ultistats.match.engine.pilot.match-id=", "ultistats.match.engine.pilot.pulling-team-id=",
    "ultistats.point-substitutions.write-enabled=true", "ultistats.point-incoming-reserves.write-enabled=true",
    "ultistats.point-results.write-enabled=true", "ultistats.announcements.write-enabled=true", "ultistats.possession-change.write-enabled=true",
])
abstract class VoiceMentionCorrectionFixture : MatchEnginePilotFixture() {
    @Autowired protected lateinit var fixtureJdbc: JdbcTemplate
    @Autowired protected lateinit var objectMapper: ObjectMapper
    @Autowired private lateinit var fixtureAuth: AuthService
    @Autowired private lateinit var pilot: MatchEnginePilot
    @Autowired private lateinit var preparedSnapshots: PreparedMatchSnapshotService
    protected val voicePath get() = "$v1/voice-commands"
    protected fun read() = response(send("GET", journal), 200)
    protected fun start() = response(send("POST", "$v1/start", mapOf("timestamp" to at.toString(), "firstPullingTeamId" to pulling), login, "0.6.0"), 200)
    protected fun unknown(team: UUID): UUID = requireNotNull(fixtureJdbc.queryForObject(
        "SELECT participant_id FROM match_participants WHERE match_id=? AND team_id=? AND kind='UNKNOWN' AND unknown_slot=1",
        UUID::class.java, matchId, team))
    protected fun mention(id: UUID, event: Map<String, Any>, role: String, candidates: List<UUID> = emptyList()) = mapOf(
        "mentionId" to id, "rawText" to "неизвестный", "resolution" to if (candidates.isEmpty()) "EXPLICIT_UNKNOWN" else "AMBIGUOUS",
        "eventId" to event.getValue("eventId"), "role" to role, "candidateParticipantIds" to candidates)
    protected fun capture(id: UUID, events: List<Map<String, Any>>, mentions: List<Map<String, Any>>) = mapOf(
        "captureId" to id, "transcript" to "Пас неизвестному", "utteranceStartedAt" to at.toString(),
        "action" to mapOf("kind" to "EVENT_BATCH", "body" to batch(read(), *events.toTypedArray())), "mentions" to mentions)
    protected fun append(vararg events: Map<String, Any>) = response(send("POST", "$journal/batch", batch(read(), *events), login, "0.6.0"), 201)
    protected fun endpoint(mentionId: UUID) = "/api/v2/matches/$matchId/voice-mentions/$mentionId/correction"
    protected fun body(target: UUID, lineupRevision: Long? = null): Map<String, Any?> = mapOf(
        "correctionId" to UUID.randomUUID(), "targetParticipantId" to target,
        "expectedLogRevision" to read()["logRevision"].asLong(), "expectedLineupRevision" to lineupRevision)
    // Global mapper omits nulls from some values; the protocol requires explicit absence.
    protected fun bytes(body: Map<String, Any?>): ByteArray = objectMapper.writeValueAsBytes(objectMapper.valueToTree<com.fasterxml.jackson.databind.node.ObjectNode>(body)
        .apply { if (body.containsKey("expectedLineupRevision") && body["expectedLineupRevision"] == null) putNull("expectedLineupRevision") })
    protected fun put(mentionId: UUID, body: Map<String, Any?>, version: String? = "0.6.0", status: Int = 200) =
        response(send("PUT", endpoint(mentionId), bytes(body), login, version), status)
    protected fun undo(event: Map<String, Any>) = response(send("POST", "$journal/undo", mapOf("commandId" to UUID.randomUUID(),
        "expectedLastEventId" to event.getValue("eventId"), "expectedLogRevision" to read()["logRevision"].asLong()), login, "0.6.0"), 200)

    protected fun verifyLinkedSpokenCorrection() {
        start()
        val u = unknown(receiving)
        val firstMention = UUID.randomUUID(); val secondMention = UUID.randomUUID()
        val firstCapture = UUID.randomUUID(); val secondCapture = UUID.randomUUID()
        val pull = event("PULL", puller); val pickup = event("PICKUP", receiver)
        val first = event("PASS", receiver, u); val dependent = event("PASS", u, scorer)
        val second = event("PASS", scorer, u); val goal = event("GOAL", u, receiver)
        val firstEnvelope = capture(firstCapture, listOf(pull, pickup, first), listOf(mention(firstMention, first, "TO", listOf(scorer, reserve))))
        val originalReceipt = response(send("POST", voicePath, firstEnvelope, login, "0.6.0"), 201)
        val announcement = UUID.randomUUID()
        response(send("POST", "$v1/announcements", mapOf("id" to announcement, "startedAt" to at.toString()), login, "0.6.0"), 201)
        append(dependent)
        response(send("POST", voicePath, capture(secondCapture, listOf(second, goal), listOf(mention(secondMention, second, "TO"))), login, "0.6.0"), 201)
        val before = read()
        val preparedBefore = preparedSnapshots.read(matchId)!!
        val originalReference = preparedBefore.snapshot.voiceReferences.mentions.first { it.mentionId == firstMention }
        assertEquals(VoiceMentionStatus.UNRESOLVED, originalReference.currentStatus)
        assertEquals("неизвестный", originalReference.rawText)
        assertEquals(at, originalReference.utteranceStartedAt)
        assertEquals("0.6.0", preparedBefore.snapshot.capabilities.engineVersion)
        val preparedWire = preparedBefore.snapshotBytes.toString(Charsets.UTF_8)
        for (privateField in listOf("transcript", "actorAccountId", "receipt", "Пас неизвестному")) assertFalse(preparedWire.contains(privateField))
        val interval = response(send("GET", "$v1/announcements"), 200)
        val score = scores()
        assertEquals("UNRESOLVED", response(send("GET", "$voicePath/$firstCapture", session = login), 200)["mentions"].single()["currentStatus"].asText())
        val command = body(reserve)
        assertEquals(401, send("PUT", endpoint(firstMention), bytes(command), engineVersion = "0.6.0").statusCode())
        assertEquals(400, send("PUT", endpoint(firstMention), bytes(command - "expectedLineupRevision"), login, "0.6.0").statusCode())
        assertEquals("MATCH_ENGINE_CLIENT_REQUIRED", put(firstMention, command, null, 409)["code"].asText())
        assertEquals("EVENT_LOG_STALE", put(firstMention, command + ("expectedLogRevision" to 0), status = 409)["code"].asText())
        assertEquals(409, send("PUT", endpoint(firstMention), bytes(command + ("targetParticipantId" to scorer)), login, "0.6.0").statusCode())
        assertEquals(409, send("PUT", endpoint(firstMention), bytes(command + ("targetParticipantId" to puller)), login, "0.6.0").statusCode())
        val correctionCapture = UUID.randomUUID()
        val speech = mapOf("captureId" to correctionCapture, "transcript" to "Уточнение резерв", "utteranceStartedAt" to at.plusSeconds(5).toString())
        val spoken = command + ("voiceCapture" to speech)
        assertEquals("VOICE_CAPTURE_CONFLICT", put(firstMention, spoken + ("voiceCapture" to (speech + ("captureId" to firstCapture))), status = 409)["code"].asText())
        fixtureJdbc.execute("ALTER TABLE voice_commands ADD CONSTRAINT force_correction_capture_rejection CHECK (action_kind <> 'MENTION_CORRECTION')")
        try {
            assertEquals(500, send("PUT", endpoint(firstMention), bytes(spoken), login, "0.6.0").statusCode())
            assertEquals(before, read()); assertEquals(0, count("voice_mention_corrections")); assertEquals(2, count("voice_commands"))
        } finally { fixtureJdbc.execute("ALTER TABLE voice_commands DROP CONSTRAINT force_correction_capture_rejection") }
        val frozen = bytes(spoken)
        val accepted = response(send("PUT", endpoint(firstMention), frozen, login, "0.6.0"), 200)
        assertEquals(listOf(first.getValue("eventId").toString(), dependent.getValue("eventId").toString()), accepted["changes"].map { it["eventId"].asText() })
        assertEquals(listOf("TO", "FROM"), accepted["changes"].map { it["role"].asText() })
        assertTrue(accepted["expectedLineupRevision"].isNull && accepted["lineupRevision"].isNull)
        assertEquals(before["lastSequenceNumber"], accepted["lastSequenceNumber"])
        assertEquals(before["logRevision"].asLong() + 1, accepted["logRevision"].asLong())
        assertEquals(correctionCapture.toString(), accepted["voiceCaptureId"].asText())
        ReflectionTestUtils.setField(pilot, "authoritative", false)
        try {
            assertEquals(accepted, response(send("PUT", endpoint(firstMention), frozen, login), 200))
            assertEquals(409, send("PUT", endpoint(secondMention), bytes(body(receiver)), login, "0.6.0").statusCode())
        } finally { ReflectionTestUtils.setField(pilot, "authoritative", true) }
        assertEquals(409, send("PUT", endpoint(firstMention), byteArrayOf(32) + frozen, login, "0.6.0").statusCode())
        assertEquals(409, send("PUT", endpoint(secondMention), frozen, login, "0.6.0").statusCode())
        val other = fixtureAuth.createAccount(fixtureAuth.principal(login.credential), CreateAccountRequest("correction-organizer", "Correction organizer", AuthRole.ORGANIZER))
        val temporary = fixtureAuth.login("correction-organizer", other.temporaryPassword, null)
        val staff = fixtureAuth.changePassword(fixtureAuth.principal(temporary.credential), other.temporaryPassword, "changed-organizer-password")
        assertEquals(409, send("PUT", endpoint(firstMention), frozen, staff, "0.6.0").statusCode())
        val after = read()
        val preparedAfter = preparedSnapshots.read(matchId)!!
        val resolvedReference = preparedAfter.snapshot.voiceReferences.mentions.first { it.mentionId == firstMention }
        assertEquals(VoiceMentionStatus.RESOLVED, resolvedReference.currentStatus)
        assertEquals(reserve, resolvedReference.currentActorId)
        assertEquals(reserve, resolvedReference.correctedParticipantId)
        assertEquals(null, resolvedReference.rawText)
        assertEquals(null, resolvedReference.utteranceStartedAt)
        assertTrue(preparedBefore.basis.stateFingerprint != preparedAfter.basis.stateFingerprint)
        assertEquals(preparedAfter.basis, preparedSnapshots.basis(matchId, preparedAfter.basis.journal))
        assertFalse(preparedAfter.snapshotBytes.toString(Charsets.UTF_8).contains("Уточнение резерв"))
        assertEquals(before["events"].map { listOf(it["id"], it["type"], it["occurredAt"], it["sequenceNumber"]) },
            after["events"].map { listOf(it["id"], it["type"], it["occurredAt"], it["sequenceNumber"]) })
        assertEquals(reserve.toString(), after["events"][2]["toParticipantId"].asText())
        assertEquals(reserve.toString(), after["events"][3]["fromParticipantId"].asText())
        assertEquals(u.toString(), after["events"][4]["toParticipantId"].asText())
        assertEquals(u.toString(), after["events"][5]["fromParticipantId"].asText())
        assertEquals(score, scores()); assertEquals(interval, response(send("GET", "$v1/announcements"), 200))
        val source = response(send("GET", "$voicePath/$firstCapture", session = login), 200)
        assertEquals(originalReceipt, source["receipt"])
        assertEquals("RESOLVED", source["mentions"].single()["currentStatus"].asText())
        val correction = response(send("GET", "$voicePath/$correctionCapture", session = login), 200)
        assertEquals("MENTION_CORRECTION", correction["receipt"]["actionKind"].asText())
        assertEquals(accepted, correction["receipt"]["result"])
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(frozen)), correction["requestSha256"].asText())
        assertEquals(401, send("GET", "$voicePath/$correctionCapture").statusCode())
        assertFalse(after.toString().contains("Уточнение"))
        assertEquals("VOICE_CAPTURE_CONFLICT", response(send("POST", voicePath, firstEnvelope + ("captureId" to correctionCapture), login, "0.6.0"), 409)["code"].asText())
        // Independent later same-UNKNOWN mention is still unresolved; receiver on both sides of GOAL is ineligible.
        assertEquals("UNRESOLVED", response(send("GET", "$voicePath/$secondCapture", session = login), 200)["mentions"].single()["currentStatus"].asText())
        put(secondMention, body(receiver), status = 409)
        for (tail in listOf(goal, second, dependent)) undo(tail)
        assertEquals("VOID", response(send("GET", "$voicePath/$secondCapture", session = login), 200)["mentions"].single()["currentStatus"].asText())
        val voided = preparedSnapshots.read(matchId)!!
        assertEquals(VoiceMentionStatus.VOID, voided.snapshot.voiceReferences.mentions.first { it.mentionId == secondMention }.currentStatus)
        assertEquals(voided.basis, preparedSnapshots.basis(matchId, preparedAfter.basis.journal))
        append(event("GOAL", reserve, receiver))
        assertEquals(accepted, response(send("PUT", endpoint(firstMention), frozen, login), 200))
    }
}

class VoiceMentionCorrectionHttpTest : VoiceMentionCorrectionFixture() {
    @Test fun `spoken linked correction is addressed atomic and recoverable`() = verifyLinkedSpokenCorrection()

    @Test fun `manual pull brick lineage and optional lineup eligibility remain strict`() {
        val docs = response(send("GET", "/v3/api-docs", session = login), 200)
        val schema = docs["components"]["schemas"]["VoiceMentionCorrectionRequest"]
        assertTrue(schema["required"].any { it.asText() == "expectedLineupRevision" })
        assertTrue(schema["properties"]["expectedLineupRevision"]["type"].any { it.asText() == "null" })
        val route = docs["paths"]["/api/v2/matches/{matchId}/voice-mentions/{mentionId}/correction"]["put"]
        assertTrue(route["responses"].has("200"))
        val contract = Path.of("build/contracts/voice-mention-correction-openapi.json")
        Files.createDirectories(contract.parent)
        Files.writeString(contract, docs.toString())
        start()
        val point = response(send("GET", "$v1/point-lineups"), 200)["points"].last()["pointId"].asText()
        fun team(id: UUID, vararg players: UUID) = mapOf("teamId" to id, "entries" to players.map { mapOf("kind" to "PLAYER", "participantId" to it) })
        response(send("PUT", "$v1/point-lineups/$point", mapOf("expectedLogRevision" to 0,
            "teams" to listOf(team(receiving, receiver, scorer), team(pulling, puller, pullingTeammate))), login, "0.6.0"), 200)
        val u = unknown(pulling); val ru = unknown(receiving)
        val pull = event("PULL", u); val brick = event("BRICK", u)
        val pullMention = UUID.randomUUID()
        response(send("POST", voicePath, capture(UUID.randomUUID(), listOf(pull, brick), listOf(mention(pullMention, pull, "PARTICIPANT", listOf(puller)))), login, "0.6.0"), 201)
        put(pullMention, body(puller), status = 409)
        val corrected = put(pullMention, body(puller, 1))
        assertEquals(listOf("PARTICIPANT", "PARTICIPANT"), corrected["changes"].map { it["role"].asText() })
        assertEquals(listOf(puller.toString(), puller.toString()), read()["events"].map { it["participantId"].asText() })
        val pickup = event("PICKUP", receiver); val pass = event("PASS", receiver, ru); val mentionId = UUID.randomUUID()
        response(send("POST", voicePath, capture(UUID.randomUUID(), listOf(pickup, pass), listOf(mention(mentionId, pass, "TO"))), login, "0.6.0"), 201)
        put(mentionId, body(reserve, 1), status = 409)
        val receipt = put(mentionId, body(scorer, 1))
        assertEquals(scorer.toString(), receipt["changes"].single()["actorId"].asText())
        append(event("GOAL", scorer, receiver))
    }

    @Test fun `approved completion locks the original voice mention without mutation`() {
        start()
        val pointId = response(send("GET", "$v1/point-lineups"), 200)["points"].last()["pointId"].asText()
        fun team(id: UUID, vararg players: UUID) = mapOf("teamId" to id, "entries" to players.map { mapOf("kind" to "PLAYER", "participantId" to it) })
        val pointPath = "$v1/point-lineups/$pointId"
        response(send("PUT", pointPath, mapOf("expectedLogRevision" to 0,
            "teams" to listOf(team(receiving, receiver, scorer), team(pulling, puller, pullingTeammate))), login, "0.6.0"), 200)
        val u = unknown(pulling); val pull = event("PULL", u); val pickup = event("PICKUP", receiver); val mentionId = UUID.randomUUID()
        response(send("POST", voicePath, capture(UUID.randomUUID(), listOf(pull, pickup), listOf(mention(mentionId, pull, "PARTICIPANT"))), login, "0.6.0"), 201)
        val marker = UUID.randomUUID(); val base = read()
        response(send("PUT", "$pointPath/result", mapOf("operationId" to marker, "scoringTeamId" to receiving,
            "expectedLogRevision" to base["logRevision"].asLong(), "expectedLastSequenceNumber" to base["lastSequenceNumber"].asInt()), login, "0.6.0"), 200)
        response(send("POST", "$v1/end", mapOf("timestamp" to java.time.Instant.now().plusSeconds(1).toString()), login, "0.6.0"), 200)
        val draft = "$pointPath/completion-draft"
        val draftBase = mapOf("expectedClosingEventId" to marker, "expectedLogRevision" to read()["logRevision"].asLong(),
            "expectedLineupRevision" to 1, "expectedDraftRevision" to 0)
        val saved = response(send("PUT", draft, draftBase + ("insertions" to listOf(mapOf("id" to UUID.randomUUID(), "type" to "GOAL",
            "fromActorId" to receiver, "toActorId" to scorer, "afterEventId" to pickup["eventId"], "elapsedOffsetMs" to 2000))), login, "0.6.0"), 200)
        assertTrue(saved["diagnostics"].isEmpty, saved.toString())
        response(send("PUT", "$draft/approval", draftBase + mapOf("operationId" to UUID.randomUUID(), "expectedDraftRevision" to saved["draftRevision"]), login, "0.6.0"), 200)
        val historyUrl = journal.replace("/v2/", "/v3/")
        val before = response(send("GET", historyUrl), 200)
        val command = mapOf("correctionId" to UUID.randomUUID(), "targetParticipantId" to puller,
            "expectedLogRevision" to before["logRevision"].asLong(), "expectedLineupRevision" to 1)
        assertEquals("POINT_COMPLETION_APPROVAL_LOCKED", put(mentionId, command, status = 409)["code"].asText())
        assertEquals(before, response(send("GET", historyUrl), 200)); assertEquals(0, count("voice_mention_corrections"))
    }

    @Test fun `legacy opening seed and unrelated turnover warning are retained`() {
        start()
        fixtureJdbc.update("UPDATE matches SET first_pulling_team_id=NULL WHERE id=?", matchId)
        val point = response(send("GET", "$v1/point-lineups"), 200)["points"].last()["pointId"].asText()
        val confirmationId = UUID.randomUUID()
        val quick = mapOf("captureId" to UUID.randomUUID(), "transcript" to "Очко", "utteranceStartedAt" to at.toString(),
            "action" to mapOf("kind" to "POINT_RESULT", "pointId" to point,
                "body" to mapOf("operationId" to UUID.randomUUID(), "scoringTeamId" to pulling, "expectedLogRevision" to 0, "expectedLastSequenceNumber" to 0)),
            "confirmation" to mapOf("captureId" to confirmationId, "text" to "Да", "startedAt" to at.plusSeconds(1).toString()))
        response(send("POST", voicePath, quick, login, "0.6.0"), 201)
        val u = unknown(pulling); val pull = event("PULL", u); val mentionId = UUID.randomUUID()
        response(send("POST", voicePath, capture(UUID.randomUUID(), listOf(pull), listOf(mention(mentionId, pull, "PARTICIPANT"))), login, "0.6.0"), 201)
        val speech = mapOf("captureId" to confirmationId, "transcript" to "Уточнение", "utteranceStartedAt" to at.toString())
        assertEquals("VOICE_CAPTURE_CONFLICT", put(mentionId, body(puller) + ("voiceCapture" to speech), status = 409)["code"].asText())
        val pickup = event("PICKUP", receiver); val loss = event("INCOMPLETE_PASS", receiver); val otherPickup = event("PICKUP", puller)
        append(pickup, loss, otherPickup)
        // Prior binaries admitted an opposing-turnover pickup. Preserve the unrelated historical warning verbatim.
        fixtureJdbc.update("UPDATE events SET from_participant_id=? WHERE id=?", scorer, otherPickup.getValue("eventId"))
        val corrected = put(mentionId, body(puller))
        assertEquals(puller.toString(), corrected["changes"].single()["actorId"].asText())
        assertEquals(scorer.toString(), read()["events"].last()["participantId"].asText())
    }
}

@ActiveProfiles("postgres-list", inheritProfiles = false)
@TestPropertySource(properties = ["spring.datasource.url=\${TEST_POSTGRES_URL}", "spring.datasource.driver-class-name=org.postgresql.Driver"])
@EnabledIfEnvironmentVariable(named = "TEST_POSTGRES_URL", matches = ".+")
class VoiceMentionCorrectionPostgresTest : VoiceMentionCorrectionFixture() {
    @Test fun `real PostgreSQL linked spoken correction and receipt rollback`() = verifyLinkedSpokenCorrection()
}
