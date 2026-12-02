package com.github.mihanizzm.ultistats.obs

import com.fasterxml.jackson.databind.ObjectMapper
import com.github.mihanizzm.ultistats.MatchAbstractTest
import com.github.mihanizzm.ultistats.auth.security.AuthProblem
import com.github.mihanizzm.ultistats.dto.request.ConfirmPointLineupPlayer
import com.github.mihanizzm.ultistats.dto.request.ConfirmPointLineupRequest
import com.github.mihanizzm.ultistats.dto.request.ConfirmPointLineupTeam
import com.github.mihanizzm.ultistats.dto.request.ConfirmPointLineupTemporary
import com.github.mihanizzm.ultistats.dto.request.OnePlayerEventRequest
import com.github.mihanizzm.ultistats.dto.request.PutPointResultRequest
import com.github.mihanizzm.ultistats.model.Match
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.PointStatus
import com.github.mihanizzm.ultistats.service.PointLineupClient
import com.github.mihanizzm.ultistats.service.PointLineupService
import com.github.mihanizzm.ultistats.service.result.EventCommandResult
import com.github.mihanizzm.ultistats.service.result.MatchCommandResult
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestPropertySource
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.*

@TestPropertySource(properties = ["ultistats.point-lineups.write-enabled=true", "ultistats.point-results.write-enabled=true"])
@Import(ObsInfographicsPlayerPresentationTest.FixedTime::class)
class ObsInfographicsPlayerPresentationTest : MatchAbstractTest() {
    @Autowired private lateinit var commands: ObsInfographicsPresentationService
    @Autowired private lateinit var preview: ObsPreviewService
    @Autowired private lateinit var lineups: PointLineupService
    @Autowired private lateinit var settings: ObsInfographicsSettingsService
    @Autowired private lateinit var grids: ObsPlayerGridSettings
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var json: ObjectMapper

    @Autowired private lateinit var time: MutableClock

    @TestConfiguration
    class FixedTime {
        @Bean @Primary fun mutableClock() = MutableClock()
    }

    class MutableClock(var now: Instant = Instant.parse("2026-11-01T00:00:00Z")) : Clock() {
        override fun instant() = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = Clock.fixed(now, zone)
    }

    private val matchId = UUID.randomUUID()

    @BeforeEach fun createIndependentMatch() {
        time.now = Instant.parse("2026-11-01T00:00:00Z")
        matchService.delete(MATCH.id)
        matchService.create(Match(matchId, listOf(TEAM_1.id, TEAM_2.id)))
        assertIs<MatchCommandResult.Success<*>>(matchService.startMatch(matchId, Instant.parse(START_DATE)))
    }

    private fun exact() = commands.exactLeaders(matchId).presentation!!
    private fun automatic() = commands.autoLeaders().snapshot!!.presentation!!

    private fun ObsPresentationControl.show(kind: ObsPresentationKind) =
        ObsPresentationRequest(binding, matchId, expectedInputRevision, expectedSettingsRevision,
            expectedGeneration, UUID.randomUUID(), kind)

    private fun ObsPresentationControl.hide() =
        ObsPhaseHideRequest(binding, matchId, expectedGeneration, assertNotNull(activePhase).phaseToken, UUID.randomUUID())

    private fun confirm(extra: Boolean = false) {
        val timeline = lineups.read(matchId)!!
        val next = timeline.points.single { it.status == PointStatus.NEXT }
        val teams = listOf(TEAM_1.id to PLAYERS_1, TEAM_2.id to PLAYERS_2)
        assertNotNull(lineups.confirm(matchId, next.pointId, ConfirmPointLineupRequest(timeline.logRevision,
            teams.map { (id, players) ->
                val temporary = if (extra) listOf(ConfirmPointLineupTemporary(UUID.randomUUID(), 6)) else emptyList()
                ConfirmPointLineupTeam(id, players.map { ConfirmPointLineupPlayer(it.id) } + temporary)
            })))
    }

    @Test fun `empty AUTO infographic response exposes the current server observation time`() {
        matchService.delete(matchId)
        time.now = Instant.parse("2026-11-01T00:00:00.123Z")
        val response = json.readTree(json.writeValueAsString(preview.autoInfographics()))
        assertTrue(response.path("snapshot").isNull)
        assertEquals(time.now, Instant.parse(response.path("serverNow").asText()))
    }

    @Test fun `started roster exits on confirmation and early pull keeps the confirmed lineup for five reading seconds`() {
        val start = Instant.parse(START_DATE)
        time.now = start.plusMillis(100)
        val opening = preview.infographics(matchId)
        val roster = assertNotNull(opening.playerPresentation)
        assertEquals(ObsPresentationKind.ROSTER, roster.kind)
        assertEquals(ObsPresentationOrigin.AUTO, roster.origin)
        assertEquals(start, roster.enterStartedAt)
        assertEquals(start.plusMillis(350), roster.startedAt)
        assertEquals(roster, preview.autoInfographics().snapshot!!.playerPresentation)

        time.now = start.plusMillis(700)
        confirm()
        val confirmed = preview.infographics(matchId)
        val exit = assertNotNull(confirmed.rosterExit)
        val point = assertNotNull(confirmed.playerPresentation)
        assertEquals(ObsRosterExit(roster.generation, time.now), exit)
        assertEquals(ObsPresentationKind.POINT, point.kind)
        assertEquals(exit.endsAt, point.enterStartedAt)
        assertEquals(exit.endsAt.plusMillis(350), point.startedAt)
        assertEquals(point.startedAt.plusSeconds(10), point.expiresAt)

        time.now = time.now.plusMillis(1)
        assertIs<EventCommandResult.Success>(eventService.create(matchId,
            OnePlayerEventRequest(EventType.PULL, time.now, PLAYERS_2[0].id), PointLineupClient.LINEUPS))
        val pulled = assertNotNull(preview.infographics(matchId).playerPresentation)
        assertEquals(point.copy(expiresAt = point.startedAt.plusSeconds(5)), pulled)
        time.now = pulled.expiresAt.minusMillis(1)
        assertEquals(pulled, preview.infographics(matchId).playerPresentation)
        time.now = pulled.expiresAt
        val expired = preview.infographics(matchId)
        assertNull(expired.playerPresentation)
        assertEquals(ObsRosterExit(point.generation, pulled.expiresAt), expired.rosterExit)
        assertFalse(json.valueToTree<com.fasterxml.jackson.databind.JsonNode>(expired).has("recentPointPullExit"))
        time.now = pulled.expiresAt.plusMillis(350)
        val afterExit = preview.infographics(matchId)
        assertNull(afterExit.rosterExit)
        val receipt = json.valueToTree<com.fasterxml.jackson.databind.JsonNode>(afterExit).path("recentPointPullExit")
        assertEquals(point.generation.toString(), receipt.path("generation").asText())
        assertEquals(pulled.expiresAt, Instant.parse(receipt.path("startsAt").asText()))
        val auto = assertNotNull(preview.autoInfographics().snapshot)
        assertEquals(receipt, json.valueToTree<com.fasterxml.jackson.databind.JsonNode>(auto).path("recentPointPullExit"))
        time.now = time.now.plusMillis(1000)
        assertFalse(json.valueToTree<com.fasterxml.jackson.databind.JsonNode>(preview.infographics(matchId)).has("recentPointPullExit"))
    }

    @Test fun `roster budgets match ten player pages for automatic and manual shows`() {
        time.now = Instant.parse(START_DATE).plusMillis(500)
        fun addPlayer() = jdbc.update(
            "INSERT INTO match_participants (match_id, participant_id, team_id, kind, first_name, last_name) " +
                "VALUES (?, ?, ?, 'PLAYER', 'Synthetic', 'Player')",
            matchId, UUID.randomUUID(), TEAM_1.id,
        )
        repeat(5) { addPlayer() }
        val one = assertNotNull(preview.infographics(matchId).playerPresentation)
        assertEquals(one.startedAt.plusSeconds(one.pageSeconds.toLong()), one.expiresAt)
        addPlayer()
        val two = assertNotNull(preview.infographics(matchId).playerPresentation)
        assertEquals(two.startedAt.plusSeconds(two.pageSeconds * 2L), two.expiresAt)
        assertEquals(two, preview.autoInfographics().snapshot!!.playerPresentation)

        val request = exact().show(ObsPresentationKind.ROSTER)
        val manual = commands.show(request)
        assertEquals(manual.startedAt.plusSeconds(manual.pageSeconds * 2L), manual.expiresAt)
        assertEquals(manual, preview.infographics(matchId).playerPresentation)
        val legacy = manual.copy(expiresAt = manual.startedAt.plusSeconds(manual.pageSeconds * 3L))
        jdbc.update("UPDATE obs_infographics_presentations SET expires_at = ? WHERE generation = ?",
            Timestamp.from(legacy.expiresAt), legacy.generation)
        assertEquals(legacy, commands.show(request))
        assertEquals(legacy, preview.infographics(matchId).playerPresentation)
    }

    @Test fun `saved grids are independent and an automatic generation keeps the grid at its own epoch`() {
        val start = Instant.parse(START_DATE)
        jdbc.update("INSERT INTO match_participants(match_id, participant_id, team_id, kind, first_name, last_name) " +
            "VALUES (?, ?, ?, 'PLAYER', 'Synthetic', 'Player')", matchId, UUID.randomUUID(), TEAM_1.id)
        time.now = start.minusMillis(1)
        grids.save(matchId, json.readTree("""{"roster":"1x5","point":"1x7"}"""))
        time.now = start.plusMillis(400)
        val roster = assertNotNull(preview.infographics(matchId).playerPresentation)
        assertEquals(ObsPlayerGrid.ONE_BY_FIVE, roster.grid)
        assertEquals(roster.startedAt.plusSeconds(2L * roster.pageSeconds), roster.expiresAt)
        assertEquals(roster, preview.autoInfographics().snapshot?.playerPresentation)

        time.now = time.now.plusMillis(1)
        val saved = grids.save(matchId, json.readTree("""{"roster":"2x7"}"""))
        assertEquals(ObsPlayerGrid.ONE_BY_SEVEN, saved.point)
        assertEquals(saved, preview.infographics(matchId).previewGrids)
        assertEquals(roster, preview.infographics(matchId).playerPresentation)

        time.now = start.plusMillis(700)
        confirm(extra = true)
        val point = assertNotNull(preview.infographics(matchId).playerPresentation)
        assertEquals(ObsPlayerGrid.ONE_BY_SEVEN, point.grid)
        time.now = time.now.plusMillis(1)
        grids.save(matchId, json.readTree("""{"point":"1x5"}"""))
        assertEquals(point, preview.autoInfographics().snapshot?.playerPresentation)
        assertEquals(ObsPlayerGrid.ONE_BY_FIVE, preview.infographics(matchId).previewGrids?.point)

        val manual = commands.show(exact().show(ObsPresentationKind.POINT))
        assertEquals(ObsPlayerGrid.ONE_BY_FIVE, manual.grid)
        assertEquals(manual.startedAt.plusSeconds(2L * manual.pageSeconds), manual.expiresAt)
        time.now = time.now.plusMillis(1)
        grids.save(matchId, json.readTree("""{"point":"2x7"}"""))
        assertEquals(manual, preview.infographics(matchId).playerPresentation)
        val next = commands.show(exact().show(ObsPresentationKind.POINT))
        assertEquals(ObsPlayerGrid.TWO_BY_SEVEN, next.grid)
        assertEquals(next.startedAt.plusSeconds(next.pageSeconds.toLong()), next.expiresAt)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `PULL after five seconds carries only its own late exit and respects binding suppression`(suppressed: Boolean) {
        time.now = Instant.parse(START_DATE).plusMillis(700)
        confirm()
        val lineup = assertNotNull(preview.infographics(matchId).playerPresentation)
        time.now = lineup.startedAt.plusSeconds(5)
        if (suppressed) commands.hidePhase(exact().hide())
        val pullAt = lineup.startedAt.plusSeconds(6)
        time.now = pullAt
        assertIs<EventCommandResult.Success>(eventService.create(matchId,
            OnePlayerEventRequest(EventType.PULL, pullAt, PLAYERS_2[0].id), PointLineupClient.LINEUPS))

        val expected = ObsRosterExit(lineup.generation, pullAt)
        time.now = pullAt.plusMillis(75)
        val activeExit = assertNotNull(preview.autoInfographics().snapshot)
        assertEquals(expected, activeExit.rosterExit)
        assertNull(activeExit.recentPointPullExit)

        time.now = pullAt.plusMillis(500)
        val auto = assertNotNull(preview.autoInfographics().snapshot)
        assertNull(auto.rosterExit)
        assertNull(auto.playerPresentation)
        assertEquals(expected, auto.recentPointPullExit)
        assertEquals(expected.takeUnless { suppressed }, preview.infographics(matchId).recentPointPullExit)
    }

    @Test fun `a natural lineup timeout does not carry a PULL exit`() {
        time.now = Instant.parse(START_DATE).plusMillis(700)
        confirm()
        val lineup = assertNotNull(preview.infographics(matchId).playerPresentation)
        time.now = lineup.expiresAt.plusMillis(500)
        val snapshot = preview.infographics(matchId)
        assertNull(snapshot.playerPresentation)
        assertNull(snapshot.rosterExit)
        assertNull(snapshot.recentPointPullExit)
    }

    @ParameterizedTest
    @ValueSource(longs = [4999, 5000, 5001, 9999, 10000, 10001])
    fun `pull deadline is clamped to the closed five through ten second window`(pullOffset: Long) {
        confirm() // The bounded roster pass is already over.
        val point = assertNotNull(preview.infographics(matchId).playerPresentation)
        time.now = point.startedAt.plusMillis(pullOffset)
        assertIs<EventCommandResult.Success>(eventService.create(matchId,
            OnePlayerEventRequest(EventType.PULL, time.now, PLAYERS_2[0].id), PointLineupClient.LINEUPS))
        val deadline = point.startedAt.plusMillis(pullOffset.coerceIn(5000, 10000))
        val snapshot = preview.infographics(matchId)
        if (time.now < deadline) assertEquals(point.copy(expiresAt = deadline), snapshot.playerPresentation)
        else {
            assertNull(snapshot.playerPresentation)
            assertEquals(ObsRosterExit(point.generation, deadline), snapshot.rosterExit)
        }
    }

    @Test fun `point result interrupts the roster without fabricating a lineup and successor can confirm`() {
        val start = Instant.parse(START_DATE)
        time.now = start.plusMillis(200)
        val roster = assertNotNull(preview.infographics(matchId).playerPresentation)
        time.now = start.plusMillis(500)
        closePoint()
        val skipped = preview.infographics(matchId)
        assertNull(skipped.playerPresentation)
        assertEquals(ObsRosterExit(roster.generation, time.now), skipped.rosterExit)
        assertTrue(skipped.teams.all { it.places.isEmpty() })
        time.now = time.now.plusMillis(1)
        confirm()
        val next = assertNotNull(preview.infographics(matchId).playerPresentation)
        assertEquals(skipped.rosterExit!!.endsAt, next.enterStartedAt)
        assertEquals(next.startedAt.plusSeconds(10), next.expiresAt)
    }

    @Test fun `completion closes the current lineup before the minimum and later points own separate windows`() {
        time.now = Instant.parse(START_DATE).plusMillis(500)
        confirm()
        val point = assertNotNull(preview.infographics(matchId).playerPresentation)
        time.now = point.startedAt.plusMillis(1)
        closePoint()
        val closed = preview.infographics(matchId)
        assertNull(closed.playerPresentation)
        assertEquals(ObsRosterExit(point.generation, time.now), closed.rosterExit)
        confirm()
        val next = assertNotNull(preview.infographics(matchId).playerPresentation)
        assertNotEquals(point.generation, next.generation)
        assertEquals(closed.rosterExit!!.endsAt, next.enterStartedAt)
        time.now = next.expiresAt
        val ended = preview.infographics(matchId)
        assertNull(ended.playerPresentation)
        assertEquals(ObsRosterExit(next.generation, next.expiresAt), ended.rosterExit)
        time.now = next.expiresAt.plusMillis(350)
        assertNull(preview.infographics(matchId).rosterExit)
    }

    @Test fun `stopping during roster handoff cancels the queued lineup without changing the roster exit`() {
        time.now = Instant.parse(START_DATE).plusMillis(500)
        confirm()
        val handoff = preview.infographics(matchId)
        assertEquals(ObsPresentationKind.POINT, handoff.playerPresentation?.kind)
        val request = exact().hide()
        commands.hidePhase(request)
        assertNull(preview.infographics(matchId).playerPresentation)
        time.now = time.now.plusMillis(1)
        commands.hidePhase(request)
        assertEquals(handoff.rosterExit, preview.infographics(matchId).rosterExit)
        time.now = handoff.rosterExit!!.endsAt
        val hidden = preview.infographics(matchId)
        assertNull(hidden.rosterExit)
        assertNull(hidden.playerPresentation)
        assertEquals("LINEUP", hidden.suppressedPhase)
        assertEquals(handoff.playerPresentation, preview.autoInfographics().snapshot?.playerPresentation)
    }

    @Test fun `a legacy lineup keeps its selection and manual availability without a fresh automatic epoch`() {
        confirm()
        val point = lineups.read(matchId)!!.points.single()
        jdbc.update("UPDATE match_point_lineups SET confirmed_at = NULL WHERE match_id = ? AND point_id = ?", matchId, point.pointId)
        val retained = preview.infographics(matchId)
        assertNull(retained.playerPresentation)
        assertEquals("LEGACY_POINT_OPEN", retained.phase.anchorKind)
        assertEquals(listOf(PLAYERS_1.size, PLAYERS_2.size), retained.teams.map { it.places.size })
        assertEquals(ObsPresentationOrigin.MANUAL, commands.show(exact().show(ObsPresentationKind.POINT)).origin)
    }

    @Test fun `stopped lineup stays suppressed after a later manual show`() {
        confirm()
        val stop = exact().hide()
        commands.hidePhase(stop)
        val manual = commands.show(exact().show(ObsPresentationKind.POINT))
        assertEquals(manual, preview.infographics(matchId).playerPresentation)
        commands.hide(manual.generation)
        time.now = time.now.plusMillis(351)
        assertNull(preview.infographics(matchId).playerPresentation)
        assertEquals("LINEUP", preview.infographics(matchId).suppressedPhase)
    }

    private fun closePoint() {
        val timeline = lineups.read(matchId)!!
        val point = timeline.points.last()
        val closed = timeline.points.count { it.status == PointStatus.COMPLETED }
        assertIs<MatchCommandResult.Success<*>>(eventService.putPointResult(matchId, point.pointId,
            PutPointResultRequest(UUID.randomUUID(), TEAM_1.id, timeline.logRevision, closed.toLong()),
            PointLineupClient.POINT_RESULTS))
    }

    @Test fun `manual roster and confirmed NEXT share the finite sequence and capture policy`() {
        val initial = exact()
        assertEquals(ObsPresentationBinding.EXACT, initial.binding)
        assertEquals(matchId, initial.matchId)
        assertEquals(mapOf("LEADERS" to false, "STATS" to false, "ROSTER" to true, "POINT" to false),
            initial.availability.mapKeys { it.key.name })
        assertEquals("OBS_PRESENTATION_NO_POINT",
            assertFailsWith<AuthProblem> { commands.show(initial.show(ObsPresentationKind.POINT)) }.code)
        val roster = commands.show(initial.show(ObsPresentationKind.ROSTER))
        assertEquals(roster.startedAt.plusSeconds(settings.get().rosterPageSeconds.toLong()), roster.expiresAt)
        assertEquals(roster, exact().activePresentation)
        assertEquals(roster, preview.infographics(matchId).playerPresentation)
        assertNull(automatic().activePresentation)

        confirm()
        assertEquals(ObsPresentationOrigin.AUTO, preview.infographics(matchId).playerPresentation?.origin)
        assertTrue(exact().availability.getValue(ObsPresentationKind.POINT))
        val oldPolicy = settings.get()
        val command = exact().show(ObsPresentationKind.POINT)
        val point = commands.show(command)
        settings.save(json.valueToTree(oldPolicy.copy(pointPageSeconds = if (oldPolicy.pointPageSeconds == 7) 8 else 7)))
        assertEquals(point, commands.show(command))
        assertEquals(point, preview.infographics(matchId).playerPresentation)
        assertEquals(point.startedAt.plusSeconds(oldPolicy.pointPageSeconds.toLong()), point.expiresAt)
        assertEquals("OBS_PRESENTATION_GENERATION_STALE", assertFailsWith<AuthProblem> { commands.hide(roster.generation) }.code)

        val start = Instant.parse(START_DATE)
        jdbc.update("UPDATE obs_infographics_presentations SET started_at=?, expires_at=? WHERE generation=?",
            Timestamp.from(start), Timestamp.from(start.plusSeconds(point.pageSeconds.toLong())), point.generation)
        assertNull(exact().activePresentation)
        assertEquals(ObsPresentationKind.POINT, exact().activePhase?.kind)
        assertEquals(ObsPresentationOrigin.AUTO, preview.infographics(matchId).playerPresentation?.origin)
        assertEquals("LINEUP", preview.infographics(matchId).phase.kind)
    }

    @Test fun `stop and replacement keep one transition deadline on the original binding`() {
        val request = exact().show(ObsPresentationKind.ROSTER)
        val roster = commands.show(request)
        assertEquals(roster.startedAt.minusMillis(350), roster.enterStartedAt)
        assertEquals(roster, preview.infographics(matchId).playerPresentation)
        time.now = roster.startedAt.minusMillis(220)
        commands.hide(roster.generation)
        val stopped = assertNotNull(preview.infographics(matchId).rosterExit)
        assertEquals(roster.generation, stopped.generation)
        assertEquals(time.now, stopped.startsAt)
        time.now = time.now.plusMillis(100)
        commands.hide(roster.generation)
        assertEquals(stopped, preview.infographics(matchId).rosterExit)
        assertEquals(roster, commands.show(request))
        val next = commands.show(exact().show(ObsPresentationKind.ROSTER))
        assertEquals(stopped.endsAt, next.enterStartedAt)
        assertEquals(stopped, preview.infographics(matchId).rosterExit)
        assertNull(preview.autoInfographics().snapshot!!.rosterExit)
    }

    @Test fun `a queued lineup can be cancelled without interrupting the outgoing roster`() {
        confirm()
        val roster = commands.show(exact().show(ObsPresentationKind.ROSTER))
        time.now = roster.startedAt.plusMillis(150)
        val point = commands.show(exact().show(ObsPresentationKind.POINT))
        val phase = preview.infographics(matchId)
        val exit = assertNotNull(phase.rosterExit)
        assertEquals(roster.generation, exit.generation)
        assertEquals(exit.endsAt, point.startedAt)
        assertEquals(point, phase.playerPresentation)

        commands.hide(point.generation)
        val cancelled = preview.infographics(matchId)
        assertNull(cancelled.playerPresentation)
        assertEquals(exit, cancelled.rosterExit)
        time.now = exit.endsAt
        assertNull(preview.infographics(matchId).rosterExit)
    }

    @Test fun `queued cancellation and natural expiration are distinct from legacy rows`() {
        val pending = commands.show(exact().show(ObsPresentationKind.ROSTER))
        commands.hide(pending.generation)
        val cancelled = preview.infographics(matchId)
        assertNull(cancelled.playerPresentation)
        assertNull(cancelled.rosterExit)

        val current = commands.show(exact().show(ObsPresentationKind.ROSTER))
        time.now = current.expiresAt
        val expiration = preview.infographics(matchId)
        assertNull(expiration.playerPresentation)
        assertEquals(ObsRosterExit(current.generation, current.expiresAt), expiration.rosterExit)
        time.now = current.expiresAt.plusMillis(350)
        assertNull(preview.infographics(matchId).rosterExit)

        val legacy = commands.show(exact().show(ObsPresentationKind.ROSTER))
        jdbc.update("UPDATE obs_infographics_presentations SET teams_json = '[]' WHERE generation = ?", legacy.generation)
        time.now = legacy.startedAt
        assertEquals(legacy.copy(enterStartedAt = null, grid = null), preview.infographics(matchId).playerPresentation)
        time.now = legacy.expiresAt
        val expired = preview.infographics(matchId)
        assertNull(expired.playerPresentation)
        assertNull(expired.rosterExit)
        assertNull(expired.suppressedPhase)
    }

    @Test fun `base hide expires with its canonical phase and a replay cannot hide a newer show`() {
        time.now = Instant.parse(START_DATE).plusMillis(100)
        val initial = exact()
        val captured = initial.hide()
        assertEquals(ObsPresentationKind.ROSTER, initial.activePhase?.kind)
        commands.hidePhase(captured)
        assertNull(exact().activePhase)
        assertNotNull(exact().expectedGeneration)
        assertEquals("ROSTER", preview.infographics(matchId).suppressedPhase)
        assertNull(preview.autoInfographics().snapshot!!.suppressedPhase)

        val currentShow = commands.show(exact().show(ObsPresentationKind.ROSTER))
        commands.hidePhase(captured)
        assertEquals(currentShow, exact().activePresentation)
        commands.hide(currentShow.generation)
        assertNull(exact().activePhase)
        assertEquals("ROSTER", preview.infographics(matchId).suppressedPhase)
        val stale = initial.hide().copy(expectedGeneration = exact().expectedGeneration)
        time.now = time.now.plusMillis(500)
        confirm()
        assertEquals("OBS_PRESENTATION_PHASE_STALE", assertFailsWith<AuthProblem> { commands.hidePhase(stale) }.code)

        val pointHide = exact().hide()
        commands.hidePhase(pointHide)
        assertEquals("LINEUP", preview.infographics(matchId).suppressedPhase)
        time.now = time.now.plusSeconds(1)
        assertIs<EventCommandResult.Success>(eventService.create(matchId,
            OnePlayerEventRequest(EventType.PULL, time.now, PLAYERS_2[0].id), PointLineupClient.LINEUPS))
        assertEquals("LINEUP", preview.infographics(matchId).suppressedPhase)
        assertFalse(exact().availability.getValue(ObsPresentationKind.POINT))
        time.now = time.now.plusSeconds(10)
        assertNull(preview.infographics(matchId).suppressedPhase)
    }

    @Test fun `AUTO phase token cannot be moved or reused after displacement`() {
        time.now = Instant.parse(START_DATE).plusMillis(100)
        val stale = automatic().hide()
        assertEquals("OBS_PRESENTATION_PHASE_STALE", assertFailsWith<AuthProblem> {
            commands.hidePhase(stale.copy(binding = ObsPresentationBinding.EXACT))
        }.code)
        val other = UUID.randomUUID()
        matchService.create(Match(other, listOf(TEAM_1.id, TEAM_2.id)))
        assertIs<MatchCommandResult.Success<*>>(matchService.startMatch(other, Instant.parse(START_DATE).plusSeconds(20)))
        assertEquals(other, automatic().matchId)
        assertEquals("OBS_PRESENTATION_INPUT_STALE", assertFailsWith<AuthProblem> { commands.hidePhase(stale) }.code)
        matchService.delete(other)
        assertEquals(matchId, automatic().matchId)
        assertEquals("OBS_PRESENTATION_PHASE_STALE", assertFailsWith<AuthProblem> { commands.hidePhase(stale) }.code)
        commands.hidePhase(automatic().hide())
        assertEquals("ROSTER", preview.autoInfographics().snapshot!!.suppressedPhase)
        assertNull(preview.infographics(matchId).suppressedPhase)
    }
}
