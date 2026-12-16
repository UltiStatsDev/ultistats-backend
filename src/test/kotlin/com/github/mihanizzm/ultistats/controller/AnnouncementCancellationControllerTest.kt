package com.github.mihanizzm.ultistats.controller

import com.fasterxml.jackson.databind.JsonNode
import com.github.mihanizzm.ultistats.fixture.LegacyDomainHttpSecurity
import com.github.mihanizzm.ultistats.obs.ObsScoreboardService
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val a5CancellationTime = Instant.parse("2026-07-28T12:00:17Z")

@Import(LegacyDomainHttpSecurity::class, AnnouncementCancellationControllerTest.FixedClock::class)
@AutoConfigureMockMvc
@SpringBootTest(properties = ["ultistats.announcements.write-enabled=true"])
class AnnouncementCancellationControllerTest : AnnouncementHttpFixture() {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var obs: ObsScoreboardService

    @TestConfiguration
    class FixedClock {
        @Bean
        @Primary
        fun cancellationTestClock(): Clock = Clock.fixed(a5CancellationTime, ZoneOffset.UTC)
    }
    @Test
    fun `cancel removes only the target and blocks stale starts and ends`() {
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        val future = Instant.now().plusSeconds(86_400)
        val start = mapOf("id" to first, "teamId" to match.teamIds[0], "startedAt" to future)
        val opened = command(route, start, 201)
        assertEquals(opened, command(route, start, 200))
        val receipt = command("$route/$first/cancel", null, 200)
        assertEquals(setOf("id", "cancelledAt"), receipt.fieldNames().asSequence().toSet())
        assertEquals(first.toString(), receipt["id"].asText())
        assertEquals(a5CancellationTime, Instant.parse(receipt["cancelledAt"].asText()))
        assertTrue(a5CancellationTime.isBefore(future))
        assertTrue(list().isEmpty)

        val next = command(route, mapOf("id" to second, "startedAt" to at), 201)
        val journalPath = "/api/v2/matches/${match.id}/events"
        val journal = read(journalPath)
        assertEquals("ANNOUNCEMENT_CONFLICT", command(route, start, 409)["code"].asText())
        assertEquals("ANNOUNCEMENT_CONFLICT",
            command("$route/$first/end", mapOf("endedAt" to future), 409)["code"].asText())
        assertEquals(receipt, command("$route/$first/cancel", null, 200))
        assertEquals(next, list().single())
        assertEquals(second, obs.exactSnapshot(match.id).activePauses.single().id)
        assertEquals(journal, read(journalPath))
        assertEquals(1, auditCount())
        createMatch()
        assertEquals("RESOURCE_NOT_FOUND", command("$route/$first/cancel", null, 404)["code"].asText())
        assertEquals(0, auditCount())
    }

    @Test
    fun `list exposes cancellation capability and closed or missing targets are preserved`() {
        mvc.perform(get(route)).andExpect(status().isOk)
            .andExpect(header().string("X-UltiStats-Announcement-Cancel-Enabled", "true"))
        val id = UUID.randomUUID()
        val start = mapOf("id" to id, "startedAt" to at)
        command(route, start, 201)
        val closed = command("$route/$id/end", mapOf("endedAt" to at.plusSeconds(8)), 200)
        assertEquals("ANNOUNCEMENT_NOT_OPEN", command("$route/$id/cancel", null, 409)["code"].asText())
        assertEquals("RESOURCE_NOT_FOUND", command("$route/${UUID.randomUUID()}/cancel", null, 404)["code"].asText())
        assertEquals(closed, command(route, start, 200))
        assertEquals(closed, list().single())
        createMatch()
        assertEquals("RESOURCE_NOT_FOUND", command("$route/$id/cancel", null, 404)["code"].asText())
    }
    @ParameterizedTest(name = "cancel = {0}")
    @ValueSource(booleans = [false, true])
    fun `A5 distinguishes a real eight second announcement from a correction`(cancel: Boolean) {
        val roster = matches.getOrThrow(match.id).participantsByTeam
        val puller = roster.getValue(match.teamIds[0]).first().participantId // N11
        val offense = roster.getValue(match.teamIds[1])
        val holder = offense[0].participantId // W22
        val receiver = offense[1].participantId // W10
        event("PULL", at.plusSeconds(1), mapOf("participantId" to puller))
        event("BRICK", at.plusSeconds(2), mapOf("participantId" to puller))
        event("PICKUP", at.plusSeconds(3), mapOf("participantId" to holder))
        val journalPath = "/api/v2/matches/${match.id}/events"
        val matchPath = "/api/v1/matches/${match.id}"
        val journal = read(journalPath)
        val details = read(matchPath)
        val lineups = read("$matchPath/point-lineups")
        val id = UUID.randomUUID()
        command(route, mapOf("id" to id, "startedAt" to at.plusSeconds(9)), 201)
        assertEquals(id, obs.exactSnapshot(match.id).activePauses.single().id)
        if (cancel) {
            val receipt = command("$route/$id/cancel", null, 200)
            assertEquals(at.plusSeconds(17).toString(), receipt["cancelledAt"].asText())
        } else {
            command("$route/$id/end", mapOf("endedAt" to at.plusSeconds(17)), 200)
        }
        assertTrue(obs.exactSnapshot(match.id).activePauses.isEmpty())
        assertEquals(journal, read(journalPath))
        assertEquals(details, read(matchPath))
        assertEquals(lineups, read("$matchPath/point-lineups"))

        val pass = mapOf("fromParticipantId" to holder, "toParticipantId" to receiver)
        event("PASS", at.plusSeconds(21), pass)
        val stats = read("$matchPath/statistics")
        val announcements = stats["announcements"]
        assertEquals(if (cancel) 0 else 1, announcements["count"].asInt())
        assertEquals(if (cancel) 0 else 8_000, announcements["durationMs"].asInt())
        assertEquals(announcements["count"], announcements["unknown"]["count"])
        assertTrue(announcements["byTeam"].all { it["count"].asInt() == 0 })
        val holderTime = stats["teams"][1]["participants"].single {
            it["participantId"].asText() == holder.toString()
        }["time"]
        val holdMs = if (cancel) 18_000 else 10_000
        assertEquals(holdMs, holderTime["possessionTimeMs"].asInt())
        assertEquals(holdMs, holderTime["averagePossessionTimeMs"].asInt())
        assertEquals(if (cancel) 1 else 0, auditCount())

        if (cancel) {
            command("$eventRoute/undo", null, 200)
            assertTrue(list().isEmpty)
            event("PASS", at.plusSeconds(21), pass)
        }
        event("GOAL", at.plusSeconds(22), mapOf("fromParticipantId" to receiver, "toParticipantId" to holder))
        command("$matchPath/end", mapOf("timestamp" to at.plusSeconds(23)), 200)
        val exported = command("/api/v1/matches/export", mapOf("matchIds" to listOf(match.id)), 200)["matches"].single()
        if (cancel) {
            assertEquals("RESOURCE_NOT_FOUND", correct(id, mapOf("teamId" to match.teamIds[0], "expectedAttributionRevision" to 0),
                404)["code"].asText())
            assertFalse(exported.has("announcements"))
            assertTrue(list().isEmpty)
            assertEquals(1, auditCount())
        } else {
            assertEquals(id.toString(), exported["announcements"].single()["id"].asText())
            assertEquals(0, auditCount())
        }
    }

    private fun auditCount() = jdbc.queryForObject(
        "SELECT count(*) FROM match_announcement_cancellations WHERE match_id = ?", Int::class.javaObjectType, match.id,
    )

    private fun read(path: String): JsonNode = mapper.readTree(
        mvc.perform(get(path)).andExpect(status().isOk).andReturn().response.contentAsByteArray,
    )

}
