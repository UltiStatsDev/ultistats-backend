package com.github.mihanizzm.ultistats.obs

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.mihanizzm.ultistats.MatchAbstractTest
import com.github.mihanizzm.ultistats.auth.security.AuthProblem
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.OnePlayerEvent
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import com.github.mihanizzm.ultistats.service.result.EventCommandResult
import com.github.mihanizzm.ultistats.service.result.MatchCommandResult
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Instant
import java.util.UUID
import kotlin.test.*

@Import(ObsInfographicsPlayerPresentationTest.FixedTime::class)
class ObsInfographicsPostmatchLifecycleTest : MatchAbstractTest() {
    @Autowired private lateinit var commands: ObsInfographicsPresentationService
    @Autowired private lateinit var preview: ObsPreviewService
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var json: ObjectMapper
    @Autowired private lateinit var time: ObsInfographicsPlayerPresentationTest.MutableClock

    @BeforeEach fun finishMatch() {
        jdbc.update("DELETE FROM obs_infographics_presentations")
        time.now = Instant.parse(END_DATE)
        val start = Instant.parse(START_DATE).plusSeconds(10)
        for (event in listOf(
            OnePlayerEvent(PLAYERS_2[0].id, start, EventType.PULL),
            OnePlayerEvent(PLAYERS_1[0].id, start.plusSeconds(1), EventType.PICKUP),
            TwoPlayerEvent(PLAYERS_1[0].id, PLAYERS_1[1].id, start.plusSeconds(2), EventType.GOAL),
        )) assertIs<EventCommandResult.Success>(eventService.create(event, MATCH.id))
        assertIs<MatchCommandResult.Success<*>>(matchService.endMatch(MATCH.id, time.now))
    }

    private fun exact() = preview.infographics(MATCH.id)
    private fun auto() = assertNotNull(preview.autoInfographics().snapshot)

    private fun request(): ObsPresentationRequest {
        val control = assertNotNull(commands.exactLeaders(MATCH.id).presentation)
        return ObsPresentationRequest(control.binding, MATCH.id, control.expectedInputRevision,
            control.expectedSettingsRevision, control.expectedGeneration, UUID.randomUUID(), ObsPresentationKind.STATS)
    }

    private fun exit(snapshot: ObsInfographicsSnapshot, receipt: ObsPresentationReceipt, start: Instant) {
        val outgoing = assertNotNull(snapshot.rosterExit)
        assertEquals(receipt.generation, outgoing.generation)
        assertEquals(start, outgoing.startsAt)
        assertEquals(start.plusMillis(350), outgoing.endsAt)
        assertEquals("STATS", json.valueToTree<JsonNode>(outgoing).path("kind").asText())
    }

    @Test fun `finish schedules matching entry reading and exit for independent bindings`() {
        val exact = assertNotNull(exact().statsPresentation)
        val auto = assertNotNull(auto().statsPresentation)
        assertNotEquals(exact.generation, auto.generation)
        assertEquals(exact.copy(generation = auto.generation), auto)
        assertEquals(ObsPresentationOrigin.AUTO, exact.origin)
        assertEquals(time.now.plusMillis(1100), exact.enterStartedAt)
        assertEquals(time.now.plusMillis(1450), exact.startedAt)
        assertEquals(exact.startedAt.plusSeconds(exact.pageSeconds.toLong()), exact.expiresAt)

        time.now = exact.expiresAt.minusMillis(1)
        assertEquals(exact, exact().statsPresentation)
        time.now = exact.expiresAt
        assertNull(exact().statsPresentation)
        exit(exact(), exact, time.now)
        exit(auto(), auto, time.now)
        time.now = time.now.plusMillis(350)
        assertNull(exact().rosterExit)
        assertNull(auto().rosterExit)
        assertNotNull(exact().postmatch)
    }

    @Test fun `entry stop keeps its original exit and a new manual replay waits for it`() {
        val automatic = assertNotNull(exact().statsPresentation)
        time.now = assertNotNull(automatic.enterStartedAt).plusMillis(90)
        val stoppedAt = time.now
        commands.hide(automatic.generation)
        assertNull(exact().statsPresentation)
        exit(exact(), automatic, stoppedAt)
        assertNotNull(auto().statsPresentation)
        time.now = time.now.plusMillis(100)
        commands.hide(automatic.generation)
        exit(exact(), automatic, stoppedAt)

        val operation = request()
        val manual = commands.show(operation)
        assertEquals(ObsPresentationOrigin.MANUAL, manual.origin)
        assertEquals(stoppedAt.plusMillis(350), manual.enterStartedAt)
        assertEquals(stoppedAt.plusMillis(700), manual.startedAt)
        assertEquals(manual, commands.show(operation))
        assertEquals("OBS_PRESENTATION_GENERATION_STALE",
            assertFailsWith<AuthProblem> { commands.hide(automatic.generation) }.code)
        exit(exact(), automatic, stoppedAt)
        time.now = manual.startedAt
        assertEquals(manual, exact().statsPresentation)
        assertNull(exact().rosterExit)
        time.now = manual.expiresAt.plusMillis(350)
        commands.hide(manual.generation)
        assertNull(exact().statsPresentation)
        assertNull(exact().rosterExit)
        assertEquals(manual, commands.show(operation))
    }

    @Test fun `pending stop and legacy expiry do not synthesize an exit`() {
        val pending = assertNotNull(exact().statsPresentation)
        commands.hide(pending.generation)
        assertNull(exact().statsPresentation)
        assertNull(exact().rosterExit)
        val command = commands.show(request())
        jdbc.update("UPDATE obs_infographics_presentations SET teams_json = '[]' WHERE generation = ?", command.generation)
        time.now = command.startedAt
        assertEquals(command.copy(enterStartedAt = null), exact().statsPresentation)
        time.now = command.expiresAt
        assertNull(exact().statsPresentation)
        assertNull(exact().rosterExit)
    }
}
