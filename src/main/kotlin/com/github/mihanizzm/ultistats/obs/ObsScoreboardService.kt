package com.github.mihanizzm.ultistats.obs

import com.fasterxml.jackson.databind.ObjectMapper
import com.github.mihanizzm.ultistats.exception.EntityNotFoundException
import com.github.mihanizzm.ultistats.exception.InvalidPatchException
import com.github.mihanizzm.ultistats.model.MatchStatus
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.repository.jpa.MatchAnnouncementRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataEventRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataMatchRepository
import com.github.mihanizzm.ultistats.validation.event.EventSequencePolicy
import com.github.mihanizzm.ultistats.validation.event.EventSequenceState
import org.springframework.context.ApplicationEventPublisher
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

@Service
class ObsScoreboardService(
    private val jdbc: JdbcTemplate,
    private val json: ObjectMapper,
    private val publisher: ApplicationEventPublisher,
    private val matches: SpringDataMatchRepository,
    private val events: SpringDataEventRepository,
    private val announcements: MatchAnnouncementRepository,
    private val sequencePolicy: EventSequencePolicy,
) {
    // Multiple reads must describe one committed match, including concurrent score/finish changes.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun snapshot(matchId: UUID): ObsScoreboardSnapshot {
        val times = jdbc.query("SELECT started_at, ended_at FROM matches WHERE id = ? AND deleted_at IS NULL",
            { rs, _ -> rs.getTimestamp(1)?.toInstant() to rs.getTimestamp(2)?.toInstant() }, matchId)
            .firstOrNull() ?: throw EntityNotFoundException("Match $matchId not found")
        return readSnapshot(matchId, times.first, times.second)
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun exactSnapshot(matchId: UUID): ObsExactScoreboardSnapshot {
        val match = matches.findByIdAndDeletedAtIsNull(matchId)
            ?: throw EntityNotFoundException("Match $matchId not found")
        val scoreboard = readSnapshot(matchId, match.effectiveStartedAt, match.effectiveEndedAt)
        val activePauses = if (match.status == MatchStatus.IN_PROGRESS) {
            activePauses(matchId, scoreboard.teams.map { it.teamId }.toSet())
        } else emptyList()
        return ObsExactScoreboardSnapshot(scoreboard, activePauses)
    }

    private fun activePauses(matchId: UUID, teamIds: Set<UUID>): List<ObsScoreboardPause> = buildList {
        eventPause(matchId, teamIds)?.let(::add)
        announcements.list(matchId).filter { it.endedAt == null }.forEach {
            add(ObsScoreboardPause(it.id, ObsScoreboardPauseType.ANNOUNCEMENT, it.startedAt))
        }
    }.sortedWith(compareBy({ it.startedAt }, { it.id }))

    private fun eventPause(matchId: UUID, teamIds: Set<UUID>): ObsScoreboardPause? {
        val rows = events.findAllByMatchIdAndDeletedAtIsNullOrderBySequenceNumber(matchId)
        var state: EventSequenceState = EventSequenceState.BeforeFirstPull
        try {
            for (row in rows) {
                // Legacy timeout rows can confirm the phase even when attribution is absent.
                val unattributedTimeout = row.teamId == null &&
                    (row.eventType == EventType.TIMEOUT_START || row.eventType == EventType.TIMEOUT_END)
                if (!unattributedTimeout) row.toDomain()
                state = sequencePolicy.transition(state, row.eventType) ?: return null
            }
        } catch (_: IllegalArgumentException) {
            return null
        }
        val (startType, pauseType) = when (state) {
            is EventSequenceState.Timeout -> EventType.TIMEOUT_START to ObsScoreboardPauseType.TIMEOUT
            EventSequenceState.Halftime -> EventType.HALFTIME_START to ObsScoreboardPauseType.HALFTIME
            is EventSequenceState.Announcement -> EventType.ANNOUNCEMENT_START to ObsScoreboardPauseType.ANNOUNCEMENT
            else -> return null
        }
        return rows.lastOrNull { it.eventType == startType }?.let { start ->
            val teamId = start.teamId?.takeIf { startType == EventType.TIMEOUT_START && it in teamIds }
            ObsScoreboardPause(start.id, pauseType, start.effectiveOccurredAt, teamId)
        }
    }

    internal fun teams(matchId: UUID): List<ObsScoreboardTeam> = jdbc.query(
        """
            SELECT mt.team_id, mt.team_name, t.photo_url, mt.score
            FROM match_teams mt JOIN teams t ON t.id = mt.team_id
            WHERE mt.match_id = ? ORDER BY mt.position
        """.trimIndent(),
        { rs, _ -> ObsScoreboardTeam(rs.getObject(1, UUID::class.java), rs.getString(2), rs.getString(3), rs.getInt(4)) },
        matchId,
    )

    private fun readSnapshot(matchId: UUID, startedAt: Instant?, endedAt: Instant?): ObsScoreboardSnapshot {
        val teams = teams(matchId)
        val profile = jdbc.query("SELECT payload FROM obs_scoreboard_profiles WHERE match_id = ?",
            { rs, _ -> json.readValue(rs.getString(1), ObsScoreboardProfile::class.java) }, matchId)
            .firstOrNull() ?: ObsScoreboardProfile()
        // A planned match may legitimately replace its teams after a profile was saved.
        // Expose only current team overrides so an unchanged admin save remains valid.
        val members = teams.map { it.teamId }.toSet()
        val currentProfile = profile.copy(
            shortNames = profile.shortNames.filterKeys { it in members },
            teamColors = profile.teamColors.filterKeys { it in members },
        )
        return ObsScoreboardSnapshot(matchId, teams, when {
            endedAt != null -> MatchStatus.FINISHED
            startedAt != null -> MatchStatus.IN_PROGRESS
            else -> MatchStatus.PLANNED
        }, startedAt, endedAt, Instant.now(), currentProfile)
    }

    @Transactional
    fun save(matchId: UUID, profile: ObsScoreboardProfile): ObsScoreboardProfile {
        // Same row lock as match team/lifecycle commands; also serializes first profile inserts.
        val exists = jdbc.query("SELECT id FROM matches WHERE id = ? AND deleted_at IS NULL FOR UPDATE",
            { rs, _ -> rs.getObject(1, UUID::class.java) }, matchId).isNotEmpty()
        if (!exists) throw EntityNotFoundException("Match $matchId not found")
        val teamIds = jdbc.query("SELECT team_id FROM match_teams WHERE match_id = ?",
            { rs, _ -> rs.getObject(1, UUID::class.java) }, matchId).toSet()
        if ((profile.shortNames.keys + profile.teamColors.keys).any { it !in teamIds }) {
            throw InvalidPatchException("Scoreboard overrides must reference teams of this match")
        }
        if (profile.shortNames.values.any { it.isBlank() || it.length > 80 || it.any(Char::isISOControl) }) {
            throw InvalidPatchException("Scoreboard short names must contain 1–80 characters without control characters")
        }
        if (profile.teamColors.values.any { !it.matches(Regex("#[0-9a-fA-F]{6}")) }) {
            throw InvalidPatchException("Scoreboard colors must use #RRGGBB")
        }
        val payload = json.writeValueAsString(profile)
        if (jdbc.update("UPDATE obs_scoreboard_profiles SET payload = ? WHERE match_id = ?", payload, matchId) == 0) {
            jdbc.update("INSERT INTO obs_scoreboard_profiles (match_id, payload) VALUES (?, ?)", matchId, payload)
        }
        publisher.publishEvent(ScoreboardProfileChanged(matchId))
        return profile
    }
}
