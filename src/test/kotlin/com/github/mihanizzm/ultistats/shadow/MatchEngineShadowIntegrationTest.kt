package com.github.mihanizzm.ultistats.shadow

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.github.mihanizzm.ultistats.dto.request.AnnouncementStartRequest
import com.github.mihanizzm.ultistats.dto.request.ConfirmPointLineupPlayer
import com.github.mihanizzm.ultistats.dto.request.ConfirmPointLineupRequest
import com.github.mihanizzm.ultistats.dto.request.ConfirmPointLineupTeam
import com.github.mihanizzm.ultistats.dto.request.ConfirmPointLineupTemporary
import com.github.mihanizzm.ultistats.dto.request.CreateEventBatchRequest
import com.github.mihanizzm.ultistats.dto.request.CreateEventRequest
import com.github.mihanizzm.ultistats.dto.request.OnePlayerEventRequest
import com.github.mihanizzm.ultistats.dto.request.SystemEventRequest
import com.github.mihanizzm.ultistats.dto.request.TwoPlayerEventRequest
import com.github.mihanizzm.ultistats.dto.request.UndoEventRequest
import com.github.mihanizzm.ultistats.dto.response.UndoCommandOutcome
import com.github.mihanizzm.ultistats.model.Match
import com.github.mihanizzm.ultistats.model.Player
import com.github.mihanizzm.ultistats.model.Team
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.EventType.*
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import com.github.mihanizzm.ultistats.service.EventService
import com.github.mihanizzm.ultistats.service.MatchService
import com.github.mihanizzm.ultistats.service.PlayerService
import com.github.mihanizzm.ultistats.service.PointLineupClient.LINEUPS
import com.github.mihanizzm.ultistats.service.PointLineupService
import com.github.mihanizzm.ultistats.service.TeamPlayerService
import com.github.mihanizzm.ultistats.service.TeamService
import com.github.mihanizzm.ultistats.service.result.EventBatchResult
import com.github.mihanizzm.ultistats.service.result.EventCommandResult
import com.github.mihanizzm.ultistats.service.result.UndoCommandResult
import com.github.mihanizzm.ultistats.service.statistics.StatisticsService
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.time.Instant
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@SpringBootTest(properties = [
    "ultistats.point-lineups.write-enabled=true",
    "spring.datasource.url=jdbc:h2:mem:match-engine-shadow;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
])
@Import(ShadowTestEvidence::class)
@ActiveProfiles("point-lineup-h2")
@ExtendWith(OutputCaptureExtension::class)
class MatchEngineShadowIntegrationTest {
    @Autowired private lateinit var teams: TeamService
    @Autowired private lateinit var players: PlayerService
    @Autowired private lateinit var memberships: TeamPlayerService
    @Autowired private lateinit var matches: MatchService
    @Autowired private lateinit var events: EventService
    @Autowired private lateinit var lineups: PointLineupService
    @Autowired private lateinit var json: ObjectMapper
    @Autowired private lateinit var evidence: ShadowTestEvidence
    @Autowired private lateinit var statistics: StatisticsService
    @Autowired private lateinit var transactions: TransactionTemplate
    private val enabled = System.getenv("ULTISTATS_MATCH_ENGINE_SHADOW_ENABLED") == "true"

    @Test
    fun `synthetic match decisions are identical with observation on or off`(capture: CapturedOutput) {
        if (enabled) {
            val location = Class.forName("org.ultistats.engine.MatchEngineKt").protectionDomain.codeSource.location.toURI()
            val sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(Path.of(location))))
            assertEquals("72c0cc19a3fc3c9b257540bea3826137faf45769411bc3a553db762c99b3e0c0", sha256)
        }
        val rows = mutableListOf<Map<String, Any?>>()
        var observed = 0
        fun row(label: String, step: String, current: String, outcome: String, reason: String? = null,
                phase: String? = null, holder: String? = null, score: List<Int>? = null) {
            if (!enabled) {
                assertTrue(diagnostics(capture).isEmpty())
                return
            }
            val result = awaitRow(capture, observed++)
            val measured = evidence.reports.poll()
            assertFalse(result.has("currentScore"))
            assertFalse(result.has("engineScore"))
            assertEquals(current, result.path("current").asText(), "$label $step")
            assertEquals(outcome, result.path("outcome").asText(), "$label $step")
            reason?.let { assertEquals(it, result.path("reason").asText(), "$label $step") }
            phase?.let { assertEquals(it, result.path("enginePhase").asText(), "$label $step") }
            holder?.let { assertEquals(it, result.path("engineHolder").asText(), "$label $step") }
            score?.let { assertEquals(it, measured?.engineScore, "$label $step") }
            rows.add(mapOf("scenario" to label, "step" to step, "comparison" to result,
                "currentScore" to measured?.currentScore, "engineScore" to measured?.engineScore))
        }
        val s1 = fixture()
        s1.confirm()
        val pull = s1.one(PULL, "N11", 1)
        s1.accept(pull)
        row("S1", "PULL N11", "ACCEPTED", "MATCH", phase = "AWAITING_PICKUP", holder = "NONE")
        assertTrue(assertIs<EventCommandResult.Success>(s1.create(pull)).replayed)
        s1.accept(s1.one(BRICK, "N11", 2))
        row("S1", "BRICK N11", "ACCEPTED", "MATCH", phase = "AWAITING_PICKUP", holder = "NONE")
        s1.accept(s1.one(PICKUP, "W22", 3))
        row("S1", "PICKUP W22", "ACCEPTED", "MATCH", phase = "IN_POSSESSION", holder = "LAST_PICKUP")

        val beforeBadPass = s1.log()
        val badPass = s1.two(PASS, "W22", "N10", 4)
        assertIs<EventBatchResult.Rejected>(
            events.appendBatch(s1.match, CreateEventBatchRequest(
                beforeBadPass.lastSequenceNumber, beforeBadPass.logRevision, listOf(badPass),
            ), LINEUPS),
        )
        assertEquals(beforeBadPass, s1.log())
        row("S2", "PASS W22 to N10", "FACTORY_REJECTED", "MATCH", "INELIGIBLE_PLAYER",
            phase = "IN_POSSESSION", holder = "LAST_PICKUP", score = listOf(0, 0))

        s1.accept(s1.two(PASS, "W22", "W10", 4))
        row("S1/S2", "PASS W22 to W10", "ACCEPTED", "MATCH", phase = "IN_POSSESSION", holder = "LAST_RECEIVER")
        val goal = s1.two(GOAL, "W10", "W7", 5)
        val savedGoal = s1.accept(goal).event as TwoPlayerEvent
        assertEquals(s1.actors.getValue("W10"), savedGoal.fromParticipant)
        assertEquals(s1.actors.getValue("W7"), savedGoal.toParticipant)
        assertEquals(listOf(1, 0), s1.score())
        val attacks = statistics.recalculateMatchStatistics(matches.getOrThrow(s1.match))
            .playerStatistics.associate { it.participantId to it.attack }
        assertEquals(1, attacks.getValue(s1.actors.getValue("W10")).assists)
        assertEquals(1, attacks.getValue(s1.actors.getValue("W7")).goals)
        row("S1", "GOAL W10 to W7", "ACCEPTED", "MATCH", phase = "AWAITING_PULL", holder = "NONE", score = listOf(1, 0))

        val s3 = fixture()
        assertEquals(null, lineups.read(s3.match)!!.points.single().lineup)
        s3.accept(s3.one(PULL, "N11", 1))
        row("S3", "PULL N11 from roster", "ACCEPTED", "MATCH", phase = "AWAITING_PICKUP")

        val beforeUndo = s1.log()
        val undo = assertIs<UndoCommandResult.Recorded>(events.undo(s1.match,
            UndoEventRequest(UUID.randomUUID(), goal.eventId, beforeUndo.logRevision), LINEUPS,
        ))
        assertEquals(UndoCommandOutcome.APPLIED, undo.response.outcome)
        assertEquals(beforeUndo.events.dropLast(1), s1.log().events)
        assertEquals(listOf(0, 0), s1.score())
        assertEquals(1L, lineups.read(s1.match)!!.points.single().lineup?.revision)
        row("S5", "UNDO GOAL", "ACCEPTED", "MATCH", phase = "IN_POSSESSION", holder = "LAST_RECEIVER", score = listOf(0, 0))
        if (enabled) assertEquals("CONFIRMED", awaitRow(capture, observed - 1).path("engineLineup").asText())

        val absent = fixture().also { it.reachNext { step -> row("S4 setup", step, "ACCEPTED", "MATCH") } }
        val beforeNextPull = absent.log()
        assertEquals(null, lineups.read(absent.match)!!.points.last().lineup)
        assertIs<EventCommandResult.BadRequest>(absent.create(absent.two(PASS, "W22", "N10", 6)))
        assertEquals(beforeNextPull, absent.log())
        row("S4 context", "factory rejection on NEXT without an authoritative prefix", "FACTORY_REJECTED", "GAP",
            "FACTORY_PREFIX_UNAVAILABLE")
        absent.accept(absent.one(PULL, "W5", 6))
        assertEquals(6, absent.log().events.size)
        row("S4", "PULL W5 from roster", "ACCEPTED", "MATCH", phase = "AWAITING_PICKUP")
        if (enabled) assertEquals("ABSENT", awaitRow(capture, observed - 1).path("engineLineup").asText())

        val confirmed = fixture().also { it.reachNext { step -> row("S4 control setup", step, "ACCEPTED", "MATCH") } }
        confirmed.confirm(next = true)
        confirmed.accept(confirmed.one(PULL, "W5", 6))
        row("S4 control", "PULL W5 with confirmed lineup", "ACCEPTED", "MATCH", phase = "AWAITING_PICKUP")
        if (enabled) assertEquals("CONFIRMED", awaitRow(capture, observed - 1).path("engineLineup").asText())

        val unavailable = fixture().also { it.reachNext { step -> row("S4 unavailable setup", step, "ACCEPTED", "MATCH") } }
        unavailable.confirm(next = true, temporary = true)
        unavailable.accept(unavailable.one(PULL, "W5", 6))
        assertEquals(6, unavailable.log().events.size)
        row("S4 unavailable", "PULL W5 with a temporary lineup entry", "ACCEPTED", "GAP", "LINEUP_UNAVAILABLE")

        val s6 = fixture().also { it.reachPickup { step -> row("S6 setup", step, "ACCEPTED", "MATCH") } }
        val beforeWrongGoal = s6.log()
        val rejectedGoal = assertIs<EventCommandResult.Conflict>(s6.create(s6.two(GOAL, "W10", "W7", 4)))
        assertEquals("EVENT_HOLDER_MISMATCH", rejectedGoal.problem.code.name)
        assertEquals(beforeWrongGoal, s6.log())
        assertEquals(listOf(0, 0), s6.score())
        row("S6", "GOAL W10 to W7 before pass", "WRITE_REJECTED", "MATCH", "HOLDER_MISMATCH",
            phase = "IN_POSSESSION", holder = "LAST_PICKUP", score = listOf(0, 0))
        s6.accept(s6.two(PASS, "W22", "W10", 5))
        row("S6 downstream", "PASS from the unchanged holder", "ACCEPTED", "MATCH",
            phase = "IN_POSSESSION", holder = "LAST_RECEIVER", score = listOf(0, 0))

        val s7 = fixture().also { it.reachPickup { step -> row("S7 setup", step, "ACCEPTED", "MATCH") } }
        s7.accept(AnnouncementStartRequest(ANNOUNCEMENT_START, START.plusSeconds(4), null, UUID.randomUUID()))
        row("S7", "ANNOUNCEMENT_START", "ACCEPTED", "GAP", "UNSUPPORTED_EVENT")
        s7.accept(SystemEventRequest(ANNOUNCEMENT_END, START.plusSeconds(5), UUID.randomUUID()))
        row("S7", "ANNOUNCEMENT_END", "ACCEPTED", "GAP", "UNSUPPORTED_PREFIX")
        s7.accept(s7.two(PASS, "W22", "W10", 6))
        assertEquals(6, s7.log().events.size)
        row("S7", "PASS after announcement", "ACCEPTED", "GAP", "UNSUPPORTED_PREFIX")
        assertFalse(capture.err.contains(s1.match.toString()))
        assertFalse(capture.err.contains(s1.actors.getValue("W22").toString()))
        assertFalse(capture.err.contains("W22"))
        if (enabled) println("match-engine-synthetic-matrix " +
            json.writer().without(SerializationFeature.INDENT_OUTPUT).writeValueAsString(rows))
    }

    @Test
    fun `adapter failure preserves both a committed write and factory rejection`(capture: CapturedOutput) {
        val fixture = fixture()
        fixture.confirm()
        if (enabled) evidence.failNext.set(true)
        fixture.accept(fixture.one(PULL, "N11", 1))
        assertEquals(1, fixture.log().events.size)
        if (enabled) assertEquals("ERROR", awaitRow(capture, 0).path("outcome").asText())
        fixture.accept(fixture.one(BRICK, "N11", 2))
        fixture.accept(fixture.one(PICKUP, "W22", 3))
        val before = fixture.log()
        if (enabled) {
            assertEquals("MATCH", awaitRow(capture, 2).path("outcome").asText())
            evidence.failNext.set(true)
        }
        assertIs<EventCommandResult.BadRequest>(fixture.create(fixture.two(PASS, "W22", "N10", 4)))
        assertEquals(before, fixture.log())
        assertEquals(listOf(0, 0), fixture.score())
        if (enabled) {
            val row = awaitRow(capture, 3)
            assertEquals("FACTORY_REJECTED", row.path("current").asText())
            assertEquals("ADAPTER_FAILURE", row.path("reason").asText())
            assertEquals("ERROR", row.path("outcome").asText())
            assertFalse(capture.err.contains("synthetic adapter exception"))
        } else {
            assertTrue(diagnostics(capture).isEmpty())
            if (System.getProperty("matchEngine.onClasspath") == "false") {
                assertFailsWith<ClassNotFoundException> { Class.forName("org.ultistats.engine.MatchEngineKt") }
            }
        }
        evidence.reports.clear()
    }

    @Test
    fun `only committed batches are observed as accepted`(capture: CapturedOutput) {
        val fixture = fixture()
        fixture.confirm()
        val pull = fixture.one(PULL, "N11", 1)
        val brick = fixture.one(BRICK, "N11", 2)
        val pickup = fixture.one(PICKUP, "W22", 3)
        val valid = CreateEventBatchRequest(0, 0, listOf(pull, brick, pickup))
        transactions.executeWithoutResult { status ->
            assertIs<EventBatchResult.Success>(events.appendBatch(fixture.match, valid, LINEUPS))
            status.setRollbackOnly()
        }
        assertTrue(fixture.log().events.isEmpty())
        val invalid = valid.copy(events = listOf(pull, brick, fixture.two(PASS, "W22", "W10", 3)))
        assertIs<EventBatchResult.Rejected>(events.appendBatch(fixture.match, invalid, LINEUPS))
        assertTrue(fixture.log().events.isEmpty())
        assertIs<EventBatchResult.Success>(events.appendBatch(fixture.match, valid, LINEUPS))
        assertEquals(3, fixture.log().events.size)
        if (enabled) {
            val rejected = awaitRow(capture, 0)
            assertEquals("WRITE_REJECTED", rejected.path("current").asText())
            assertEquals("VALIDATED_BATCH", rejected.path("prefixOrigin").asText())
            assertEquals("MATCH", rejected.path("outcome").asText())
            assertEquals("PICKUP", awaitRow(capture, 3).path("action").asText())
            assertEquals(4, diagnostics(capture).size)
        } else {
            assertTrue(diagnostics(capture).isEmpty())
        }
        evidence.reports.clear()
    }

    private fun diagnostics(capture: CapturedOutput) =
        capture.err.substringBeforeLast('\n', missingDelimiterValue = "").lineSequence().filter { it.startsWith("match-engine-shadow ") }.toList()

    private fun awaitRow(capture: CapturedOutput, index: Int): JsonNode {
        repeat(250) {
            diagnostics(capture).getOrNull(index)?.let { return json.readTree(it.substringAfter(' ')) }
            TimeUnit.MILLISECONDS.sleep(20)
        }
        error("Missing shadow diagnostic #${index + 1}. Received ${diagnostics(capture).size}")
    }

    private fun fixture(): Fixture {
        val names = listOf(listOf("W22", "W10", "W7", "W5"), listOf("N11", "N10", "N9", "N8"))
        val teamIds = names.map { group ->
            val team = UUID.randomUUID()
            teams.create(Team(team, group.first().take(1)))
            for (name in group) {
                val player = UUID.randomUUID()
                players.create(Player(player, name, "Synthetic"))
                memberships.add(team, player, name.drop(1).toInt())
            }
            team
        }
        val match = UUID.randomUUID()
        matches.create(Match(match, teamIds, playersPerTeam = 3))
        matches.startMatch(match, START)
        val roster = matches.getOrThrow(match).participantsByTeam
        val actors = names.zip(teamIds).flatMap { (group, team) ->
            group.map { name -> name to roster.getValue(team).single { it.number == name.drop(1).toInt() }.participantId }
        }.toMap()
        return Fixture(match, teamIds, actors)
    }

    private inner class Fixture(val match: UUID, val teamIds: List<UUID>, val actors: Map<String, UUID>) {
        fun log() = requireNotNull(events.snapshot(match, LINEUPS))
        fun score() = matches.getOrThrow(match).teamScores.let { scores -> teamIds.map { id -> scores.single { it.teamId == id }.score } }
        fun one(type: EventType, from: String, n: Long) =
            OnePlayerEventRequest(type, START.plusSeconds(n), actors.getValue(from), UUID.randomUUID())
        fun two(type: EventType, from: String, to: String, n: Long) =
            TwoPlayerEventRequest(type, START.plusSeconds(n), actors.getValue(from), actors.getValue(to), UUID.randomUUID())
        fun create(request: CreateEventRequest) = events.create(match, request, LINEUPS)
        fun accept(request: CreateEventRequest) = assertIs<EventCommandResult.Success>(create(request)).event
        fun reachPickup(after: (String) -> Unit) {
            confirm()
            for ((request, step) in listOf(
                one(PULL, "N11", 1) to "PULL N11", one(BRICK, "N11", 2) to "BRICK N11",
                one(PICKUP, "W22", 3) to "PICKUP W22",
            )) {
                accept(request)
                after(step)
            }
        }
        fun reachNext(after: (String) -> Unit) {
            reachPickup(after)
            accept(two(PASS, "W22", "W10", 4))
            after("PASS W22 to W10")
            accept(two(GOAL, "W10", "W7", 5))
            after("GOAL W10 to W7")
        }
        fun confirm(next: Boolean = false, temporary: Boolean = false) {
            val state = requireNotNull(lineups.read(match))
            val selection = if (next) listOf("W22", "W10", "W5") else listOf("W22", "W10", "W7")
            lineups.confirm(match, state.points.last().pointId, ConfirmPointLineupRequest(
                state.logRevision,
                teamIds.zip(listOf(selection, listOf("N11", "N10", "N9"))).map { (team, names) ->
                    val entries = names.map { ConfirmPointLineupPlayer(actors.getValue(it)) }
                    ConfirmPointLineupTeam(team, if (temporary && team == teamIds.first()) {
                        entries.drop(1) + ConfirmPointLineupTemporary(UUID.randomUUID(), 1)
                    } else entries)
                },
            ), LINEUPS)
        }
    }

    private companion object {
        val START: Instant = Instant.parse("2026-10-15T09:00:00Z")
    }
}


@TestConfiguration
internal class ShadowTestEvidence {
    val reports = LinkedBlockingQueue<ShadowReport>()
    val failNext = AtomicBoolean()

    @Bean
    @Primary
    @ConditionalOnProperty(name = ["ultistats.match.engine.shadow.enabled"], havingValue = "true")
    fun testShadowComparator(@Qualifier("jvmMatchShadowComparator") actual: ShadowComparator): ShadowComparator =
        object : ShadowComparator {
            override fun compare(prefix: ShadowPrefix, attempt: ShadowAttempt): ShadowReport {
                check(!failNext.getAndSet(false)) { "synthetic adapter exception" }
                return actual.compare(prefix, attempt).also { reports.add(it) }
            }
        }
}
