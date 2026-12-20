package com.github.mihanizzm.ultistats.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.github.mihanizzm.ultistats.fixture.MatchEventTestFixture
import com.github.mihanizzm.ultistats.model.Match
import com.github.mihanizzm.ultistats.model.MatchStatus
import com.github.mihanizzm.ultistats.model.Player
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import com.github.mihanizzm.ultistats.dto.response.OnePlayerEventResponse
import com.github.mihanizzm.ultistats.model.Team
import com.github.mihanizzm.ultistats.model.events.PointTimeline
import com.github.mihanizzm.ultistats.offline.PreparedCanonicalJson
import com.github.mihanizzm.ultistats.service.result.EventCommandResult
import com.github.mihanizzm.ultistats.service.result.MatchCommandResult
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestPropertySource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.Future
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import java.time.Instant
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest(properties = ["ultistats.announcements.write-enabled=true"])
@ActiveProfiles("point-lineup-h2")
@TestPropertySource(properties = ["spring.datasource.url=jdbc:h2:mem:prepared-snapshot-test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH"])
open class PreparedMatchSnapshotTest {
    @Autowired private lateinit var snapshots: PreparedMatchSnapshotService
    @Autowired private lateinit var matches: MatchService
    @Autowired private lateinit var teams: TeamService
    @Autowired private lateinit var players: PlayerService
    @Autowired private lateinit var memberships: TeamPlayerService
    @Autowired private lateinit var events: EventService
    @Autowired private lateinit var announcements: MatchAnnouncementService
    @Autowired private lateinit var mapper: ObjectMapper
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var transaction: TransactionTemplate

    @Test
    fun `lifecycle point identity highwater and independent intervals produce consistent basis`() {
        val matchId = createMatch()
        val planned = assertNotNull(snapshots.read(matchId))
        assertEquals(MatchStatus.PLANNED, planned.snapshot.position.status)
        assertNull(planned.snapshot.position.pointId)
        assertEquals(0, planned.snapshot.position.lastSequenceNumber)
        assertEquals(2, planned.snapshot.match.teams.size)
        assertTrue(planned.snapshot.match.teams.all { it.participants.size >= 2 })
        assertContentEquals(planned.snapshotBytes, snapshots.read(matchId)!!.snapshotBytes)
        assertContentEquals(planned.snapshotBytes, PreparedCanonicalJson.encode(PreparedCanonicalJson.parse(planned.snapshotBytes)))
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(planned.snapshotBytes)), planned.snapshotDigest)
        val wire = mapper.readTree(planned.snapshotBytes)
        assertTrue(wire["position"]["pointId"].isNull)
        assertTrue(wire["match"]["startedAt"].isNull)
        assertEquals(setOf("schema", "installationId", "matchId", "match", "journal", "pointLineups", "announcements",
            "slotReservations", "voiceReferences", "position", "capabilities"), wire.fieldNames().asSequence().toSet())
        assertTrue(wire["pointLineups"]["points"].isArray)
        assertTrue(wire["pointLineups"]["approvedPoints"].isArray)
        assertTrue(wire["capabilities"]["engineVersion"].isNull)

        val startedAt = Instant.parse("2026-10-15T10:00:00.123456789Z")
        assertIs<MatchCommandResult.Success<Match>>(matches.startMatch(matchId, startedAt))
        val started = snapshots.read(matchId)!!
        assertEquals(startedAt, started.snapshot.match.startedAt)
        assertEquals(PointTimeline.pointId(matchId, null), started.snapshot.position.pointId)
        assertEquals(planned.basis.journal, started.basis.journal)
        assertNotEquals(planned.basis.stateFingerprint, started.basis.stateFingerprint)
        val intervalId = UUID.randomUUID()
        assertIs<MatchCommandResult.Success<MatchAnnouncementService.StartResult>>(
            announcements.start(matchId, intervalId, null, startedAt.plusSeconds(1)),
        )
        val during = snapshots.basis(matchId, started.basis.journal)!!
        assertEquals(started.basis.journal, during.journal)
        assertNotEquals(started.basis.stateFingerprint, during.stateFingerprint)
        assertEquals(during, snapshots.read(matchId)!!.basis)
        assertIs<MatchCommandResult.Success<*>>(announcements.end(matchId, intervalId, startedAt.plusSeconds(2)))
        assertNotEquals(during.stateFingerprint, snapshots.basis(matchId, during.journal)!!.stateFingerprint)

        MatchEventTestFixture(matches, events).recordCompletedPoint(matchId, startedAt.plusSeconds(10))
        val closed = snapshots.read(matchId)!!
        val tail = closed.snapshot.journal.events.last().id
        assertEquals(PointTimeline.pointId(matchId, tail), closed.snapshot.position.pointId)
        assertEquals(tail, closed.snapshot.position.activeTailId)
        assertEquals(3, closed.snapshot.position.lastSequenceNumber)
        assertEquals(closed.basis, snapshots.basis(matchId, closed.basis.journal))
        assertIs<EventCommandResult.Success>(events.undoLast(matchId))
        val undone = snapshots.read(matchId)!!
        assertEquals(3, undone.snapshot.position.lastSequenceNumber)
        assertTrue(tail in undone.snapshot.slotReservations.usedEventIds)
        assertEquals(PointTimeline.pointId(matchId, null), undone.snapshot.position.pointId)
        assertNotEquals(closed.basis.journal, undone.basis.journal)
        assertEquals(undone.basis, snapshots.basis(matchId, closed.basis.journal))
        val prior = undone.snapshot.journal.events.last() as OnePlayerEventResponse
        val roster = matches.getOrThrow(matchId).participantsByTeam.values.single { side -> side.any { it.participantId == prior.participantId } }
        val goal = TwoPlayerEvent(prior.participantId,
            roster.first { it.participantId != prior.participantId }.participantId, startedAt.plusSeconds(12),
            EventType.GOAL)
        assertIs<EventCommandResult.Success>(events.create(goal, matchId))
        val beforeEnd = snapshots.read(matchId)!!
        assertIs<MatchCommandResult.Success<*>>(matches.endMatch(matchId, startedAt.plusSeconds(15)))
        val finished = snapshots.read(matchId)!!
        assertEquals(MatchStatus.FINISHED, finished.snapshot.position.status)
        assertNull(finished.snapshot.position.pointId)
        assertNull(finished.snapshot.position.lineupRevision)
        assertEquals(beforeEnd.basis.journal, finished.basis.journal)
        assertNotEquals(beforeEnd.basis.stateFingerprint, finished.basis.stateFingerprint)
        assertEquals(finished.basis, snapshots.basis(matchId, beforeEnd.basis.journal))
        matches.delete(matchId)
        assertNull(snapshots.read(matchId))
    }

    @Test
    fun `prepared snapshot waits on existing match lock and contains committed position`() {
        val matchId = createMatch()
        val executor = Executors.newSingleThreadExecutor()
        lateinit var pending: Future<PreparedSnapshotRead?>
        val start = Instant.parse("2026-10-15T10:00:00.123456789Z")
        try {
            transaction.executeWithoutResult {
                checkNotNull(matches.getForUpdate(matchId))
                pending = executor.submit<PreparedSnapshotRead?> { snapshots.read(matchId) }
                val postgres = jdbc.dataSource!!.connection.use { it.metaData.databaseProductName == "PostgreSQL" }
                val waiters = if (postgres) "SELECT COUNT(*) FROM pg_stat_activity WHERE cardinality(pg_blocking_pids(pid))>0 AND lower(query) LIKE '%matches%'"
                    else "SELECT COUNT(*) FROM information_schema.sessions WHERE session_state='BLOCKED' AND LOWER(executing_statement) LIKE '%matches%'"
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (jdbc.queryForObject(waiters, Int::class.java) == 0) {
                    check(!pending.isDone && System.nanoTime() < deadline) { "Prepared read did not wait for match lock" }
                    Thread.sleep(10)
                }
                assertIs<MatchCommandResult.Success<*>>(matches.startMatch(matchId, start))
                MatchEventTestFixture(matches, events).recordCompletedPoint(matchId, start.plusSeconds(10))
            }
            val result = checkNotNull(pending.get(10, TimeUnit.SECONDS))
            assertEquals(MatchStatus.IN_PROGRESS, result.snapshot.position.status)
            assertEquals(start, result.snapshot.match.startedAt)
            assertEquals(3, result.snapshot.position.lastSequenceNumber)
            assertEquals(3, result.snapshot.match.eventCount)
            assertEquals(result.snapshot.position.activeTailId, result.snapshot.journal.events.last().id)
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `roster snapshot settings and membership number changes alter basis without journal revision`() {
        val matchId = createMatch()
        val original = snapshots.read(matchId)!!
        val player = Player(UUID.randomUUID(), "Prepared", "Roster", "https://example.invalid/photo")
        players.create(player)
        val replacement = Team(UUID.randomUUID(), "Prepared replacement")
        teams.create(replacement)
        memberships.add(replacement.id, player.id, 12)
        val sides = listOf(original.snapshot.match.teams.first().teamId, replacement.id)
        assertIs<MatchCommandResult.Success<*>>(matches.update(matchId, sides, null, 3))
        val changed = snapshots.read(matchId)!!
        assertEquals(original.basis.journal, changed.basis.journal)
        assertNotEquals(original.basis.stateFingerprint, changed.basis.stateFingerprint)
        val actual = changed.snapshot.match.teams.last().participants.single { it.participantId == player.id }
        assertEquals(12, actual.number)
        assertEquals("Prepared Roster", actual.displayName)
        assertNull(actual.photoUrl)
        assertEquals(3, changed.snapshot.match.playersPerTeam)
        assertEquals(changed.basis, snapshots.basis(matchId, original.basis.journal))
        // Catalog edits alone cannot change the historical match roster or its authoritative basis.
        memberships.add(replacement.id, player.id, 13)
        assertEquals(changed.basis, snapshots.basis(matchId, changed.basis.journal))
        assertEquals(12, snapshots.read(matchId)!!.snapshot.match.teams.last().participants.single { it.participantId == player.id }.number)
        // Re-selecting the team is a real roster snapshot change, now capturing the updated number.
        assertIs<MatchCommandResult.Success<*>>(matches.update(matchId, original.snapshot.match.teams.map { it.teamId }, null, 3))
        assertIs<MatchCommandResult.Success<*>>(matches.update(matchId, sides, null, 3))
        val renumbered = snapshots.read(matchId)!!
        assertEquals(13, renumbered.snapshot.match.teams.last().participants.single { it.participantId == player.id }.number)
        assertEquals(changed.basis.journal, renumbered.basis.journal)
        assertNotEquals(changed.basis.stateFingerprint, renumbered.basis.stateFingerprint)
    }

    @Test
    fun `canonical point identity matches the shared opening vector`() {
        val fixture = UUID.fromString("2445245d-8d21-4c72-830e-0c6de9347b07")
        assertEquals(UUID.fromString("99d2a497-3ebd-3c8b-bb14-544c858c3530"), PointTimeline.pointId(fixture, null))
        assertEquals(UUID.fromString("24278c49-bc37-34a6-81a9-555ba576cf31"), PointTimeline.pointId(fixture,
            UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")))
        assertEquals(UUID.fromString("484c4dc4-862c-3bf5-bc26-6980d0321347"), PointTimeline.pointId(fixture,
            UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")))
    }

    private fun createMatch(): UUID {
        val sides = List(2) { Team(UUID.randomUUID(), "Prepared snapshot team $it") }
        sides.forEach(teams::create)
        return UUID.randomUUID().also { matches.create(Match(it, sides.map(Team::id))) }
    }
}

@ActiveProfiles("postgres-list", inheritProfiles = false)
@TestPropertySource(properties = ["spring.datasource.url=\${TEST_POSTGRES_URL}", "spring.datasource.driver-class-name=org.postgresql.Driver"])
@EnabledIfEnvironmentVariable(named = "TEST_POSTGRES_URL", matches = ".+")
class PreparedMatchSnapshotPostgresTest : PreparedMatchSnapshotTest()
