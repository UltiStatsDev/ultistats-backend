package com.github.mihanizzm.ultistats.obs

import org.springframework.context.annotation.Import
import com.github.mihanizzm.ultistats.fixture.LegacyDomainHttpSecurity

import com.fasterxml.jackson.databind.ObjectMapper
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.*

@SpringBootTest
@AutoConfigureMockMvc
@Import(LegacyDomainHttpSecurity::class, ObsDatabaseHelper::class)
class ObsConfigIntegrationTest {
    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var configStream: ObsConfigStream
    @Autowired lateinit var notifications: ObsNotificationStream
    private fun internalStream(path: String) = ObsInternalStreamProbe(configStream, notifications).open(path)
    @Autowired lateinit var json: ObjectMapper
    @Autowired lateinit var database: ObsDatabaseHelper
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var service: ObsConfigService
    @Autowired lateinit var transaction: TransactionTemplate

    @Autowired lateinit var realtime: com.github.mihanizzm.ultistats.realtime.MatchRealtimePublisher

    @BeforeEach fun reset() { database.resetConfig() }

    private fun defaults() = mvc.perform(get("/api/v1/obs/config"))
        .andExpect(status().isOk).andReturn().response.contentAsString

    @Test fun `defaults are shared and saved config survives independent database reads`() {
        val config = json.readTree(defaults())
        org.junit.jupiter.api.Assertions.assertEquals(5, config["maxRows"].asInt())
        org.junit.jupiter.api.Assertions.assertEquals(8, config["ttlSeconds"].asInt())
        val updated = config.deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>()
            .put("maxRows", 12).put("corner", "BOTTOM_LEFT")
        mvc.perform(put("/api/v1/obs/config").contentType(MediaType.APPLICATION_JSON).content(updated.toString()))
            .andExpect(status().isOk).andExpect(jsonPath("$.maxRows").value(12))
        val persisted = database.persistedConfig()
        org.junit.jupiter.api.Assertions.assertEquals(12, json.readTree(persisted)["maxRows"].asInt())
        mvc.perform(get("/api/v1/obs/config")).andExpect(jsonPath("$.corner").value("BOTTOM_LEFT"))
    }

    @Test fun `match scoped config replaces only authoritative pair and legacy save still replaces all`() {
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        val other = UUID.randomUUID()
        val match = UUID.randomUUID()
        jdbc.update("INSERT INTO matches(id, players_per_team) VALUES (?, 7)", match)
        try {
            listOf(first, second).forEachIndexed { index, team ->
                jdbc.update("INSERT INTO teams(id, name) VALUES (?, 'Synthetic')", team)
                jdbc.update(
                    "INSERT INTO match_teams(match_id, team_id, position, team_name) VALUES (?, ?, ?, 'Synthetic')",
                    match, team, index + 1,
                )
            }
            val path = "/api/v1/obs/config"
            fun putConfig(query: String, colors: Map<UUID, String>) = mvc.perform(
                put(path + query).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(ObsConfig(maxRows = 8, teamColors = colors))),
            )

            putConfig("", mapOf(first to "#110000", second to "#220000", other to "#330000"))
                .andExpect(status().isOk)
            val initial = database.gameState()
            putConfig("?matchId=$match", mapOf(first to "#aa0000"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.teamColors.$first").value("#aa0000"))
                .andExpect(jsonPath("$.teamColors.$second").doesNotExist())
                .andExpect(jsonPath("$.teamColors.$other").value("#330000"))
            putConfig("?matchId=$match", mapOf(other to "#bbbbbb")).andExpect(status().isBadRequest)
            putConfig("?matchId=$match", mapOf(first to "not-a-color")).andExpect(status().isBadRequest)
            putConfig("?matchId=${UUID.randomUUID()}", emptyMap()).andExpect(status().isNotFound)
            putConfig("?preserveTeamColors=true", emptyMap()).andExpect(status().isOk)
                .andExpect(jsonPath("$.teamColors.$first").value("#aa0000"))
                .andExpect(jsonPath("$.teamColors.$other").value("#330000"))
            org.junit.jupiter.api.Assertions.assertEquals(initial, database.gameState())
            putConfig("", emptyMap()).andExpect(status().isOk).andExpect(jsonPath("$.teamColors").isEmpty)
        } finally {
            jdbc.update("DELETE FROM match_teams WHERE match_id = ?", match)
            jdbc.update("DELETE FROM matches WHERE id = ?", match)
            jdbc.update("DELETE FROM teams WHERE id IN (?, ?)", first, second)
        }
    }

    @Test fun `reject invalid config without persisting it`() {
        val valid = json.readTree(defaults())
        listOf("maxRows" to "0", "maxRows" to "21", "ttlSeconds" to "61",
            "backgroundColor" to "\"red\"", "corner" to "\"CENTER\"",
            "categories" to "[null]",
            "teamColors" to "{\"00000000-0000-0000-0000-000000000001\":null}",
            "teamColors" to "{\"not-a-uuid\":\"#ffffff\"}",
            "teamColors" to "{\"00000000-0000-0000-0000-000000000001\":\"url(x)\"}").forEach { (key, value) ->
            val invalid = valid.deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>()
            invalid.set<com.fasterxml.jackson.databind.JsonNode>(key, json.readTree(value))
            mvc.perform(put("/api/v1/obs/config").contentType(MediaType.APPLICATION_JSON).content(invalid.toString()))
                .andExpect(status().isBadRequest).andExpect(jsonPath("$.detail").exists())
        }
        org.junit.jupiter.api.Assertions.assertEquals("{}", database.persistedConfig())
    }

    @Test fun `noncolor save uses the persisted global and team colors instead of the form snapshot`() {
        val team = UUID.randomUUID()
        val path = "/api/v1/obs/config"
        fun write(query: String, config: ObsConfig) = mvc.perform(
            put(path + query).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(config)),
        )
        write("", ObsConfig(backgroundColor = "#123456", textColor = "#FEDCBA", teamColors = mapOf(team to "#FF1177")))
            .andExpect(status().isOk)
        write("?preserveColors=true", ObsConfig(maxRows = 10, ttlSeconds = 16, corner = ObsCorner.BOTTOM_LEFT))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.maxRows").value(10))
            .andExpect(jsonPath("$.ttlSeconds").value(16))
            .andExpect(jsonPath("$.corner").value("BOTTOM_LEFT"))
            .andExpect(jsonPath("$.backgroundColor").value("#123456"))
            .andExpect(jsonPath("$.textColor").value("#FEDCBA"))
            .andExpect(jsonPath("$.teamColors.$team").value("#FF1177"))
        write("?preserveColors=true", ObsConfig(teamColors = mapOf(team to "#000000")))
            .andExpect(status().isBadRequest)
        mvc.perform(get(path)).andExpect(jsonPath("$.teamColors.$team").value("#FF1177"))
    }

    @Test fun `internal config publisher greets then notifies without creating gaming events`() {
        val count = database.gameState()
        val stream = internalStream("config")
        mvc.perform(put("/api/v1/obs/config").contentType(MediaType.APPLICATION_JSON).content(defaults()))
            .andExpect(status().isOk)
        org.junit.jupiter.api.Assertions.assertTrue(stream.response.contentAsString.contains("event:connected"))
        org.junit.jupiter.api.Assertions.assertTrue(stream.response.contentAsString.contains("event:config-changed"))
        org.junit.jupiter.api.Assertions.assertEquals(count, database.gameState())
    }

    @Test fun `new APIs appear in OpenAPI`() {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk)
            .andExpect(content().string(containsString("/api/v1/obs/config/stream")))
    }
    @Test fun `rolled back config does not leak notification or changed state`() {
        val stream = internalStream("config")
        transaction.executeWithoutResult { status ->
            service.save(ObsConfig(maxRows = 19))
            status.setRollbackOnly()
        }
        org.junit.jupiter.api.Assertions.assertEquals(5, service.get().maxRows)
        org.junit.jupiter.api.Assertions.assertFalse(stream.response.contentAsString.contains("config-changed"))
    }
    @Test fun `internal OBS publisher keeps commit semantics while HTTP stream is retired`() {
        val stream = internalStream("notifications")
        try {
            val matchId = java.util.UUID.randomUUID()
            val eventId = java.util.UUID.randomUUID()
            transaction.executeWithoutResult {
                service.save(ObsConfig(maxRows = 9))
                realtime.eventLogChanged(matchId, com.github.mihanizzm.ultistats.dto.response.realtime.MatchRealtimeOperation.UPDATED, eventId)
                realtime.matchFinished(matchId)
                org.assertj.core.api.Assertions.assertThat(stream.response.contentAsString)
                    .doesNotContain("event:config-changed", "event:event-log-changed", "event:match-finished")
            }
            org.assertj.core.api.Assertions.assertThat(stream.response.contentAsString)
                .contains("event:connected", "event:config-changed", "event:event-log-changed", "event:match-finished", matchId.toString(), eventId.toString())
            // Shared config remains live after a finished match; this is not a terminal match subscription.
            val before = stream.response.contentAsString
            service.save(ObsConfig(maxRows = 10))
            org.assertj.core.api.Assertions.assertThat(stream.response.contentAsString.length).isGreaterThan(before.length)
            val committed = stream.response.contentAsString
            transaction.executeWithoutResult { status ->
                service.save(ObsConfig(maxRows = 11))
                realtime.eventLogChanged(matchId, com.github.mihanizzm.ultistats.dto.response.realtime.MatchRealtimeOperation.DELETED, eventId)
                realtime.matchFinished(matchId)
                status.setRollbackOnly()
            }
            org.assertj.core.api.Assertions.assertThat(stream.response.contentAsString).isEqualTo(committed)
            org.assertj.core.api.Assertions.assertThat(service.get().maxRows).isEqualTo(10)
            mvc.perform(get("/v3/api-docs")).andExpect(status().isOk)
                .andExpect(jsonPath("$.paths['/api/v1/obs/stream'].get.responses['410']").exists())
        } finally { runCatching { stream.request.asyncContext?.complete() } }
    }

}
