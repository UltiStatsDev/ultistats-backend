package com.github.mihanizzm.ultistats.controller

import org.springframework.context.annotation.Import
import com.github.mihanizzm.ultistats.fixture.LegacyDomainHttpSecurity

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.github.mihanizzm.ultistats.model.Match
import com.github.mihanizzm.ultistats.model.MatchParticipantKind
import com.github.mihanizzm.ultistats.model.Player
import com.github.mihanizzm.ultistats.model.Team
import com.github.mihanizzm.ultistats.model.events.AnnouncementStartEvent
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.OnePlayerEvent
import com.github.mihanizzm.ultistats.model.events.SystemEvent
import com.github.mihanizzm.ultistats.model.events.TeamEvent
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import com.github.mihanizzm.ultistats.service.EventService
import com.github.mihanizzm.ultistats.service.MatchService
import com.github.mihanizzm.ultistats.service.PlayerService
import com.github.mihanizzm.ultistats.service.TeamPlayerService
import com.github.mihanizzm.ultistats.service.TeamService
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.SoftAssertions.assertSoftly
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.io.ByteArrayInputStream
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.zip.ZipInputStream

@Import(LegacyDomainHttpSecurity::class)
@SpringBootTest
@AutoConfigureMockMvc
@Suppress("NonAsciiCharacters")
class StatisticsControllerTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var objectMapper: ObjectMapper

    @Autowired
    lateinit var matchService: MatchService

    @Autowired
    lateinit var teamService: TeamService

    @Autowired
    lateinit var playerService: PlayerService

    @Autowired
    lateinit var eventService: EventService

    @Autowired
    lateinit var teamPlayerService: TeamPlayerService

    @Autowired
    lateinit var jdbc: JdbcTemplate

    private lateinit var team1: Team
    private lateinit var team2: Team
    private lateinit var players1: List<Player>
    private lateinit var players2: List<Player>
    private lateinit var match: Match

    @BeforeEach
    fun setup() {
        matchService.getAll().forEach { matchService.delete(it.id) }
        teamService.getAll().forEach { teamService.delete(it.id) }
        playerService.getAll().forEach { playerService.delete(it.id) }

        val (t1, p1) = createTestTeam("Команда 1")
        val (t2, p2) = createTestTeam("Команда 2")
        team1 = t1
        team2 = t2
        players1 = p1
        players2 = p2
        match = createTestMatch(team1, team2)
        matchService.startMatch(match.id, MATCH_STARTED_AT)
    }

    @Test
    fun `Статистика события возвращает сгруппированный контракт со снимками и миллисекундами`() {
        eventService.create(OnePlayerEvent(players2[0].id, MATCH_STARTED_AT.plusSeconds(1), EventType.PULL), match.id)
        eventService.create(OnePlayerEvent(players1[0].id, MATCH_STARTED_AT.plusSeconds(2), EventType.PICKUP), match.id)
        eventService.create(TwoPlayerEvent(players1[0].id, players1[1].id, MATCH_STARTED_AT.plusSeconds(3), EventType.PASS), match.id)

        teamService.update(team1.copy(name = "Переименованная команда"))
        playerService.update(players1[0].copy(firstName = "Новый", lastName = "Игрок"))

        mockMvc.perform(get("/api/v1/matches/${match.id}/statistics"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.matchId").value(match.id.toString()))
            .andExpect(jsonPath("$.teams.length()").value(2))
            .andExpect(jsonPath("$.teams[0].teamId").value(team1.id.toString()))
            .andExpect(jsonPath("$.teams[0].teamName").value("Команда 1"))
            .andExpect(jsonPath("$.teams[1].teamId").value(team2.id.toString()))
            .andExpect(jsonPath("$.teams[1].teamName").value("Команда 2"))
            .andExpect(jsonPath("$.teams[0].participants[0].firstName").value("Игрок"))
            .andExpect(jsonPath("$.teams[0].participants[0].lastName").value("Один"))
            .andExpect(jsonPath("$.teams[0].participants[0].displayName").value("Игрок Один"))
            .andExpect(jsonPath("$.teams[0].attack.allPasses").value(1))
            .andExpect(jsonPath("$.teams[0].attack.breaks").value(0))
            .andExpect(jsonPath("$.teams[1].attack.breaks").value(0))
            .andExpect(jsonPath("$.time.totalTimeMs").isNumber)
            .andExpect(jsonPath("$.teams[0].time.possessionTimeMs").isNumber)
            .andExpect(jsonPath("$.teams[0].participants[0].time.possessionTimeMs").isNumber)
            .andExpect(jsonPath("$.playerStatistics").doesNotExist())
            .andExpect(jsonPath("$.teamStatistics").doesNotExist())
    }

    @Test
    fun `Completed announcements report teams in snapshot order and zero for a legacy log`() {
        eventService.create(OnePlayerEvent(players1[0].id, MATCH_STARTED_AT.plusSeconds(1), EventType.PULL), match.id)

        mockMvc.perform(get("/api/v1/matches/${match.id}/statistics"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.announcements.count").value(0))
            .andExpect(jsonPath("$.announcements.durationMs").value(0))
            .andExpect(jsonPath("$.announcements.byTeam.length()").value(2))
            .andExpect(jsonPath("$.announcements.byTeam[0].teamId").value(team1.id.toString()))
            .andExpect(jsonPath("$.announcements.byTeam[0].count").value(0))
            .andExpect(jsonPath("$.announcements.byTeam[0].durationMs").value(0))
            .andExpect(jsonPath("$.announcements.byTeam[1].teamId").value(team2.id.toString()))
            .andExpect(jsonPath("$.announcements.byTeam[1].count").value(0))
            .andExpect(jsonPath("$.announcements.byTeam[1].durationMs").value(0))
            .andExpect(jsonPath("$.announcements.unknown.count").value(0))
            .andExpect(jsonPath("$.announcements.unknown.durationMs").value(0))
    }

    @Test
    fun `Completed announcement totals include unknown and remove an undone end`() {
        eventService.create(OnePlayerEvent(players1[0].id, MATCH_STARTED_AT.plusSeconds(1), EventType.PULL), match.id)

        fun start(teamId: UUID?, seconds: Long) = eventService.create(
            AnnouncementStartEvent(teamId, MATCH_STARTED_AT.plusSeconds(seconds)), match.id,
        )

        fun end(seconds: Long, nanos: Long = 0) = eventService.create(
            SystemEvent(MATCH_STARTED_AT.plusSeconds(seconds).plusNanos(nanos), EventType.ANNOUNCEMENT_END), match.id,
        )

        start(team1.id, 2)
        end(3, 600_000)
        start(team1.id, 4)
        end(4)
        start(team2.id, 5)
        end(5)
        start(null, 6)
        end(8, 600_000)

        fun assertTotals(unknownCount: Int, unknownDuration: Int, totalDuration: Int) {
            mockMvc.perform(get("/api/v1/matches/${match.id}/statistics"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.announcements.count").value(3 + unknownCount))
                .andExpect(jsonPath("$.announcements.durationMs").value(totalDuration))
                .andExpect(jsonPath("$.announcements.byTeam[0].teamId").value(team1.id.toString()))
                .andExpect(jsonPath("$.announcements.byTeam[0].count").value(2))
                .andExpect(jsonPath("$.announcements.byTeam[0].durationMs").value(1000))
                .andExpect(jsonPath("$.announcements.byTeam[1].teamId").value(team2.id.toString()))
                .andExpect(jsonPath("$.announcements.byTeam[1].count").value(1))
                .andExpect(jsonPath("$.announcements.byTeam[1].durationMs").value(0))
                .andExpect(jsonPath("$.announcements.unknown.count").value(unknownCount))
                .andExpect(jsonPath("$.announcements.unknown.durationMs").value(unknownDuration))
        }

        assertTotals(1, 2000, 3001)
        start(null, 9)
        assertTotals(1, 2000, 3001)
        eventService.undoLast(match.id)
        eventService.undoLast(match.id)
        assertTotals(0, 0, 1000)
    }

    @Test
    fun `Reversed legacy announcement keeps its team and does not rewind possession`() {
        fun at(seconds: Long) = MATCH_STARTED_AT.plusSeconds(seconds)
        val endId = UUID.randomUUID()
        eventService.create(OnePlayerEvent(players2[0].id, at(1), EventType.PULL), match.id)
        eventService.create(OnePlayerEvent(players1[0].id, at(2), EventType.PICKUP), match.id)
        eventService.create(AnnouncementStartEvent(team2.id, at(8)), match.id)
        eventService.create(SystemEvent(at(9), EventType.ANNOUNCEMENT_END), match.id, endId)
        eventService.create(TwoPlayerEvent(players1[0].id, players1[1].id, at(11), EventType.PASS), match.id)
        eventService.create(TwoPlayerEvent(players1[1].id, players1[0].id, at(14), EventType.GOAL), match.id)

        val path = "/api/v1/matches/${match.id}"
        val journalPath = "/api/v2/matches/${match.id}/events"
        fun read(path: String) = objectMapper.readTree(mockMvc.perform(get(path))
            .andExpect(status().isOk).andReturn().response.contentAsByteArray)
        val before = read(journalPath)
        // Emulate an already accepted legacy row with a clock reversal.
        assertThat(jdbc.update("UPDATE events SET occurred_at = ?, original_occurred_at = ? WHERE id = ?",
            at(5).atOffset(ZoneOffset.UTC), at(5).toString(), endId)).isEqualTo(1)
        val expected = before.deepCopy<ObjectNode>()
        (expected["events"][3] as ObjectNode).put("occurredAt", at(5).toString())
        assertThat(read(journalPath)).isEqualTo(expected)

        val stats = read("$path/statistics")
        val announcements = stats["announcements"]
        val offense = stats["teams"][0]
        val holderId = before["events"][1]["participantId"].asText()
        val receiverId = before["events"][4]["toParticipantId"].asText()
        val holder = offense["participants"].single { it["participantId"].asText() == holderId }
        val receiver = offense["participants"].single { it["participantId"].asText() == receiverId }
        assertSoftly { softly ->
            softly.assertThat(announcements["count"].asInt()).describedAs("announcement count").isEqualTo(1)
            softly.assertThat(announcements["durationMs"].asLong()).describedAs("announcement duration").isZero()
            softly.assertThat(announcements["byTeam"][1]["teamId"].asText()).isEqualTo(team2.id.toString())
            softly.assertThat(announcements["byTeam"][1]["count"].asInt()).isEqualTo(1)
            softly.assertThat(announcements["byTeam"][1]["durationMs"].asLong()).isZero()
            softly.assertThat(holder["time"]["possessionTimeMs"].asLong()).describedAs("original holder time").isEqualTo(9000L)
            softly.assertThat(holder["time"]["averagePossessionTimeMs"].asLong()).isEqualTo(9000L)
            softly.assertThat(receiver["time"]["possessionTimeMs"].asLong()).describedAs("receiving holder time").isEqualTo(3000L)
            softly.assertThat(offense["time"]["possessionTimeMs"].asLong()).isEqualTo(12000L)
            softly.assertThat(stats["time"]["totalTimeMs"].asLong()).isEqualTo(13000L)
            softly.assertThat(stats["time"]["pureGameTimeMs"].asLong()).isEqualTo(13000L)
            softly.assertThat(offense["attack"]["score"].asInt()).isEqualTo(1)
        }
        assertThat(read(journalPath)).isEqualTo(expected)
    }

    @Test
    fun `UNKNOWN break is rebuilt after undo and deleted canonical goals`() {
        val unknowns = matchService.getOrThrow(match.id).participantsByTeam.getValue(team1.id)
            .filter { it.kind == MatchParticipantKind.UNKNOWN }
        eventService.create(OnePlayerEvent(unknowns[0].participantId, MATCH_STARTED_AT.plusSeconds(1), EventType.PULL), match.id)
        eventService.create(OnePlayerEvent(players2[0].id, MATCH_STARTED_AT.plusSeconds(2), EventType.PICKUP), match.id)
        eventService.create(OnePlayerEvent(players2[0].id, MATCH_STARTED_AT.plusSeconds(3), EventType.INCOMPLETE_PASS), match.id)
        eventService.create(OnePlayerEvent(unknowns[0].participantId, MATCH_STARTED_AT.plusSeconds(4), EventType.PICKUP), match.id)
        val goal = TwoPlayerEvent(unknowns[0].participantId, unknowns[1].participantId, MATCH_STARTED_AT.plusSeconds(5), EventType.GOAL)
        eventService.create(goal, match.id)

        fun assertBreaks(expected: Int) {
            mockMvc.perform(get("/api/v1/matches/${match.id}/statistics"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.teams[0].attack.breaks").value(expected))
                .andExpect(jsonPath("$.teams[0].attack.score").value(expected))
                .andExpect(jsonPath("$.teams[1].attack.breaks").value(0))
        }
        assertBreaks(1)
        eventService.undoLast(match.id)
        assertBreaks(0)
        eventService.create(goal, match.id)
        assertBreaks(1)
        eventService.remove(eventService.getAllEventsOfMatch(match.id).last().id, match.id)
        assertBreaks(0)
    }

    @Test
    fun `UNKNOWN defender Callahan counts a single break and keeps defense and time`() {
        val unknown = matchService.getOrThrow(match.id).participantsByTeam.getValue(team1.id)
            .first { it.kind == MatchParticipantKind.UNKNOWN }
        eventService.create(OnePlayerEvent(players1[0].id, MATCH_STARTED_AT.plusSeconds(1), EventType.PULL), match.id)
        eventService.create(OnePlayerEvent(players2[0].id, MATCH_STARTED_AT.plusSeconds(2), EventType.PICKUP), match.id)
        eventService.create(TwoPlayerEvent(players2[0].id, unknown.participantId, MATCH_STARTED_AT.plusSeconds(5), EventType.CALLAHAN), match.id)
        mockMvc.perform(get("/api/v1/matches/${match.id}/statistics"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.teams[0].attack.breaks").value(1))
            .andExpect(jsonPath("$.teams[0].attack.score").value(1))
            .andExpect(jsonPath("$.teams[0].defense.callahans").value(1))
            .andExpect(jsonPath("$.teams[1].attack.breaks").value(0))
            .andExpect(jsonPath("$.teams[1].attack.score").value(0))
            .andExpect(jsonPath("$.teams[1].time.possessionTimeMs").value(3000))
            .andExpect(jsonPath("$.time.totalTimeMs").value(4000))
    }

    @Test
    fun `Незаполняемые и дублирующиеся поля не публикуются в статистике`() {
        val response = mockMvc.perform(get("/api/v1/matches/${match.id}/statistics"))
            .andExpect(status().isOk)
            .andReturn()

        val statistics = objectMapper.readTree(response.response.contentAsString)
        assertThat(statistics["teams"].map { it["attack"]["breaks"].intValue() }).containsExactly(0, 0)
        val removedFields = listOf(
            "saves",
            "saveGoals",
            "possessionTime",
            "percentOfPossession",
            "timeSpentOnViolationDiscussions",
        )

        removedFields.forEach { field ->
            assertThat(statistics.findValues(field))
                .describedAs("Поле %s не должно входить в Statistics API", field)
                .isEmpty()
        }
    }

    @Test
    fun `Статистика включает четыре неизвестных участника с явными nullable полями`() {
        val expectedUnknownIds = matchService.getOrThrow(match.id).participantsByTeam.values.flatten()
            .filter { it.kind == MatchParticipantKind.UNKNOWN }
            .map { it.participantId.toString() }
            .toSet()

        val response = mockMvc.perform(get("/api/v1/matches/${match.id}/statistics"))
            .andExpect(status().isOk)
            .andReturn()
        val teams = objectMapper.readTree(response.response.contentAsString).get("teams")
        val participants = teams.flatMap { team -> team.get("participants").toList() }
        val unknowns = participants.filter { it.get("kind").asText() == MatchParticipantKind.UNKNOWN.name }

        assertThat(participants).allSatisfy { participant ->
            assertThat(participant.hasNonNull("participantId")).isTrue()
            assertThat(participant.has("playerId")).isFalse()
        }
        assertThat(unknowns.map { it.get("participantId").asText() })
            .containsExactlyInAnyOrderElementsOf(expectedUnknownIds)
        assertThat(unknowns).hasSize(4)
        assertThat(unknowns).allSatisfy { unknown ->
            assertThat(unknown.has("firstName")).isTrue()
            assertThat(unknown.get("firstName").isNull).isTrue()
            assertThat(unknown.has("lastName")).isTrue()
            assertThat(unknown.get("lastName").isNull).isTrue()
            assertThat(unknown.has("number")).isTrue()
            assertThat(unknown.get("number").isNull).isTrue()
            assertThat(unknown.get("displayName").asText())
                .isEqualTo("Неизвестный игрок ${unknown.get("unknownSlot").asInt()}")
        }
    }

    @Test
    fun `Несуществующий матч возвращает структурированный 404`() {
        val missingId = UUID.randomUUID()
        val instance = "/api/v1/matches/$missingId/statistics"

        mockMvc.perform(get(instance))
            .andExpect(status().isNotFound)
            .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"))
            .andExpect(jsonPath("$.title").value("Resource not found"))
            .andExpect(jsonPath("$.detail").value("Match $missingId not found"))
            .andExpect(jsonPath("$.instance").value(instance))
    }

    @Test
    fun `Мягко удаленный матч возвращает структурированный 404`() {
        matchService.delete(match.id)
        val instance = "/api/v1/matches/${match.id}/statistics"

        mockMvc.perform(get(instance))
            .andExpect(status().isNotFound)
            .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"))
            .andExpect(jsonPath("$.instance").value(instance))
    }

    @Test
    fun `Временная статистика публикуется числом миллисекунд`() {
        eventService.create(OnePlayerEvent(players1[0].id, MATCH_STARTED_AT.plusSeconds(1), EventType.PULL), match.id)
        eventService.create(OnePlayerEvent(players2[0].id, MATCH_STARTED_AT.plusSeconds(10), EventType.PICKUP), match.id)
        eventService.create(TeamEvent(team2.id, MATCH_STARTED_AT.plusSeconds(15), EventType.TIMEOUT_START), match.id)
        eventService.create(TeamEvent(team2.id, MATCH_STARTED_AT.plusSeconds(75), EventType.TIMEOUT_END), match.id)
        eventService.create(TwoPlayerEvent(players2[0].id, players2[1].id, MATCH_STARTED_AT.plusSeconds(90), EventType.PASS), match.id)
        eventService.create(TwoPlayerEvent(players2[1].id, players2[2].id, MATCH_STARTED_AT.plusSeconds(100), EventType.GOAL), match.id)

        mockMvc.perform(get("/api/v1/matches/${match.id}/statistics"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.time.totalTimeMs").isNumber)
            .andExpect(jsonPath("$.time.betweenPointsTimeMs").isNumber)
            .andExpect(jsonPath("$.time.timeoutTimeMs").isNumber)
            .andExpect(jsonPath("$.time.halftimeTimeMs").isNumber)
            .andExpect(jsonPath("$.time.pureGameTimeMs").isNumber)
            .andExpect(jsonPath("$.teams[1].time.possessionTimeMs").isNumber)
            .andExpect(jsonPath("$.teams[1].time.betweenPointsTimeMs").isNumber)
            .andExpect(jsonPath("$.teams[1].time.timeoutTimeMs").isNumber)
            .andExpect(jsonPath("$.teams[1].participants[0].time.possessionTimeMs").isNumber)
            .andExpect(jsonPath("$.teams[1].participants[0].time.averagePossessionTimeMs").value(20_000))
            .andExpect(jsonPath("$.teams[1].participants[0].time.averagePossessionTimeAvailable").value(true))
    }

    @Test
    fun `Экспорт скачивает ZIP с CSV таблицами и snapshot данными`() {
        val response = mockMvc.perform(
            get("/api/v1/matches/${match.id}/statistics/export")
                .accept("application/zip"),
        )
            .andExpect(status().isOk)
            .andExpect(content().contentType("application/zip"))
            .andExpect(
                header().string(
                    HttpHeaders.CONTENT_DISPOSITION,
                    "attachment; filename=\"match_${match.id}_statistics.zip\"",
                ),
            )
            .andReturn()

        val entries = readZipEntries(response.response.contentAsByteArray)
        assertThat(entries.keys).containsExactly("match.csv", "teams.csv", "participants.csv")
        assertThat(entries.getValue("match.csv")).startsWith("match_id,total_time_ms,")
        assertThat(entries.getValue("teams.csv"))
            .contains("${match.id},${team1.id},Команда 1,")
            .contains("${match.id},${team2.id},Команда 2,")
        assertThat(entries.getValue("participants.csv"))
            .contains("${players1[0].id},PLAYER,,Игрок,Один,Игрок Один,1,")
            .contains("UNKNOWN,1,,,Неизвестный игрок 1,,")
    }

    @Test
    fun `Экспорт отсутствующего матча возвращает структурированный 404`() {
        val missingId = UUID.randomUUID()
        val instance = "/api/v1/matches/$missingId/statistics/export"

        mockMvc.perform(get(instance).accept("application/zip"))
            .andExpect(status().isNotFound)
            .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
            .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"))
            .andExpect(jsonPath("$.detail").value("Match $missingId not found"))
            .andExpect(jsonPath("$.instance").value(instance))
    }

    @Test
    fun `OpenAPI документирует стабильный ответ и ProblemDetail`() {
        mockMvc.perform(get("/v3/api-docs"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.paths['/api/v1/matches/{matchId}/statistics'].get.responses['200'].content['application/json'].schema['\$ref']")
                .value("#/components/schemas/MatchStatisticsResponse"))
            .andExpect(jsonPath("$.components.schemas.PlayerTimeStatisticsResponse.properties.averagePossessionTimeAvailable.type").value("boolean"))
            .andExpect(jsonPath("$.paths['/api/v1/matches/{matchId}/statistics'].get.responses['200'].content['application/json'].example.teams[0].participants[0].time.averagePossessionTimeAvailable").value(true))
            .andExpect(jsonPath("$.paths['/api/v1/matches/{matchId}/statistics'].get.responses['200'].content['application/json'].example.time.totalTimeMs").isNumber)
            .andExpect(jsonPath("$.paths['/api/v1/matches/{matchId}/statistics'].get.responses['200'].content['application/json'].example.teams[0].participants[0].displayName").value("Ivan Ivanov"))
            .andExpect(jsonPath("$.paths['/api/v1/matches/{matchId}/statistics'].get.responses['200'].content['application/json'].example.teams[0].participants[0].attack.passes").isNumber)
            .andExpect(jsonPath("$.paths['/api/v1/matches/{matchId}/statistics'].get.responses['200'].content['application/json'].example.teams[0].participants[0].time.possessionTimeMs").isNumber)
            .andExpect(jsonPath("$.paths['/api/v1/matches/{matchId}/statistics'].get.responses['404'].content['application/problem+json'].schema['\$ref']")
                .value("#/components/schemas/ProblemDetail"))
    }

    @Test
    fun `OpenAPI документирует ZIP экспорт и ProblemDetail`() {
        mockMvc.perform(get("/v3/api-docs"))
            .andExpect(status().isOk)
            .andExpect(
                jsonPath("$.paths['/api/v1/matches/{matchId}/statistics/export'].get.responses['200'].content['application/zip'].schema.type")
                    .value("string"),
            )
            .andExpect(
                jsonPath("$.paths['/api/v1/matches/{matchId}/statistics/export'].get.responses['200'].content['application/zip'].schema.format")
                    .value("binary"),
            )
            .andExpect(
                jsonPath("$.paths['/api/v1/matches/{matchId}/statistics/export'].get.responses['404'].content['application/problem+json'].schema['\$ref']")
                    .value("#/components/schemas/ProblemDetail"),
            )
    }

    @Test
    fun `OpenAPI documents nonnegative integer team breaks and example`() {
        mockMvc.perform(get("/v3/api-docs"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.components.schemas.TeamAttackStatisticsResponse.properties.breaks.type").value("integer"))
            .andExpect(jsonPath("$.components.schemas.TeamAttackStatisticsResponse.properties.breaks.minimum").value(0))
            .andExpect(jsonPath("$.paths['/api/v1/matches/{matchId}/statistics'].get.responses['200'].content['application/json'].example.teams[0].attack.breaks").value(1))
    }

    @Test
    fun `Average availability distinguishes unknown participant zero hold from missing and open holds`() {
        val unknown = matchService.getOrThrow(match.id).participantsByTeam.getValue(team2.id)
            .first { it.kind == MatchParticipantKind.UNKNOWN }.participantId
        fun participantTime(id: UUID) = objectMapper.readTree(mockMvc.perform(
            get("/api/v1/matches/${match.id}/statistics"))
            .andExpect(status().isOk).andReturn().response.contentAsString)
            .get("teams").flatMap { it.get("participants").toList() }
            .first { it.get("participantId").asText() == id.toString() }.get("time")
        assertThat(participantTime(unknown).path("averagePossessionTimeAvailable").asBoolean(true)).isFalse()
        eventService.create(OnePlayerEvent(players1[0].id, MATCH_STARTED_AT, EventType.PULL), match.id)
        eventService.create(OnePlayerEvent(unknown, MATCH_STARTED_AT.plusSeconds(1), EventType.PICKUP), match.id)
        assertThat(participantTime(unknown).path("averagePossessionTimeAvailable").asBoolean(true)).isFalse()
        eventService.create(TwoPlayerEvent(unknown, players2[0].id, MATCH_STARTED_AT.plusSeconds(1), EventType.GOAL), match.id)
        assertThat(participantTime(unknown).get("averagePossessionTimeMs").asLong()).isZero()
        assertThat(participantTime(unknown).path("averagePossessionTimeAvailable").asBoolean()).isTrue()
        assertThat(participantTime(players2[0].id).path("averagePossessionTimeAvailable").asBoolean(true)).isFalse()
        eventService.undoLast(match.id)
        assertThat(participantTime(unknown).path("averagePossessionTimeAvailable").asBoolean(true)).isFalse()
    }

    private fun createTestTeam(name: String): Pair<Team, List<Player>> {
        val teamId = UUID.randomUUID()
        val players = listOf(
            Player(UUID.randomUUID(), "Игрок", "Один"),
            Player(UUID.randomUUID(), "Игрок", "Два"),
            Player(UUID.randomUUID(), "Игрок", "Три"),
        )
        val team = Team(id = teamId, name = name)
        teamService.create(team)
        players.forEach { playerService.create(it) }
        players.forEachIndexed { index, player -> teamPlayerService.add(teamId, player.id, index + 1) }
        return team to players
    }

    private fun createTestMatch(team1: Team, team2: Team): Match {
        val match = Match(id = UUID.randomUUID(), teamIds = listOf(team1.id, team2.id))
        matchService.create(match)
        return match
    }

    private fun readZipEntries(content: ByteArray): Map<String, String> = buildMap {
        ZipInputStream(ByteArrayInputStream(content)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                put(entry.name, zip.readBytes().toString(Charsets.UTF_8))
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
    }

    companion object {
        private val MATCH_STARTED_AT = Instant.parse("2025-01-01T00:00:00Z")
    }
}
