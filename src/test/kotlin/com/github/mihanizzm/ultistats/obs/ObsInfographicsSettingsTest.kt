package com.github.mihanizzm.ultistats.obs

import com.github.mihanizzm.ultistats.fixture.LegacyDomainHttpSecurity
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.*
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals

@SpringBootTest
@AutoConfigureMockMvc
@Import(LegacyDomainHttpSecurity::class)
@Transactional
class ObsInfographicsSettingsTest {
    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var service: ObsInfographicsSettingsService
    @Autowired lateinit var json: com.fasterxml.jackson.databind.ObjectMapper
    @Autowired lateinit var jdbc: org.springframework.jdbc.core.JdbcTemplate
    private val path = "/api/v1/obs/infographics/settings"
    private fun write(body: String) = mvc.perform(put(path).contentType(MediaType.APPLICATION_JSON).content(body))

    @Test fun `match grid API saves one selector without changing its sibling or another match`() {
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        for (id in listOf(first, second)) jdbc.update("INSERT INTO matches(id, players_per_team) VALUES (?, 7)", id)
        fun endpoint(id: UUID) = "/api/v1/obs/infographics/grids/$id"
        fun save(body: String) = mvc.perform(put(endpoint(first)).contentType(MediaType.APPLICATION_JSON).content(body))
        mvc.perform(get(endpoint(first))).andExpect(status().isOk).andExpect(jsonPath("$.point").value("2x5"))
        save("""{"point":"1x7"}""").andExpect(status().isOk).andExpect(jsonPath("$.roster").value("2x5"))
        save("""{"roster":"2x7"}""").andExpect(status().isOk).andExpect(jsonPath("$.point").value("1x7"))
        listOf("{}", """{"point":null}""", """{"roster":"3x5"}""", """{"point":"1x5","other":1}""").forEach {
            save(it).andExpect(status().isBadRequest)
        }
        mvc.perform(get(endpoint(first))).andExpect(status().isOk)
            .andExpect(jsonPath("$.point").value("1x7")).andExpect(jsonPath("$.roster").value("2x7"))
        mvc.perform(get(endpoint(second))).andExpect(status().isOk)
            .andExpect(jsonPath("$.point").value("2x5")).andExpect(jsonPath("$.roster").value("2x5"))
        mvc.perform(get(endpoint(UUID.randomUUID()))).andExpect(status().isNotFound)
    }

    @Test fun `three independent settings persist and old config cannot erase them`() {
        write("""{"rosterPageSeconds":2,"pointPageSeconds":15,"leaderPageSeconds":7}""")
            .andExpect(status().isOk).andExpect(jsonPath("$.revision").isNumber)
        mvc.perform(get(path)).andExpect(status().isOk)
            .andExpect(jsonPath("$.rosterPageSeconds").value(2))
            .andExpect(jsonPath("$.pointPageSeconds").value(15))
            .andExpect(jsonPath("$.leaderPageSeconds").value(7))
        mvc.perform(put("/api/v1/obs/config").contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isOk)
        mvc.perform(get(path)).andExpect(jsonPath("$.pointPageSeconds").value(15))
    }

    @Test fun `unconfigured API reads and saves effective defaults without creating history`() {
        mvc.perform(get(path)).andExpect(status().isOk)
            .andExpect(jsonPath("$.rosterPageSeconds").value(8))
            .andExpect(jsonPath("$.pointPageSeconds").value(8))
            .andExpect(jsonPath("$.leaderPageSeconds").value(8))
            .andExpect(jsonPath("$.statsSeconds").value(15))
            .andExpect(jsonPath("$.revision").value(0))
        write("""{"rosterPageSeconds":8,"pointPageSeconds":8,"leaderPageSeconds":8}""")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.statsSeconds").value(15))
            .andExpect(jsonPath("$.revision").value(0))
        assertEquals(0L, historyCount())
    }

    @Test fun `first save can explicitly set the former defaults and repeat it without another revision`() {
        val legacy = """{"rosterPageSeconds":5,"pointPageSeconds":5,"leaderPageSeconds":5,"statsSeconds":10}"""
        repeat(2) {
            write(legacy).andExpect(status().isOk)
                .andExpect(jsonPath("$.revision").value(1))
                .andExpect(jsonPath("$.rosterPageSeconds").value(5))
                .andExpect(jsonPath("$.pointPageSeconds").value(5))
                .andExpect(jsonPath("$.leaderPageSeconds").value(5))
                .andExpect(jsonPath("$.statsSeconds").value(10))
        }
        assertEquals(1L, historyCount())
        assertEquals(ObsInfographicsSettings(5, 5, 5, 1, 10), service.get())
    }

    @Test fun `stored legacy settings retain current and historical values across a new edit`() {
        val stored = Instant.parse("2020-01-01T00:00:00Z")
        jdbc.update("UPDATE obs_infographics_settings SET revision = 4 WHERE id = 1")
        jdbc.update(
            "INSERT INTO obs_infographics_settings_history VALUES (4, ?, 5, 5, 5, 10)",
            Timestamp.from(stored),
        )
        val legacy = ObsInfographicsSettings(5, 5, 5, 4, 10)
        assertEquals(legacy, service.get())
        val saved = service.save(json.readTree("""{"rosterPageSeconds":3,"pointPageSeconds":8,"leaderPageSeconds":11}"""))
        assertEquals(ObsInfographicsSettings(3, 8, 11, 5, 10), saved)
        assertEquals(saved, service.get())
        assertEquals(legacy, service.at(stored))
        assertEquals(saved, service.at(Instant.now().plusSeconds(1)))
        val defaults = ObsInfographicsSettings(8, 8, 8, 0, 15)
        assertEquals(defaults, service.at(stored.minusSeconds(1)))
        assertEquals(defaults, service.at(null))
        assertEquals(2L, historyCount())
    }

    private fun historyCount() =
        jdbc.queryForObject("SELECT COUNT(*) FROM obs_infographics_settings_history", Long::class.java)

    @Test fun `strict local JSON integers reject coercion missing and null`() {
        listOf("1", "16", "3.5", "5.0", "\"5\"", "true", "null", "2147483648").forEach { value ->
            write("""{"rosterPageSeconds":$value,"pointPageSeconds":5,"leaderPageSeconds":5}""")
                .andExpect(status().isBadRequest)
        }
        write("""{"pointPageSeconds":5,"leaderPageSeconds":5}""").andExpect(status().isBadRequest)
    }
}
