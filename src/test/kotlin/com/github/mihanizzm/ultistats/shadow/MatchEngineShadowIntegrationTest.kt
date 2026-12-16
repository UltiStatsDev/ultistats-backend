package com.github.mihanizzm.ultistats.shadow

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.databind.node.BooleanNode
import com.github.mihanizzm.ultistats.controller.POINT_LINEUPS_HEADER
import com.github.mihanizzm.ultistats.dto.request.ConfirmPointLineupPlayer
import com.github.mihanizzm.ultistats.dto.request.ConfirmPointLineupRequest
import com.github.mihanizzm.ultistats.dto.request.ConfirmPointLineupTeam
import com.github.mihanizzm.ultistats.dto.request.ConfirmPointLineupTemporary
import com.github.mihanizzm.ultistats.dto.request.AnnouncementStartRequest
import com.github.mihanizzm.ultistats.dto.request.CreateEventBatchRequest
import com.github.mihanizzm.ultistats.dto.request.CreateEventRequest
import com.github.mihanizzm.ultistats.dto.request.IdentifyPointLineupSlotRequest
import com.github.mihanizzm.ultistats.dto.request.OnePlayerEventRequest
import com.github.mihanizzm.ultistats.dto.request.PointStarterCorrectionRequest
import com.github.mihanizzm.ultistats.dto.request.SystemEventRequest
import com.github.mihanizzm.ultistats.dto.request.TeamEventRequest
import com.github.mihanizzm.ultistats.dto.request.TwoPlayerEventRequest
import com.github.mihanizzm.ultistats.dto.request.UndoEventRequest
import com.github.mihanizzm.ultistats.dto.response.OnePlayerEventResponse
import com.github.mihanizzm.ultistats.dto.response.AnnouncementStartResponse
import com.github.mihanizzm.ultistats.dto.response.SystemEventResponse
import com.github.mihanizzm.ultistats.dto.response.UndoCommandOutcome
import com.github.mihanizzm.ultistats.dto.response.TwoPlayerEventResponse
import com.github.mihanizzm.ultistats.fixture.LegacyDomainHttpSecurity
import com.github.mihanizzm.ultistats.model.EventEntity
import com.github.mihanizzm.ultistats.model.MatchParticipantKind
import com.github.mihanizzm.ultistats.model.PointLineupTemporary
import com.github.mihanizzm.ultistats.model.events.actorId
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataEventBatchReceiptRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataEventRepository
import com.github.mihanizzm.ultistats.service.MatchAnnouncementService
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.EventType.*
import com.github.mihanizzm.ultistats.model.events.OnePlayerEvent
import com.github.mihanizzm.ultistats.model.events.PointStatus
import com.github.mihanizzm.ultistats.model.events.TeamEvent
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import com.github.mihanizzm.ultistats.service.EventService
import com.github.mihanizzm.ultistats.service.MatchService
import com.github.mihanizzm.ultistats.service.PointLineupClient
import com.github.mihanizzm.ultistats.service.PointLineupClient.INCOMING_RESERVES
import com.github.mihanizzm.ultistats.service.PointLineupClient.LINEUPS
import com.github.mihanizzm.ultistats.service.PointLineupClient.SUBSTITUTIONS
import com.github.mihanizzm.ultistats.service.PointLineupService
import com.github.mihanizzm.ultistats.service.PointLineupRejectedException
import com.github.mihanizzm.ultistats.service.result.EventBatchResult
import com.github.mihanizzm.ultistats.service.result.EventCommandResult
import com.github.mihanizzm.ultistats.service.result.MatchCommandResult
import com.github.mihanizzm.ultistats.service.result.UndoCommandResult
import com.github.mihanizzm.ultistats.transfer.MatchTransferService
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest(properties = [
    "ultistats.point-lineups.write-enabled=true",
    "ultistats.point-substitutions.write-enabled=true",
    "ultistats.point-incoming-reserves.write-enabled=true",
    "ultistats.announcements.write-enabled=true",
    "ultistats.possession-change.write-enabled=true",
    "spring.datasource.url=jdbc:h2:mem:match-engine-shadow;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
])
@AutoConfigureMockMvc
@Import(ShadowTestEvidence::class, ShadowFixtures::class, LegacyDomainHttpSecurity::class)
@ActiveProfiles("point-lineup-h2")
@ExtendWith(OutputCaptureExtension::class)
class MatchEngineShadowIntegrationTest {
    @Autowired private lateinit var fixtures: ShadowFixtures
    @Autowired private lateinit var matches: MatchService
    @Autowired private lateinit var announcements: MatchAnnouncementService
    @Autowired private lateinit var eventRepository: SpringDataEventRepository
    @Autowired private lateinit var batchReceipts: SpringDataEventBatchReceiptRepository
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var events: EventService
    @Autowired private lateinit var lineups: PointLineupService
    @Autowired private lateinit var json: ObjectMapper
    @Autowired private lateinit var evidence: ShadowTestEvidence
    @Autowired private lateinit var transactions: TransactionTemplate
    @Autowired private lateinit var transfer: MatchTransferService
    @Autowired private lateinit var mvc: MockMvc
    private val enabled = System.getenv("ULTISTATS_MATCH_ENGINE_SHADOW_ENABLED") == "true"

    @Test
    fun `synthetic match decisions are identical with observation on or off`(capture: CapturedOutput) {
        if (enabled) {
            val location = Class.forName("org.ultistats.engine.MatchEngineKt").protectionDomain.codeSource.location.toURI()
            val sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(Path.of(location))))
            assertEquals("857051f246f4f8ffd9f099fc33519a8636d890f8742a1349bca6f54b859a5443", sha256)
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
            assertFalse(result.has("currentReplayDiscrepancies"))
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
        row("P1", "PULL W5 with a temporary lineup entry", "ACCEPTED", "MATCH")

        val s6 = fixtures.create().also { it.reachPickup { step -> row("S6 setup", step, "ACCEPTED", "MATCH") } }
        val beforeWrongGoal = s6.log()
        val wrongGoal = s6.two(GOAL, "W10", "W7", 4)
        val problem = json.readTree(mvc.perform(post("/api/v1/matches/${s6.match}/events")
            .header(POINT_LINEUPS_HEADER, "4").contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsBytes(wrongGoal)))
            .andExpect(status().isConflict).andReturn().response.contentAsString)
        assertEquals("EVENT_HOLDER_MISMATCH", problem.path("code").asText())
        assertNull(lineups.read(s6.match)?.points?.single()?.closingEventId)
        assertEquals(beforeWrongGoal, s6.log())
        assertEquals(listOf(0, 0), s6.score())
        row("S6", "GOAL W10 to W7 before pass", "WRITE_REJECTED", "MATCH", "HOLDER_MISMATCH",
            phase = "IN_POSSESSION", holder = "LAST_PICKUP", score = listOf(0, 0))
        rows.add(mapOf("scenario" to "S6", "step" to "strict new rejection", "backendReason" to problem.path("code").asText(),
            "backendScore" to s6.score(), "journalUnchanged" to true, "backendGameplayRevision" to beforeWrongGoal.logRevision))
        s6.accept(s6.two(PASS, "W22", "W10", 5))
        row("S6 downstream", "PASS from the unchanged holder", "ACCEPTED", "MATCH",
            phase = "IN_POSSESSION", holder = "LAST_RECEIVER", score = listOf(0, 0))

        val s7 = fixtures.create().also { it.reachPickup { step -> row("S7 setup", step, "ACCEPTED", "MATCH") } }
        s7.accept(AnnouncementStartRequest(ANNOUNCEMENT_START, SHADOW_START.plusSeconds(4), null, UUID.randomUUID()))
        row("S7", "new ANNOUNCEMENT_START", "ACCEPTED", "MATCH", phase = "ANNOUNCEMENT")
        s7.accept(SystemEventRequest(ANNOUNCEMENT_END, SHADOW_START.plusSeconds(5), UUID.randomUUID()))
        row("S7", "new ANNOUNCEMENT_END", "ACCEPTED", "MATCH", phase = "IN_POSSESSION")
        s7.accept(s7.two(PASS, "W22", "W10", 6))
        assertEquals(6, s7.log().events.size)
        row("S7", "PASS after persisted announcement pair", "ACCEPTED", "MATCH", phase = "IN_POSSESSION")
        s7.accept(s7.two(GOAL, "W10", "W7", 7))
        assertEquals(listOf(1, 0), s7.score())
        row("S7", "GOAL after PASS W22 to W10", "ACCEPTED", "MATCH", score = listOf(1, 0))?.let {
            assertTrue(it.replayDiscrepancies.isEmpty())
            assertTrue(it.currentReplayDiscrepancies.isEmpty())
        }
        assertEquals(emptyList(), announcements.list(s7.match))
        assertEquals(1, s7.stats().timeStatistics.announcements.getValue(null).count)

        for (markers in listOf(false, true)) {
            val label = if (markers) "H3" else "H2"
            val old = fixtures.create().also { it.reachPickup { step -> row(label, step, "ACCEPTED", "MATCH") } }
            if (markers) {
                val start = AnnouncementStartRequest(ANNOUNCEMENT_START, SHADOW_START.plusSeconds(4), null, UUID.randomUUID())
                old.accept(start)
                row(label, "legacy START write", "ACCEPTED", "MATCH", phase = "ANNOUNCEMENT")
                old.accept(SystemEventRequest(ANNOUNCEMENT_END, SHADOW_START.plusSeconds(5), UUID.randomUUID()))
                row(label, "legacy END write", "ACCEPTED", "MATCH", phase = "IN_POSSESSION")
                assertEquals(1, old.stats().timeStatistics.announcements.getValue(null).count)
            }
            val beforeGoal = old.log()
            val historicalGoal = UUID.randomUUID()
            val holder = old.actors.getValue("W22")
            val author = old.actors.getValue("W10")
            val scorer = old.actors.getValue("W7")
            // Seed an existing historical row directly in the isolated H2 journal.
            transactions.executeWithoutResult {
                eventRepository.insert(EventEntity.fromDomain(historicalGoal, old.match, beforeGoal.lastSequenceNumber + 1,
                    TwoPlayerEvent(author, scorer, SHADOW_START.plusSeconds(7), GOAL)))
                jdbc.update("UPDATE matches SET event_log_revision = event_log_revision + 1 WHERE id = ?", old.match)
                matches.recalculateScore(old.match)
            }
            val historical = old.log().events
            assertEquals(beforeGoal.events, historical.dropLast(1))
            val storedGoal = assertIs<TwoPlayerEventResponse>(historical.last())
            assertEquals(historicalGoal, storedGoal.id)
            assertEquals(GOAL, storedGoal.type)
            assertEquals(author, storedGoal.fromParticipantId)
            assertEquals(scorer, storedGoal.toParticipantId)
            assertFalse(historical.any { it.type == PASS })
            assertEquals(listOf(1, 0), old.score())
            val stats = old.stats()
            assertEquals(1, stats.playerStatistics.single { it.participantId == author }.attack.assists)
            assertEquals(1, stats.playerStatistics.single { it.participantId == scorer }.attack.goals)
            assertEquals(0, stats.playerStatistics.single { it.participantId == holder }.attack.assists)
            assertTrue(stats.ordinaryPassAttemptsByParticipantId.values.all { it == 0L })
            val points = assertNotNull(lineups.read(old.match)).points
            assertEquals(historicalGoal, points.first().closingEventId)
            assertEquals(listOf(PointStatus.COMPLETED, PointStatus.NEXT), points.map { it.status })

            val expected = listOf(ShadowHistoryDiscrepancy(historicalGoal, "HOLDER_MISMATCH", holder, author))
            fun assertWarning(report: ShadowReport?) {
                report?.let {
                    assertEquals(true, it.historyEqual)
                    assertEquals(expected, it.currentReplayDiscrepancies)
                    assertEquals(expected, it.replayDiscrepancies)
                    assertEquals(historical.map { event -> event.id }, it.retainedHistoryIds)
                }
            }

            val nextPull = old.accept(old.one(PULL, "W5", 8))
            val replay = row(label, "new PULL after retained old GOAL with no PASS", "ACCEPTED", "MATCH",
                phase = "AWAITING_PICKUP", score = listOf(1, 0))
            assertEquals(historical, old.log().events.dropLast(1))
            assertWarning(replay)
            if (replay != null) {
                rows.add(mapOf("scenario" to label, "step" to "confirmed replay evidence",
                    "retainedEventIds" to replay.retainedHistoryIds, "retainedEventTypes" to historical.map { it.type },
                    "backendWarnings" to replay.currentReplayDiscrepancies, "engineWarnings" to replay.replayDiscrepancies))
            }
            fun undo(id: UUID) {
                val request = UndoEventRequest(UUID.randomUUID(), id, old.log().logRevision)
                val result = assertIs<UndoCommandResult.Recorded>(events.undo(old.match, request, LINEUPS))
                assertEquals(UndoCommandOutcome.APPLIED, result.response.outcome)
            }
            undo(nextPull.id)
            assertWarning(row(label, "Undo of next PULL", "ACCEPTED", "MATCH",
                phase = "AWAITING_PULL", score = listOf(1, 0)))
            assertEquals(historical, old.log().events)
            assertEquals(points, assertNotNull(lineups.read(old.match)).points)
            undo(historicalGoal)
            row(label, "Undo of historical GOAL", "ACCEPTED", "MATCH", phase = "IN_POSSESSION", score = listOf(0, 0))?.let {
                assertEquals(true, it.historyEqual)
                assertTrue(it.currentReplayDiscrepancies.isEmpty())
                assertTrue(it.replayDiscrepancies.isEmpty())
                assertTrue(it.retainedHistoryIds.isEmpty())
            }
            assertEquals(beforeGoal.events, old.log().events)
            assertEquals(listOf(0, 0), old.score())
            assertNull(lineups.read(old.match)?.points?.single()?.closingEventId)
            val bad = assertIs<EventCommandResult.Conflict>(old.create(old.two(PASS, "W10", "W7", 9)))
            assertEquals("EVENT_HOLDER_MISMATCH", bad.problem.code.name)
            row(label, "PASS from prior GOAL author", "WRITE_REJECTED", "MATCH", "HOLDER_MISMATCH")
            old.accept(old.two(PASS, "W22", "W10", 9))
            row(label, "PASS from restored holder", "ACCEPTED", "MATCH", holder = "LAST_RECEIVER", score = listOf(0, 0))
        }

        val other = fixtures.create().also { it.reachPickup { step -> row("unsupported setup", step, "ACCEPTED", "MATCH") } }
        other.accept(TeamEventRequest(TIMEOUT_START, SHADOW_START.plusSeconds(4), other.teamIds.first(), UUID.randomUUID()))
        row("coverage", "TIMEOUT_START", "ACCEPTED", "MATCH", phase = "TIMEOUT")
        other.accept(TeamEventRequest(TIMEOUT_END, SHADOW_START.plusSeconds(5), other.teamIds.first(), UUID.randomUUID()))
        row("coverage", "TIMEOUT_END after committed START", "ACCEPTED", "MATCH", phase = "IN_POSSESSION")
        other.accept(other.two(PASS, "W22", "W10", 6))
        row("coverage", "PASS after committed timeout", "ACCEPTED", "MATCH")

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
    fun `legacy batch validates staged markers and the next request replays the committed pair`(capture: CapturedOutput) {
        val game = ObservedGame("C1", capture, LINEUPS)
        val f = game.fixture
        f.reachPickup { step -> game.row(step.substringBefore(' ')) }
        val base = f.log()
        val at = SHADOW_START.plusSeconds(4).plusNanos(123_456_789)
        val start = AnnouncementStartRequest(ANNOUNCEMENT_START, at, null, UUID.randomUUID())
        val end = SystemEventRequest(ANNOUNCEMENT_END, at.plusNanos(1), UUID.randomUUID())
        val pass = f.two(PASS, "W22", "W10", 6)
        val invalid = CreateEventBatchRequest(base.lastSequenceNumber, base.logRevision, listOf(start, pass, end))
        val failed = assertIs<EventBatchResult.Rejected>(events.appendBatch(f.match, invalid, LINEUPS))
        assertEquals("EVENT_SEQUENCE_VIOLATION", failed.problem.code.name)
        assertEquals(pass.eventId, failed.eventId)
        assertEquals(1, failed.eventIndex)
        assertEquals(base.lastSequenceNumber, failed.lastSequenceNumber)
        assertEquals(base.logRevision, failed.logRevision)
        assertEquals(base, f.log())
        fun receipt() = batchReceipts.findByMatchIdAndBaseSequenceNumberAndBaseLogRevision(
            f.match, base.lastSequenceNumber, base.logRevision,
        )
        assertNull(receipt())
        game.row("PASS", current = "WRITE_REJECTED", reason = "ACTION_NOT_ALLOWED",
            phase = "ANNOUNCEMENT", origin = "VALIDATED_BATCH", announcementResume = "IN_POSSESSION")

        val valid = invalid.copy(events = listOf(start, end, pass))
        val result = assertIs<EventBatchResult.Success>(events.appendBatch(f.match, valid, LINEUPS))
        assertEquals(base.logRevision + 1, result.response.logRevision)
        val stored = result.response.events
        assertEquals(listOf(start.eventId, end.eventId, pass.eventId), stored.map { it.id })
        assertEquals((4..6).toList(), stored.map { it.sequenceNumber })
        val rawStart = assertIs<AnnouncementStartResponse>(stored[0])
        val rawEnd = assertIs<SystemEventResponse>(stored[1])
        assertEquals(at, rawStart.occurredAt)
        assertEquals(end.occurredAt, rawEnd.occurredAt)
        val startJson = json.valueToTree<JsonNode>(rawStart)
        assertTrue(startJson.path("teamId").isNull)
        assertFalse(json.valueToTree<JsonNode>(rawEnd).has("teamId"))
        assertEquals(base.events + stored, f.log().events)
        val firstReceipt = assertNotNull(receipt())
        val committed = f.log()
        assertEquals(result.copy(replayed = true), events.appendBatch(f.match, valid, LINEUPS))
        assertEquals(firstReceipt.id, receipt()?.id)
        assertEquals(committed, f.log())
        game.row("ANNOUNCEMENT_START", phase = "ANNOUNCEMENT", origin = "COMMITTED", announcementResume = "IN_POSSESSION")
        game.row("ANNOUNCEMENT_END", phase = "IN_POSSESSION", origin = "VALIDATED_BATCH")
        game.row("PASS", phase = "IN_POSSESSION", origin = "VALIDATED_BATCH")

        f.accept(f.two(PASS, "W10", "W22", 7))
        game.row("PASS", phase = "IN_POSSESSION", origin = "COMMITTED")
        val expected = listOf(
            ShadowAnnouncementMarker(rawStart.id, ANNOUNCEMENT_START, null, rawStart.occurredAt),
            ShadowAnnouncementMarker(rawEnd.id, ANNOUNCEMENT_END, null, rawEnd.occurredAt),
        )
        val reports = evidence.reports.toList()
        if (enabled) {
            assertEquals(8, reports.size)
            val (denied, opened, closed) = reports.drop(3)
            for (report in listOf(denied, opened)) {
                assertEquals(expected.take(1), report.currentAnnouncementJournal)
                assertEquals(expected.take(1), report.engineAnnouncementJournal)
            }
            for (report in listOf(closed, reports[6], reports[7])) {
                assertEquals(expected, report.currentAnnouncementJournal)
                assertEquals(expected, report.engineAnnouncementJournal)
            }
        }
        game.assertQuiet(legacy = mapOf(
            "failedBatch" to failed,
            "receiptReplayed" to true,
            "backendRaw" to listOf(rawStart, rawEnd),
            "engineRaw" to reports.lastOrNull()?.engineAnnouncementJournal,
        ))
    }

    @Test
    fun `legacy marker validation preserves Backend timestamp authority`(capture: CapturedOutput) {
        val game = ObservedGame("C2", capture, LINEUPS)
        val f = game.fixture
        f.confirm()
        val at = SHADOW_START.plusSeconds(4).plusNanos(987_654_321)
        val start = AnnouncementStartRequest(ANNOUNCEMENT_START, at, f.teamIds.last(), UUID.randomUUID())
        val end = SystemEventRequest(ANNOUNCEMENT_END, at, UUID.randomUUID())
        val backend = mutableListOf<Map<String, Any?>>()
        fun denied(request: CreateEventRequest, code: String, reason: String, phase: String,
                   outcome: String = "MATCH", resume: String? = null) {
            val before = f.log()
            val result = assertIs<EventCommandResult.Conflict>(f.create(request))
            assertEquals(code, result.problem.code.name)
            assertEquals(before, f.log())
            backend.add(mapOf("request" to request, "backendReason" to code))
            game.row(request.type.name, outcome, reason, "WRITE_REJECTED", phase, announcementResume = resume)
        }
        denied(start, "EVENT_SEQUENCE_VIOLATION", "ACTION_NOT_ALLOWED", "AWAITING_PULL")
        denied(end, "EVENT_SEQUENCE_VIOLATION", "UNKNOWN_ANNOUNCEMENT", "AWAITING_PULL")
        game.accept(f.one(PULL, "N11", 1), "AWAITING_PICKUP")
        val freeDiscAt = SHADOW_START.plusSeconds(1).plusNanos(321)
        game.accept(start.copy(eventId = UUID.randomUUID(), occurredAt = freeDiscAt),
            "ANNOUNCEMENT", announcementResume = "AWAITING_PICKUP")
        game.accept(end.copy(eventId = UUID.randomUUID(), occurredAt = freeDiscAt), "AWAITING_PICKUP")
        game.accept(f.one(BRICK, "N11", 2), "AWAITING_PICKUP")
        val pickup = f.one(PICKUP, "W22", 3)
        game.accept(pickup, "IN_POSSESSION")

        val foreign = start.copy(teamId = UUID.randomUUID())
        val beforeForeign = f.log()
        val badRequest = assertIs<EventCommandResult.BadRequest>(f.create(foreign))
        assertEquals("INVALID_REQUEST", badRequest.problem.code.name)
        assertEquals(beforeForeign, f.log())
        backend.add(mapOf("request" to foreign, "backendReason" to badRequest.problem.code.name))
        game.row("ANNOUNCEMENT_START", reason = "INVALID_ANNOUNCEMENT_TEAM", current = "FACTORY_REJECTED")
        denied(start.copy(occurredAt = SHADOW_START.minusNanos(1)), "EVENT_BEFORE_START",
            "ANNOUNCEMENT_BEFORE_MATCH_START", "IN_POSSESSION")
        denied(start.copy(occurredAt = pickup.occurredAt.minusNanos(1)), "EVENT_OUT_OF_ORDER",
            "EVENT_OUT_OF_ORDER", "IN_POSSESSION")

        val opened = game.accept(start, "ANNOUNCEMENT", announcementResume = "IN_POSSESSION")
        val openLog = f.log()
        assertEquals(opened, assertIs<EventCommandResult.Success>(f.create(start)).event)
        val conflictingId = assertIs<EventCommandResult.Conflict>(f.create(start.copy(teamId = null)))
        assertEquals("EVENT_IDEMPOTENCY_CONFLICT", conflictingId.problem.code.name)
        assertEquals(openLog, f.log())
        denied(start.copy(eventId = UUID.randomUUID()), "EVENT_SEQUENCE_VIOLATION",
            "ANNOUNCEMENT_ALREADY_OPEN", "ANNOUNCEMENT", resume = "IN_POSSESSION")
        denied(end.copy(occurredAt = at.minusNanos(1)), "EVENT_OUT_OF_ORDER",
            "ANNOUNCEMENT_END_BEFORE_START", "ANNOUNCEMENT", resume = "IN_POSSESSION")
        val closed = game.accept(end, "IN_POSSESSION")
        assertEquals(listOf(at, at), f.log().events.takeLast(2).map { it.occurredAt })
        assertEquals(closed, assertIs<EventCommandResult.Success>(f.create(end)).event)
        val repeated = CreateEventBatchRequest(f.log().lastSequenceNumber, f.log().logRevision, listOf(start, start))
        val rejected = assertIs<EventBatchResult.Rejected>(events.appendBatch(f.match, repeated, LINEUPS))
        assertEquals("INVALID_REQUEST", rejected.problem.code.name)
        assertEquals(1, rejected.eventIndex)
        game.assertQuiet(legacy = mapOf("backendRejections" to backend, "equalTimes" to listOf(opened, closed),
            "duplicateId" to rejected.problem.code.name, "occupiedId" to conflictingId.problem.code.name,
            "engineRaw" to evidence.reports.lastOrNull()?.engineAnnouncementJournal))
    }

    @Test
    fun `HTTP START compares staged game time to the nanosecond`(capture: CapturedOutput) {
        var index = 0
        for (offset in -1L..1L) {
            val f = fixtures.create()
            f.reachPickup { if (enabled) assertEquals("MATCH", awaitRow(capture, index++).path("outcome").asText()) }
            val base = f.log()
            val pass = f.two(PASS, "W22", "W10", 4)
                .copy(occurredAt = SHADOW_START.plusSeconds(4).plusNanos(987_654_321))
            val marker = AnnouncementStartRequest(
                ANNOUNCEMENT_START, pass.occurredAt.plusNanos(offset), null, UUID.randomUUID(),
            )
            val path = "/api/v2/matches/${f.match}/events/batch"
            val body = CreateEventBatchRequest(base.lastSequenceNumber, base.logRevision, listOf(pass, marker))
            val write = mvc.perform(post(path).header(POINT_LINEUPS_HEADER, "2").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)))
            fun receipt() = batchReceipts.findByMatchIdAndBaseSequenceNumberAndBaseLogRevision(
                f.match, base.lastSequenceNumber, base.logRevision,
            )
            if (offset < 0) {
                val rejected = json.readTree(write.andExpect(status().isConflict).andReturn().response.contentAsString)
                assertEquals("EVENT_OUT_OF_ORDER", rejected.path("code").asText())
                assertEquals(1, rejected.path("eventIndex").asInt())
                assertEquals(marker.eventId.toString(), rejected.path("eventId").asText())
                assertEquals(base, f.log())
                assertNull(receipt())
            } else {
                write.andExpect(status().isCreated)
                val log = f.log().events
                assertEquals(base.events, log.dropLast(2))
                val pair = log.takeLast(2)
                assertEquals(listOf(pass.eventId, marker.eventId), pair.map { it.id })
                assertEquals(listOf(base.lastSequenceNumber + 1, base.lastSequenceNumber + 2), pair.map { it.sequenceNumber })
                assertEquals(listOf(pass.occurredAt, marker.occurredAt), pair.map { it.occurredAt })
                assertNotNull(receipt())
                if (enabled) assertEquals("PASS", awaitRow(capture, index++).path("action").asText())
            }
            if (enabled) {
                val observed = awaitRow(capture, index++)
                assertEquals("ANNOUNCEMENT_START", observed.path("action").asText())
                assertEquals("VALIDATED_BATCH", observed.path("prefixOrigin").asText())
                assertEquals("MATCH", observed.path("outcome").asText(), observed.toString())
                assertEquals(if (offset < 0) "REJECTED" else "ACCEPTED", observed.path("engine").asText())
                if (offset < 0) assertEquals("EVENT_OUT_OF_ORDER", observed.path("reason").asText())
                assertTrue(observed.path("compared").any { it.asText() == "latest_occurred_at" })
                assertTrue(observed.path("compared").any { it.asText() == "event_times_complete" })
                assertFalse(uuidPattern.containsMatchIn(observed.toString()))
                assertFalse(observed.toString().contains(pass.occurredAt.toString()))
            }
        }
        assertEquals(index, diagnostics(capture).size)
        evidence.reports.clear()
    }

    @Test
    fun `START uses the surviving time after Undo independently of a later standalone interval`(capture: CapturedOutput) {
        val game = ObservedGame("C2 surviving START chronology", capture)
        val f = game.fixture
        f.reachPickup { step -> game.row(step.substringBefore(' ')) }
        val pickup = f.log().events.last()
        val floor = pickup.occurredAt
        transactions.executeWithoutResult {
            assertEquals(1, jdbc.update("UPDATE events SET original_occurred_at = NULL WHERE id = ?", pickup.id))
        }
        assertEquals(pickup, f.log().events.last())
        val future = f.two(PASS, "W22", "W10", 7).copy(occurredAt = floor.plusSeconds(4).plusNanos(987_654_321))
        fun marker(at: Instant) = AnnouncementStartRequest(ANNOUNCEMENT_START, at, null, UUID.randomUUID())
        game.accept(future, "IN_POSSESSION")
        game.conflict(marker(floor), "EVENT_OUT_OF_ORDER", "EVENT_OUT_OF_ORDER")
        game.undo(future, "IN_POSSESSION")
        if (enabled) {
            val undo = diagnostics(capture).map { json.readTree(it.substringAfter(' ')) }
                .single { it.path("action").asText() == "UNDO" }
            assertTrue(undo.path("compared").any { it.asText() == "latest_occurred_at" })
            assertTrue(undo.path("compared").any { it.asText() == "event_times_complete" })
        }
        assertEquals(floor, f.log().events.last().occurredAt)
        game.conflict(marker(floor.minusNanos(1)), "EVENT_OUT_OF_ORDER", "EVENT_OUT_OF_ORDER")

        val standalone = UUID.randomUUID()
        assertIs<MatchCommandResult.Success<*>>(announcements.start(f.match, standalone, null, floor.plusSeconds(100)))
        game.accept(marker(floor), "ANNOUNCEMENT", announcementResume = "IN_POSSESSION")
        game.accept(SystemEventRequest(ANNOUNCEMENT_END, floor, UUID.randomUUID()), "IN_POSSESSION")
        game.accept(marker(floor.plusNanos(1)), "ANNOUNCEMENT", announcementResume = "IN_POSSESSION")
        assertEquals(listOf(floor, floor, floor.plusNanos(1)), f.log().events.takeLast(3).map { it.occurredAt })
        game.assertQuiet()
    }

    @Test
    fun `HTTP retained END before its START resumes play and Undo restores the original pause`(capture: CapturedOutput) {
        val game = ObservedGame("C4 retained reverse END", capture)
        val f = game.fixture
        f.reachPickup { game.row(it.substringBefore(' ')) }
        val startAt = SHADOW_START.plusSeconds(5).plusNanos(123_456_789)
        val endAt = startAt.minusSeconds(2).minusNanos(1)
        val start = AnnouncementStartRequest(ANNOUNCEMENT_START, startAt, f.teamIds.first(), UUID.randomUUID())
        val end = SystemEventRequest(ANNOUNCEMENT_END, endAt, UUID.randomUUID())
        val v1 = "/api/v1/matches/${f.match}/events"
        val v2 = "/api/v2/matches/${f.match}/events"
        writeEventHttp(v1, start, 201)
        game.row("ANNOUNCEMENT_START", phase = "ANNOUNCEMENT")
        val problem = writeEventHttp(v1, end, 409)
        assertEquals("EVENT_OUT_OF_ORDER", problem.path("code").asText())
        game.row("ANNOUNCEMENT_END", reason = "ANNOUNCEMENT_END_BEFORE_START", current = "WRITE_REJECTED")
        writeEventHttp(v1, end.copy(occurredAt = startAt), 201)
        game.row("ANNOUNCEMENT_END", phase = "IN_POSSESSION")
        seedAcceptedEndTime(end)

        val journal = readEventHttp(v2)
        val pair = journal.path("events").toList().takeLast(2)
        assertEquals(listOf(start.eventId, end.eventId).map { it.toString() }, pair.map { it.path("id").asText() })
        assertEquals(listOf(4, 5), pair.map { it.path("sequenceNumber").asInt() })
        assertEquals(listOf(startAt, endAt).map(Instant::toString), pair.map { it.path("occurredAt").asText() })
        val expected = ShadowLegacyAnnouncementOrder(requireNotNull(end.eventId), requireNotNull(start.eventId),
            "ANNOUNCEMENT_END_BEFORE_START", startAt, endAt)
        fun checkWarning(holder: String): ShadowReport? {
            if (!enabled) return null
            return evidence.reports.last().also {
                assertEquals(listOf(expected), it.currentReplayDiscrepancies)
                assertEquals(listOf(expected), it.replayDiscrepancies)
                assertEquals(true, it.historyEqual)
                assertEquals(f.actors.getValue(holder), it.currentHolderId)
                assertEquals(it.currentHolderId, it.engineHolderId)
                assertEquals(true, it.scoreEqual)
                assertEquals("CONFIRMED", it.engineLineup)
                assertEquals(it.currentAnnouncementJournal, it.engineAnnouncementJournal)
            }
        }

        val between = start.copy(eventId = UUID.randomUUID(), occurredAt = startAt.minusNanos(1))
        assertEquals("EVENT_OUT_OF_ORDER", writeEventHttp(v1, between, 409).path("code").asText())
        game.row("ANNOUNCEMENT_START", reason = "EVENT_OUT_OF_ORDER", current = "WRITE_REJECTED", phase = "IN_POSSESSION")
        val warning = checkWarning("W22")
        assertEquals(journal, readEventHttp(v2))

        fun undo(eventId: UUID?): JsonNode {
            val command = UndoEventRequest(UUID.randomUUID(), eventId, readEventHttp(v2).path("logRevision").asLong())
            return writeEventHttp("$v2/undo", command, 200).also {
                assertEquals("APPLIED", it.path("outcome").asText())
                assertEquals(it, writeEventHttp("$v2/undo", command, 200))
            }
        }
        val pass = f.two(PASS, "W22", "W10", 5).copy(occurredAt = startAt)
        writeEventHttp(v1, pass, 201)
        game.row("PASS", phase = "IN_POSSESSION")
        checkWarning("W10")
        undo(pass.eventId)
        game.row("UNDO", phase = "IN_POSSESSION")
        checkWarning("W22")

        for (time in listOf(startAt, startAt.plusNanos(1))) {
            val next = start.copy(eventId = UUID.randomUUID(), occurredAt = time)
            writeEventHttp(v1, next, 201)
            game.row("ANNOUNCEMENT_START", phase = "ANNOUNCEMENT")
            checkWarning("W22")
            undo(next.eventId)
            game.row("UNDO", phase = "IN_POSSESSION")
            checkWarning("W22")
        }
        assertEquals(journal.path("events"), readEventHttp(v2).path("events"))
        val stale = UndoEventRequest(UUID.randomUUID(), end.eventId, journal.path("logRevision").asLong())
        val rejected = writeEventHttp("$v2/undo", stale, 409)
        assertEquals("EVENT_LOG_STALE", rejected.path("code").asText())
        val receipt = undo(end.eventId)
        assertEquals(rejected, writeEventHttp("$v2/undo", stale, 409))
        assertEquals(rejected.path("commandResult"), readEventHttp("$v2/undo/${stale.commandId}"))
        game.row("UNDO", phase = "ANNOUNCEMENT", announcementResume = "IN_POSSESSION")
        val afterUndo = readEventHttp(v2)
        assertEquals(journal.path("events").toList().dropLast(1), afterUndo.path("events").toList())
        if (enabled) {
            val comparison = evidence.reports.last()
            assertTrue(comparison.replayDiscrepancies.isEmpty())
            assertTrue(comparison.currentReplayDiscrepancies.isEmpty())
            assertEquals(f.actors.getValue("W22"), comparison.engineHolderId)
            assertEquals(startAt, comparison.engineAnnouncementJournal.last().at)
        }
        writeEventHttp(v1, end.copy(occurredAt = startAt, eventId = UUID.randomUUID()), 201)
        game.row("ANNOUNCEMENT_END", phase = "IN_POSSESSION")
        game.assertQuiet(legacy = mapOf("historicalPair" to pair, "backendWarning" to warning?.currentReplayDiscrepancies,
            "engineWarning" to warning?.replayDiscrepancies, "undoReceipt" to receipt, "staleUndoReceipt" to rejected))
    }

    @Test
    fun `HTTP PASS uses the active maximum and keeps a stored earlier PASS playable`(capture: CapturedOutput) {
        val game = ObservedGame("PASS chronology after retained reverse END", capture)
        val f = game.fixture
        f.reachPickup { game.row(it.substringBefore(' ')) }
        val maximum = SHADOW_START.plusSeconds(5).plusNanos(123_456_789)
        val start = AnnouncementStartRequest(ANNOUNCEMENT_START, maximum, null, UUID.randomUUID())
        val end = SystemEventRequest(ANNOUNCEMENT_END, maximum.minusSeconds(2), UUID.randomUUID())
        val v1 = "/api/v1/matches/${f.match}/events"
        val v2 = "/api/v2/matches/${f.match}/events"
        writeEventHttp(v1, start, 201)
        game.row("ANNOUNCEMENT_START", phase = "ANNOUNCEMENT")
        writeEventHttp(v1, end.copy(occurredAt = maximum), 201)
        game.row("ANNOUNCEMENT_END", phase = "IN_POSSESSION")
        seedAcceptedEndTime(end)

        val before = readEventHttp(v2)
        val sequence = before.path("lastSequenceNumber").asInt()
        val revision = before.path("logRevision").asLong()
        val pair = before.path("events").toList().takeLast(2)
        assertEquals(listOf(start.eventId, end.eventId).map { it.toString() }, pair.map { it.path("id").asText() })
        assertEquals(listOf(start.occurredAt, end.occurredAt).map(Instant::toString), pair.map { it.path("occurredAt").asText() })
        val warning = ShadowLegacyAnnouncementOrder(requireNotNull(end.eventId), requireNotNull(start.eventId),
            "ANNOUNCEMENT_END_BEFORE_START", maximum, end.occurredAt)
        val rejectedRows = mutableListOf<JsonNode>()

        fun checkWarning(holder: String) {
            if (!enabled) return
            val comparison = evidence.reports.last()
            assertEquals(listOf(warning), comparison.currentReplayDiscrepancies)
            assertEquals(listOf(warning), comparison.replayDiscrepancies)
            assertEquals(f.actors.getValue(holder), comparison.currentHolderId)
        }

        fun reject(pass: TwoPlayerEventRequest, staged: TwoPlayerEventRequest? = null) {
            val index = diagnostics(capture).size
            val problem = if (staged == null) writeEventHttp(v1, pass, 409) else
                writeEventHttp("$v2/batch", CreateEventBatchRequest(sequence, revision, listOf(staged, pass)), 409)
            assertEquals("EVENT_OUT_OF_ORDER", problem.path("code").asText())
            if (staged != null) {
                assertEquals(1, problem.path("eventIndex").asInt(-1))
                assertEquals(pass.eventId.toString(), problem.path("eventId").asText())
                assertEquals(sequence, problem.path("lastSequenceNumber").asInt())
                assertEquals(revision, problem.path("logRevision").asLong())
                assertFalse(eventRepository.existsById(requireNotNull(staged.eventId)))
            }
            assertEquals(before, readEventHttp(v2))
            assertEquals(listOf(0, 0), f.score())
            assertFalse(eventRepository.existsById(requireNotNull(pass.eventId)))
            assertNull(batchReceipts.findByMatchIdAndBaseSequenceNumberAndBaseLogRevision(f.match, sequence, revision))
            if (enabled) {
                val row = awaitRow(capture, index)
                game.row("PASS", outcome = row.path("outcome").asText(), current = "WRITE_REJECTED",
                    origin = if (staged == null) "COMMITTED" else "VALIDATED_BATCH")
                checkWarning(if (staged == null) "W22" else "W10")
                rejectedRows.add(row)
            }
        }

        val literal = f.two(PASS, "W22", "W10", 4)
        assertTrue(end.occurredAt < literal.occurredAt && literal.occurredAt < maximum)
        reject(literal)
        val early = f.two(PASS, "W22", "W10", 5).copy(occurredAt = maximum.minusNanos(1))
        reject(early)
        val staged = f.two(PASS, "W22", "W10", 5).copy(occurredAt = maximum.plusNanos(1))
        reject(f.two(PASS, "W10", "W7", 5).copy(occurredAt = maximum), staged)

        val equal = f.two(PASS, "W22", "W10", 5).copy(occurredAt = maximum)
        val later = f.two(PASS, "W10", "W22", 5).copy(occurredAt = maximum.plusNanos(1))
        for ((request, holder) in listOf(equal to "W10", later to "W22")) {
            val used = writeEventHttp(v1, request, 201)
            assertEquals(request.eventId.toString(), used.path("id").asText())
            assertEquals(request.occurredAt.toString(), used.path("occurredAt").asText())
            game.row("PASS", phase = "IN_POSSESSION")
            checkWarning(holder)
        }
        game.undo(later, "IN_POSSESSION")
        checkWarning("W10")

        // Model a PASS that was accepted before the chronology check was introduced.
        transactions.executeWithoutResult {
            assertEquals(1, jdbc.update("UPDATE events SET occurred_at = ?, original_occurred_at = ? WHERE id = ?",
                literal.occurredAt.atOffset(java.time.ZoneOffset.UTC), literal.occurredAt.toString(), equal.eventId))
        }
        val retained = readEventHttp(v2).path("events").last()
        assertEquals(equal.eventId.toString(), retained.path("id").asText())
        assertEquals(literal.occurredAt.toString(), retained.path("occurredAt").asText())
        assertEquals(equal.fromParticipantId.toString(), retained.path("fromParticipantId").asText())
        assertEquals(equal.toParticipantId.toString(), retained.path("toParticipantId").asText())
        val continuation = f.two(PASS, "W10", "W7", 5).copy(occurredAt = maximum)
        writeEventHttp(v1, continuation, 201)
        game.row("PASS", phase = "IN_POSSESSION")
        checkWarning("W7")
        assertEquals(retained, readEventHttp(v2).path("events").toList().dropLast(1).last())
        assertEquals(listOf(0, 0), f.score())

        game.assertQuiet(legacy = mapOf("historicalPair" to pair, "retainedPass" to retained,
            "earlyPass" to literal.occurredAt, "maximum" to maximum, "rejectedPasses" to rejectedRows))
        if (enabled) {
            val expected = Triple("MATCH", "EVENT_OUT_OF_ORDER", "REJECTED")
            assertEquals(List(3) { expected }, rejectedRows.map {
                Triple(it.path("outcome").asText(), it.path("reason").asText(), it.path("engine").asText())
            })
        }
    }

    @Test
    fun `HTTP new END between START and substitution rejects while a retained END resumes W5`(capture: CapturedOutput) {
        val game = ObservedGame("C4 retained intermediate END", capture)
        val f = game.fixture
        f.reachPickup { game.row(it.substringBefore(' ')) }
        val second = SHADOW_START.plusSeconds(9)
        val start = AnnouncementStartRequest(ANNOUNCEMENT_START, second.plusNanos(30), null, UUID.randomUUID())
        val sub = f.two(PLAYER_SUBSTITUTION, "W22", "W5", 9).copy(occurredAt = second.plusNanos(35))
        val end = SystemEventRequest(ANNOUNCEMENT_END, second.plusNanos(32), UUID.randomUUID())
        val v1 = "/api/v1/matches/${f.match}/events"
        val v2 = "/api/v2/matches/${f.match}/events"
        writeEventHttp(v1, start, 201)
        game.row("ANNOUNCEMENT_START", phase = "ANNOUNCEMENT")
        val before = readEventHttp(v2)
        val lineupBefore = lineups.read(f.match)
        val sequence = before.path("lastSequenceNumber").asInt()
        val revision = before.path("logRevision").asLong()
        val batch = CreateEventBatchRequest(sequence, revision, listOf(sub, end))
        val batchProblem = writeEventHttp("$v2/batch", batch, 409)
        assertEquals("EVENT_OUT_OF_ORDER", batchProblem.path("code").asText())
        assertEquals(1, batchProblem.path("eventIndex").asInt(-1))
        assertEquals(end.eventId.toString(), batchProblem.path("eventId").asText())
        assertEquals(before.path("lastSequenceNumber"), batchProblem.path("lastSequenceNumber"))
        assertEquals(before.path("logRevision"), batchProblem.path("logRevision"))
        assertEquals(before, readEventHttp(v2))
        assertEquals(lineupBefore, lineups.read(f.match))
        assertFalse(eventRepository.existsById(sub.eventId!!))
        assertFalse(eventRepository.existsById(end.eventId!!))
        assertNull(batchReceipts.findByMatchIdAndBaseSequenceNumberAndBaseLogRevision(f.match, sequence, revision))
        game.row("ANNOUNCEMENT_END", reason = "EVENT_OUT_OF_ORDER", current = "WRITE_REJECTED",
            phase = "ANNOUNCEMENT", origin = "VALIDATED_BATCH")
        if (enabled) {
            assertEquals("REJECTED", evidence.reports.last().engine)
            assertEquals("CONFIRMED", evidence.reports.last().engineLineup)
            assertEquals(f.actors.getValue("W5"), evidence.reports.last().engineHolderId)
        }

        writeEventHttp("$v2/batch", batch.copy(events = listOf(sub)), 201)
        game.row("PLAYER_SUBSTITUTION", phase = "ANNOUNCEMENT")
        val afterSub = readEventHttp(v2)
        val endProblem = writeEventHttp(v1, end, 409)
        assertEquals("EVENT_OUT_OF_ORDER", endProblem.path("code").asText())
        assertEquals(afterSub, readEventHttp(v2))
        assertFalse(eventRepository.existsById(end.eventId!!))
        game.row("ANNOUNCEMENT_END", reason = "EVENT_OUT_OF_ORDER", current = "WRITE_REJECTED",
            phase = "ANNOUNCEMENT", origin = "COMMITTED")
        writeEventHttp(v1, end.copy(occurredAt = sub.occurredAt), 201)
        game.row("ANNOUNCEMENT_END", phase = "IN_POSSESSION")
        seedAcceptedEndTime(end)
        val historical = readEventHttp(v2).path("events").toList().takeLast(3)
        assertEquals(listOf(start.eventId, sub.eventId, end.eventId).map { it.toString() }, historical.map { it.path("id").asText() })
        assertEquals(listOf(4, 5, 6), historical.map { it.path("sequenceNumber").asInt() })
        assertEquals(listOf(start.occurredAt, sub.occurredAt, end.occurredAt).map(Instant::toString),
            historical.map { it.path("occurredAt").asText() })
        val pass = f.two(PASS, "W5", "W10", 9).copy(occurredAt = sub.occurredAt)
        val accepted = writeEventHttp(v1, pass, 201)
        assertEquals(pass.fromParticipantId.toString(), accepted.path("fromParticipantId").asText())
        game.row("PASS", phase = "IN_POSSESSION")
        if (enabled) {
            val comparison = evidence.reports.last()
            assertTrue(comparison.historyReasons.isEmpty())
            assertEquals(f.actors.getValue("W10"), comparison.engineHolderId)
        }
        assertEquals(historical, readEventHttp(v2).path("events").toList().dropLast(1).takeLast(3))
        game.assertQuiet(legacy = mapOf("batchHttp409" to batchProblem, "singleHttp409" to endProblem,
            "historical" to historical, "acceptedPass" to accepted, "resumedHolder" to f.actors.getValue("W5")))
    }

    private fun writeEventHttp(path: String, request: Any, expected: Int): JsonNode = mvc.perform(post(path)
        .header(POINT_LINEUPS_HEADER, "2").contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsBytes(request))).andExpect(status().`is`(expected))
        .andReturn().response.contentAsByteArray.let(json::readTree)

    private fun readEventHttp(path: String): JsonNode = mvc.perform(get(path).header(POINT_LINEUPS_HEADER, "2"))
        .andExpect(status().isOk).andReturn().response.contentAsByteArray.let(json::readTree)

    private fun seedAcceptedEndTime(end: SystemEventRequest) {
        transactions.executeWithoutResult {
            assertEquals(1, jdbc.update("UPDATE events SET occurred_at = ?, original_occurred_at = ? WHERE id = ?",
                end.occurredAt.atOffset(java.time.ZoneOffset.UTC), end.occurredAt.toString(), end.eventId))
        }
    }

    @Test
    fun `legacy announcement Undo restores pause and the original holder around a substitution`(capture: CapturedOutput) {
        val game = ObservedGame("C3", capture)
        val f = game.fixture
        f.reachPickup { step -> game.row(step.substringBefore(' ')) }
        val start = AnnouncementStartRequest(ANNOUNCEMENT_START, SHADOW_START.plusSeconds(4), null, UUID.randomUUID())
        val sub = f.two(PLAYER_SUBSTITUTION, "W22", "W5", 5)
        val end = SystemEventRequest(ANNOUNCEMENT_END, SHADOW_START.plusSeconds(6), UUID.randomUUID())
        val pass = f.two(PASS, "W5", "W10", 7)
        val base = f.log()
        val batch = CreateEventBatchRequest(base.lastSequenceNumber, base.logRevision, listOf(start, sub, end, pass))
        assertIs<EventBatchResult.Success>(events.appendBatch(f.match, batch, SUBSTITUTIONS))
        game.row("ANNOUNCEMENT_START", phase = "ANNOUNCEMENT", announcementResume = "IN_POSSESSION")
        game.row("PLAYER_SUBSTITUTION", phase = "ANNOUNCEMENT", origin = "VALIDATED_BATCH",
            announcementResume = "IN_POSSESSION")
        game.row("ANNOUNCEMENT_END", phase = "IN_POSSESSION", origin = "VALIDATED_BATCH")
        game.row("PASS", phase = "IN_POSSESSION", origin = "VALIDATED_BATCH")
        game.undo(pass, "IN_POSSESSION")
        game.undo(end, "ANNOUNCEMENT", announcementResume = "IN_POSSESSION")
        game.conflict(pass.copy(eventId = UUID.randomUUID()))
        game.undo(sub, "ANNOUNCEMENT", announcementResume = "IN_POSSESSION")
        game.undo(start, "IN_POSSESSION")
        game.accept(f.two(PASS, "W22", "W10", 8), "IN_POSSESSION")
        assertEquals(listOf(PULL, BRICK, PICKUP, PASS), f.log().events.map { it.type })
        assertEquals(listOf(1, 2, 3, 8), f.log().events.map { it.sequenceNumber })
        assertEquals(emptyList(), announcements.list(f.match))
        game.assertQuiet(legacy = mapOf("activeIds" to f.log().events.map { it.id }))
    }

    @Test
    fun `standalone interval survives gameplay Undo and cancellation keeps original skewed clocks`(capture: CapturedOutput) {
        val game = ObservedGame("C3 modern", capture, LINEUPS)
        val f = game.fixture
        f.reachPickup { step -> game.row(step.substringBefore(' ')) }
        val gameplay = f.log()
        val id = UUID.randomUUID()
        val future = Instant.parse("2099-01-02T03:04:05.123456789Z")
        val opened = assertIs<MatchCommandResult.Success<*>>(announcements.start(f.match, id, null, future))
        val interval = assertIs<MatchAnnouncementService.StartResult>(opened.value).interval
        assertEquals(gameplay, f.log())
        val pass = f.two(PASS, "W22", "W10", 5)
        game.accept(pass, "IN_POSSESSION")
        game.undo(pass, "IN_POSSESSION")
        assertEquals(gameplay.events, f.log().events)
        assertEquals(listOf(interval), announcements.list(f.match))
        assertIs<MatchCommandResult.InvalidRequest>(announcements.end(f.match, id, future.minusNanos(1)))
        val beforeCancel = f.log()
        val receipt = assertIs<MatchCommandResult.Success<*>>(announcements.cancel(f.match, id))
        val cancelledAt = assertIs<Instant>(receipt.value)
        assertTrue(cancelledAt.isBefore(future))
        assertEquals(MatchCommandResult.Success(cancelledAt), announcements.cancel(f.match, id))
        val audit = jdbc.queryForMap(
            """SELECT started_second, started_nano, cancelled_second, cancelled_nano
                FROM match_announcement_cancellations WHERE match_id = ? AND id = ?""",
            f.match, id,
        )
        assertEquals(future.epochSecond, audit["started_second"])
        assertEquals(future.nano, audit["started_nano"])
        assertEquals(cancelledAt.epochSecond, audit["cancelled_second"])
        assertEquals(cancelledAt.nano, audit["cancelled_nano"])
        assertEquals(beforeCancel, f.log())
        assertEquals(emptyList(), announcements.list(f.match))
        game.accept(f.two(PASS, "W22", "W10", 7), "IN_POSSESSION")
        val count = f.stats().timeStatistics.announcements.values.sumOf { it.count }
        assertEquals(0, count)
        game.assertQuiet(legacy = mapOf("openInterval" to interval, "audit" to audit, "announcementsInStats" to count))
    }

    @Test
    fun `T1 compares pre-pull timeouts without disclosing either hypothetical side`(capture: CapturedOutput) {
        val game = ObservedGame("T1", capture)
        val f = game.fixture
        val initial = lineups.read(f.match)!!.points.single()
        game.accept(game.timeout(TIMEOUT_START, 1, 0), "TIMEOUT", "AWAITING_PULL", unknownSide = true)
        val end = game.timeout(TIMEOUT_END, 2, 1)
        assertEquals(f.teamIds[1], assertIs<TeamEvent>(
            game.accept(end, "AWAITING_PULL", unknownSide = true).event,
        ).team)
        val beforePull = lineups.read(f.match)!!.points.single()
        assertEquals(initial.pointId, beforePull.pointId)
        assertEquals(null, beforePull.lineup)
        assertEquals(null, beforePull.pullEventId)

        val pull = f.one(PULL, "N11", 3)
        game.accept(pull, "AWAITING_PICKUP")
        game.undo(pull, "AWAITING_PULL", unknownSide = true)
        game.undo(end, "TIMEOUT", "AWAITING_PULL", unknownSide = true)
        game.accept(game.timeout(TIMEOUT_END, 4, 0), "AWAITING_PULL", unknownSide = true)
        game.accept(f.one(PULL, "N11", 5), "AWAITING_PICKUP")
        game.accept(f.one(PICKUP, "W22", 6), "IN_POSSESSION")
        game.accept(f.two(GOAL, "W22", "W7", 7), "AWAITING_PULL")
        val next = lineups.read(f.match)!!.points.last()
        game.accept(game.timeout(TIMEOUT_START, 8, 1), "TIMEOUT", "AWAITING_PULL")
        game.accept(game.timeout(TIMEOUT_END, 9, 0), "AWAITING_PULL")
        assertEquals(next, lineups.read(f.match)!!.points.last())
        assertEquals(listOf(1, 0), f.score())
        game.accept(f.one(PULL, "W5", 10), "AWAITING_PICKUP")
        game.assertQuiet()
    }

    @Test
    fun `T2 T3 compare resume invalid timeout actions and exact receipts`(capture: CapturedOutput) {
        val game = ObservedGame("T2/T3", capture)
        val f = game.fixture
        val start = game.timeout(TIMEOUT_START, 4, 0)
        val end = game.timeout(TIMEOUT_END, 8, 1)
        game.conflict(end)
        f.confirm()
        game.accept(f.one(PULL, "N11", 1), "AWAITING_PICKUP")
        game.conflict(start)
        game.accept(f.one(BRICK, "N11", 2), "AWAITING_PICKUP")
        game.conflict(start)
        game.accept(f.one(PICKUP, "W22", 3), "IN_POSSESSION")
        game.outsider(TIMEOUT_START, 4)
        game.accept(start, "TIMEOUT", "IN_POSSESSION")
        val before = f.log()
        assertTrue(assertIs<EventCommandResult.Success>(f.create(start)).replayed)
        assertEquals(before, f.log())
        game.outsider(TIMEOUT_END, 7)
        game.conflict(game.timeout(TIMEOUT_START, 5, 1))
        game.conflict(f.two(PASS, "W22", "W10", 5))
        game.conflict(f.two(GOAL, "W22", "W7", 5))
        game.conflict(f.one(PULL, "W5", 5))

        val continued = f.two(PASS, "W22", "W10", 10)
        val resume = CreateEventBatchRequest(before.lastSequenceNumber, before.logRevision, listOf(end, continued))
        val success = assertIs<EventBatchResult.Success>(events.appendBatch(f.match, resume, SUBSTITUTIONS))
        assertEquals(success.copy(replayed = true), events.appendBatch(f.match, resume, SUBSTITUTIONS))
        game.row("TIMEOUT_END", phase = "IN_POSSESSION", origin = "COMMITTED")
        game.row("PASS", phase = "IN_POSSESSION", origin = "VALIDATED_BATCH")
        val postResume = f.two(PASS, "W10", "W7", 11)
        f.accept(postResume)
        game.row("PASS", phase = "IN_POSSESSION", origin = "COMMITTED", timeoutHistory = true)
        val statistics = f.stats()
        assertEquals(4L, statistics.teamStatistics.single { it.teamId == f.teamIds[0] }.time.totalTimeSpentOnTimeouts.seconds)
        assertEquals(0L, statistics.teamStatistics.single { it.teamId == f.teamIds[1] }.time.totalTimeSpentOnTimeouts.seconds)
        assertEquals(3L, statistics.playerStatistics.single { it.participantId == f.actors.getValue("W22") }
            .time.totalPossessionTime.seconds)
        game.undo(postResume, "IN_POSSESSION")
        game.undo(continued, "IN_POSSESSION")
        game.undo(end, "TIMEOUT", "IN_POSSESSION")
        game.undo(start, "IN_POSSESSION")
        game.conflict(f.two(PASS, "W10", "W7", 8), "EVENT_HOLDER_MISMATCH", "HOLDER_MISMATCH")
        game.accept(f.two(PASS, "W22", "W10", 9), "IN_POSSESSION")
        assertEquals(listOf(0, 0), f.score())
        game.accept(f.one(INCOMPLETE_PASS, "W10", 10), "AWAITING_PICKUP")
        game.accept(f.one(PICKUP, "N10", 11), "IN_POSSESSION")
        game.assertQuiet()
    }

    @Test
    fun `T4 compares staged roster substitution and keeps announcement intervals independent`(capture: CapturedOutput) {
        val game = ObservedGame("T4", capture)
        val f = game.fixture
        f.confirm()
        val beforePull = game.timeout(TIMEOUT_START, 0, 0)
        game.accept(beforePull, "TIMEOUT", "AWAITING_PULL", unknownSide = true)
        val prePull = f.log()
        val premature = f.two(PLAYER_SUBSTITUTION, "W22", "W5", 1)
        assertEquals("POINT_SUBSTITUTION_CONFLICT", assertFailsWith<PointLineupRejectedException> {
            events.appendBatch(f.match, CreateEventBatchRequest(prePull.lastSequenceNumber, prePull.logRevision,
                listOf(premature)), SUBSTITUTIONS)
        }.code.name)
        assertEquals(prePull, f.log())
        game.row("PLAYER_SUBSTITUTION", "MATCH", "ACTION_NOT_ALLOWED", "LINEUP_REJECTED", "TIMEOUT")
        game.undo(beforePull, "AWAITING_PULL", unknownSide = true)
        game.accept(f.one(PULL, "N11", 1), "AWAITING_PICKUP")
        game.accept(f.one(PICKUP, "W22", 3), "IN_POSSESSION")

        val announcementId = UUID.randomUUID()
        assertIs<MatchCommandResult.Success<*>>(
            announcements.start(f.match, announcementId, null, SHADOW_START.plusSeconds(3)),
        )
        val standalone = announcements.list(f.match)
        val start = game.timeout(TIMEOUT_START, 4, 0)
        val substitution = f.two(PLAYER_SUBSTITUTION, "W22", "W5", 5)
        val end = game.timeout(TIMEOUT_END, 8, 0)
        val pass = f.two(PASS, "W5", "W10", 10)
        val base = f.log()
        val batch = CreateEventBatchRequest(base.lastSequenceNumber, base.logRevision, listOf(start, substitution, end, pass))
        val success = assertIs<EventBatchResult.Success>(events.appendBatch(f.match, batch, SUBSTITUTIONS))
        game.row("TIMEOUT_START", phase = "TIMEOUT", resume = "IN_POSSESSION", origin = "COMMITTED")
        game.row("PLAYER_SUBSTITUTION", phase = "TIMEOUT", resume = "IN_POSSESSION", origin = "VALIDATED_BATCH")
        game.row("TIMEOUT_END", phase = "IN_POSSESSION", origin = "VALIDATED_BATCH")
        game.row("PASS", phase = "IN_POSSESSION", origin = "VALIDATED_BATCH")
        assertEquals(standalone, announcements.list(f.match))
        assertEquals(success.copy(replayed = true), events.appendBatch(f.match, batch, SUBSTITUTIONS))
        assertEquals(listOf(0, 0), f.score())

        game.undo(pass, "IN_POSSESSION")
        game.undo(end, "TIMEOUT", "IN_POSSESSION")
        game.undo(substitution, "TIMEOUT", "IN_POSSESSION")
        assertEquals(standalone, announcements.list(f.match))
        game.accept(game.timeout(TIMEOUT_END, 11, 0), "IN_POSSESSION")
        game.accept(f.two(PASS, "W22", "W10", 12), "IN_POSSESSION")
        game.assertQuiet()
    }

    @Test
    fun `P1 P2 P4 preserve raw starters through score identification and Undo`(capture: CapturedOutput) {
        val game = ObservedGame("P1 P2 P4", capture)
        val f = game.fixture
        fun points() = requireNotNull(lineups.read(f.match)).points
        val wx = UUID.randomUUID()
        val nx = UUID.randomUUID()
        val unknown = matches.getOrThrow(f.match).participantsByTeam.getValue(f.teamIds[0])
            .first { it.kind == MatchParticipantKind.UNKNOWN }.participantId
        val point = points().single().pointId
        fun confirm(west: UUID, north: UUID) = lineups.confirm(f.match, point, ConfirmPointLineupRequest(
            f.log().logRevision,
            listOf(
                ConfirmPointLineupTeam(f.teamIds[0], listOf(
                    ConfirmPointLineupPlayer(f.actors.getValue("W22")), ConfirmPointLineupTemporary(west, 1),
                    ConfirmPointLineupPlayer(f.actors.getValue("W7")),
                )),
                ConfirmPointLineupTeam(f.teamIds[1], listOf(
                    ConfirmPointLineupTemporary(north, 1), ConfirmPointLineupPlayer(f.actors.getValue("N10")),
                )),
            ),
        ), LINEUPS)
        assertFailsWith<PointLineupRejectedException> { confirm(wx, wx) }
        val original = requireNotNull(confirm(wx, nx)).lineup!!
        val pull = f.one(PULL, "N11", 1).copy(participantId = nx)
        val brick = f.one(BRICK, "N11", 2).copy(participantId = nx)
        val pickup = f.one(PICKUP, "W22", 3)
        val pass = f.two(PASS, "W22", "W10", 4).copy(toParticipantId = wx)
        val goal = f.two(GOAL, "W10", "W7", 5).copy(fromParticipantId = wx)
        val batch = CreateEventBatchRequest(0, f.log().logRevision, listOf(pull, brick, pickup, pass, goal))
        val success = assertIs<EventBatchResult.Success>(events.appendBatch(f.match, batch, INCOMING_RESERVES))
        game.row("PULL", phase = "AWAITING_PICKUP", temporary = true, origin = "COMMITTED")
        game.row("BRICK", phase = "AWAITING_PICKUP", temporary = true, origin = "VALIDATED_BATCH")
        game.row("PICKUP", temporary = true, origin = "VALIDATED_BATCH")
        game.row("PASS", temporary = true, origin = "VALIDATED_BATCH")
        game.row("GOAL", phase = "AWAITING_PULL", origin = "VALIDATED_BATCH", temporary = true)
        assertEquals(success.copy(replayed = true), events.appendBatch(f.match, batch, INCOMING_RESERVES))
        val journal = f.log()
        assertEquals(listOf(1, 0), f.score())
        assertEquals(nx, eventRepository.findById(pull.eventId!!).orElseThrow().fromSlotId)
        assertEquals(nx, eventRepository.findById(brick.eventId!!).orElseThrow().fromSlotId)
        assertEquals(wx, eventRepository.findById(pass.eventId!!).orElseThrow().toSlotId)
        assertEquals(wx, eventRepository.findById(goal.eventId!!).orElseThrow().fromSlotId)
        assertNull(points().last().lineup)
        assertTrue(listOf(wx, nx).none(matches.getOrThrow(f.match).participantsByTeam.values.flatten()
            .map { it.participantId }::contains))

        assertEquals("POINT_LINEUP_CONFLICT", assertFailsWith<PointLineupRejectedException> {
            f.create(pull.copy(eventId = UUID.randomUUID(), participantId = wx, occurredAt = SHADOW_START.plusSeconds(6)))
        }.code.name)
        game.row("PULL", current = "LINEUP_REJECTED", reason = "INELIGIBLE_PLAYER")
        fun identify(actor: UUID, close: UUID = goal.eventId!!) = lineups.identify(f.match, point, wx,
            IdentifyPointLineupSlotRequest(actor, original.revision, close), LINEUPS)
        for (invalid in listOf(f.actors.getValue("W22"), f.actors.getValue("N11"), UUID.randomUUID(), unknown)) {
            assertFailsWith<PointLineupRejectedException> { identify(invalid) }
        }
        assertFailsWith<PointLineupRejectedException> { identify(f.actors.getValue("W10"), UUID.randomUUID()) }
        val identified = requireNotNull(identify(f.actors.getValue("W10"))).lineup!!
        assertEquals(original.revision + 1, identified.revision)
        assertEquals(f.actors.getValue("W10"), identified.teams.flatMap { it.entries }
            .filterIsInstance<PointLineupTemporary>().single { it.slotId == wx }.resolvedParticipantId)
        assertEquals(journal, f.log())
        game.undo(goal, "IN_POSSESSION", temporary = true)
        assertEquals(listOf(0, 0), f.score())

        val resolvedActor = f.two(PASS, "W10", "W7", 6)
        assertFailsWith<PointLineupRejectedException> { f.create(resolvedActor) }
        game.row("PASS", current = "LINEUP_REJECTED", reason = "HOLDER_MISMATCH", temporary = true)
        val crossTeam = f.two(PASS, "W22", "W10", 6).copy(fromParticipantId = wx, toParticipantId = nx)
        assertIs<EventCommandResult.BadRequest>(f.create(crossTeam))
        game.row("PASS", outcome = "GAP", current = "FACTORY_REJECTED", reason = "FACTORY_SLOT_CONTEXT_UNAVAILABLE")
        val missing = crossTeam.copy(toParticipantId = UUID.randomUUID())
        assertIs<EventCommandResult.BadRequest>(f.create(missing))
        game.row("PASS", outcome = "GAP", current = "FACTORY_REJECTED", reason = "FACTORY_SLOT_CONTEXT_UNAVAILABLE")

        // Remove a single observed starter from the adapter input after a real accepted write.
        // The database and authoritative gameplay state stay intact.
        if (enabled) evidence.modifyNext.set { frame ->
            val saved = frame.lineups.getValue(point)
            frame.copy(lineups = frame.lineups + (point to saved.copy(teams = saved.teams.map { team ->
                team.copy(entries = team.entries.filter { it.actorId != wx })
            })))
        }
        f.accept(f.two(PASS, "W22", "W7", 6).copy(fromParticipantId = wx))
        game.row("PASS", outcome = "GAP", reason = "SLOT_METADATA_UNAVAILABLE")
        game.accept(f.two(PASS, "W7", "W22", 7), "IN_POSSESSION")
        f.accept(f.two(PASS, "W22", "W7", 8).copy(toParticipantId = unknown))
        game.row("PASS", outcome = "GAP", reason = "UNKNOWN_ACTOR")
        game.assertQuiet(mapOf("WX" to wx, "NX" to nx, "resolvedWX" to f.actors.getValue("W10")))
    }

    @Test
    fun `P3 introduces reserve at its validated substitution in a timeout batch and excludes it after Undo`(capture: CapturedOutput) {
        val game = ObservedGame("P3 T4", capture, INCOMING_RESERVES)
        val f = game.fixture
        val wy = UUID.randomUUID()
        f.reachPickup { game.row(it.substringBefore(' ')) }
        val initial = requireNotNull(lineups.read(f.match)).points.single()
        val start = game.timeout(TIMEOUT_START, 4, 0)
        val substitution = f.two(PLAYER_SUBSTITUTION, "W22", "W5", 5)
            .copy(toParticipantId = wy, createIncomingReserve = BooleanNode.TRUE)
        val end = game.timeout(TIMEOUT_END, 8, 0)
        val pass = f.two(PASS, "W22", "W10", 10).copy(fromParticipantId = wy)
        assertIs<EventCommandResult.BadRequest>(f.create(pass))
        game.row("PASS", outcome = "GAP", current = "FACTORY_REJECTED", reason = "UNSUPPORTED_ACTOR")
        val base = f.log()
        // A declared reserve is parsed but only the locked lineup validation can provision it.
        val outside = substitution.copy(fromParticipantId = f.actors.getValue("W5"))
        val bad = CreateEventBatchRequest(base.lastSequenceNumber, base.logRevision, listOf(start, outside, end, pass))
        assertFailsWith<PointLineupRejectedException> { events.appendBatch(f.match, bad, INCOMING_RESERVES) }
        game.row("PLAYER_SUBSTITUTION", outcome = "GAP", current = "LINEUP_REJECTED",
            reason = "RESERVE_INTRODUCTION_UNVALIDATED", origin = "VALIDATED_BATCH")
        assertEquals(base, f.log())

        val batch = bad.copy(events = listOf(start, substitution, end, pass))
        val success = assertIs<EventBatchResult.Success>(events.appendBatch(f.match, batch, INCOMING_RESERVES))
        game.row("TIMEOUT_START", phase = "TIMEOUT", origin = "COMMITTED", temporary = false)
        game.row("PLAYER_SUBSTITUTION", phase = "TIMEOUT", origin = "VALIDATED_BATCH", temporary = true)
        game.row("TIMEOUT_END", phase = "IN_POSSESSION", origin = "VALIDATED_BATCH", temporary = true)
        game.row("PASS", phase = "IN_POSSESSION", origin = "VALIDATED_BATCH", temporary = true)
        fun point() = requireNotNull(lineups.read(f.match)).points.single()
        val slot = point().substitutionSlots.single()
        assertEquals(wy, slot.slotId)
        assertEquals(f.teamIds[0], slot.teamId)
        assertEquals(1, slot.number)
        assertNull(slot.resolvedParticipantId)
        assertEquals(substitution.eventId, slot.introducedByEventId)
        assertEquals(initial.lineup, point().lineup)
        assertTrue(point().effectiveTeams!!.flatMap { it.entries }.any { it.actorId == wy })
        assertEquals(success.copy(replayed = true), events.appendBatch(f.match, batch, INCOMING_RESERVES))
        game.undo(pass, "IN_POSSESSION", temporary = true)
        game.undo(end, "TIMEOUT", temporary = true)
        game.undo(substitution, "TIMEOUT", temporary = true, removedReserve = true)
        assertEquals(initial.lineup!!.teams, point().effectiveTeams)
        assertTrue(point().substitutionSlots.isEmpty())
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM match_point_lineup_entries WHERE match_id = ? AND slot_id = ?",
            Int::class.java, f.match, wy))
        game.accept(end.copy(eventId = UUID.randomUUID()), "IN_POSSESSION")
        assertIs<EventCommandResult.BadRequest>(events.create(f.match, pass.copy(eventId = UUID.randomUUID()), INCOMING_RESERVES))
        game.row("PASS", current = "FACTORY_REJECTED", outcome = "GAP", reason = "FACTORY_PREFIX_UNAVAILABLE")
        game.accept(f.two(PASS, "W22", "W10", 11), "IN_POSSESSION")
        game.assertQuiet(mapOf("WY" to wy, "introducedBy" to substitution.eventId))
    }

    @Test
    fun `I1 I2 I3 loss takes a single thrower and either team can recover before or after Undo`(capture: CapturedOutput) {
        val game = ObservedGame("I1/I2/I3", capture)
        val f = game.fixture
        f.reachPickup { game.row(it.substringBefore(' ')) }
        val pointBefore = lineups.read(f.match)!!.points.single()
        val westHolder = f.actors.getValue("W22")
        game.conflict(f.one(INCOMPLETE_PASS, "W10", 4), "EVENT_HOLDER_MISMATCH", "HOLDER_MISMATCH")
        game.disc(null, "FIRST_RECEIVING", westHolder)
        val loss = f.one(INCOMPLETE_PASS, "W22", 4)
        assertEquals(westHolder, assertIs<OnePlayerEvent>(game.accept(loss, "AWAITING_PICKUP").event).participant)
        val raw = assertIs<OnePlayerEventResponse>(f.log().events.last())
        val wire = json.valueToTree<JsonNode>(raw)
        assertEquals(westHolder.toString(), wire.path("participantId").asText())
        assertFalse(wire.has("fromParticipantId"))
        assertFalse(wire.has("toParticipantId"))
        game.disc("FIRST_PULLING", "FIRST_RECEIVING", null)
        game.losses(listOf(ShadowIncompletePass(raw.id, westHolder)))
        assertEquals(pointBefore.pointId, lineups.read(f.match)!!.points.single().pointId)
        assertEquals(pointBefore.lineup, lineups.read(f.match)!!.points.single().lineup)
        assertEquals(listOf(0, 0), f.score())

        val stats = f.stats()
        val attack = stats.playerStatistics.single { it.participantId == westHolder }.attack
        assertEquals(listOf(1, 0, 0, 0, 0), listOf(attack.incompletePasses, attack.passes, attack.catches, attack.goals, attack.assists))
        assertEquals(mapOf(westHolder to 1L), stats.ordinaryPassAttemptsByParticipantId.filterValues { it > 0 })
        val west = stats.teamStatistics.single { it.teamId == f.teamIds[0] }.attack
        assertEquals(1, west.allPasses)
        assertEquals(0, west.completePasses)
        game.conflict(f.one(INCOMPLETE_PASS, "W22", 5))
        game.conflict(f.two(PASS, "W22", "W10", 5))

        val north = f.one(PICKUP, "N10", 5)
        game.accept(north, "IN_POSSESSION")
        game.disc(null, "FIRST_RECEIVING", f.actors.getValue("N10"))
        game.undo(north, "AWAITING_PICKUP")
        game.disc("FIRST_PULLING", "FIRST_RECEIVING", null)
        val sameSide = f.one(PICKUP, "W10", 6)
        game.accept(sameSide, "IN_POSSESSION")
        game.disc(null, "FIRST_RECEIVING", f.actors.getValue("W10"))
        game.undo(sameSide, "AWAITING_PICKUP")
        val set = f.one(POSSESSION_SET, "N10", 7)
        game.accept(set, "IN_POSSESSION")
        game.disc(null, "FIRST_RECEIVING", f.actors.getValue("N10"))
        assertEquals(stats.ordinaryPassAttemptsByParticipantId, f.stats().ordinaryPassAttemptsByParticipantId)
        assertEquals(stats.teamStatistics.map { it.attack.possessions }, f.stats().teamStatistics.map { it.attack.possessions })
        game.undo(set, "AWAITING_PICKUP")
        game.undo(loss, "IN_POSSESSION")
        game.disc(null, "FIRST_RECEIVING", westHolder)
        game.losses(emptyList())
        game.accept(f.two(PASS, "W22", "W10", 8), "IN_POSSESSION")

        game.assertQuiet(legacy = mapOf("storedLoss" to raw, "actualAttack" to attack,
            "actualOrdinaryAttempts" to stats.ordinaryPassAttemptsByParticipantId, "actualTeamAttack" to west))
    }

    @Test
    fun `I1 the original loss pickup pass goal chain scores only for the recovering side`(capture: CapturedOutput) {
        val game = ObservedGame("I1 goal chain", capture)
        val f = game.fixture
        f.reachPickup { game.row(it.substringBefore(' ')) }
        val loss = f.one(INCOMPLETE_PASS, "W22", 4)
        val pickup = f.one(PICKUP, "N10", 5)
        val pass = f.two(PASS, "N10", "N9", 6)
        val goal = f.two(GOAL, "N9", "N11", 7)
        game.accept(loss, "AWAITING_PICKUP")
        game.accept(pickup, "IN_POSSESSION")
        game.accept(pass, "IN_POSSESSION")
        val scored = assertIs<TwoPlayerEvent>(game.accept(goal, "AWAITING_PULL").event)
        assertEquals(f.actors.getValue("N9"), scored.fromParticipant)
        assertEquals(f.actors.getValue("N11"), scored.toParticipant)
        assertEquals(listOf(0, 1), f.score())
        val points = lineups.read(f.match)!!.points
        assertEquals(goal.eventId, points.first().closingEventId)
        assertEquals(PointStatus.NEXT, points.last().status)
        assertEquals(listOf(loss.eventId, pickup.eventId, pass.eventId, goal.eventId), f.log().events.takeLast(4).map { it.id })
        game.losses(listOf(ShadowIncompletePass(loss.eventId!!, f.actors.getValue("W22"))))
        game.assertQuiet(legacy = mapOf("storedChain" to f.log().events.takeLast(4), "actualScore" to f.score()))
    }

    @Test
    fun `I4 completed timeout preserves the holder and legacy pause and substitution preserve the loose disc`(capture: CapturedOutput) {
        val game = ObservedGame("I4", capture)
        val f = game.fixture
        f.confirm()
        game.accept(f.one(PULL, "N11", 1), "AWAITING_PICKUP")
        game.accept(f.one(PICKUP, "W22", 3), "IN_POSSESSION")
        game.accept(game.timeout(TIMEOUT_START, 4, 0), "TIMEOUT", "IN_POSSESSION")
        game.accept(game.timeout(TIMEOUT_END, 8, 1), "IN_POSSESSION")
        game.disc(null, "FIRST_RECEIVING", f.actors.getValue("W22"))
        game.accept(f.one(INCOMPLETE_PASS, "W22", 9), "AWAITING_PICKUP")
        game.disc("FIRST_PULLING", "FIRST_RECEIVING", null)
        game.conflict(game.timeout(TIMEOUT_START, 10, 0))
        game.conflict(game.timeout(TIMEOUT_END, 11, 0))
        game.conflict(f.one(BRICK, "N11", 12))
        val at = SHADOW_START.plusSeconds(13)
        game.accept(AnnouncementStartRequest(ANNOUNCEMENT_START, at, null, UUID.randomUUID()), "ANNOUNCEMENT",
            announcementResume = "AWAITING_PICKUP")
        game.disc(null, "FIRST_RECEIVING", null)
        val base = f.log()
        val sub = f.two(PLAYER_SUBSTITUTION, "W22", "W5", 14)
        val end = SystemEventRequest(ANNOUNCEMENT_END, at.plusSeconds(2), UUID.randomUUID())
        assertIs<EventBatchResult.Success>(events.appendBatch(f.match, CreateEventBatchRequest(
            base.lastSequenceNumber, base.logRevision, listOf(sub, end)), SUBSTITUTIONS))
        game.row("PLAYER_SUBSTITUTION", phase = "ANNOUNCEMENT", announcementResume = "AWAITING_PICKUP")
        game.disc(null, "FIRST_RECEIVING", null)
        game.row("ANNOUNCEMENT_END", phase = "AWAITING_PICKUP", origin = "VALIDATED_BATCH")
        game.disc("FIRST_PULLING", "FIRST_RECEIVING", null)
        game.accept(f.one(PICKUP, "N10", 16), "IN_POSSESSION")
        game.disc(null, "FIRST_RECEIVING", f.actors.getValue("N10"))
        assertEquals(listOf(0, 0), f.score())
        game.assertQuiet(legacy = mapOf("actualTimeoutSeconds" to f.stats().teamStatistics
            .single { it.teamId == f.teamIds[0] }.time.totalTimeSpentOnTimeouts.seconds))
    }

    @Test
    fun `F1 v1 rejects the pulling team in an unconfirmed point and direct retry replays`(capture: CapturedOutput) {
        firstPickup(capture, brick = false)
    }

    @Test
    fun `F2 v1 rejects the pulling team after BRICK in a confirmed point`(capture: CapturedOutput) {
        firstPickup(capture, brick = true)
    }

    private fun firstPickup(capture: CapturedOutput, brick: Boolean) {
        val game = ObservedGame(if (brick) "F2" else "F1", capture)
        val f = game.fixture
        if (brick) f.confirm()
        game.accept(f.one(PULL, "N11", 1), "AWAITING_PICKUP")
        if (brick) game.accept(f.one(BRICK, "N11", 2), "AWAITING_PICKUP")
        val before = f.log()
        val path = "/api/v1/matches/${f.match}/events"
        fun postEvent(request: CreateEventRequest, expectedStatus: Int) = mvc.perform(post(path)
            .header(POINT_LINEUPS_HEADER, "2").contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsBytes(request)))
            .andExpect(status().`is`(expectedStatus)).andReturn().response.contentAsByteArray.let(json::readTree)
        val wrong = f.one(PICKUP, "N10", 3)
        val rejected = postEvent(wrong, 409)
        assertFirstPickupProblem(rejected, if (brick) "PICKUP_REQUIRED" else "PULL_IN_FLIGHT")
        assertEquals(before, f.log())
        assertFalse(eventRepository.existsById(wrong.eventId!!))
        game.row("PICKUP", reason = "INELIGIBLE_PLAYER", current = "WRITE_REJECTED", phase = "AWAITING_PICKUP")

        val right = f.one(PICKUP, "W22", 3)
        val accepted = postEvent(right, 201)
        assertEquals(right.participantId.toString(), accepted.path("participantId").asText())
        assertEquals(accepted, postEvent(right, 200))
        game.row("PICKUP", phase = "IN_POSSESSION")
        assertEquals(before.events.map { it.id } + right.eventId, f.log().events.map { it.id })
        assertEquals(listOf(0, 0), f.score())
        game.assertQuiet(legacy = mapOf("rejected" to rejected, "storedFirstPickup" to accepted))
    }

    @Test
    fun `F3 atomic staged first pickup uses introduced teams through announcements and nested substitutions`(capture: CapturedOutput) {
        val game = ObservedGame("F3", capture, INCOMING_RESERVES)
        val f = game.fixture
        f.confirm(temporary = true)
        val westSlot = lineups.read(f.match)!!.points.single().lineup!!.teams
            .flatMap { it.entries }.filterIsInstance<PointLineupTemporary>().single()
        val westReserve = UUID.randomUUID()
        val nestedWestReserve = UUID.randomUUID()
        val northReserve = UUID.randomUUID()
        val pull = f.one(PULL, "N11", 1)
        val brick = f.one(BRICK, "N11", 2)
        assertIs<MatchCommandResult.Success<*>>(announcements.start(f.match, UUID.randomUUID(), null, SHADOW_START.plusSeconds(3)))
        val announcement = AnnouncementStartRequest(ANNOUNCEMENT_START, SHADOW_START.plusSeconds(4), null, UUID.randomUUID())
        val substitutions = listOf(
            f.two(PLAYER_SUBSTITUTION, "W22", "W5", 5).copy(fromParticipantId = westSlot.slotId, toParticipantId = westReserve, createIncomingReserve = BooleanNode.TRUE),
            f.two(PLAYER_SUBSTITUTION, "W22", "W5", 6).copy(fromParticipantId = westReserve, toParticipantId = nestedWestReserve, createIncomingReserve = BooleanNode.TRUE),
            f.two(PLAYER_SUBSTITUTION, "N11", "N8", 7).copy(toParticipantId = northReserve, createIncomingReserve = BooleanNode.TRUE),
        )
        val end = SystemEventRequest(ANNOUNCEMENT_END, SHADOW_START.plusSeconds(8), UUID.randomUUID())
        val prefix = listOf(pull, brick, announcement) + substitutions + end
        val before = requireNotNull(events.snapshot(f.match, INCOMING_RESERVES))
        val beforeAnnouncements = announcements.list(f.match)
        val wrong = f.one(PICKUP, "N10", 9).copy(participantId = northReserve)
        val batch = CreateEventBatchRequest(before.lastSequenceNumber, before.logRevision, prefix + wrong)
        val path = "/api/v2/matches/${f.match}/events/batch"
        val rejected = mvc.perform(post(path).header(POINT_LINEUPS_HEADER, "3").contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsBytes(batch))).andExpect(status().isConflict)
            .andReturn().response.contentAsByteArray.let(json::readTree)
        assertFirstPickupProblem(rejected, "PICKUP_REQUIRED")
        assertEquals(wrong.eventId.toString(), rejected.path("eventId").asText())
        assertEquals(prefix.size, rejected.path("eventIndex").asInt())
        assertEquals(before.lastSequenceNumber, rejected.path("lastSequenceNumber").asInt())
        assertEquals(before.logRevision, rejected.path("logRevision").asLong())
        assertEquals(before, events.snapshot(f.match, INCOMING_RESERVES))
        assertTrue(batch.events.filterNotNull().none { eventRepository.existsById(it.eventId!!) })
        assertTrue(lineups.read(f.match)!!.points.single().substitutionSlots.isEmpty())
        assertNull(batchReceipts.findByMatchIdAndBaseSequenceNumberAndBaseLogRevision(f.match, before.lastSequenceNumber, before.logRevision))
        game.row("PICKUP", reason = "INELIGIBLE_PLAYER", current = "WRITE_REJECTED", phase = "AWAITING_PICKUP", origin = "VALIDATED_BATCH")

        val right = f.one(PICKUP, "W22", 9).copy(participantId = nestedWestReserve)
        val valid = batch.copy(events = prefix + right)
        val accepted = assertIs<EventBatchResult.Success>(events.appendBatch(f.match, valid, INCOMING_RESERVES))
        assertEquals(accepted.copy(replayed = true), events.appendBatch(f.match, valid, INCOMING_RESERVES))
        assertEquals(prefix.map { it.eventId } + right.eventId, accepted.response.events.map { it.id })
        assertEquals(nestedWestReserve, eventRepository.findById(right.eventId!!).orElseThrow().fromSlotId)
        assertEquals(beforeAnnouncements, announcements.list(f.match))
        assertEquals(listOf(0, 0), f.score())
        (prefix + right).forEach { game.row(it.type.name) }
        game.assertQuiet(legacy = mapOf("rejected" to rejected, "storedFirstPickup" to accepted.response.events.last()))
    }

    @Test
    fun `F4 Undo and DELETE restore first pickup with proven UNKNOWN teams and preserve PATCH roles`(capture: CapturedOutput) {
        val game = ObservedGame("F4", capture)
        val f = game.fixture
        f.confirm()
        val byTeam = matches.getOrThrow(f.match).participantsByTeam
        fun unknown(side: Int) = byTeam.getValue(f.teamIds[side]).first { it.kind == MatchParticipantKind.UNKNOWN }.participantId
        val wrong = f.one(PICKUP, "N10", 2).copy(participantId = unknown(1))
        val right = f.one(PICKUP, "W22", 2).copy(participantId = unknown(0))
        game.accept(f.one(PULL, "N11", 1), "AWAITING_PICKUP")
        game.conflict(wrong, engine = "INELIGIBLE_PLAYER")
        game.accept(right, "IN_POSSESSION")
        val beforeEdit = f.log()
        val path = "/api/v1/matches/${f.match}/events"
        mvc.perform(patch("$path/${right.eventId}").header(POINT_LINEUPS_HEADER, "2").contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsBytes(mapOf("type" to "PICKUP", "participantId" to wrong.participantId))))
            .andExpect(status().isBadRequest)
        assertEquals(beforeEdit, f.log())
        // The shared mutation path also rejects a newly invalid first pickup.
        val invalidEdit = assertIs<EventCommandResult.Conflict>(events.update(right.eventId!!, f.match, SUBSTITUTIONS) {
            assertIs<OnePlayerEvent>(it.event).copy(participant = wrong.participantId)
        })
        assertEquals("EVENT_SEQUENCE_VIOLATION", invalidEdit.problem.code.name)
        assertEquals(beforeEdit, f.log())

        game.undo(right, "AWAITING_PICKUP")
        game.conflict(wrong, engine = "INELIGIBLE_PLAYER")
        val afterUndo = f.log()
        val deletedId = assertIs<EventCommandResult.Conflict>(events.create(f.match, right, SUBSTITUTIONS))
        assertEquals("EVENT_IDEMPOTENCY_CONFLICT", deletedId.problem.code.name)
        assertEquals(afterUndo, f.log())

        val second = right.copy(eventId = UUID.randomUUID())
        game.accept(second, "IN_POSSESSION")
        mvc.perform(delete("$path/${second.eventId}").header(POINT_LINEUPS_HEADER, "2"))
            .andExpect(status().isNoContent)
        assertEquals(listOf(PULL), f.log().events.map { it.type })
        game.conflict(wrong, engine = "INELIGIBLE_PLAYER")
        game.accept(f.one(PICKUP, "W22", 3), "IN_POSSESSION")
        game.assertQuiet(legacy = mapOf("replayedUndo" to true, "retainedWrongActor" to wrong.participantId,
            "rightActor" to right.participantId, "existingPatchRoles" to true))
    }

    @Test
    fun `F5 historical first pickup keeps its actor boundaries receipt and correct continuation`(capture: CapturedOutput) {
        val game = ObservedGame("F5", capture)
        val f = game.fixture
        f.confirm()
        val pull = f.one(PULL, "N11", 1)
        val brick = f.one(BRICK, "N11", 2)
        val pickup = f.one(PICKUP, "W22", 3).let { it.copy(occurredAt = it.occurredAt.plusNanos(123_456_789)) }
        val v1 = "/api/v1/matches/${f.match}/events"
        val v2 = "/api/v2/matches/${f.match}/events"
        val base = f.log()
        val newBatch = CreateEventBatchRequest(base.lastSequenceNumber, base.logRevision, listOf(pull, brick, pickup))
        val seeded = assertIs<EventBatchResult.Success>(events.appendBatch(f.match, newBatch, SUBSTITUTIONS))
        listOf("PULL", "BRICK", "PICKUP").forEach { game.row(it) }

        // Emulate the receipt and exact journal produced by the pre-BF server.
        val historicalPickup = pickup.copy(participantId = f.actors.getValue("N10"))
        val historicalBatch = newBatch.copy(events = listOf(pull, brick, historicalPickup))
        fun hash(value: String) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))
        fun fingerprint(event: OnePlayerEventRequest) =
            hash("${event.type}|${event.occurredAt}|${event.participantId}")
        val receiptFingerprint = hash(listOf(pull, brick, historicalPickup).joinToString("|") { "${it.eventId}:${fingerprint(it)}" })
        transactions.executeWithoutResult {
            assertEquals(1, jdbc.update("UPDATE events SET from_participant_id = ?, creation_fingerprint = ? WHERE id = ?",
                historicalPickup.participantId, fingerprint(historicalPickup), historicalPickup.eventId))
            assertEquals(1, jdbc.update("UPDATE event_batch_receipts SET fingerprint = ? WHERE match_id = ?", receiptFingerprint, f.match))
        }

        val before = f.log()
        val beforePoint = lineups.read(f.match)!!.points.single()
        assertEquals(seeded.response.events.map { it.id }, before.events.map { it.id })
        val rawPickup = readEventHttp(v2).path("events").last()
        assertEquals(historicalPickup.eventId.toString(), rawPickup.path("id").asText())
        assertEquals(historicalPickup.participantId.toString(), rawPickup.path("participantId").asText())
        assertEquals(historicalPickup.occurredAt.toString(), rawPickup.path("occurredAt").asText())
        assertEquals("PICKUP", rawPickup.path("type").asText())
        assertEquals(3, rawPickup.path("sequenceNumber").asInt())
        assertEquals(json.readTree(json.writeValueAsString(before)), writeEventHttp("$v2/batch", historicalBatch, 200))
        assertTrue(assertIs<EventCommandResult.Success>(events.create(f.match, historicalPickup, SUBSTITUTIONS)).replayed)

        val expected = ShadowFirstPickupTeam(requireNotNull(historicalPickup.eventId), "FIRST_PICKUP_WRONG_TEAM",
            historicalPickup.participantId, f.teamIds.first(), f.teamIds.last())
        fun checkWarning(holder: UUID?, score: List<Int>, retained: List<UUID>) {
            if (!enabled) return
            val report = evidence.reports.last()
            val expectedWarnings = if (retained.isEmpty()) emptyList() else listOf(expected)
            assertEquals(expectedWarnings, report.currentReplayDiscrepancies)
            assertEquals(expectedWarnings, report.replayDiscrepancies)
            assertEquals(true, report.historyEqual)
            assertEquals(retained, report.retainedHistoryIds)
            assertEquals(holder, report.currentHolderId)
            assertEquals(holder, report.engineHolderId)
            assertEquals(if (holder == null) null else "FIRST_PULLING", report.enginePossession)
            assertEquals(score, report.currentScore)
            assertEquals(score, report.engineScore)
            assertEquals(retained.isNotEmpty(), "historical_pickup_journal" in report.compared)
        }

        val prefixIds = before.events.map { it.id }
        val pass = f.two(PASS, "N10", "N9", 4)
        val goal = f.two(GOAL, "N9", "N11", 5)
        val withPassIds = prefixIds + requireNotNull(pass.eventId)
        writeEventHttp(v1, pass, 201)
        game.row("PASS", phase = "IN_POSSESSION")
        checkWarning(f.actors.getValue("N9"), listOf(0, 0), prefixIds)
        writeEventHttp(v1, goal, 201)
        game.row("GOAL", phase = "AWAITING_PULL")
        checkWarning(null, listOf(0, 1), withPassIds)
        assertEquals(before.events, f.log().events.take(3))
        val point = lineups.read(f.match)!!.points.first()
        assertEquals(beforePoint.pointId, point.pointId)
        assertEquals(pull.eventId, point.pullEventId)
        assertEquals(goal.eventId, point.closingEventId)
        assertEquals(listOf(0, 1), f.score())
        val retried = assertIs<EventBatchResult.Success>(events.appendBatch(f.match, historicalBatch, SUBSTITUTIONS))
        assertTrue(retried.replayed)
        assertEquals(before.events, retried.response.events)

        val source = transfer.export(listOf(f.match), SUBSTITUTIONS)
        val copy = transfer.importPackage(source, SUBSTITUTIONS)
        val copiedMatch = copy.matchIds.getValue(f.match)
        val copiedJournal = requireNotNull(events.snapshot(copiedMatch, SUBSTITUTIONS)).events
        val copiedPickup = assertIs<OnePlayerEventResponse>(copiedJournal[2])
        assertEquals(copy.participantIds.getValue(f.match).getValue(historicalPickup.participantId), copiedPickup.participantId)
        assertEquals(f.log().events.map { it.type }, copiedJournal.map { it.type })
        assertEquals(f.log().events.map { copy.eventIds.getValue(it.id) }, copiedJournal.map { it.id })
        assertEquals(f.score(), matches.getOrThrow(copiedMatch).teamScores.map { it.score })

        val correction = PointStarterCorrectionRequest(
            f.log().logRevision, point.lineup!!.revision, goal.eventId!!,
            f.actors.getValue("N11"), f.actors.getValue("N8"),
        )
        val preview = requireNotNull(lineups.previewStarterCorrection(f.match, point.pointId, correction, SUBSTITUTIONS))
        assertTrue(preview.changedEvents.any { it.eventId == pull.eventId })
        assertNotNull(lineups.correctStarter(f.match, point.pointId, correction, SUBSTITUTIONS))
        assertEquals(before.events[2], f.log().events[2])
        assertEquals(rawPickup, readEventHttp(v2).path("events")[2])

        fun undo(eventId: UUID?, phase: String): JsonNode {
            val command = UndoEventRequest(UUID.randomUUID(), eventId, readEventHttp(v2).path("logRevision").asLong())
            return writeEventHttp("$v2/undo", command, 200).also {
                assertEquals("APPLIED", it.path("outcome").asText())
                assertEquals(it, writeEventHttp("$v2/undo", command, 200))
                game.row("UNDO", phase = phase)
            }
        }
        val undoGoal = undo(goal.eventId, "IN_POSSESSION")
        checkWarning(f.actors.getValue("N9"), listOf(0, 0), withPassIds)
        assertEquals(listOf(0, 0), f.score())
        undo(pass.eventId, "IN_POSSESSION")
        checkWarning(historicalPickup.participantId, listOf(0, 0), prefixIds)
        assertEquals(rawPickup, readEventHttp(v2).path("events").last())
        undo(historicalPickup.eventId, "AWAITING_PICKUP")
        checkWarning(null, listOf(0, 0), emptyList())
        val afterUndo = readEventHttp(v2)
        assertEquals(prefixIds.take(2).map(UUID::toString), afterUndo.path("events").map { it.path("id").asText() })
        val wrongNew = historicalPickup.copy(eventId = UUID.randomUUID())
        assertFirstPickupProblem(writeEventHttp(v1, wrongNew, 409), "PICKUP_REQUIRED")
        game.row("PICKUP", reason = "INELIGIBLE_PLAYER", current = "WRITE_REJECTED", phase = "AWAITING_PICKUP")
        checkWarning(null, listOf(0, 0), emptyList())
        assertEquals(afterUndo, readEventHttp(v2))
        game.assertQuiet(legacy = mapOf("historicalPickup" to rawPickup, "warning" to expected,
            "scoreAfterGoal" to listOf(0, 1), "undoGoal" to undoGoal, "scoreAfterUndo" to f.score(),
            "oldReceiptReplayed" to retried.replayed, "portableCopyRetainedPickup" to true, "sameTeamStarterCorrection" to true))
    }

    @Test
    fun `F6 first possession ends the gate, either side can recover a loss, and next pull uses its own team`(capture: CapturedOutput) {
        val game = ObservedGame("F6", capture)
        val f = game.fixture
        game.accept(f.one(PULL, "N11", 1), "AWAITING_PICKUP")
        val firstSet = f.one(POSSESSION_SET, "N10", 2)
        game.accept(firstSet, "IN_POSSESSION")
        game.undo(firstSet, "AWAITING_PICKUP")
        game.conflict(f.one(PICKUP, "N10", 3), engine = "INELIGIBLE_PLAYER")
        game.accept(f.one(POSSESSION_SET, "W22", 3), "IN_POSSESSION")
        game.accept(f.one(INCOMPLETE_PASS, "W22", 4), "AWAITING_PICKUP")
        game.disc("FIRST_PULLING", "FIRST_RECEIVING", null)
        val recoveredByNorth = f.one(PICKUP, "N10", 5)
        game.accept(recoveredByNorth, "IN_POSSESSION")
        game.undo(recoveredByNorth, "AWAITING_PICKUP")
        game.disc("FIRST_PULLING", "FIRST_RECEIVING", null)
        game.accept(f.one(PICKUP, "W10", 5), "IN_POSSESSION")
        game.accept(f.two(GOAL, "W10", "W22", 6), "AWAITING_PULL")
        game.accept(f.one(PULL, "W22", 7), "AWAITING_PICKUP")
        game.conflict(f.one(PICKUP, "W10", 8), engine = "INELIGIBLE_PLAYER")
        game.accept(f.one(PICKUP, "N10", 8), "IN_POSSESSION")
        assertEquals(listOf(1, 0), f.score())
        game.assertQuiet(legacy = mapOf("actualScore" to f.score(), "storedFirstPickupNextPoint" to f.log().events.last()))
    }

    private fun assertFirstPickupProblem(problem: JsonNode, state: String) {
        assertEquals("EVENT_SEQUENCE_VIOLATION", problem.path("code").asText())
        assertEquals("PICKUP", problem.path("attemptedEventType").asText())
        assertEquals(state, problem.path("currentState").asText())
        assertEquals("Only a participant on the receiving team can make the first PICKUP after PULL.", problem.path("detail").asText())
    }

    @Test
    fun `I5 temporary holder stays raw through loss and Undo without gaining a new lineup place`(capture: CapturedOutput) {
        val game = ObservedGame("I5 temporary", capture)
        val f = game.fixture
        f.confirm(temporary = true)
        val before = lineups.read(f.match)!!.points.single().lineup
        val slot = before!!.teams.flatMap { it.entries }.filterIsInstance<PointLineupTemporary>().single()
        game.accept(f.one(PULL, "N11", 1), "AWAITING_PICKUP")
        game.accept(f.one(PICKUP, "W22", 2).copy(participantId = slot.slotId), "IN_POSSESSION")
        val loss = f.one(INCOMPLETE_PASS, "W22", 3).copy(participantId = slot.slotId)
        game.accept(loss, "AWAITING_PICKUP")
        game.losses(listOf(ShadowIncompletePass(loss.eventId!!, slot.slotId)))
        val entity = eventRepository.findById(loss.eventId!!).orElseThrow()
        assertEquals(slot.slotId, entity.fromSlotId)
        assertNull(entity.fromParticipantId)
        assertNull(entity.toSlotId)
        assertNull(entity.toParticipantId)
        assertEquals(before, lineups.read(f.match)!!.points.single().lineup)
        game.undo(loss, "IN_POSSESSION", temporary = true)
        game.disc(null, "FIRST_RECEIVING", slot.slotId)
        game.assertQuiet(synthetic = mapOf("temporaryHolder" to slot.slotId, "lossEvent" to loss.eventId))
    }

    @Test
    fun `I5 I6 two same-team UNKNOWN actors survive receipts with confirmed lineup`(capture: CapturedOutput) {
        unknownLossRecovery(capture, confirm = true)
    }

    @Test
    fun `I5 I6 two same-team UNKNOWN actors survive receipts with absent lineup`(capture: CapturedOutput) {
        unknownLossRecovery(capture, confirm = false)
    }

    private fun unknownLossRecovery(capture: CapturedOutput, confirm: Boolean) {
        val game = ObservedGame("I5/I6 UNKNOWN confirmed=$confirm", capture)
        val f = game.fixture
        val baseMatch = matches.getOrThrow(f.match)
        val unknowns = baseMatch.participantsByTeam.getValue(f.teamIds[0])
            .filter { it.kind == MatchParticipantKind.UNKNOWN }.sortedBy { it.unknownSlot }
        val (first, second) = unknowns.map { it.participantId }
        assertTrue(first != second)
        val foreign = matches.getOrThrow(fixtures.create().match).participantsByTeam.values.flatten()
            .first { it.kind == MatchParticipantKind.UNKNOWN }.participantId
        if (confirm) f.confirm()
        val lineupBefore = lineups.read(f.match)!!.points.single().lineup
        game.accept(f.one(PULL, "N11", 1), "AWAITING_PICKUP")
        val base = f.log()
        val pick = f.one(PICKUP, "W22", 2).copy(participantId = first)
        val loss = f.one(INCOMPLETE_PASS, "W22", 3).copy(participantId = first)
        val recover = f.one(PICKUP, "W10", 4).copy(participantId = second)
        fun request(vararg rows: CreateEventRequest) = CreateEventBatchRequest(base.lastSequenceNumber, base.logRevision, rows.toList())
        fun receipt() = batchReceipts.findByMatchIdAndBaseSequenceNumberAndBaseLogRevision(
            f.match, base.lastSequenceNumber, base.logRevision)
        val invalid = request(pick, loss.copy(participantId = second), recover)
        val rejected = assertIs<EventBatchResult.Rejected>(events.appendBatch(f.match, invalid, SUBSTITUTIONS))
        assertEquals("EVENT_HOLDER_MISMATCH", rejected.problem.code.name)
        assertEquals(loss.eventId, rejected.eventId)
        assertEquals(1, rejected.eventIndex)
        assertEquals(base, f.log())
        assertNull(receipt())
        game.row("INCOMPLETE_PASS", current = "WRITE_REJECTED", reason = "HOLDER_MISMATCH",
            phase = "IN_POSSESSION", origin = "VALIDATED_BATCH")
        game.disc(null, "FIRST_RECEIVING", first)

        val valid = request(pick, loss, recover)
        transactions.executeWithoutResult { status ->
            assertIs<EventBatchResult.Success>(events.appendBatch(f.match, valid, SUBSTITUTIONS))
            status.setRollbackOnly()
        }
        assertEquals(base, f.log())
        assertNull(receipt())
        val stored = assertIs<EventBatchResult.Success>(events.appendBatch(f.match, valid, SUBSTITUTIONS))
        assertEquals(base.logRevision + 1, stored.response.logRevision)
        assertEquals(listOf(pick.eventId, loss.eventId, recover.eventId), stored.response.events.map { it.id })
        assertEquals(listOf(first, first, second), stored.response.events.map { assertIs<OnePlayerEventResponse>(it).participantId })
        game.row("PICKUP", phase = "IN_POSSESSION", origin = "COMMITTED")
        game.disc(null, "FIRST_RECEIVING", first)
        game.row("INCOMPLETE_PASS", phase = "AWAITING_PICKUP", origin = "VALIDATED_BATCH")
        game.losses(listOf(ShadowIncompletePass(loss.eventId!!, first)))
        game.disc("FIRST_PULLING", "FIRST_RECEIVING", null)
        game.row("PICKUP", phase = "IN_POSSESSION", origin = "VALIDATED_BATCH")
        game.disc(null, "FIRST_RECEIVING", second)

        val committed = f.log()
        val receiptId = assertNotNull(receipt()).id
        assertEquals(stored.copy(replayed = true), events.appendBatch(f.match, valid, SUBSTITUTIONS))
        assertEquals(receiptId, receipt()?.id)
        val different = assertIs<EventBatchResult.Rejected>(events.appendBatch(f.match, invalid, SUBSTITUTIONS))
        assertEquals("EVENT_IDEMPOTENCY_CONFLICT", different.problem.code.name)
        assertEquals(committed, f.log())
        val path = "/api/v2/matches/${f.match}/events"
        val read = mvc.perform(get(path).header(POINT_LINEUPS_HEADER, "2")).andExpect(status().isOk)
            .andReturn().response.contentAsString
        assertEquals(json.readTree(json.writeValueAsString(committed)), json.readTree(read))
        assertEquals(lineupBefore, lineups.read(f.match)!!.points.single().lineup)
        assertEquals(listOf(0, 0), f.score())
        assertEquals(1L, f.stats().ordinaryPassAttemptsByParticipantId.getValue(first))

        game.conflict(f.one(INCOMPLETE_PASS, "W22", 5).copy(participantId = first),
            "EVENT_HOLDER_MISMATCH", "HOLDER_MISMATCH")
        game.disc(null, "FIRST_RECEIVING", second)
        val absent = f.one(INCOMPLETE_PASS, "W22", 5).copy(participantId = foreign)
        assertIs<EventCommandResult.BadRequest>(f.create(absent))
        game.row("INCOMPLETE_PASS", "GAP", if (confirm) "UNSUPPORTED_ACTOR" else "FACTORY_PREFIX_UNAVAILABLE",
            "FACTORY_REJECTED", comparatorInvoked = confirm)
        assertEquals(committed, f.log())

        game.undo(recover, "AWAITING_PICKUP")
        game.disc("FIRST_PULLING", "FIRST_RECEIVING", null)
        game.undo(loss, "IN_POSSESSION")
        game.disc(null, "FIRST_RECEIVING", first)
        game.losses(emptyList())
        assertEquals(listOf(first), f.log().events.filter { it.type == PICKUP }
            .map { assertIs<OnePlayerEventResponse>(it).participantId })
        val anotherLoss = f.one(INCOMPLETE_PASS, "W22", 6).copy(participantId = first)
        if (enabled) evidence.failNext.set(true)
        f.accept(anotherLoss)
        game.row("INCOMPLETE_PASS", "ERROR", "ADAPTER_FAILURE", comparatorInvoked = false)
        assertEquals(first, assertIs<OnePlayerEventResponse>(f.log().events.last()).participantId)
        game.assertQuiet(legacy = mapOf("firstUnknown" to first, "secondUnknown" to second,
            "backendStoredBatch" to stored.response, "receiptId" to receiptId, "changedPayload" to different.problem.code))
    }

    private inner class ObservedGame(
        private val scenario: String, private val capture: CapturedOutput, private val client: PointLineupClient = SUBSTITUTIONS,
    ) {
        val fixture = fixtures.create()
        private val rows = mutableListOf<JsonNode>()
        private var diagnosticsWithoutComparison = 0

        fun timeout(type: EventType, sec: Long, side: Int) =
            TeamEventRequest(type, SHADOW_START.plusSeconds(sec), fixture.teamIds[side], UUID.randomUUID())

        fun accept(request: CreateEventRequest, phase: String, resume: String? = null, unknownSide: Boolean = false,
                   announcementResume: String? = null) =
            assertIs<EventCommandResult.Success>(events.create(fixture.match, request, client))
                .also { row(request.type.name, phase = phase, resume = resume, unknownSide = unknownSide,
                    announcementResume = announcementResume) }.event

        fun conflict(request: CreateEventRequest, backend: String = "EVENT_SEQUENCE_VIOLATION",
                     engine: String = "ACTION_NOT_ALLOWED") {
            fun log() = requireNotNull(events.snapshot(fixture.match, client))
            val before = log()
            val conflict = assertIs<EventCommandResult.Conflict>(events.create(fixture.match, request, client))
            assertEquals(backend, conflict.problem.code.name)
            assertEquals(before, log())
            row(request.type.name, reason = engine, current = "WRITE_REJECTED")
        }

        fun outsider(type: EventType, sec: Long) {
            val before = fixture.log()
            val request = timeout(type, sec, 0).copy(teamId = UUID.randomUUID())
            val rejected = assertIs<EventCommandResult.BadRequest>(fixture.create(request))
            assertEquals("INVALID_REQUEST", rejected.problem.code.name)
            assertEquals(before, fixture.log())
            row(type.name, reason = "INVALID_TIMEOUT_TEAM", current = "FACTORY_REJECTED")
        }

        fun undo(
            request: CreateEventRequest, phase: String, resume: String? = null,
            unknownSide: Boolean = false, temporary: Boolean? = null, removedReserve: Boolean = false,
            announcementResume: String? = null,
        ) {
            fun log() = requireNotNull(events.snapshot(fixture.match, client))
            val before = log()
            val command = UndoEventRequest(UUID.randomUUID(), request.eventId, before.logRevision)
            val actual = assertIs<UndoCommandResult.Recorded>(events.undo(fixture.match, command, client))
            assertEquals(UndoCommandOutcome.APPLIED, actual.response.outcome)
            assertEquals(before.events.dropLast(1), log().events)
            val after = log()
            assertEquals(actual, events.undo(fixture.match, command, client))
            assertEquals(after, log())
            row("UNDO", phase = phase, resume = resume, unknownSide = unknownSide, temporary = temporary,
                announcementResume = announcementResume)
            if (enabled && removedReserve) {
                assertTrue(rows.last().path("compared").any { it.asText() == "undone_reserve_ineligible" })
            }
        }

        fun row(action: String, outcome: String = "MATCH", reason: String? = null, current: String = "ACCEPTED",
                phase: String? = null, resume: String? = null, unknownSide: Boolean = false, origin: String? = null,
                timeoutHistory: Boolean = false, temporary: Boolean? = null, announcementResume: String? = null,
                comparatorInvoked: Boolean = true) {
            if (!enabled) return
            val result = awaitRow(capture, rows.size)
            rows.add(result)
            if (!comparatorInvoked) diagnosticsWithoutComparison++
            assertEquals(action, result.path("action").asText())
            assertEquals(current, result.path("current").asText())
            assertEquals(outcome, result.path("outcome").asText(), result.toString())
            reason?.let { assertEquals(it, result.path("reason").asText()) }
            phase?.let { assertEquals(it, result.path("enginePhase").asText()) }
            resume?.let { assertEquals(it, result.path("engineTimeoutResume").asText()) }
            origin?.let { assertEquals(it, result.path("prefixOrigin").asText()) }
            announcementResume?.let { assertEquals(it, result.path("engineAnnouncementResume").asText()) }
            if (unknownSide) {
                assertFalse(result.hasNonNull("enginePullingTeam"))
                assertFalse(result.hasNonNull("enginePossession"))
                assertEquals("UNKNOWN", result.path("openingPullDirection").asText())
            }
            if (action in setOf("TIMEOUT_START", "TIMEOUT_END") && current == "ACCEPTED") {
                assertTrue(result.path("compared").any { it.asText() == "timeout_event_team" })
                assertTrue(result.path("scoreEqual").asBoolean())
            }
            temporary?.let { assertEquals(it, result.path("compared").any { field -> field.asText() == "temporary_slots" }) }
            if (timeoutHistory) assertTrue(result.path("compared").any { it.asText() == "timeout_journal_teams" })
            if (phase == "TIMEOUT") {
                assertTrue(result.path("compared").any { it.asText() == "timeout_start_team" })
                assertTrue(result.path("compared").any { it.asText() == "active_lineup" })
            }
        }

        fun disc(hint: String?, receiving: String, holder: UUID?) {
            if (!enabled) return
            val report = evidence.reports.elementAt(rows.lastIndex - diagnosticsWithoutComparison)
            assertEquals(hint, report.pickupHint)
            assertEquals(hint, report.enginePickupHint)
            assertEquals(receiving, report.engineReceivingTeam)
            assertEquals(holder, report.currentHolderId)
            assertEquals(holder, report.engineHolderId)
        }

        fun losses(expected: List<ShadowIncompletePass>) {
            if (!enabled) return
            val report = evidence.reports.elementAt(rows.lastIndex - diagnosticsWithoutComparison)
            assertEquals(expected, report.currentIncompletePasses)
            assertEquals(expected, report.engineIncompletePasses)
        }

        fun assertQuiet(synthetic: Map<String, UUID?> = emptyMap(), legacy: Map<String, Any?> = emptyMap()) {
            assertEquals(rows.size, diagnostics(capture).size)
            assertFalse(diagnostics(capture).any { fixture.match.toString() in it })
            assertFalse(diagnostics(capture).any { diagnostic -> fixture.teamIds.any { it.toString() in diagnostic } })
            assertFalse(diagnostics(capture).any { row -> uuidPattern.containsMatchIn(row) || "Synthetic" in row ||
                "currentScore" in row || "engineScore" in row || "currentAnnouncementJournal" in row ||
                "engineAnnouncementJournal" in row || "HolderId" in row || "IncompletePasses" in row })
            if (enabled) {
                val (marker, details) = when {
                    scenario.startsWith("F") -> "match-engine-first-pickup-matrix" to (legacy + synthetic)
                    scenario.startsWith("I") -> "match-engine-incomplete-pass-matrix" to (legacy + synthetic)
                    legacy.isNotEmpty() -> "match-engine-legacy-matrix" to legacy
                    synthetic.isNotEmpty() -> "match-engine-temporary-matrix" to synthetic
                    else -> "match-engine-timeout-matrix" to emptyMap<String, Any?>()
                }
                println(marker + " " + json.writer().without(SerializationFeature.INDENT_OUTPUT)
                    .writeValueAsString(mapOf("scenario" to scenario, "steps" to rows, "synthetic" to details)))
            }
            evidence.reports.clear()
        }
    }

    private val uuidPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", RegexOption.IGNORE_CASE)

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
    val modifyNext = AtomicReference<((ShadowPrefix) -> ShadowPrefix)?>(null)

    @Bean
    @Primary
    @ConditionalOnProperty(name = ["ultistats.match.engine.shadow.enabled"], havingValue = "true")
    fun testShadowComparator(@Qualifier("jvmMatchShadowComparator") actual: ShadowComparator): ShadowComparator =
        object : ShadowComparator {
            override fun compare(prefix: ShadowPrefix, attempt: ShadowAttempt): ShadowReport {
                check(!failNext.getAndSet(false)) { "synthetic adapter exception" }
                val frame = modifyNext.getAndSet(null)?.invoke(prefix) ?: prefix
                return actual.compare(frame, attempt).also { reports.add(it) }
            }
        }
}
