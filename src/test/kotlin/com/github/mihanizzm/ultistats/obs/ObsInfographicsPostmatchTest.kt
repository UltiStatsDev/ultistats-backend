package com.github.mihanizzm.ultistats.obs

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.mihanizzm.ultistats.MatchAbstractTest
import com.github.mihanizzm.ultistats.dto.request.PointCompletionActionType
import com.github.mihanizzm.ultistats.dto.request.PointCompletionInsertion
import com.github.mihanizzm.ultistats.dto.response.statistics.AnnouncementSummaryResponse
import com.github.mihanizzm.ultistats.dto.response.statistics.AnnouncementTotalsResponse
import com.github.mihanizzm.ultistats.dto.response.statistics.DefenseStatisticsResponse
import com.github.mihanizzm.ultistats.dto.response.statistics.MatchStatisticsResponse
import com.github.mihanizzm.ultistats.dto.response.statistics.MatchTimeStatisticsResponse
import com.github.mihanizzm.ultistats.dto.response.statistics.TeamAttackStatisticsResponse
import com.github.mihanizzm.ultistats.dto.response.statistics.TeamStatisticsResponse
import com.github.mihanizzm.ultistats.dto.response.statistics.TeamTimeStatisticsResponse
import com.github.mihanizzm.ultistats.facade.StatisticsFacade
import com.github.mihanizzm.ultistats.model.EventEntity
import com.github.mihanizzm.ultistats.model.Match
import com.github.mihanizzm.ultistats.model.MatchStatus
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.OnePlayerEvent
import com.github.mihanizzm.ultistats.model.events.PointTimeline
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataEventRepository
import com.github.mihanizzm.ultistats.service.PointLineupClient
import com.github.mihanizzm.ultistats.service.result.EventCommandResult
import com.github.mihanizzm.ultistats.service.result.MatchCommandResult
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ObsInfographicsPostmatchTest {
    private val matchId = UUID(0, 1)
    private val left = UUID(0, 2)
    private val right = UUID(0, 3)
    private val horizon = Instant.parse("2026-11-26T12:34:56Z")

    @Test
    fun `projects six canonical counters in selected team order and preserves event horizon`() {
        val home = team(left, complete = 5, all = 7, defense = DefenseStatisticsResponse(2, 3, 4, 4, 1), breaks = 2)
        val away = team(right)
        val panel = project(away, home)
        assertEquals(horizon, panel.statsAsOfEventAt)
        assertEquals(listOf(left, right), panel.teams.map { it.teamId })
        assertEquals(listOf(0, 12), panel.teams.map { it.score })
        assertEquals(ObsPostmatchMetrics(5, 2, 9, 4, 1, 2), panel.teams[0].metrics)
        assertEquals(5.0 / 7, panel.teams[0].accuracy)
        assertEquals(ObsPostmatchMetrics(0, 0, 0, 0, 0, 0), panel.teams[1].metrics)
        assertNull(panel.teams[1].accuracy)
    }

    @Test
    fun `uses combined canonical possession with real one sided zero and no all zero shares`() {
        val examples = listOf(
            Triple(360_000L, 240_000L, listOf(0.6, 0.4)),
            Triple(1L, 2L, listOf(1.0 / 3, 2.0 / 3)),
            Triple(0L, 5L, listOf(0.0, 1.0)),
            Triple(0L, 0L, listOf(null, null)),
            Triple(1L, -1L, listOf(null, null)),
        )
        for ((home, away, fractions) in examples) {
            val panel = project(team(left, possession = home), team(right, possession = away))
            assertEquals(fractions, panel.teams.map { it.possession })
            assertEquals(home.takeIf { it >= 0 }, panel.teams[0].possessionTimeMs)
        }
    }

    @Test
    fun `invalid derived counters and absent legacy team are unavailable independently`() {
        val invalid = team(left, complete = 7, all = 5, defense = DefenseStatisticsResponse(-1, 2, 3, 0, 0), breaks = -1)
        val panel = project(invalid)
        assertNull(panel.teams[0].accuracy)
        assertNull(panel.teams[0].possession)
        assertEquals(ObsPostmatchMetrics(7, null, null, 0, 0, null), panel.teams[0].metrics)
        assertEquals(ObsPostmatchMetrics(null, null, null, null, null, null), panel.teams[1].metrics)
        assertEquals(12, panel.teams[1].score)
        assertNull(panel.teams[1].possessionTimeMs)
        assertEquals(0.0, project(team(left, all = 2), team(right)).teams[0].accuracy)

        val max = Int.MAX_VALUE
        val largeBlocks = project(team(left, defense = DefenseStatisticsResponse(max, max, max, 0, 0)))
        assertEquals(6_442_450_941L, largeBlocks.teams[0].metrics.blocks)
    }

    private fun project(vararg teams: TeamStatisticsResponse) = ObsInfographicsPostmatchService.project(
        listOf(left, right), mapOf(right to 12, left to 0), MatchStatisticsResponse(
            matchId, teams.toList(), MatchTimeStatisticsResponse(800_000, 11, 22, 33, 799_934),
            AnnouncementSummaryResponse(0, 0, emptyList(), AnnouncementTotalsResponse(0, 0)),
        ), horizon,
    )

    private fun team(
        id: UUID, possession: Long = 0, complete: Int = 0, all: Int = 0,
        defense: DefenseStatisticsResponse = DefenseStatisticsResponse(0, 0, 0, 0, 0), breaks: Int = 0,
    ) = TeamStatisticsResponse(
        id, "Команда", TeamAttackStatisticsResponse(0, complete, all, 0, 0, 0, breaks),
        defense, TeamTimeStatisticsResponse(possession, 0, 0), emptyList(),
    )
}

@SpringBootTest(properties = ["spring.datasource.url=jdbc:h2:mem:obs-postmatch;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE"])
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import(ObsSourceKeysIntegrationTest.Config::class)
class ObsInfographicsPostmatchPayloadTest : MatchAbstractTest() {
    @Autowired private lateinit var mvc: MockMvc
    @Autowired private lateinit var json: ObjectMapper
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var statistics: StatisticsFacade
    @Autowired private lateinit var events: SpringDataEventRepository

    @Test
    fun `protected finished infographics use the saved scoreboard by team UUID`() {
        val matchId = UUID.randomUUID()
        val start = Instant.parse(START_DATE)
        val ids = listOf(TEAM_2.id, TEAM_1.id)
        matchService.create(Match(matchId, ids))
        assertIs<MatchCommandResult.Success<*>>(matchService.startMatch(matchId, start))
        val play = listOf(
            OnePlayerEvent(PLAYERS_1[0].id, start.plusSeconds(1), EventType.PULL),
            OnePlayerEvent(PLAYERS_2[0].id, start.plusSeconds(2), EventType.PICKUP),
            TwoPlayerEvent(PLAYERS_2[0].id, PLAYERS_2[1].id, start.plusSeconds(3), EventType.PASS),
        )
        val originals = play.map { assertIs<EventCommandResult.Success>(eventService.create(it, matchId)).event }
        val horizon = start.plusSeconds(8)
        val marker = UUID.randomUUID()
        events.save(EventEntity(marker, matchId, 4, EventType.POINT_RESULT, horizon, teamId = TEAM_2.id))
        matchService.recalculateScore(matchId)
        assertIs<MatchCommandResult.Success<*>>(
            matchService.endMatch(matchId, start.plusSeconds(10), PointLineupClient.POINT_RESULTS),
        )

        val infographicKey = sourceKey(matchId, ObsSourceKeyScope.EXACT_INFOGRAPHICS)
        val scoreboardKey = sourceKey(matchId, ObsSourceKeyScope.EXACT_SCOREBOARD)
        val infographicPath = "/api/v1/obs/sources/infographics/$matchId"
        val scoreboardPath = "/api/v1/obs/sources/scoreboard/$matchId"
        fun infographic() = read(infographicPath, infographicKey).also {
            assertEquals("FINISHED", it["status"].asText())
        }["postmatch"]
        fun scores(teams: JsonNode) = teams.map {
            val score = it["score"]
            assertTrue(score.isIntegralNumber)
            UUID.fromString(it["teamId"].asText()) to score.intValue()
        }

        val raw = infographic()
        assertEquals(listOf(TEAM_2.id to 1, TEAM_1.id to 0), scores(raw["teams"]))
        assertEquals(1, raw["teams"][0]["metrics"]["accuratePasses"].intValue())

        val journal = eventService.getAllEventsOfMatch(matchId, PointLineupClient.POINT_RESULTS)
        val point = PointTimeline.from(matchId, MatchStatus.FINISHED, journal).single { it.closingEventId == marker }
        val restoredPass = PointCompletionInsertion(
            UUID.randomUUID(), originals.last().id, PointCompletionActionType.PASS, PLAYERS_2[1].id, PLAYERS_2[0].id, 5000L,
        )
        jdbc.update(
            "INSERT INTO match_point_completion_approvals (match_id, point_id, closing_event_id, insertions) VALUES (?, ?, ?, ?)",
            matchId, point.pointId, marker, json.writeValueAsString(listOf(restoredPass)),
        )

        val before = infographic()
        assertEquals(listOf(TEAM_2.id to 1, TEAM_1.id to 0), scores(before["teams"]))
        assertEquals(horizon, Instant.parse(before["statsAsOfEventAt"].asText()))
        assertEquals(2, before["teams"][0]["metrics"]["accuratePasses"].intValue())

        // Simulate a persisted score that differs from the event-based statistics.
        jdbc.update("UPDATE match_teams SET score = 0 WHERE match_id = ? AND team_id = ?", matchId, TEAM_2.id)
        jdbc.update("UPDATE match_teams SET score = 12 WHERE match_id = ? AND team_id = ?", matchId, TEAM_1.id)
        val aggregate = assertNotNull(statistics.get(matchId))
        assertEquals(mapOf(TEAM_2.id to 1, TEAM_1.id to 0), aggregate.teams.associate { it.teamId to it.attack.score })

        val scoreboard = read(scoreboardPath, scoreboardKey)
        assertEquals("FINISHED", scoreboard["status"].asText())
        val expected = listOf(TEAM_2.id to 0, TEAM_1.id to 12)
        assertEquals(expected, scores(scoreboard["teams"]))
        val after = infographic()
        assertEquals(expected, scores(after["teams"]))
        assertEquals(before["statsAsOfEventAt"], after["statsAsOfEventAt"])
        for ((previous, current) in before["teams"].zip(after["teams"])) {
            for (field in listOf("accuracy", "possessionTimeMs", "possession", "metrics")) {
                assertEquals(previous[field], current[field], field)
            }
        }
        read(infographicPath, null, 401)
        read(infographicPath, scoreboardKey, 403)
    }

    private fun sourceKey(matchId: UUID, scope: ObsSourceKeyScope): String {
        val secret = UUID.randomUUID().toString().replace("-", "") + "synthetic00"
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret.toByteArray()))
        jdbc.update(
            "INSERT INTO obs_source_keys(key_id, match_id, scope, secret_digest, created_at) VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP)",
            UUID.randomUUID(), matchId, scope.name, digest,
        )
        return secret
    }

    private fun read(path: String, key: String?, status: Int = 200): JsonNode {
        val request = get(path)
        key?.let { request.header(HttpHeaders.AUTHORIZATION, "Bearer $it") }
        val response = mvc.perform(request).andReturn().response
        assertEquals(status, response.status)
        assertEquals("no-store", response.getHeader(HttpHeaders.CACHE_CONTROL))
        return json.readTree(response.contentAsString)
    }
}
