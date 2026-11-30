package com.github.mihanizzm.ultistats.obs

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.github.mihanizzm.ultistats.MatchAbstractTest
import com.github.mihanizzm.ultistats.auth.security.AuthProblem
import com.github.mihanizzm.ultistats.dto.request.CreateEventBatchRequest
import com.github.mihanizzm.ultistats.dto.request.OnePlayerEventRequest
import com.github.mihanizzm.ultistats.dto.request.TeamEventRequest
import com.github.mihanizzm.ultistats.dto.request.TwoPlayerEventRequest
import com.github.mihanizzm.ultistats.model.Match
import com.github.mihanizzm.ultistats.model.events.AnnouncementStartEvent
import com.github.mihanizzm.ultistats.model.events.Event
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.OnePlayerEvent
import com.github.mihanizzm.ultistats.model.events.SystemEvent
import com.github.mihanizzm.ultistats.model.events.TeamEvent
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import com.github.mihanizzm.ultistats.service.result.EventBatchResult
import com.github.mihanizzm.ultistats.service.result.EventCommandResult
import com.github.mihanizzm.ultistats.service.result.MatchCommandResult
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.temporal.ChronoUnit
import java.security.MessageDigest
import java.util.HexFormat
import java.time.Instant
import java.util.UUID
import kotlin.test.*

@TestPropertySource(properties = [
    "spring.datasource.url=jdbc:h2:mem:obs-pause-leaders;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
])
@Import(ObsInfographicsPlayerPresentationTest.FixedTime::class)
class ObsInfographicsPauseLeadersTest : MatchAbstractTest() {
    @Autowired private lateinit var commands: ObsInfographicsPresentationService
    @Autowired private lateinit var preview: ObsPreviewService
    @Autowired private lateinit var sources: ObsInfographicsService
    @Autowired private lateinit var tx: TransactionTemplate
    @Autowired private lateinit var settings: ObsInfographicsSettingsService
    @Autowired private lateinit var time: ObsInfographicsPlayerPresentationTest.MutableClock
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var json: ObjectMapper

    private val anchor = Instant.parse(START_DATE).plusSeconds(60)
    private val matchId get() = MATCH.id

    @BeforeEach fun reset() {
        time.now = anchor
        jdbc.update("DELETE FROM obs_infographics_presentations")
        jdbc.update("DELETE FROM obs_source_keys")
        jdbc.update("DELETE FROM obs_infographics_settings_history")
        jdbc.update("UPDATE obs_infographics_settings SET revision=0, roster_page_seconds=5, point_page_seconds=5, leader_page_seconds=5, stats_seconds=10")
    }

    private fun write(event: Event, id: UUID = UUID.randomUUID()) =
        assertIs<EventCommandResult.Success>(eventService.create(event, matchId, id))

    private fun goal() {
        write(OnePlayerEvent(PLAYERS_2[0].id, anchor.minusSeconds(10), EventType.PULL))
        write(OnePlayerEvent(PLAYERS_1[0].id, anchor.minusSeconds(9), EventType.PICKUP))
        write(TwoPlayerEvent(PLAYERS_1[0].id, PLAYERS_1[1].id, anchor.minusSeconds(8), EventType.GOAL))
    }

    private fun timeout(type: EventType = EventType.TIMEOUT_START) = TeamEvent(TEAM_1.id, time.now, type)
    private fun exact() = preview.infographics(matchId).leaderPresentation
    private fun automatic() = preview.autoInfographics().snapshot?.leaderPresentation
    private fun staff() = assertNotNull(commands.exactLeaders(matchId).presentation)

    private fun sourceKey(scope: ObsSourceKeyScope, match: UUID?, character: Char): List<String> {
        val secret = character.toString().repeat(43)
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret.toByteArray()))
        jdbc.update(
            "INSERT INTO obs_source_keys(key_id, match_id, scope, secret_digest, created_at) VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP)",
            UUID.randomUUID(), match, scope.name, digest,
        )
        return listOf("Bearer $secret")
    }

    @Test fun `manual leader plates reserve separate entry reading and exit for ranked categories`() {
        goal()
        write(OnePlayerEvent(PLAYERS_1[0].id, anchor.minusSeconds(7), EventType.PULL))
        write(OnePlayerEvent(PLAYERS_2[0].id, anchor.minusSeconds(6), EventType.PICKUP))
        write(TwoPlayerEvent(PLAYERS_2[0].id, PLAYERS_1[1].id, anchor.minusSeconds(5), EventType.BLOCK))
        val control = staff()
        val request = ObsPresentationRequest(control.binding, matchId, control.expectedInputRevision,
            control.expectedSettingsRevision, control.expectedGeneration, UUID.randomUUID())
        val receipt = commands.show(request)
        assertEquals(anchor.plusMillis(1100), receipt.enterStartedAt)
        assertEquals(anchor.plusMillis(1450), receipt.startedAt)
        val presentation = assertNotNull(exact())
        val wire = json.valueToTree<JsonNode>(presentation)
        val cycles = wire.path("categoryCycles")
        assertEquals(listOf("attack", "defense"), cycles.map { it.path("category").asText() })
        assertEquals(receipt.startedAt.plusSeconds(16).toString(), cycles[0].path("expiresAt").asText())
        assertEquals(receipt.startedAt.plusMillis(16350).toString(), cycles[1].path("enterStartedAt").asText())
        assertEquals(receipt.startedAt.plusMillis(24700), receipt.expiresAt)
        assertEquals(receipt, commands.show(request))

        time.now = receipt.startedAt.plusSeconds(16).plusMillis(100)
        commands.hide(receipt.generation)
        val exit = assertNotNull(preview.infographics(matchId).rosterExit)
        assertEquals(receipt.startedAt.plusSeconds(16), exit.startsAt)
        assertEquals(ObsPresentationKind.LEADERS, exit.kind)
        commands.hide(receipt.generation)
        assertEquals(exit, preview.infographics(matchId).rosterExit)
        time.now = exit.endsAt
        assertNull(preview.infographics(matchId).rosterExit)
        assertNull(exact())
    }

    @Test fun `confirmed resume cancels automatic page entry with its original outgoing deadline`() {
        goal()
        write(timeout())
        val first = assertNotNull(exact())
        time.now = anchor.plusMillis(1200)
        tx.executeWithoutResult {
            write(timeout(EventType.TIMEOUT_END))
            it.setRollbackOnly()
        }
        assertEquals(first, exact())
        assertNull(preview.infographics(matchId).rosterExit)
        write(timeout(EventType.TIMEOUT_END))
        assertNull(exact())
        assertNull(automatic())
        val exit = assertNotNull(preview.infographics(matchId).rosterExit)
        val autoExit = assertNotNull(preview.autoInfographics().snapshot?.rosterExit)
        assertEquals(first.generation, exit.generation)
        assertEquals(time.now, exit.startsAt)
        assertEquals(time.now.plusMillis(350), exit.endsAt)
        assertEquals(exit.startsAt, autoExit.startsAt)
        assertIs<EventCommandResult.Success>(eventService.undoLast(matchId))
        assertEquals(exit, preview.infographics(matchId).rosterExit)
        time.now = exit.endsAt
        assertNull(preview.infographics(matchId).rosterExit)
        assertNull(exact())
        assertNull(automatic())
    }

    @Test fun `protected EXACT and AUTO read committed pause generations on their own keys`() {
        val exactKey = sourceKey(ObsSourceKeyScope.EXACT_INFOGRAPHICS, matchId, 'A')
        val autoKey = sourceKey(ObsSourceKeyScope.AUTO_INFOGRAPHICS, null, 'B')
        goal()
        tx.executeWithoutResult {
            write(timeout())
            it.setRollbackOnly()
        }
        assertNull(sources.exact(matchId, exactKey).leaderPresentation)
        assertNull(sources.auto(autoKey).snapshot?.leaderPresentation)

        time.now = anchor.plusNanos(999_999_820)
        write(timeout())
        val onAir = assertNotNull(sources.exact(matchId, exactKey).leaderPresentation)
        val start = time.now.truncatedTo(ChronoUnit.MICROS).plusMillis(1450)
        assertEquals(start, onAir.startedAt)
        assertEquals(start.plusSeconds(16), onAir.expiresAt)
        assertEquals(onAir, exact())
        assertEquals(assertNotNull(automatic()), sources.auto(autoKey).snapshot?.leaderPresentation)
        assertEquals(403, assertFailsWith<AuthProblem> { sources.exact(matchId, autoKey) }.status)
        assertEquals(403, assertFailsWith<AuthProblem> { sources.auto(exactKey) }.status)
        assertEquals(401, assertFailsWith<AuthProblem> { sources.auto(emptyList()) }.status)
        commands.hide(onAir.generation)
        assertNull(sources.exact(matchId, exactKey).leaderPresentation)
    }

    @Test fun `committed timeout anchors exactly one cycle on both bindings and supports explicit scoped stop`() {
        goal()
        val id = UUID.randomUUID()
        val start = timeout()
        write(start, id)
        val first = assertNotNull(exact())
        val auto = assertNotNull(automatic())
        assertNotEquals(first.generation, auto.generation)
        assertEquals(anchor.plusMillis(1450), first.startedAt)
        assertEquals(listOf("attack"), first.categoryCycles?.map { it.category })
        assertEquals(8, first.pageSeconds)
        assertEquals(first.startedAt.plusSeconds(16), first.expiresAt)
        assertEquals(listOf(2, 0), first.teams.map { it.attack.size })
        val control = staff()
        assertEquals(ObsPresentationOrigin.AUTO, control.activePresentation?.origin)
        assertEquals(first.generation, control.activeGeneration)

        time.now = anchor.plusSeconds(9)
        assertTrue(write(start, id).replayed)
        assertEquals(first, exact())
        assertEquals(auto, automatic())
        commands.hide(first.generation)
        commands.hide(first.generation)
        assertNull(exact())
        assertNull(staff().activePresentation)
        assertEquals(auto, automatic())

        write(timeout(EventType.TIMEOUT_END))
        assertNull(automatic())
        assertIs<EventCommandResult.Success>(eventService.undoLast(matchId))
        assertNull(automatic())
        time.now = anchor.plusSeconds(10)
        write(timeout(EventType.TIMEOUT_END))
        write(timeout())
        val next = assertNotNull(exact())
        assertNotEquals(first.generation, next.generation)
        commands.hide(first.generation)
        assertEquals(next, exact())
        assertIs<EventCommandResult.Success>(eventService.undoLast(matchId))
        assertNull(exact())
        assertNull(automatic())
    }

    @Test fun `halftime takes saved custom timing and ends or expires without starting another cycle`() {
        goal()
        time.now = anchor.minusSeconds(1)
        settings.save(json.valueToTree(settings.get().copy(leaderPageSeconds = 3)))
        time.now = anchor
        write(SystemEvent(time.now, EventType.HALFTIME_START))
        val first = assertNotNull(exact())
        assertEquals(3, first.pageSeconds)
        assertEquals(first.startedAt.plusSeconds(6), first.expiresAt)
        time.now = anchor.plusSeconds(1)
        settings.save(json.valueToTree(settings.get().copy(leaderPageSeconds = 12)))
        assertEquals(first, exact())
        time.now = anchor.plusSeconds(2)
        write(SystemEvent(time.now, EventType.HALFTIME_END))
        assertNull(exact())
        assertNull(automatic())
        val exit = assertNotNull(preview.infographics(matchId).rosterExit)
        assertEquals(time.now, exit.startsAt)
        assertEquals(exit, preview.infographics(matchId).rosterExit)
        commands.hide(first.generation)
        assertEquals(exit, preview.infographics(matchId).rosterExit)
        time.now = anchor.plusSeconds(3)
        write(OnePlayerEvent(PLAYERS_1[0].id, time.now, EventType.PULL))
        assertNull(exact())
    }

    @Test fun `resume during notice cancels the pending plate and an already expired backdated pause never schedules`() {
        goal()
        val pauseId = UUID.randomUUID()
        val start = timeout()
        write(start, pauseId)
        val pending = assertNotNull(exact())
        time.now = anchor.plusMillis(500)
        assertTrue(write(start, pauseId).replayed)
        assertEquals(pending, exact())
        write(timeout(EventType.TIMEOUT_END))
        assertNull(preview.infographics(matchId).rosterExit)
        time.now = anchor.plusSeconds(40)
        assertNull(exact())
        assertNull(automatic())
        write(TeamEvent(TEAM_1.id, anchor.plusSeconds(2), EventType.TIMEOUT_START))
        assertNull(exact())
        assertNull(automatic())
    }

    @Test fun `resume with new statistics stops the manual reading and cancels the overshadowed automatic cycle`() {
        goal()
        write(timeout())
        val control = staff()
        val manual = commands.show(ObsPresentationRequest(control.binding, matchId, control.expectedInputRevision,
            control.expectedSettingsRevision, control.expectedGeneration, UUID.randomUUID()))
        time.now = manual.startedAt.plusMillis(300)
        assertEquals(manual.generation, exact()?.generation)
        val log = assertNotNull(eventService.snapshot(matchId))
        assertIs<EventBatchResult.Success>(eventService.appendBatch(matchId,
            CreateEventBatchRequest(log.lastSequenceNumber, log.logRevision, listOf(
                TeamEventRequest(EventType.TIMEOUT_END, time.now, TEAM_1.id, UUID.randomUUID()),
                OnePlayerEventRequest(EventType.PULL, time.now, PLAYERS_1[0].id, UUID.randomUUID()),
                OnePlayerEventRequest(EventType.PICKUP, time.now, PLAYERS_2[0].id, UUID.randomUUID()),
                TwoPlayerEventRequest(EventType.GOAL, time.now, PLAYERS_2[0].id, PLAYERS_2[1].id, UUID.randomUUID()),
            ))))
        assertNull(exact())
        val exit = assertNotNull(preview.infographics(matchId).rosterExit)
        assertEquals(manual.generation, exit.generation)
        assertEquals(time.now, exit.startsAt)
        time.now = exit.endsAt
        assertNull(exact())
        assertNull(automatic())
        assertNull(preview.infographics(matchId).rosterExit)
    }

    @Test fun `a successor pause and manual show honor the original automatic exit`() {
        goal()
        write(timeout())
        val first = assertNotNull(exact())
        time.now = first.startedAt.plusMillis(200)
        val log = assertNotNull(eventService.snapshot(matchId))
        assertIs<EventBatchResult.Success>(eventService.appendBatch(matchId,
            CreateEventBatchRequest(log.lastSequenceNumber, log.logRevision, listOf(
                TeamEventRequest(EventType.TIMEOUT_END, time.now, TEAM_1.id, UUID.randomUUID()),
                TeamEventRequest(EventType.TIMEOUT_START, time.now, TEAM_1.id, UUID.randomUUID()),
            ))))
        val replacement = preview.infographics(matchId)
        val outgoing = assertNotNull(replacement.rosterExit)
        assertEquals(first.generation, outgoing.generation)
        val successor = assertNotNull(replacement.leaderPresentation)
        assertNotEquals(first.generation, successor.generation)
        assertTrue(assertNotNull(successor.categoryCycles).first().enterStartedAt >= outgoing.endsAt)

        val control = staff()
        val manual = commands.show(ObsPresentationRequest(control.binding, matchId, control.expectedInputRevision,
            control.expectedSettingsRevision, control.expectedGeneration, UUID.randomUUID()))
        assertEquals(outgoing.endsAt, manual.enterStartedAt)
        assertEquals(outgoing, preview.infographics(matchId).rosterExit)
        time.now = outgoing.endsAt
        assertNull(preview.infographics(matchId).rosterExit)
        assertEquals(manual.generation, exact()?.generation)
    }

    @Test fun `stored automatic pause receipts preserve canonical precision and the old finite pages`() {
        goal()
        time.now = anchor.plusNanos(999_999_820)
        write(timeout())
        val generation = assertNotNull(exact()).generation
        val stored = json.readTree(jdbc.queryForObject(
            "SELECT teams_json FROM obs_infographics_presentations WHERE generation = ?", String::class.java, generation,
        )) as ObjectNode
        stored.remove("leaderMotion")
        jdbc.update("UPDATE obs_infographics_presentations SET teams_json = ?, started_at = ?, expires_at = ? WHERE generation = ?",
            stored.toString(), Timestamp.from(time.now), Timestamp.from(time.now.plusSeconds(16)), generation)
        val legacy = assertNotNull(exact())
        assertEquals(time.now, legacy.startedAt)
        assertEquals(time.now.plusSeconds(16), legacy.expiresAt)
        assertNull(legacy.categoryCycles)
        assertNull(staff().activePresentation?.enterStartedAt)
        commands.hide(generation)
        assertNull(exact())
        assertNull(preview.infographics(matchId).rosterExit)
    }

    @Test fun `a saved five second leader interval remains a user override`() {
        goal()
        time.now = anchor.minusSeconds(2)
        settings.save(json.valueToTree(settings.get().copy(leaderPageSeconds = 3)))
        time.now = anchor.minusSeconds(1)
        settings.save(json.valueToTree(settings.get().copy(leaderPageSeconds = 5)))
        time.now = anchor
        write(timeout())
        assertEquals(5, exact()?.pageSeconds)
    }

    @Test fun `newer manual roster takes priority and the pause expires on its original deadline`() {
        goal()
        write(timeout())
        val cycle = assertNotNull(exact())
        val control = staff()
        val manual = commands.show(ObsPresentationRequest(control.binding, matchId, control.expectedInputRevision,
            control.expectedSettingsRevision, control.expectedGeneration, UUID.randomUUID(), ObsPresentationKind.ROSTER))
        assertNull(exact())
        assertEquals(manual.generation, preview.infographics(matchId).playerPresentation?.generation)
        assertEquals(manual, staff().activePresentation)
        assertEquals("OBS_PRESENTATION_GENERATION_STALE", assertFailsWith<AuthProblem> { commands.hide(cycle.generation) }.code)
        commands.hide(manual.generation)
        time.now = cycle.expiresAt.minusMillis(1)
        assertEquals(cycle, exact())
        time.now = cycle.expiresAt
        assertNull(exact())
        assertNull(automatic())
        val outgoing = assertNotNull(preview.infographics(matchId).rosterExit)
        commands.hide(cycle.generation)
        assertEquals(outgoing, preview.infographics(matchId).rosterExit)
    }

    @Test fun `already active manual leaders remain above a newly committed pause`() {
        goal()
        time.now = anchor.minusSeconds(1)
        val control = staff()
        val manual = commands.show(ObsPresentationRequest(control.binding, matchId, control.expectedInputRevision,
            control.expectedSettingsRevision, control.expectedGeneration, UUID.randomUUID()))
        time.now = anchor
        write(timeout())
        assertEquals(manual.generation, exact()?.generation)
        assertEquals(manual, staff().activePresentation)
        assertEquals(ObsPresentationOrigin.AUTO, commands.autoLeaders().snapshot?.presentation?.activePresentation?.origin)
    }

    @Test fun `automatic selection returning to a paused match cannot replay the old cycle`() {
        goal()
        write(timeout())
        assertNotNull(automatic())
        val other = UUID.randomUUID()
        matchService.create(Match(other, listOf(TEAM_1.id, TEAM_2.id)))
        assertIs<MatchCommandResult.Success<*>>(matchService.startMatch(other, anchor.minusSeconds(1)))
        assertEquals(other, preview.autoInfographics().snapshot?.matchId)
        assertNull(automatic())
        matchService.delete(other)
        assertEquals(matchId, preview.autoInfographics().snapshot?.matchId)
        assertNull(automatic())
        assertNotNull(exact())
    }

    @Test fun `announcement and timeout without ranked leaders leave the leader presentation empty`() {
        time.now = anchor.minusSeconds(30)
        write(timeout())
        assertNull(exact())
        assertNull(automatic())
        write(timeout(EventType.TIMEOUT_END))
        goal()
        time.now = anchor.plusSeconds(1)
        write(OnePlayerEvent(PLAYERS_1[0].id, time.now, EventType.PULL))
        write(AnnouncementStartEvent(null, time.now.plusMillis(1)))
        assertNull(exact())
        assertNull(automatic())
        assertNull(staff().activePresentation)
    }
}
