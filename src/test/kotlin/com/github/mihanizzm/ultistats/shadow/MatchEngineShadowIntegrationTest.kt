package com.github.mihanizzm.ultistats.shadow

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.github.mihanizzm.ultistats.dto.request.AnnouncementStartRequest
import com.github.mihanizzm.ultistats.dto.request.CreateEventBatchRequest
import com.github.mihanizzm.ultistats.dto.request.SystemEventRequest
import com.github.mihanizzm.ultistats.dto.request.TeamEventRequest
import com.github.mihanizzm.ultistats.dto.request.UndoEventRequest
import com.github.mihanizzm.ultistats.dto.response.UndoCommandOutcome
import com.github.mihanizzm.ultistats.model.EventEntity
import com.github.mihanizzm.ultistats.model.events.actorId
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataEventRepository
import com.github.mihanizzm.ultistats.service.MatchAnnouncementService
import com.github.mihanizzm.ultistats.model.events.EventType.*
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import com.github.mihanizzm.ultistats.service.EventService
import com.github.mihanizzm.ultistats.service.MatchService
import com.github.mihanizzm.ultistats.service.PointLineupClient.LINEUPS
import com.github.mihanizzm.ultistats.service.PointLineupService
import com.github.mihanizzm.ultistats.service.PointLineupRejectedException
import com.github.mihanizzm.ultistats.service.result.EventBatchResult
import com.github.mihanizzm.ultistats.service.result.EventCommandResult
import com.github.mihanizzm.ultistats.service.result.UndoCommandResult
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
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@SpringBootTest(properties = [
    "ultistats.point-lineups.write-enabled=true",
    "ultistats.possession-change.write-enabled=true",
    "spring.datasource.url=jdbc:h2:mem:match-engine-shadow;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
])
@Import(ShadowTestEvidence::class, ShadowFixtures::class)
@ActiveProfiles("point-lineup-h2")
@ExtendWith(OutputCaptureExtension::class)
class MatchEngineShadowIntegrationTest {
    @Autowired private lateinit var fixtures: ShadowFixtures
    @Autowired private lateinit var matches: MatchService
    @Autowired private lateinit var announcements: MatchAnnouncementService
    @Autowired private lateinit var eventRepository: SpringDataEventRepository
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var events: EventService
    @Autowired private lateinit var lineups: PointLineupService
    @Autowired private lateinit var json: ObjectMapper
    @Autowired private lateinit var evidence: ShadowTestEvidence
    @Autowired private lateinit var transactions: TransactionTemplate
    private val enabled = System.getenv("ULTISTATS_MATCH_ENGINE_SHADOW_ENABLED") == "true"

    @Test
    fun `synthetic match decisions are identical with observation on or off`(capture: CapturedOutput) {
        if (enabled) {
            val location = Class.forName("org.ultistats.engine.MatchEngineKt").protectionDomain.codeSource.location.toURI()
            val sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(Path.of(location))))
            assertEquals("3e27ff28068e67737b7b87cc565d44927fb240ad6c21343a6f2a4fda57eee075", sha256)
        }
        val rows = mutableListOf<Map<String, Any?>>()
        var observed = 0
        fun row(label: String, step: String, current: String, outcome: String, reason: String? = null,
                phase: String? = null, holder: String? = null, score: List<Int>? = null): ShadowReport? {
            if (!enabled) {
                assertTrue(diagnostics(capture).isEmpty())
                return null
            }
            val result = awaitRow(capture, observed++)
            val measured = evidence.reports.poll()
            assertFalse(result.has("currentScore"))
            assertFalse(result.has("engineScore"))
            assertFalse(result.has("retainedHistoryIds"))
            assertFalse(result.has("replayDiscrepancies"))
            assertEquals(current, result.path("current").asText(), "$label $step")
            assertEquals(outcome, result.path("outcome").asText(), "$label $step")
            reason?.let { assertEquals(it, result.path("reason").asText(), "$label $step") }
            phase?.let { assertEquals(it, result.path("enginePhase").asText(), "$label $step") }
            holder?.let { assertEquals(it, result.path("engineHolder").asText(), "$label $step") }
            score?.let { assertEquals(it, measured?.engineScore, "$label $step") }
            rows.add(mapOf("scenario" to label, "step" to step, "comparison" to result,
                "currentScore" to measured?.currentScore, "engineScore" to measured?.engineScore))
            return measured
        }
        val s1 = fixtures.create()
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
        val attacks = s1.stats()
            .playerStatistics.associate { it.participantId to it.attack }
        assertEquals(1, attacks.getValue(s1.actors.getValue("W10")).assists)
        assertEquals(1, attacks.getValue(s1.actors.getValue("W7")).goals)
        row("S1", "GOAL W10 to W7", "ACCEPTED", "MATCH", phase = "AWAITING_PULL", holder = "NONE", score = listOf(1, 0))

        val s3 = fixtures.create()
        assertEquals(null, lineups.read(s3.match)!!.points.single().lineup)
        s3.accept(s3.one(PULL, "N11", 1))
        row("S3", "PULL N11 from roster", "ACCEPTED", "MATCH", phase = "AWAITING_PICKUP")

        val beforeUndo = s1.log()
        val undoRequest = UndoEventRequest(UUID.randomUUID(), goal.eventId, beforeUndo.logRevision)
        val undo = assertIs<UndoCommandResult.Recorded>(events.undo(s1.match, undoRequest, LINEUPS))
        assertEquals(UndoCommandOutcome.APPLIED, undo.response.outcome)
        val undoneLog = s1.log()
        assertEquals(undo.response, events.undoOutcome(s1.match, requireNotNull(undoRequest.commandId)))
        assertEquals(undo.response, assertIs<UndoCommandResult.Recorded>(events.undo(s1.match, undoRequest, LINEUPS)).response)
        assertEquals(undoneLog, s1.log())
        rows.add(mapOf("scenario" to "S5", "step" to "undo receipt replay", "receiptStable" to true,
            "backendGameplayRevision" to undoneLog.logRevision))
        assertEquals(beforeUndo.events.dropLast(1), s1.log().events)
        assertEquals(listOf(0, 0), s1.score())
        assertEquals(1L, lineups.read(s1.match)!!.points.single().lineup?.revision)
        row("S5", "UNDO GOAL", "ACCEPTED", "MATCH", phase = "IN_POSSESSION", holder = "LAST_RECEIVER", score = listOf(0, 0))
        if (enabled) assertEquals("CONFIRMED", awaitRow(capture, observed - 1).path("engineLineup").asText())

        val absent = fixtures.create().also { it.reachNext { step -> row("S4 setup", step, "ACCEPTED", "MATCH") } }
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

        for ((request, step) in listOf(
            absent.one(PICKUP, "N10", 7) to "PICKUP N10",
            absent.two(PASS, "N10", "N9", 8) to "PASS N10 to N9",
            absent.two(GOAL, "N9", "N11", 9) to "GOAL N9 to N11",
        )) {
            absent.accept(request)
            row("L1", step, "ACCEPTED", "MATCH")
        }
        assertEquals(listOf(1, 1), absent.score())
        assertEquals(null, lineups.read(absent.match)!!.points.last().lineup)
        absent.confirm(third = true)
        val refreshed = lineups.read(absent.match)!!
        val north = refreshed.points.last().lineup!!.teams.single { it.teamId == absent.teamIds[1] }
        assertEquals(listOf("N11", "N10", "N8").map(absent.actors::getValue).toSet(), north.entries.map { it.actorId }.toSet())
        val stale = assertFailsWith<PointLineupRejectedException> { absent.confirm(third = true, expectedLineup = 0) }
        assertEquals("POINT_LINEUP_CONFLICT", stale.code.name)
        assertEquals(refreshed, lineups.read(absent.match))
        val prior = absent.log()
        val excluded = assertFailsWith<PointLineupRejectedException> { absent.create(absent.one(PULL, "N9", 10)) }
        assertEquals(prior, absent.log())
        row("L1", "PULL excluded N9", "LINEUP_REJECTED", "MATCH", "INELIGIBLE_PLAYER", score = listOf(1, 1))
        val third = absent.one(PULL, "N8", 10)
        absent.accept(third)
        val thirdLog = absent.log()
        assertTrue(assertIs<EventCommandResult.Success>(absent.create(third)).replayed)
        assertEquals(thirdLog, absent.log())
        val thirdReport = row("L1", "PULL N8 confirmed on the third boundary", "ACCEPTED", "MATCH", score = listOf(1, 1))
        thirdReport?.let { assertEquals("CONFIRMED", it.inputLineup) }
        rows.add(mapOf("scenario" to "L1", "step" to "third boundary controls", "north" to listOf("N11", "N10", "N8"),
            "staleLineupReason" to stale.code.name, "excludedPullReason" to excluded.code.name, "replayStable" to true,
            "backendGameplayRevision" to thirdLog.logRevision))

        val confirmed = fixtures.create().also { it.reachNext { step -> row("S4 control setup", step, "ACCEPTED", "MATCH") } }
        confirmed.confirm(next = true)
        confirmed.accept(confirmed.one(PULL, "W5", 6))
        row("S4 control", "PULL W5 with confirmed lineup", "ACCEPTED", "MATCH", phase = "AWAITING_PICKUP")
        if (enabled) assertEquals("CONFIRMED", awaitRow(capture, observed - 1).path("engineLineup").asText())

        val unavailable = fixtures.create().also { it.reachNext { step -> row("S4 unavailable setup", step, "ACCEPTED", "MATCH") } }
        unavailable.confirm(next = true, temporary = true)
        unavailable.accept(unavailable.one(PULL, "W5", 6))
        assertEquals(6, unavailable.log().events.size)
        row("S4 unavailable", "PULL W5 with a temporary lineup entry", "ACCEPTED", "GAP", "LINEUP_UNAVAILABLE")

        val s6 = fixtures.create().also { it.reachPickup { step -> row("S6 setup", step, "ACCEPTED", "MATCH") } }
        val beforeWrongGoal = s6.log()
        val rejectedGoal = assertIs<EventCommandResult.Conflict>(s6.create(s6.two(GOAL, "W10", "W7", 4)))
        assertEquals("EVENT_HOLDER_MISMATCH", rejectedGoal.problem.code.name)
        assertEquals(beforeWrongGoal, s6.log())
        assertEquals(listOf(0, 0), s6.score())
        row("S6", "GOAL W10 to W7 before pass", "WRITE_REJECTED", "MATCH", "HOLDER_MISMATCH",
            phase = "IN_POSSESSION", holder = "LAST_PICKUP", score = listOf(0, 0))
        rows.add(mapOf("scenario" to "S6", "step" to "strict new rejection", "backendReason" to rejectedGoal.problem.code.name,
            "backendScore" to s6.score(), "journalUnchanged" to true, "backendGameplayRevision" to beforeWrongGoal.logRevision))
        s6.accept(s6.two(PASS, "W22", "W10", 5))
        row("S6 downstream", "PASS from the unchanged holder", "ACCEPTED", "MATCH",
            phase = "IN_POSSESSION", holder = "LAST_RECEIVER", score = listOf(0, 0))

        val s7 = fixtures.create().also { it.reachPickup { step -> row("S7 setup", step, "ACCEPTED", "MATCH") } }
        s7.accept(AnnouncementStartRequest(ANNOUNCEMENT_START, SHADOW_START.plusSeconds(4), null, UUID.randomUUID()))
        row("S7", "new ANNOUNCEMENT_START", "ACCEPTED", "DIFFERENCE", "ACTION_NOT_ALLOWED")
        s7.accept(SystemEventRequest(ANNOUNCEMENT_END, SHADOW_START.plusSeconds(5), UUID.randomUUID()))
        row("S7", "new ANNOUNCEMENT_END", "ACCEPTED", "DIFFERENCE", "ACTION_NOT_ALLOWED")
        s7.accept(s7.two(PASS, "W22", "W10", 6))
        assertEquals(6, s7.log().events.size)
        row("S7", "PASS after persisted announcement pair", "ACCEPTED", "MATCH", phase = "IN_POSSESSION")
        s7.accept(s7.two(GOAL, "W10", "W7", 7))
        assertEquals(listOf(1, 0), s7.score())
        row("S7", "GOAL after PASS W22 to W10", "ACCEPTED", "MATCH", score = listOf(1, 0))
        assertEquals(emptyList(), announcements.list(s7.match))
        assertEquals(1, s7.stats().timeStatistics.announcements.getValue(null).count)

        val old = fixtures.create().also { it.reachPickup { step -> row("S7 history setup", step, "ACCEPTED", "MATCH") } }
        old.accept(AnnouncementStartRequest(ANNOUNCEMENT_START, SHADOW_START.plusSeconds(4), null, UUID.randomUUID()))
        row("S7 history setup", "legacy START write", "ACCEPTED", "DIFFERENCE", "ACTION_NOT_ALLOWED")
        old.accept(SystemEventRequest(ANNOUNCEMENT_END, SHADOW_START.plusSeconds(5), UUID.randomUUID()))
        row("S7 history setup", "legacy END write", "ACCEPTED", "DIFFERENCE", "ACTION_NOT_ALLOWED")
        val historicalGoal = UUID.randomUUID()
        transactions.executeWithoutResult {
            eventRepository.insert(EventEntity.fromDomain(historicalGoal, old.match, 6, TwoPlayerEvent(
                old.actors.getValue("W10"), old.actors.getValue("W7"), SHADOW_START.plusSeconds(7), GOAL,
            )))
            jdbc.update("UPDATE matches SET event_log_revision = event_log_revision + 1 WHERE id = ?", old.match)
            matches.recalculateScore(old.match)
        }
        val historical = old.log().events
        assertEquals(listOf(PULL, BRICK, PICKUP, ANNOUNCEMENT_START, ANNOUNCEMENT_END, GOAL), historical.map { it.type })
        assertEquals(historicalGoal, historical.last().id)
        assertEquals(listOf(1, 0), old.score())
        old.accept(old.one(PULL, "W5", 8))
        val replay = row("S7 history", "new PULL after retained old GOAL with no PASS", "ACCEPTED", "DIFFERENCE",
            "HISTORICAL_DISCREPANCY", score = listOf(1, 0))
        assertEquals(historical, old.log().events.dropLast(1))
        replay?.let {
            assertEquals(listOf(1, 0), it.currentScore)
            assertEquals(mapOf(historicalGoal to "HOLDER_MISMATCH"), it.replayDiscrepancies)
            assertEquals(historical.map { event -> event.id }, it.retainedHistoryIds)
            rows.add(mapOf("scenario" to "S7 history", "step" to "confirmed replay evidence",
                "retainedEventIds" to it.retainedHistoryIds, "retainedEventTypes" to historical.map { event -> event.type },
                "discrepancies" to it.replayDiscrepancies, "score" to it.engineScore))
        }

        val other = fixtures.create().also { it.reachPickup { step -> row("unsupported setup", step, "ACCEPTED", "MATCH") } }
        other.accept(TeamEventRequest(TIMEOUT_START, SHADOW_START.plusSeconds(4), other.teamIds.first(), UUID.randomUUID()))
        row("coverage", "unsupported TIMEOUT_START", "ACCEPTED", "GAP", "UNSUPPORTED_EVENT")
        other.accept(TeamEventRequest(TIMEOUT_END, SHADOW_START.plusSeconds(5), other.teamIds.first(), UUID.randomUUID()))
        row("coverage", "TIMEOUT_END after unsupported marker", "ACCEPTED", "GAP", "UNSUPPORTED_PREFIX")
        other.accept(other.two(PASS, "W22", "W10", 6))
        row("coverage", "supported PASS after unsupported marker", "ACCEPTED", "GAP", "UNSUPPORTED_PREFIX")

        val possession = fixtures.create().also { it.reachPickup { step -> row("correction setup", step, "ACCEPTED", "MATCH") } }
        val set = possession.one(POSSESSION_SET, "N10", 6)
        possession.accept(set)
        row("correction", "POSSESSION_SET to N10", "ACCEPTED", "MATCH", holder = "LAST_POSSESSION_SET")
        val undoPossession = UndoEventRequest(UUID.randomUUID(), set.eventId, possession.log().logRevision)
        assertEquals(UndoCommandOutcome.APPLIED,
            assertIs<UndoCommandResult.Recorded>(events.undo(possession.match, undoPossession, LINEUPS)).response.outcome)
        row("correction", "UNDO POSSESSION_SET", "ACCEPTED", "MATCH", holder = "LAST_PICKUP")
        assertFalse(capture.err.contains(s1.match.toString()))
        assertFalse(capture.err.contains(s1.actors.getValue("W22").toString()))
        assertFalse(capture.err.contains("W22"))
        if (enabled) println("match-engine-synthetic-matrix " +
            json.writer().without(SerializationFeature.INDENT_OUTPUT).writeValueAsString(rows))
    }

    @Test
    fun `adapter failure preserves both a committed write and factory rejection`(capture: CapturedOutput) {
        val fixture = fixtures.create()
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
            } else {
                assertNotNull(Class.forName("org.ultistats.engine.MatchEngineKt"))
            }
        }
        evidence.reports.clear()
    }

    @Test
    fun `only committed batches are observed as accepted`(capture: CapturedOutput) {
        val fixture = fixtures.create()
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

    @Test
    fun `new legacy markers inside a batch remain strict until seen in committed history`(capture: CapturedOutput) {
        val fixture = fixtures.create()
        fixture.reachPickup { if (enabled) awaitRow(capture, fixture.log().events.size - 1) }
        val log = fixture.log()
        val legacyPair = listOf(
            AnnouncementStartRequest(ANNOUNCEMENT_START, SHADOW_START.plusSeconds(4), null, UUID.randomUUID()),
            SystemEventRequest(ANNOUNCEMENT_END, SHADOW_START.plusSeconds(5), UUID.randomUUID()),
        )
        val batch = CreateEventBatchRequest(log.lastSequenceNumber, log.logRevision, legacyPair)
        assertIs<EventBatchResult.Success>(events.appendBatch(fixture.match, batch, LINEUPS))
        fixture.accept(fixture.two(PASS, "W22", "W10", 6))
        assertEquals(listOf(PULL, BRICK, PICKUP, ANNOUNCEMENT_START, ANNOUNCEMENT_END, PASS), fixture.log().events.map { it.type })
        if (enabled) {
            val first = awaitRow(capture, 3)
            val downstream = awaitRow(capture, 4)
            val committed = awaitRow(capture, 5)
            assertEquals("ACTION_NOT_ALLOWED", first.path("reason").asText())
            assertEquals("VALIDATED_BATCH", downstream.path("prefixOrigin").asText())
            assertEquals("STAGED_PREFIX_REJECTED", downstream.path("reason").asText())
            assertEquals("GAP", downstream.path("outcome").asText())
            assertEquals("COMMITTED", committed.path("prefixOrigin").asText())
            assertEquals("MATCH", committed.path("outcome").asText())
            val rows = listOf(first, downstream, committed).map { mapOf("scenario" to "legacy batch", "comparison" to it) }
            println("match-engine-synthetic-matrix " +
                json.writer().without(SerializationFeature.INDENT_OUTPUT).writeValueAsString(rows))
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
