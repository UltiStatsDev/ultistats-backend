package com.github.mihanizzm.ultistats.shadow

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.github.mihanizzm.ultistats.dto.request.CreateEventRequest
import com.github.mihanizzm.ultistats.dto.request.TeamEventRequest
import com.github.mihanizzm.ultistats.dto.request.UndoEventRequest
import com.github.mihanizzm.ultistats.dto.response.UndoCommandOutcome
import com.github.mihanizzm.ultistats.exception.AnnouncementConflictException
import com.github.mihanizzm.ultistats.model.events.EventType.*
import com.github.mihanizzm.ultistats.model.events.actorId
import com.github.mihanizzm.ultistats.model.statistics.AnnouncementStatistics
import com.github.mihanizzm.ultistats.service.EventService
import com.github.mihanizzm.ultistats.service.MatchAnnouncementService
import com.github.mihanizzm.ultistats.service.PointLineupClient.LINEUPS
import com.github.mihanizzm.ultistats.service.PointLineupService
import com.github.mihanizzm.ultistats.service.result.EventCommandResult
import com.github.mihanizzm.ultistats.service.result.MatchCommandResult
import com.github.mihanizzm.ultistats.service.result.UndoCommandResult
import com.github.mihanizzm.ultistats.validation.event.EventHolderPolicy
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.ultistats.engine.Action
import org.ultistats.engine.AnnouncementId
import org.ultistats.engine.Command
import org.ultistats.engine.EventId
import org.ultistats.engine.LineupRead
import org.ultistats.engine.LineupSnapshot
import org.ultistats.engine.LineupVersion
import org.ultistats.engine.MatchState
import org.ultistats.engine.ParticipantId
import org.ultistats.engine.Play
import org.ultistats.engine.RallyBoundary
import org.ultistats.engine.Rejection
import org.ultistats.engine.Rejection.*
import org.ultistats.engine.TeamId
import org.ultistats.engine.Transition
import org.ultistats.engine.apply
import org.ultistats.engine.eligible
import org.ultistats.engine.replayEvent
import org.ultistats.engine.startMatch
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@SpringBootTest(properties = [
    "ultistats.announcements.write-enabled=true",
    "ultistats.possession-change.write-enabled=true",
    "ultistats.point-lineups.write-enabled=true",
    "ultistats.match.engine.shadow.enabled=false",
    "spring.datasource.url=jdbc:h2:mem:match-engine-announcements;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
])
@ActiveProfiles("point-lineup-h2")
@Import(ShadowFixtures::class, MatchEngineRulesComparisonTest.TestClock::class)
class MatchEngineRulesComparisonTest {
    @Autowired private lateinit var fixtures: ShadowFixtures
    @Autowired private lateinit var events: EventService
    @Autowired private lateinit var lineups: PointLineupService
    @Autowired private lateinit var calls: MatchAnnouncementService
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var json: ObjectMapper

    @TestConfiguration
    class TestClock {
        @Bean
        @Primary
        fun announcementClock(): Clock = object : Clock() {
            override fun instant(): Instant = now.get()
            override fun getZone() = ZoneOffset.UTC
            override fun withZone(zone: java.time.ZoneId): Clock = Clock.fixed(instant(), zone)
        }
    }

    @BeforeEach
    fun enableComparison() {
        assumeTrue(System.getenv("ULTISTATS_MATCH_ENGINE_SHADOW_ENABLED") == "true")
        now.set(SHADOW_START.plusSeconds(17))
    }

    @Test
    fun `L1 distinguishes unavailable reads stale versions and the third boundary`() {
        val l1 = Session("L1 Engine input controls")
        l1.fixture.confirm()
        l1.observeConfirmedLineup()
        l1.pickup()
        l1.pass("W22", "W10", 4)
        l1.record(l1.fixture.two(GOAL, "W10", "W7", 5))
        assertEquals(listOf(1, 0), l1.fixture.score())
        assertEquals(null, l1.state.lineupVersion)
        l1.record(l1.fixture.one(PULL, "W5", 6))
        l1.record(l1.fixture.one(PICKUP, "N10", 7))
        l1.pass("N10", "N9", 8)
        l1.record(l1.fixture.two(GOAL, "N9", "N11", 9))
        val before = l1.state
        val ids = before.journal.map { it.id }
        val version = before.journalRevision
        l1.fixture.confirm(third = true)
        l1.observeConfirmedLineup()
        assertEquals(listOf(1, 1), l1.fixture.score())
        val confirmed = l1.state
        assertEquals(ids, confirmed.journal.map { it.id })
        assertEquals(version, confirmed.journalRevision)
        assertEquals(setOf("N11", "N10", "N8").map(l1::actor).toSet(), eligible(confirmed).pullers)

        val command = Command.Record(EventId(UUID.randomUUID().toString()), confirmed.boundary, confirmed.lineupVersion,
            Play.Pull(l1.actor("N8")))
        fun rejected(input: MatchState, attempt: Command.Record, expected: Rejection) {
            val result = assertIs<Transition.Rejected>(apply(input, attempt))
            assertEquals(expected, result.reason)
            assertEquals(input, result.state)
            l1.rows.add(mapOf("step" to "pending input rejected", "engineReason" to result.reason.name,
                "engineJournalRevision" to input.journalRevision, "engineStateUnchanged" to true))
        }
        rejected(confirmed, command.copy(boundary = RallyBoundary.MatchStart), WRONG_BOUNDARY)
        rejected(confirmed, command.copy(lineupVersion = LineupVersion(0, 0)), LINEUP_VERSION_CHANGED)
        val unavailable = assertIs<Transition.Applied>(apply(before, Command.ObserveLineup(
            before.boundary, LineupRead.Unavailable(confirmed.lineupVersion?.snapshot, null),
        ))).state
        assertEquals(setOf(Action.TIMEOUT_START, Action.HALFTIME_START), eligible(unavailable).actions)
        assertTrue(eligible(unavailable).pullers.isEmpty())
        rejected(unavailable, command.copy(lineupVersion = null), LINEUP_RECONCILIATION_REQUIRED)
        l1.record(l1.fixture.one(PULL, "N8", 10))
        l1.emit()
    }

    @Test
    fun `T2 exact timeout retry keeps the original event while duplicate history is rejected`() {
        val session = Session("T2 retry")
        session.pickup()
        val fixture = session.fixture
        for ((request, second, team) in listOf(
            Triple(TIMEOUT_START, 4L, fixture.teamIds[0]),
            Triple(TIMEOUT_END, 8L, fixture.teamIds[1]),
        )) {
            val timeout = TeamEventRequest(request, SHADOW_START.plusSeconds(second), team, UUID.randomUUID())
            session.record(timeout)
            val before = fixture.log()
            assertTrue(assertIs<EventCommandResult.Success>(fixture.create(timeout)).replayed)
            assertEquals(before, fixture.log())
            val stored = session.state.journal.last()
            val command = Command.Record(stored.id, stored.boundary, stored.lineupVersion, stored.play)
            assertEquals(session.state, assertIs<Transition.Applied>(apply(session.state, command)).state)
            val duplicated = assertIs<Transition.Rejected>(replayEvent(session.state, stored).transition)
            assertEquals(EVENT_ID_USED, duplicated.reason)
            assertEquals(session.state, duplicated.state)
        }
    }

    @Test
    fun `A1 undo pass while open and A2 reassign possession while open`() {
        val a1 = Session("A1")
        a1.pickup()
        val pass = a1.pass("W22", "W10", 4)
        val a = UUID.randomUUID()
        a1.start(a, 5, "W")
        a1.undo(pass)
        a1.assertHolder("W22")
        a1.end(a, 8)
        a1.assertHolder("W22")
        assertEquals(listOf(PULL, BRICK, PICKUP), a1.fixture.log().events.map { it.type })
        a1.emit()

        for (undo in listOf(false, true)) {
            val a2 = Session(if (undo) "A2 undo control" else "A2")
            a2.pickup()
            a2.start(a, 5, "N")
            val before = a2.fixture.stats()
            val change = a2.record(a2.fixture.one(POSSESSION_SET, "N10", 6))
            a2.assertHolder("N10")
            val after = a2.fixture.stats()
            assertEquals(before.playerStatistics.map { it.attack to it.defense }, after.playerStatistics.map { it.attack to it.defense })
            assertEquals(before.ordinaryPassAttemptsByParticipantId, after.ordinaryPassAttemptsByParticipantId)
            if (undo) {
                a2.undo(change)
                a2.assertHolder("W22")
            } else {
                val wrongPass = a2.fixture.two(PASS, "W22", "W10", 7)
                val log = a2.fixture.log()
                val rejected = assertIs<EventCommandResult.Conflict>(a2.fixture.create(wrongPass))
                val engineBefore = a2.state
                val result = assertIs<Transition.Rejected>(apply(engineBefore, Command.Record(
                    EventId(requireNotNull(wrongPass.eventId).toString()), engineBefore.boundary, engineBefore.lineupVersion,
                    Play.Pass(a2.actor("W22"), a2.actor("W10")),
                )))
                assertEquals("EVENT_HOLDER_MISMATCH", rejected.problem.code.name)
                assertEquals(HOLDER_MISMATCH, result.reason)
                assertEquals(engineBefore, result.state)
                assertEquals(log, a2.fixture.log())
                a2.rows.add(mapOf("step" to "W22 to W10 after correction", "backendReason" to rejected.problem.code.name,
                    "engineReason" to result.reason.name, "unchanged" to true))
                a2.pass("N10", "N9", 7)
                a2.assertHolder("N9")
            }
            a2.end(a, 11)
            a2.emit()
        }
    }

    @Test
    fun `A3 between points validates start end and exact retries`() {
        val a3 = Session("A3")
        a3.pickup()
        a3.pass("W22", "W10", 4)
        a3.record(a3.fixture.two(GOAL, "W10", "W7", 5))
        assertEquals(listOf(1, 0), a3.fixture.score())

        val id = UUID.randomUUID()
        val other = UUID.randomUUID()
        val started = assertNotNull(a3.start(id, 6))
        assertTrue(started.created)
        assertEquals(started.copy(created = false), a3.start(id, 6))
        a3.start(id, 7, expected = ANNOUNCEMENT_ID_CONFLICT)
        a3.start(other, 7, expected = ANNOUNCEMENT_ALREADY_OPEN)
        a3.end(id, 5, ANNOUNCEMENT_END_BEFORE_START)
        val ended = a3.end(id, 8)
        assertNotNull(ended)
        assertEquals(ended, a3.end(id, 8))
        assertEquals(ended, a3.start(id, 6)?.interval)
        a3.end(id, 9, ANNOUNCEMENT_ID_CONFLICT)
        a3.start(other, -1, expected = ANNOUNCEMENT_BEFORE_MATCH_START)
        a3.start(other, 7, expected = ANNOUNCEMENT_OVERLAP)
        a3.compare("foreign team", INVALID_ANNOUNCEMENT_TEAM, {
            calls.start(a3.fixture.match, other, other, SHADOW_START.plusSeconds(9))
        }) { Command.StartAnnouncement(other.announcement(), TeamId(other.toString()), SHADOW_START.plusSeconds(9).engineTime()) }
        a3.emit()
    }

    @Test
    fun `A4 end and A5 cancellation preserve game and drive Backend hold statistics`() {
        for (cancel in listOf(false, true)) {
            val session = Session(if (cancel) "A5 cancellation" else "A4 / A5 normal end")
            session.pickup()
            val a = UUID.randomUUID()
            session.start(a, 9)
            if (cancel) assertEquals(SHADOW_START.plusSeconds(17), session.cancel(a))
            else assertNotNull(session.end(a, 17))
            session.pass("W22", "W10", 21)
            val stats = session.fixture.stats()
            val announcement = stats.timeStatistics.announcements[null] ?: AnnouncementStatistics()
            val holder = stats.playerStatistics.single { it.participantId == session.fixture.actors.getValue("W22") }
            val auditRows = session.audit().size
            assertEquals(if (cancel) 0 else 1, announcement.count)
            assertEquals(if (cancel) 0L else 8L, announcement.duration.seconds)
            assertEquals(if (cancel) 18L else 10L, holder.time.totalPossessionTime.seconds)
            assertEquals(announcement.count, stats.timeStatistics.announcements.values.sumOf { it.count })
            assertEquals(holder.time.totalPossessionTime, holder.time.averagePossessionTime)
            assertEquals(1, holder.attack.discPossessions)
            assertEquals(if (cancel) 1 else 0, auditRows)
            session.rows.add(mapOf("source" to "Backend", "announcementCount" to announcement.count,
                "announcementSeconds" to announcement.duration.seconds, "W22holdSeconds" to holder.time.totalPossessionTime.seconds,
                "W22holdCount" to holder.attack.discPossessions, "correctionAuditRows" to auditRows))
            session.emit()
        }
    }

    @Test
    fun `A5 future client start and late retry leave the next interval and audit untouched`() {
        val a5 = Session("A5 future client and retry")
        a5.pickup()
        val a = UUID.randomUUID()
        val b = UUID.randomUUID()
        val start = SHADOW_START.plusSeconds(90).plusNanos(123_456_789)
        a5.startAt(a, start, "N")
        a5.end(a, 17, ANNOUNCEMENT_END_BEFORE_START)
        now.set(SHADOW_START.plusSeconds(17).plusNanos(987_654_321))
        val receipt = assertNotNull(a5.cancel(a))
        assertEquals(now.get(), receipt)
        assertTrue(receipt.isBefore(start))
        val trace = a5.audit()
        assertEquals(listOf(Triple(a, start, receipt)), trace)
        val firstEngineTrace = a5.state.cancelledAnnouncements
        assertEquals(start.engineTime(), firstEngineTrace.single().startedAt)
        assertEquals(receipt.engineTime(), firstEngineTrace.single().cancelledAt)
        val next = assertNotNull(a5.start(b, 18))
        a5.startAt(a, start, "N", ANNOUNCEMENT_CANCELLED)
        a5.end(a, 90, ANNOUNCEMENT_CANCELLED)
        now.set(SHADOW_START.plusSeconds(19))
        assertEquals(receipt, a5.cancel(a))
        assertEquals(trace, a5.audit())
        assertEquals(firstEngineTrace, a5.state.cancelledAnnouncements)
        assertEquals(next.interval, calls.list(a5.fixture.match)?.single())
        assertEquals(b.announcement(), a5.state.announcements.single().id)
        a5.assertHolder("W22")
        a5.rows.add(mapOf("startedAt" to start.toString(), "cancelledAt" to receipt.toString(), "auditRows" to trace.size,
            "backendAndEngineOriginalTimestampsEqual" to true, "nextIntervalStillOpen" to true))
        a5.emit()
    }

    private inner class Session(private val scenario: String) {
        val fixture = fixtures.create()
        val rows = mutableListOf<Map<String, Any?>>()
        private val teams = fixture.teamIds.map { TeamId(it.toString()) }
        var state = startMatch(teams[0], teams[1], fixture.roster.map { (id, team) ->
            ParticipantId(id.toString()) to TeamId(team.toString())
        }.toMap(), teams[1], SHADOW_START.engineTime())
            private set

        fun actor(role: String) = ParticipantId(fixture.actors.getValue(role).toString())

        fun observeConfirmedLineup() {
            val saved = requireNotNull(lineups.read(fixture.match)?.points?.last()?.lineup)
            val active = saved.teams.flatMap { team ->
                team.entries.map { ParticipantId(it.actorId.toString()) to TeamId(team.teamId.toString()) }
            }.toMap()
            state = assertIs<Transition.Applied>(apply(state, Command.ObserveLineup(
                state.boundary, LineupRead.Confirmed(LineupSnapshot(state.boundary, saved.revision, active)),
            ))).state
        }

        fun pickup() {
            record(fixture.one(PULL, "N11", 1))
            record(fixture.one(BRICK, "N11", 2))
            record(fixture.one(PICKUP, "W22", 3))
        }

        fun pass(from: String, to: String, n: Long) = record(fixture.two(PASS, from, to, n))

        fun record(request: CreateEventRequest): UUID {
            val event = fixture.accept(request).engineEvent(state)
            val log = fixture.log()
            state = assertIs<Transition.Applied>(apply(state, Command.Record(event.id, event.boundary, event.lineupVersion, event.play))).state
            assertGame()
            rows.add(mapOf("step" to request.type.name, "backend" to "ACCEPTED", "engine" to "ACCEPTED",
                "score" to fixture.score(), "gameplayRevision" to log.logRevision))
            return UUID.fromString(event.id.value)
        }

        fun undo(id: UUID) {
            val command = UndoEventRequest(UUID.randomUUID(), id, fixture.log().logRevision)
            val receipt = assertIs<UndoCommandResult.Recorded>(events.undo(fixture.match, command, LINEUPS)).response
            assertEquals(UndoCommandOutcome.APPLIED, receipt.outcome)
            assertEquals(receipt, events.undoOutcome(fixture.match, requireNotNull(command.commandId)))
            val engineCommand = Command.UndoLast(EventId(id.toString()), state.journalRevision)
            state = assertIs<Transition.Applied>(apply(state, engineCommand)).state
            assertGame()
            val log = fixture.log()
            assertEquals(receipt, assertIs<UndoCommandResult.Recorded>(events.undo(fixture.match, command, LINEUPS)).response)
            assertEquals(log, fixture.log())
            assertEquals(state, assertIs<Transition.Applied>(apply(state, engineCommand)).state)
            rows.add(mapOf("step" to "UNDO + retry", "backend" to receipt.outcome.name, "engine" to "APPLIED",
                "receiptStable" to true, "gameplayRevision" to log.logRevision))
        }

        fun start(id: UUID, n: Long, side: String? = null, expected: Rejection? = null) =
            startAt(id, SHADOW_START.plusSeconds(n), side, expected)

        fun startAt(id: UUID, time: Instant, side: String?, expected: Rejection? = null): MatchAnnouncementService.StartResult? {
            val team = side?.let { fixture.teamIds[if (it == "W") 0 else 1] }
            return compare("START", expected, { calls.start(fixture.match, id, team, time) }) {
                Command.StartAnnouncement(id.announcement(), team?.let { TeamId(it.toString()) }, time.engineTime())
            }
        }

        fun end(id: UUID, n: Long, expected: Rejection? = null) =
            compare("END", expected, { calls.end(fixture.match, id, SHADOW_START.plusSeconds(n)) }) {
                Command.EndAnnouncement(id.announcement(), SHADOW_START.plusSeconds(n).engineTime())
            }

        fun cancel(id: UUID): Instant? = compare("CANCEL", null, { calls.cancel(fixture.match, id) }) { receipt ->
            Command.CancelAnnouncement(id.announcement(), requireNotNull(receipt).engineTime())
        }

        fun <T> compare(step: String, expected: Rejection?, backend: () -> MatchCommandResult<T>, command: (T?) -> Command): T? {
            val log = fixture.log()
            val lineup = lineups.read(fixture.match)
            val score = fixture.score()
            val before = state
            val beforeCalls = calls.list(fixture.match)
            val reply = runCatching(backend)
            val result = reply.getOrNull()
            val value = (result as? MatchCommandResult.Success)?.value
            val invalid = (result as? MatchCommandResult.InvalidRequest)?.problem
            val conflict = reply.exceptionOrNull()?.let { assertIs<AnnouncementConflictException>(it) }
            val rawCode = conflict?.code?.name ?: invalid?.code?.name
            val detail = conflict?.detail ?: invalid?.detail
            val normalized = when (detail) {
                null -> null
                "An announcement is already open" -> ANNOUNCEMENT_ALREADY_OPEN
                "Announcement was cancelled" -> ANNOUNCEMENT_CANCELLED
                "Announcement ID already has a different start", "Announcement already has a different end" -> ANNOUNCEMENT_ID_CONFLICT
                "Announcement cannot end before it starts" -> ANNOUNCEMENT_END_BEFORE_START
                "Announcement cannot start before the match" -> ANNOUNCEMENT_BEFORE_MATCH_START
                "Announcement cannot start before the previous announcement ends" -> ANNOUNCEMENT_OVERLAP
                "Announcement team is not a team in this match" -> INVALID_ANNOUNCEMENT_TEAM
                else -> error("Unmapped Backend reason: $detail")
            }
            val engineCommand = command(value)
            val transition = apply(state, engineCommand)
            val engineReason = (transition as? Transition.Rejected)?.reason
            assertEquals(expected, normalized, step)
            val expectedCode = when (normalized) {
                ANNOUNCEMENT_ALREADY_OPEN -> "ANNOUNCEMENT_ALREADY_OPEN"
                ANNOUNCEMENT_CANCELLED, ANNOUNCEMENT_ID_CONFLICT -> "ANNOUNCEMENT_CONFLICT"
                null -> null
                else -> "INVALID_REQUEST"
            }
            assertEquals(expectedCode, rawCode)
            assertEquals(expected, engineReason, step)
            assertEquals(expected == null, result is MatchCommandResult.Success, step)
            assertEquals(expected == null, transition is Transition.Applied, step)
            state = transition.state
            if (expected != null) {
                assertEquals(before, state)
                assertEquals(beforeCalls, calls.list(fixture.match))
            }
            assertEquals(game(before), game(state))
            assertEquals(log, fixture.log())
            assertEquals(lineup, lineups.read(fixture.match))
            assertEquals(score, fixture.score())
            assertEquals(calls.list(fixture.match)?.singleOrNull { it.endedAt == null }?.id?.announcement(),
                eligible(state).openAnnouncementId)
            assertEquals(calls.list(fixture.match)?.map {
                listOf(it.id.announcement(), it.teamId?.let { team -> TeamId(team.toString()) },
                    it.startedAt.engineTime(), it.endedAt?.engineTime())
            }, state.announcements.map { listOf(it.id, it.teamId, it.startedAt, it.endedAt) })
            val (id, time) = when (engineCommand) {
                is Command.StartAnnouncement -> engineCommand.id to engineCommand.startedAt
                is Command.EndAnnouncement -> engineCommand.id to engineCommand.endedAt
                is Command.CancelAnnouncement -> engineCommand.id to engineCommand.cancelledAt
                else -> error("Expected an announcement command")
            }
            rows.add(mapOf("step" to step, "intervalId" to id.value,
                "time" to Instant.ofEpochSecond(time.epochSecond, time.nano.toLong()).toString(),
                "backend" to if (value == null) "REJECTED" else "ACCEPTED",
                "engine" to if (engineReason == null) "ACCEPTED" else "REJECTED", "backendReason" to rawCode,
                "backendDetail" to detail, "engineReason" to engineReason?.name, "normalizedReason" to normalized?.name,
                "gameplayUnchanged" to true, "sharedIntervalsEqual" to true, "backendGameplayRevision" to log.logRevision,
                "engineJournalRevision" to state.journalRevision))
            return value
        }

        fun assertHolder(role: String) = assertEquals(actor(role), state.holder)

        private fun assertGame() {
            val backendJournal = events.getAllEventsOfMatch(fixture.match, LINEUPS)
            assertEquals(backendJournal.map { it.id.toString() }, state.journal.map { it.id.value })
            assertEquals(fixture.score(), teams.map(state.score::getValue))
            val holder = backendJournal.fold(null as UUID?) { previous, event -> EventHolderPolicy.holderAfter(previous, event.event) }
            assertEquals(holder?.toString(), state.holder?.value)
            assertEquals(holder?.let(fixture.roster::get)?.toString(), state.possession?.value)
        }

        fun audit(): List<Triple<UUID, Instant, Instant>> = jdbc.query(
            """SELECT id, started_second, started_nano, cancelled_second, cancelled_nano
                FROM match_announcement_cancellations WHERE match_id = ?""",
            { row, _ -> Triple(row.getObject("id", UUID::class.java),
                Instant.ofEpochSecond(row.getLong("started_second"), row.getLong("started_nano")),
                Instant.ofEpochSecond(row.getLong("cancelled_second"), row.getLong("cancelled_nano"))) },
            fixture.match,
        )

        fun emit() = println("match-engine-announcement-matrix " +
            json.writer().without(SerializationFeature.INDENT_OUTPUT)
                .writeValueAsString(mapOf("scenario" to scenario, "steps" to rows)))
    }

    private fun game(state: MatchState) = with(state) {
        listOf(boundary, phase, score, holder, possession, receivingTeam, lineupVersion, journal, journalRevision,
            eligible(this).copy(openAnnouncementId = null))
    }

    private fun UUID.announcement() = AnnouncementId(toString())

    private companion object {
        val now = AtomicReference(SHADOW_START)
    }
}
