package com.github.mihanizzm.ultistats.obs

import com.fasterxml.jackson.annotation.JsonInclude
import com.github.mihanizzm.ultistats.auth.security.AuthProblem
import com.github.mihanizzm.ultistats.model.EventEntity
import com.github.mihanizzm.ultistats.model.Match
import com.github.mihanizzm.ultistats.model.MatchStatus
import com.github.mihanizzm.ultistats.model.PointLineupPlayer
import com.github.mihanizzm.ultistats.model.PointLineupTemporary
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.PointStatus
import com.github.mihanizzm.ultistats.service.PointLineupService
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataEventRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataMatchRepository
import io.swagger.v3.oas.annotations.media.Schema
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest
import java.util.HexFormat
import java.time.Clock
import java.time.Instant
import java.util.UUID

@JsonInclude(JsonInclude.Include.ALWAYS)
data class ObsInfographicsPlayer(val participantId: UUID, val name: String, val number: Int?, val photoUrl: String? = null, val temporary: Boolean = false)
data class ObsInfographicsTeam(val teamId: UUID, val name: String, val roster: List<ObsInfographicsPlayer>, val places: List<ObsInfographicsPlayer> = emptyList())
@JsonInclude(JsonInclude.Include.ALWAYS)
data class ObsInfographicsPhase(
    val kind: String, val startedAt: Instant?, val pointId: UUID? = null,
    val lineupRevision: Long? = null, val lineupStartedAt: Instant? = null, val anchorKind: String? = null,
    val pageSeconds: Int = 5, val lineupPageSeconds: Int? = null,
    val scheduled: Boolean = false,
)
data class ObsInfographicsSettings(
    val rosterPageSeconds: Int = 5, val pointPageSeconds: Int = 5, val leaderPageSeconds: Int = 5,
    val revision: Long = 0, val statsSeconds: Int = 10,
)
data class ObsInfographicsSnapshot(
    val matchId: UUID,
    val serverNow: Instant,
    val presentationRevision: String,
    val status: MatchStatus,
    val phase: ObsInfographicsPhase,
    val teams: List<ObsInfographicsTeam>,
    val settings: ObsInfographicsSettings = ObsInfographicsSettings(),
    @get:JsonInclude(JsonInclude.Include.ALWAYS)
    val leaderPresentation: ObsLeaderPresentation? = null,
    @get:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(description = "Canonical team comparisons for the selected FINISHED match", nullable = true)
    val postmatch: ObsInfographicsPostmatch? = null,
    @get:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(description = "Active timed final statistics for this binding", nullable = true)
    val statsPresentation: ObsPresentationReceipt? = null,
    @get:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(description = "Active timed roster or confirmed NEXT lineup for this binding", nullable = true)
    val playerPresentation: ObsPresentationReceipt? = null,
    @get:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(description = "Suppressed base phase of this binding", allowableValues = ["ROSTER", "LINEUP"], nullable = true)
    val suppressedPhase: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    @field:Schema(description = "Outgoing panel lifecycle, with an explicit kind for postmatch")
    val rosterExit: ObsRosterExit? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    @field:Schema(description = "Active broadcast palette with accents scoped to the current match teams.")
    val palette: ObsMatchPalette? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    @field:Schema(description = "Recently ended automatic lineup whose reading deadline was shortened by PULL")
    val recentPointPullExit: ObsRosterExit? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val previewGrids: ObsPlayerGrids? = null,
)
@JsonInclude(JsonInclude.Include.ALWAYS)
data class ObsAutoInfographicsSnapshot(
    val snapshot: ObsInfographicsSnapshot?,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    @field:Schema(description = "Server observation time when no match was selected")
    val serverNow: Instant? = null,
)

@Service
class ObsInfographicsService(
    private val presentations: ObsInfographicsPresentationService,
    private val postmatchService: ObsInfographicsPostmatchService,
    private val baseService: ObsInfographicsBaseService,
    private val keys: ObsSourceKeyService,
    private val auto: ObsAutoSourceService,
    private val clock: Clock,
    private val sharedPalette: ObsSharedPaletteService,
) {
    // The first key lookup and all selected-match reads share the original snapshot.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun exact(matchId: UUID, authorization: List<String>): ObsInfographicsSnapshot {
        keys.authorizeSource(matchId, ObsSourceKeyScope.EXACT_INFOGRAPHICS, authorization)
        return buildSnapshot(matchId)
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun auto(authorization: List<String>): ObsAutoInfographicsSnapshot {
        val observedAt = clock.instant()
        keys.authorizeSource(null, ObsSourceKeyScope.AUTO_INFOGRAPHICS, authorization)
        return buildAuto(observedAt, false)
    }

    internal fun buildAuto(preview: Boolean = false) = buildAuto(clock.instant(), preview)

    private fun buildAuto(observedAt: Instant, preview: Boolean): ObsAutoInfographicsSnapshot {
        val matchId = auto.selectMatch() ?: return ObsAutoInfographicsSnapshot(null, observedAt)
        return ObsAutoInfographicsSnapshot(buildSnapshot(matchId, isAuto = true, preview = preview))
    }

    // Staff calls also arrive inside the preview service's original repeatable-read transaction.
    internal fun buildSnapshot(matchId: UUID, isAuto: Boolean = false, preview: Boolean = false): ObsInfographicsSnapshot {
        val now = clock.instant()
        val base = baseService.read(matchId, now)
        val teamIds = base.teams.map { it.teamId }
        val postmatch = if (base.match.status == MatchStatus.FINISHED) postmatchService.finished(matchId, teamIds) else null
        val input = "${base.match.eventLogRevision}:${base.match.status}:${base.match.effectiveStartedAt}:${base.phase}:${base.teams}:${base.settings.revision}:$postmatch"
        val revision = obsInfographicsDigest(input)
        val presentation = presentations.effective(base, isAuto, now)
        val timed = presentation?.leaders != null || presentation?.stats != null || presentation?.players != null
        val exit = presentation?.rosterExit ?: base.automatic.exit.takeUnless { timed }
        val automatic = base.automatic.current?.takeUnless {
            timed || presentation?.suppressedPhase != null || (exit != null && it.enterAt < exit.endsAt)
        }?.receipt(matchId, base.phase.pageSeconds)
        return ObsInfographicsSnapshot(matchId, now, revision, base.match.status, base.phase, base.teams, base.settings,
            presentation?.leaders, postmatch, presentation?.stats, presentation?.players ?: automatic,
            presentation?.suppressedPhase, exit, palette = sharedPalette.get().forTeams(teamIds),
            recentPointPullExit = presentation?.recentPointPullExit, previewGrids = base.grids.takeIf { preview })
    }
}

internal data class ObsInfographicsBase(
    val match: Match,
    val phase: ObsInfographicsPhase,
    val teams: List<ObsInfographicsTeam>,
    val settings: ObsInfographicsSettings,
    val automatic: ObsAutomaticPlayers,
    val grids: ObsPlayerGrids,
    val canShowManualPoint: Boolean,
    val leaderPause: ObsScoreboardPause?,
    val latestLeaderPauseId: UUID?,
) {
    fun withCurrentLeaderPhotos(leaderTeams: List<ObsTeamLeaders>): List<ObsTeamLeaders> {
        val roster = teams.associate { team -> team.teamId to team.roster.associateBy { it.participantId } }
        return leaderTeams.map { team ->
            val players = roster[team.teamId].orEmpty()
            fun photos(leaders: List<ObsLeader>) = leaders.map {
                it.copy(photoUrl = players[it.participantId]?.photoUrl)
            }
            team.copy(attack = photos(team.attack), defense = photos(team.defense))
        }
    }

    fun playerPages(kind: ObsPresentationKind): Long = when (kind) {
        ObsPresentationKind.ROSTER -> teams.maxOfOrNull { grids.roster.pages(it.roster.size) } ?: 0
        ObsPresentationKind.POINT -> if (canShowManualPoint) teams.maxOfOrNull { grids.point.pages(it.places.size) } ?: 0 else 0
        else -> error("Expected a player presentation kind")
    }
}

// Admission, on-air and staff status share the canonical roster and confirmed NEXT projection.
@Service
class ObsInfographicsBaseService(
    private val settingsService: ObsInfographicsSettingsService,
    private val gridSettings: ObsPlayerGridSettings,
    private val matches: SpringDataMatchRepository,
    private val jdbc: JdbcTemplate,
    private val lineups: PointLineupService,
    private val events: SpringDataEventRepository,
    private val scoreboard: ObsScoreboardService,
) {
    internal fun read(matchId: UUID, now: Instant): ObsInfographicsBase {
        val match = matches.findByIdAndDeletedAtIsNull(matchId) ?: throw AuthProblem(404, "OBS_SOURCE_MATCH_NOT_FOUND")
        val roster = jdbc.query(
            """
                SELECT mp.participant_id, mp.team_id, mp.first_name, mp.last_name, mp.number, p.photo_url
                FROM match_participants mp
                LEFT JOIN players p ON p.id = mp.participant_id AND p.deleted_at IS NULL
                WHERE mp.match_id = ? AND mp.kind = 'PLAYER' ORDER BY mp.participant_id
            """.trimIndent(),
            { rs, _ -> rs.getObject("team_id", UUID::class.java) to ObsInfographicsPlayer(
                rs.getObject("participant_id", UUID::class.java),
                "${rs.getString("first_name")} ${rs.getString("last_name")}",
                rs.getObject("number", Int::class.javaObjectType),
                rs.getString("photo_url")?.takeIf(managedPhotoPath::matches),
            ) }, matchId,
        ).groupBy({ it.first }, { it.second })
        val teams = jdbc.query(
            "SELECT team_id, team_name FROM match_teams WHERE match_id = ? ORDER BY position",
            { rs, _ -> rs.getObject("team_id", UUID::class.java).let { ObsInfographicsTeam(it, rs.getString("team_name"), roster[it].orEmpty()) } },
            matchId,
        )
        val settings = settingsService.get()
        val startedAt = match.effectiveStartedAt
        val live = match.status == MatchStatus.IN_PROGRESS && startedAt != null
        val points = if (live) lineups.read(matchId)?.points.orEmpty() else emptyList()
        val point = points.lastOrNull()
        val selected = point?.lineup
        val journal = if (live) events.findAllByMatchIdAndDeletedAtIsNullOrderBySequenceNumber(matchId) else emptyList()
        val confirmations = if (points.any { it.lineup != null }) confirmationTimes(matchId) else emptyMap()
        val confirmation = confirmations[point?.pointId]
        val openingAt = if (point?.number == 1) startedAt else journal
            .firstOrNull { it.id == points.getOrNull(points.lastIndex - 1)?.closingEventId }?.effectiveOccurredAt
        val rosterSeconds = settingsService.at(startedAt).rosterPageSeconds
        val grids = gridSettings.history(matchId)
        val rosterGrid = grids.at(startedAt).roster
        val rosterPages = teams.maxOfOrNull { rosterGrid.pages(it.roster.size) } ?: 0
        val automatic = if (live) automaticPlayers(matchId, checkNotNull(startedAt), now,
            rosterSeconds.toLong() * rosterPages, grids, points, confirmations, journal) else ObsAutomaticPlayers()
        val current = automatic.current
        val lineupStart = selected?.let {
            current?.takeIf { it.kind == ObsPresentationKind.POINT }?.readingAt ?: confirmation ?: openingAt
        }
        val pointSeconds = (confirmation ?: openingAt)?.takeIf { selected != null }?.let { settingsService.at(it).pointPageSeconds }
        val kind = when (current?.kind) {
            ObsPresentationKind.ROSTER -> "ROSTER"
            ObsPresentationKind.POINT -> "LINEUP"
            else -> "HIDDEN"
        }
        val phase = ObsInfographicsPhase(kind, current?.readingAt, point?.pointId, selected?.revision, lineupStart,
            selected?.let { if (confirmation != null) "CONFIRMED" else "LEGACY_POINT_OPEN" },
            if (kind == "LINEUP") pointSeconds ?: settings.pointPageSeconds else rosterSeconds, pointSeconds, scheduled = true,
        )
        val projected = teams.map { team ->
            val players = team.roster.associateBy { it.participantId }
            team.copy(places = selected?.teams?.firstOrNull { it.teamId == team.teamId }?.entries.orEmpty().mapNotNull { entry ->
                when (entry) {
                    is PointLineupPlayer -> players[entry.participantId]
                    is PointLineupTemporary -> ObsInfographicsPlayer(entry.slotId, "Игрок неизвестен", null, temporary = true)
                }
            })
        }
        val latestPause = journal.lastOrNull { it.eventType == EventType.TIMEOUT_START || it.eventType == EventType.HALFTIME_START }
        return ObsInfographicsBase(match, phase, projected, settings, automatic, grids.current, selected != null && point.status == PointStatus.NEXT,
            leaderPause(matchId, journal, teams.map { it.teamId }.toSet()), latestPause?.id)
    }

    private fun leaderPause(matchId: UUID, journal: List<EventEntity>,
                            teamIds: Set<UUID>): ObsScoreboardPause? {
        // A substitution may occur during a timeout without ending it.
        val tail = journal.lastOrNull()?.eventType
        if (tail != EventType.TIMEOUT_START && tail != EventType.HALFTIME_START && tail != EventType.PLAYER_SUBSTITUTION) return null
        val pause = scoreboard.eventPause(journal, teamIds) ?: return null
        val endType = when (pause.type) {
            ObsScoreboardPauseType.TIMEOUT -> EventType.TIMEOUT_END
            ObsScoreboardPauseType.HALFTIME -> EventType.HALFTIME_END
            ObsScoreboardPauseType.ANNOUNCEMENT -> return null
        }
        val start = journal.first { it.id == pause.id }
        // A recorded resume ends the on-air cycle even if that END is later undone.
        return pause.takeUnless { events.existsByMatchIdAndEventTypeAndSequenceNumberGreaterThan(matchId, endType, start.sequenceNumber) }
    }

    private fun confirmationTimes(matchId: UUID): Map<UUID, Instant> = jdbc.query(
        "SELECT point_id, confirmed_at FROM match_point_lineups WHERE match_id = ? AND confirmed_at IS NOT NULL",
        { row, _ -> row.getObject("point_id", UUID::class.java) to row.getTimestamp("confirmed_at").toInstant() }, matchId,
    ).toMap()
}

// LocalFileStorageService creates a new UUID and one of these three suffixes on every upload.
private val managedPhotoPath = Regex("/uploads/[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.(?:jpg|png|webp)")

internal fun obsInfographicsDigest(value: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)))
