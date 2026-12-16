package com.github.mihanizzm.ultistats.controller

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.mihanizzm.ultistats.MatchAbstractTest
import com.github.mihanizzm.ultistats.dto.request.UndoEventRequest
import com.github.mihanizzm.ultistats.dto.response.UndoCommandOutcome
import com.github.mihanizzm.ultistats.fixture.LegacyDomainHttpSecurity
import com.github.mihanizzm.ultistats.model.Match
import com.github.mihanizzm.ultistats.service.MatchAnnouncementService
import com.github.mihanizzm.ultistats.service.result.MatchCommandResult
import com.github.mihanizzm.ultistats.service.result.UndoCommandResult
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

@AutoConfigureMockMvc
@Import(LegacyDomainHttpSecurity::class)
@TestPropertySource(properties = [
    "ultistats.possession-change.write-enabled=true",
    "ultistats.announcements.write-enabled=true",
    "spring.datasource.url=jdbc:h2:mem:event-holder;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
])
class EventHolderHttpTest : MatchAbstractTest() {
    @Autowired private lateinit var mvc: MockMvc
    @Autowired private lateinit var mapper: ObjectMapper
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var announcements: MatchAnnouncementService

    private val w22 = PLAYERS_1[0].id
    private val w10 = PLAYERS_1[1].id
    private val w7 = PLAYERS_1[2].id
    private val n10 = PLAYERS_2[0].id
    private val n11 = PLAYERS_2[1].id
    private val at = Instant.parse(START_DATE)
    private lateinit var matchId: UUID
    private val v1 get() = "/api/v1/matches/$matchId/events"
    private val v2 get() = "/api/v2/matches/$matchId/events"

    @BeforeEach
    fun startFreshMatch() {
        matchId = UUID.randomUUID()
        matchService.create(Match(matchId, MATCH.teamIds))
        matchService.startMatch(matchId, at)
    }

    @Test
    fun `single and staged batch reject the wrong thrower without changing the log or score`() {
        pickup()
        val before = eventService.snapshot(matchId)!!
        val score = matchService.getOrThrow(matchId).teamScores
        val earlyGoal = event("GOAL", 2, w10, w7)
        conflict(post(v1), earlyGoal, "GOAL")

        val pass = event("PASS", 2, w22, w10)
        val badGoal = event("GOAL", 3, w22, w7)
        val request = batch(pass, badGoal, sequence = 2, revision = 2)
        mvc.perform(post("$v2/batch").json(request))
            .andExpect(status().isConflict)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(jsonPath("$.code").value("EVENT_HOLDER_MISMATCH"))
            .andExpect(jsonPath("$.attemptedEventType").value("GOAL"))
            .andExpect(jsonPath("$.lastSequenceNumber").value(2))
            .andExpect(jsonPath("$.logRevision").value(2))
            .andExpect(jsonPath("$.eventId").value(badGoal.getValue("eventId").toString()))
            .andExpect(jsonPath("$.eventIndex").value(1))
        assertEquals(before, eventService.snapshot(matchId))
        assertEquals(score, matchService.getOrThrow(matchId).teamScores)
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM event_batch_receipts WHERE match_id = ?", Int::class.java, matchId))

        val corrected = batch(pass, badGoal + ("fromParticipantId" to w10), sequence = 2, revision = 2)
        val applied = send(post("$v2/batch"), corrected, 201)
        assertEquals(applied, send(post("$v2/batch"), corrected, 200))
        assertEquals("EVENT_IDEMPOTENCY_CONFLICT", send(post("$v2/batch"), request, 409)["code"].asText())
        assertEquals(3L, eventService.snapshot(matchId)!!.logRevision)
        assertEquals(1, matchService.getOrThrow(matchId).teamScores.sumOf { it.score })
    }

    @Test
    fun `thrower roles apply to losses and defense and interception transfers to the defender`() {
        pickup()
        for (type in listOf("BLOCK", "BLOCK_MARKER", "BLOCK_FIELD", "INTERCEPTION", "CALLAHAN")) {
            conflict(post(v1), event(type, 2, w10, n10), type)
        }
        conflict(post(v1), event("INCOMPLETE_PASS", 2, w10), "INCOMPLETE_PASS")
        create(event("BLOCK_FIELD", 2, w22, n10))
        create(event("PICKUP", 3, n10))
        create(event("INCOMPLETE_PASS", 4, n10))
        create(event("PICKUP", 5, w22))
        create(event("INTERCEPTION", 6, w22, n11))
        conflict(post(v1), event("PASS", 7, w22, w10), "PASS")
        create(event("PASS", 7, n11, n10))
        create(event("CALLAHAN", 8, n10, w22))
        create(event("PULL", 9, w10))
        create(event("PICKUP", 10, n10))
        create(event("GOAL", 11, n10, n11))
        assertEquals(listOf(1, 1), matchService.getOrThrow(matchId).teamScores.map { it.score })
    }

    @Test
    fun `patch and deletion reject a new dependent mismatch and allow the ordinary tail undo`() {
        pickup()
        val pass = create(event("PASS", 2, w22, w10))
        val goal = create(event("GOAL", 3, w10, w7))
        val before = eventService.snapshot(matchId)!!
        val score = matchService.getOrThrow(matchId).teamScores
        conflict(patch("$v1/$pass"), mapOf("type" to "PASS", "fromParticipantId" to w7), "PASS")
        conflict(patch("$v1/$pass"), mapOf("type" to "PASS", "toParticipantId" to w7), "GOAL")
        conflict(delete("$v1/$pass"), null, "GOAL")
        assertEquals(before, eventService.snapshot(matchId))
        assertEquals(score, matchService.getOrThrow(matchId).teamScores)

        undo(goal)
        send(patch("$v1/$pass"), mapOf("type" to "PASS", "toParticipantId" to w7), 200)
        create(event("GOAL", 4, w7, w10))
    }

    @Test
    fun `recorded legacy mismatch remains readable exportable and exactly replayable`() {
        val pick = pickup(w10)
        val oldGoal = event("GOAL", 2, w10, w7)
        val request = batch(oldGoal, sequence = 2, revision = 2)
        val accepted = send(post("$v2/batch"), request, 201)
        // Model a pre-B1 journal with the original goal and its durable receipt intact.
        assertEquals(1, jdbc.update("UPDATE events SET from_participant_id = ? WHERE id = ?", w22, pick))
        val oldId = oldGoal.getValue("eventId").toString()
        mvc.perform(get("$v1/$oldId")).andExpect(status().isOk).andExpect(jsonPath("$.fromParticipantId").value(w10.toString()))
        mvc.perform(get(v2)).andExpect(status().isOk).andExpect(jsonPath("$.events[2].id").value(oldId))
        val exported = send(post("/api/v1/matches/export"), mapOf("matchIds" to listOf(matchId)), 200)
        val exportedGoal = exported["matches"].single()["events"].last()
        assertEquals("GOAL", exportedGoal["type"].asText())
        assertEquals(w10.toString(), exportedGoal["fromParticipantId"].asText())
        assertEquals(accepted, send(post("$v2/batch"), request, 200))
        assertEquals("EVENT_IDEMPOTENCY_CONFLICT", send(post("$v2/batch"),
            batch(oldGoal + ("fromParticipantId" to w22), sequence = 2, revision = 2), 409)["code"].asText())

        val beforeEdit = eventService.snapshot(matchId)
        val differentThrower = PLAYERS_1[3].id
        conflict(patch("$v1/$oldId"), mapOf("type" to "GOAL", "fromParticipantId" to differentThrower), "GOAL")
        conflict(patch("$v1/$pick"), mapOf("type" to "PICKUP", "participantId" to differentThrower), "GOAL")
        assertEquals(beforeEdit, eventService.snapshot(matchId))

        // An unrelated edit and repair of the old mismatch are both allowed.
        val pullId = eventService.snapshot(matchId)!!.events.first().id
        send(patch("$v1/$pullId"), mapOf("type" to "PULL", "participantId" to n11), 200)
        send(patch("$v1/$oldId"), mapOf("type" to "GOAL", "fromParticipantId" to w22), 200)
    }

    @Test
    fun `stable match-wide UNKNOWN identities can hold the disc`() {
        val unknown = matchService.getOrThrow(matchId).participantsByTeam.getValue(TEAM_1.id)
            .filter { it.unknownSlot != null }.map { it.participantId }
        pickup(unknown[0])
        conflict(post(v1), event("PASS", 2, unknown[1], w10), "PASS")
        create(event("PASS", 2, unknown[0], unknown[1]))
        create(event("GOAL", 3, unknown[1], w10))
    }

    @Test
    fun `paired announcements and timeouts preserve the holder across resume`() {
        pickup()
        fun pause(type: String, seconds: Long) =
            mapOf("type" to type, "occurredAt" to at.plusSeconds(seconds))
        create(pause("ANNOUNCEMENT_START", 2))
        create(pause("ANNOUNCEMENT_END", 3))
        create(pause("TIMEOUT_START", 4) + ("teamId" to TEAM_1.id))
        create(pause("TIMEOUT_END", 5) + ("teamId" to TEAM_1.id))
        conflict(post(v1), event("PASS", 6, w10, w7), "PASS")
        create(event("PASS", 6, w22, w10))
    }

    @Test
    fun `ordinary undo during an open standalone announcement restores the previous holder`() {
        pickup()
        val pass = create(event("PASS", 2, w22, w10))
        val announcementId = startAnnouncement(3)
        undo(pass)
        assertNull(announcements.list(matchId)!!.single().endedAt)
        assertEquals(listOf("PULL", "PICKUP"), eventService.snapshot(matchId)!!.events.map { it.type.name })
        assertIs<MatchCommandResult.Success<*>>(announcements.end(matchId, announcementId, at.plusSeconds(5)))
        assertEquals(listOf("PULL", "PICKUP"), eventService.snapshot(matchId)!!.events.map { it.type.name })
        conflict(post(v1), event("PASS", 6, w10, w7), "PASS")
        create(event("PASS", 6, w22, w7))
    }

    @Test
    fun `neutral possession change during an announcement works for either side and is undoable`() {
        pickup()
        startAnnouncement(2)
        val switched = create(event("POSSESSION_SET", 3, n10))
        val match = matchService.getOrThrow(matchId)
        val stats = statisticsService.recalculateMatchStatistics(match)
        assertEquals(0, match.teamScores.sumOf { it.score })
        assertEquals(0, stats.playerStatistics.sumOf { it.attack.passes + it.defense.interceptions })
        assertEquals(1, stats.playerStatistics.sumOf { it.attack.discPossessions })
        conflict(post(v1), event("PASS", 4, w22, w10), "PASS")
        val pass = create(event("PASS", 4, n10, n11))
        undo(pass)
        undo(switched)
        conflict(post(v1), event("PASS", 5, n10, n11), "PASS")
        create(event("POSSESSION_SET", 5, w10))
        conflict(post(v1), event("PASS", 6, w22, w7), "PASS")
        create(event("PASS", 6, w10, w7))
    }

    private fun startAnnouncement(seconds: Long): UUID = UUID.randomUUID().also { id ->
        assertIs<MatchCommandResult.Success<*>>(announcements.start(matchId, id, null, at.plusSeconds(seconds)))
    }

    private fun undo(event: UUID) {
        val before = eventService.snapshot(matchId)!!
        val request = UndoEventRequest(UUID.randomUUID(), event, before.logRevision)
        val result = assertIs<UndoCommandResult.Recorded>(eventService.undo(matchId, request)).response
        assertEquals(UndoCommandOutcome.APPLIED, result.outcome)
        assertEquals(result, assertIs<UndoCommandResult.Recorded>(eventService.undo(matchId, request)).response)
        assertEquals(before.logRevision + 1, eventService.snapshot(matchId)!!.logRevision)
    }

    private fun pickup(actor: UUID = w22): UUID {
        create(event("PULL", 0, n10))
        return create(event("PICKUP", 1, actor))
    }

    private fun event(type: String, seconds: Long, from: UUID, to: UUID? = null): Map<String, Any> =
        mapOf("eventId" to UUID.randomUUID(), "occurredAt" to at.plusSeconds(seconds), "type" to type) +
            if (to == null) mapOf("participantId" to from) else mapOf("fromParticipantId" to from, "toParticipantId" to to)

    private fun batch(vararg events: Map<String, Any>, sequence: Int, revision: Long) =
        mapOf("expectedLastSequenceNumber" to sequence, "expectedLogRevision" to revision, "events" to events)

    private fun create(event: Map<String, Any>): UUID = UUID.fromString(send(post(v1), event, 201)["id"].asText())

    private fun conflict(request: MockHttpServletRequestBuilder, body: Any?, type: String) {
        mvc.perform(if (body == null) request else request.json(body))
            .andExpect(status().isConflict)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(jsonPath("$.code").value("EVENT_HOLDER_MISMATCH"))
            .andExpect(jsonPath("$.attemptedEventType").value(type))
    }

    private fun send(request: MockHttpServletRequestBuilder, body: Any, code: Int): JsonNode =
        mapper.readTree(mvc.perform(request.json(body)).andExpect(status().`is`(code)).andReturn().response.contentAsString)

    private fun MockHttpServletRequestBuilder.json(body: Any): MockHttpServletRequestBuilder =
        contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(body))
}
