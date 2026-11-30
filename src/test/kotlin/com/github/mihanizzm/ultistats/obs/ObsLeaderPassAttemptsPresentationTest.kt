package com.github.mihanizzm.ultistats.obs

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.github.mihanizzm.ultistats.MatchAbstractTest
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.OnePlayerEvent
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import com.github.mihanizzm.ultistats.service.result.EventCommandResult
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Instant
import java.sql.Timestamp
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ObsLeaderPassAttemptsPresentationTest : MatchAbstractTest() {
    @Autowired private lateinit var commands: ObsInfographicsPresentationService
    @Autowired private lateinit var preview: ObsPreviewService
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var json: ObjectMapper

    @Test
    fun `current frozen zero is distinct from an older frozen payload with no denominator`() {
        val at = Instant.parse(START_DATE).plusSeconds(10)
        for (event in listOf(
            OnePlayerEvent(PLAYERS_2[0].id, at, EventType.PULL),
            OnePlayerEvent(PLAYERS_1[0].id, at.plusSeconds(1), EventType.PICKUP),
            TwoPlayerEvent(PLAYERS_1[0].id, PLAYERS_1[1].id, at.plusSeconds(2), EventType.GOAL),
        )) assertIs<EventCommandResult.Success>(eventService.create(event, MATCH.id))

        fun components(teams: List<ObsTeamLeaders>): List<JsonNode> = teams.first().attack.map {
            json.valueToTree<JsonNode>(it.components)
        }
        fun assertKnownZero(teams: List<ObsTeamLeaders>) {
            assertEquals(2, teams.first().attack.size)
            for (player in components(teams)) {
                val attempts = player.path("ordinaryPassAttempts")
                assertTrue(attempts.isIntegralNumber, "Expected a numeric ordinaryPassAttempts, got $attempts")
                assertEquals(0L, attempts.longValue())
            }
        }
        fun onAir() = assertNotNull(preview.infographics(MATCH.id).leaderPresentation)

        val current = commands.exactLeaders(MATCH.id)
        assertKnownZero(current.teams)
        val control = assertNotNull(current.presentation)
        val receipt = commands.show(ObsPresentationRequest(
            ObsPresentationBinding.EXACT, current.matchId, control.expectedInputRevision,
            control.expectedSettingsRevision, control.expectedGeneration, UUID.randomUUID(),
        ))
        assertKnownZero(onAir().teams)

        val stored = json.readTree(jdbc.queryForObject(
            "SELECT teams_json FROM obs_infographics_presentations WHERE generation = ?", String::class.java, receipt.generation,
        )).path("leaders")
        assertTrue(stored.isArray)
        for (team in stored) {
            for (category in listOf("attack", "defense")) {
                for (leader in team.path(category)) (leader.path("components") as ObjectNode).remove("ordinaryPassAttempts")
            }
        }
        val legacyStart = assertNotNull(receipt.enterStartedAt).minusMillis(1100)
        val legacyEnd = legacyStart.plusSeconds(receipt.pageSeconds * 2L)
        jdbc.update("UPDATE obs_infographics_presentations SET teams_json = ?, started_at = ?, expires_at = ? WHERE generation = ?",
            stored.toString(), Timestamp.from(legacyStart), Timestamp.from(legacyEnd), receipt.generation)

        val legacy = onAir()
        assertNull(legacy.categoryCycles)
        assertEquals(legacyStart, legacy.startedAt)
        assertEquals(legacyEnd, legacy.expiresAt)
        assertEquals(receipt.generation, legacy.generation)
        assertEquals(current.teams.first().attack.map { it.ratingTenths }, legacy.teams.first().attack.map { it.ratingTenths })
        assertTrue(components(legacy.teams).all { !it.hasNonNull("ordinaryPassAttempts") })
        assertKnownZero(commands.exactLeaders(MATCH.id).teams)
    }
}
