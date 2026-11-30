package com.github.mihanizzm.ultistats.obs

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.github.mihanizzm.ultistats.auth.model.AuthEntryMode
import com.github.mihanizzm.ultistats.auth.principal
import com.github.mihanizzm.ultistats.auth.security.AuthEntryClassifier
import com.github.mihanizzm.ultistats.auth.service.AuthService
import jakarta.servlet.http.Cookie
import jakarta.servlet.http.HttpServletRequest
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.jdbc.Sql
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.security.MessageDigest
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.HexFormat
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse

private val snapshotTime = Instant.parse("2026-11-30T10:00:01Z")

@SpringBootTest(properties = ["spring.datasource.url=jdbc:h2:mem:obs-infographics-palette;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE"])
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import(ObsInfographicsPaletteTest.Config::class)
@Sql("/db/migration/V11__accounts_and_sessions.sql")
class ObsInfographicsPaletteTest {
    @TestConfiguration
    class Config {
        @Bean @Primary fun fixedClock(): Clock = Clock.fixed(snapshotTime, ZoneOffset.UTC)
        @Bean @Primary fun secureConnector(): AuthEntryClassifier = object : AuthEntryClassifier {
            override fun classify(request: HttpServletRequest) = AuthEntryMode.SECURE
        }
    }

    @Autowired private lateinit var mvc: MockMvc
    @Autowired private lateinit var json: ObjectMapper
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var auth: AuthService
    @Autowired private lateinit var sharedPalette: ObsSharedPaletteService

    @Test
    fun `protected infographic views use the same palette without changing the player presentation`() {
        val match = UUID.randomUUID()
        val first = UUID.fromString("eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee")
        val second = UUID.fromString("00000000-0000-0000-0000-000000000010")
        jdbc.update("INSERT INTO matches(id, players_per_team, started_at) VALUES (?, 7, ?)",
            match, Timestamp.from(snapshotTime.minusSeconds(1)))
        // The first team is neither inserted first nor first by UUID.
        listOf(second to 2, first to 1).forEach { (team, position) ->
            jdbc.update("INSERT INTO teams(id, name) VALUES (?, 'Synthetic')", team)
            jdbc.update("INSERT INTO match_teams(match_id, team_id, position, score, team_name) VALUES (?, ?, ?, 0, 'Synthetic')",
                match, team, position)
            jdbc.update("INSERT INTO match_participants(match_id, participant_id, team_id, kind, first_name, last_name) " +
                "VALUES (?, ?, ?, 'PLAYER', 'Synthetic', 'Player')", match, UUID.randomUUID(), team)
        }

        fun seedKey(scope: ObsSourceKeyScope, matchId: UUID?): String {
            val secret = UUID.randomUUID().toString().replace("-", "") + "A".repeat(11)
            val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret.toByteArray()))
            jdbc.update("INSERT INTO obs_source_keys(key_id, match_id, scope, secret_digest, created_at) VALUES (?, ?, ?, ?, ?)",
                UUID.randomUUID(), matchId, scope.name, digest, Timestamp.from(snapshotTime))
            return secret
        }
        val exact = seedKey(ObsSourceKeyScope.EXACT_INFOGRAPHICS, match)
        val auto = seedKey(ObsSourceKeyScope.AUTO_INFOGRAPHICS, null)
        auth.ownerBootstrap("infographic-palette-owner", "OBS Owner", "synthetic-temporary")
        val initial = auth.login("infographic-palette-owner", "synthetic-temporary", null)
        val session = auth.changePassword(initial.context.principal(), "synthetic-temporary", "synthetic-permanent")
        val staff = Cookie("__Host-ULTISTATS_SESSION", session.credential)
        val views = listOf(
            Triple("sources", match.toString(), exact),
            Triple("sources", "auto", auto),
            Triple("previews", match.toString(), null),
            Triple("previews", "auto", null),
        )
        fun snapshots() = views.map { (view, target, key) ->
            val request = get("/api/v1/obs/$view/infographics/$target")
            if (key == null) request.cookie(staff) else request.header("Authorization", "Bearer $key")
            val response = mvc.perform(request).andExpect(status().isOk)
                .andExpect(header().string("Cache-Control", "no-store")).andReturn().response
            val body = json.readTree(response.contentAsString)
            if (target == "auto") body["snapshot"] else body
        }

        val baseline = snapshots()
        baseline.forEach {
            assertFalse(it.has("palette"))
            assertEquals(listOf(first.toString(), second.toString()), it["teams"].map { team -> team["teamId"].asText() })
            assertEquals("ROSTER", it["playerPresentation"]["kind"].asText())
        }
        val colors = ObsPaletteColors("#ABCDEF", "#012345", "#654321", "#FF8000", "#12CCDD")
        sharedPalette.save(json.valueToTree(ObsSharedPalette(true, colors)))
        val palette = ObsMatchPalette("#ABCDEF", "#012345", "#654321", mapOf(first to "#FF8000", second to "#12CCDD"))
        val expected = json.valueToTree<JsonNode>(palette)
        snapshots().zip(baseline).forEach { (active, legacy) ->
            assertEquals(expected, active["palette"])
            assertEquals(legacy, active.deepCopy<ObjectNode>().apply { remove("palette") })
        }
        sharedPalette.save(json.valueToTree(ObsSharedPalette(false, colors)))
        assertEquals(baseline, snapshots())
        mvc.perform(get("/api/v1/obs/previews/infographics/$match").header("Authorization", "Bearer $exact"))
            .andExpect(status().isUnauthorized)
    }
}
