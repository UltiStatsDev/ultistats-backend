package com.github.mihanizzm.ultistats.obs

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.mihanizzm.ultistats.auth.security.AuthProblem
import com.github.mihanizzm.ultistats.model.MatchStatus
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataMatchRepository
import com.github.mihanizzm.ultistats.service.MatchFinishApplied
import com.github.mihanizzm.ultistats.service.MatchPauseEnding
import com.github.mihanizzm.ultistats.service.MatchPauseStarted
import io.swagger.v3.oas.annotations.media.Schema
import org.springframework.context.event.EventListener
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

private const val PANEL_NOTICE_MILLIS = 1100L

enum class ObsPresentationBinding { EXACT, AUTO }
enum class ObsPresentationKind { LEADERS, STATS, ROSTER, POINT }
enum class ObsPresentationOrigin { MANUAL, AUTO }

data class ObsPresentationRequest(
    val binding: ObsPresentationBinding,
    val expectedMatchId: UUID,
    val expectedInputRevision: String,
    @param:JsonProperty(required = true)
    @field:Schema(type = "integer", format = "int64", minimum = "0", requiredMode = Schema.RequiredMode.REQUIRED)
    val expectedSettingsRevision: Long?,
    @param:JsonProperty(required = true)
    @field:Schema(types = ["string", "null"], format = "uuid")
    val expectedGeneration: UUID?,
    val operationId: UUID,
    @field:Schema(defaultValue = "LEADERS", requiredMode = Schema.RequiredMode.NOT_REQUIRED)
    val kind: ObsPresentationKind = ObsPresentationKind.LEADERS,
)

data class ObsPhaseHideRequest(
    val binding: ObsPresentationBinding,
    val expectedMatchId: UUID,
    @param:JsonProperty(required = true)
    @field:Schema(types = ["string", "null"], format = "uuid")
    val expectedGeneration: UUID?,
    val phaseToken: String,
    val operationId: UUID,
)

data class ObsActivePhase(
    val kind: ObsPresentationKind, val startedAt: Instant, val phaseToken: String,
    val origin: ObsPresentationOrigin = ObsPresentationOrigin.AUTO,
)

@JsonInclude(JsonInclude.Include.ALWAYS)
data class ObsPresentationControl(
    val expectedInputRevision: String,
    val expectedSettingsRevision: Long,
    @field:Schema(types = ["string", "null"], format = "uuid", requiredMode = Schema.RequiredMode.REQUIRED)
    val expectedGeneration: UUID?,
    @field:Schema(types = ["string", "null"], format = "uuid", requiredMode = Schema.RequiredMode.REQUIRED)
    val activeGeneration: UUID?,
    val canShow: Boolean,
    val canShowStats: Boolean,
    val serverNow: Instant,
    @field:Schema(nullable = true, requiredMode = Schema.RequiredMode.REQUIRED)
    val activePresentation: ObsPresentationReceipt?,
    val binding: ObsPresentationBinding,
    val matchId: UUID,
    val availability: Map<ObsPresentationKind, Boolean>,
    val activePhase: ObsActivePhase?,
)

data class ObsPresentationReceipt(
    val generation: UUID, val matchId: UUID, val startedAt: Instant, val expiresAt: Instant, val pageSeconds: Int,
    val kind: ObsPresentationKind, val origin: ObsPresentationOrigin,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    @field:Schema(description = "Server epoch for panel entry. startedAt begins reading")
    val enterStartedAt: Instant? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val grid: ObsPlayerGrid? = null,
)

data class ObsRosterExit(
    val generation: UUID,
    val startsAt: Instant,
    val endsAt: Instant = startsAt.plusMillis(PLAYER_MOTION_MILLIS),
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    @field:Schema(description = "STATS or LEADERS. Omitted for player panels", allowableValues = ["STATS", "LEADERS"])
    val kind: ObsPresentationKind? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val category: String? = null,
)

data class ObsLeaderCategoryCycle(
    val category: String, val enterStartedAt: Instant, val startedAt: Instant,
    val expiresAt: Instant, val exitEndsAt: Instant,
)

data class ObsLeaderPresentation(
    val generation: UUID, val startedAt: Instant, val expiresAt: Instant, val pageSeconds: Int,
    val teams: List<ObsTeamLeaders>,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val categoryCycles: List<ObsLeaderCategoryCycle>? = null,
)

@Service
class ObsInfographicsPresentationService(
    private val jdbc: JdbcTemplate,
    private val matches: SpringDataMatchRepository,
    private val auto: ObsAutoSourceService,
    private val leaders: ObsInfographicsLeadersService,
    private val settings: ObsInfographicsSettingsService,
    private val baseService: ObsInfographicsBaseService,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
    private data class Entry(
        val generation: UUID, val matchId: UUID, val kind: ObsPresentationKind, val origin: ObsPresentationOrigin,
        val startedAt: Instant, val expiresAt: Instant?, val pageSeconds: Int?, val phaseToken: String? = null,
        val enterStartedAt: Instant? = null,
        val grid: ObsPlayerGrid? = null,
    ) {
        fun receipt() = expiresAt?.let {
            ObsPresentationReceipt(generation, matchId, startedAt, it, checkNotNull(pageSeconds), kind, origin, enterStartedAt, grid)
        }
    }

    // Object-shaped command content carries lifecycle timing. Existing arrays are read as before.
    private data class PresentationContent(
        val rosterMotion: Boolean, val priorExit: ObsRosterExit?, val leaders: List<ObsTeamLeaders>,
        val baseRosterPhaseToken: String? = null,
        val previousPauseInput: String? = null,
        @get:JsonInclude(JsonInclude.Include.NON_DEFAULT)
        val statsMotion: Boolean = false,
        @get:JsonInclude(JsonInclude.Include.NON_DEFAULT)
        val leaderMotion: Boolean = false,
        @get:JsonInclude(JsonInclude.Include.NON_NULL)
        val grid: ObsPlayerGrid? = null,
    )

    private data class Command(
        val entry: Entry, val binding: String, val ordinal: Long, val prior: UUID?,
        val input: String, val settingsRevision: Long, val hidden: Boolean, val teamsJson: String,
        val content: PresentationContent?,
    ) {
        fun active(matchId: UUID, revision: Long, now: Instant) = entry.receipt()?.takeIf {
            !hidden && it.matchId == matchId &&
                (now >= it.startedAt || it.enterStartedAt != null || content?.priorExit != null) &&
                now < it.expiresAt && (it.kind != ObsPresentationKind.LEADERS || settingsRevision == revision)
        }

        fun leaderCycles(): List<ObsLeaderCategoryCycle>? {
            if (content?.leaderMotion != true) return null
            var enter = checkNotNull(entry.enterStartedAt)
            val seconds = checkNotNull(entry.pageSeconds)
            return leaderPages(content.leaders).map { (category, pages) ->
                val read = enter.plusMillis(PLAYER_MOTION_MILLIS)
                val leave = read.plusSeconds(seconds * pages)
                ObsLeaderCategoryCycle(category, enter, read, leave, leave.plusMillis(PLAYER_MOTION_MILLIS))
                    .also { enter = it.exitEndsAt }
            }
        }

        fun exiting(now: Instant): ObsRosterExit? {
            val prior = content?.priorExit?.takeIf { now < it.endsAt }
            if (prior != null) return prior
            val end = entry.expiresAt ?: return null
            return if (!hidden && entry.enterStartedAt != null && now >= end &&
                now < end.plusMillis(PLAYER_MOTION_MILLIS)) panelExit(end, leaderCycles()?.last()?.category) else null
        }

        fun interrupt(now: Instant): ObsRosterExit? {
            exiting(now)?.let { return it }
            if (hidden || entry.enterStartedAt == null || now < entry.enterStartedAt || now >= checkNotNull(entry.expiresAt)) return null
            val cycle = leaderCycles()?.first { now < it.exitEndsAt }
            return panelExit(cycle?.expiresAt?.let { minOf(now, it) } ?: now, cycle?.category)
        }

        private fun panelExit(start: Instant, category: String? = null) = ObsRosterExit(entry.generation, start,
            kind = entry.kind.takeIf { it == ObsPresentationKind.STATS || it == ObsPresentationKind.LEADERS },
            category = category)

        fun inSelection(revision: String?) = input.substringAfter('.', "") == revision.orEmpty()

        fun stoppedLeaderExit(revision: String?, now: Instant) =
            if (hidden && inSelection(revision)) exiting(now)?.takeIf { it.kind == ObsPresentationKind.LEADERS } else null

        fun takesOverRoster(phase: ObsActivePhase?) =
            phase?.kind == ObsPresentationKind.ROSTER && content?.baseRosterPhaseToken == phase.phaseToken
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun exactLeaders(matchId: UUID) = control(matchId, null)

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun autoLeaders(): ObsAutoLeadersSnapshot {
        val selection = auto.presentationSelection()
        return ObsAutoLeadersSnapshot(selection?.let { control(it.matchId, it.revision) })
    }

    private fun control(matchId: UUID, selectionRevision: String?): ObsLeadersSnapshot {
        val now = clock.instant()
        val base = baseService.read(matchId, now)
        val ratings = leaders.exact(matchId)
        val revision = base.settings.revision
        val input = input(ratings, selectionRevision)
        val isAuto = selectionRevision != null
        val binding = binding(matchId, isAuto)
        val latest = latest(binding)
        val pause = pauseCommand(base, selectionRevision)
        val applicable = latest?.takeIf { it.appliesTo(input, pause) }
        val active = applicable?.active(matchId, revision, now) ?: pause?.pauseReceipt(base, now)
        val phase = currentPhase(base, selectionRevision)?.takeUnless {
            active != null || phaseStopped(binding, it, latest) || latest?.takesOverRoster(it) == true
        }
        val availability = ObsPresentationKind.entries.associateWith { pages(it, ratings, base) > 0 }
        return ratings.copy(teams = base.withCurrentLeaderPhotos(ratings.teams),
            presentation = ObsPresentationControl(input, revision, latest?.entry?.generation,
                active?.generation, availability.getValue(ObsPresentationKind.LEADERS), availability.getValue(ObsPresentationKind.STATS),
                now, active, if (isAuto) ObsPresentationBinding.AUTO else ObsPresentationBinding.EXACT, matchId, availability, phase))
    }

    internal data class Active(
        val leaders: ObsLeaderPresentation? = null, val stats: ObsPresentationReceipt? = null,
        val players: ObsPresentationReceipt? = null, val suppressedPhase: String? = null,
        val rosterExit: ObsRosterExit? = null,
        val recentPointPullExit: ObsRosterExit? = null,
    )

    // Called inside the original source/preview repeatable-read snapshot, after source authorization.
    internal fun effective(base: ObsInfographicsBase, isAuto: Boolean, now: Instant): Active? {
        val matchId = base.match.id
        val binding = binding(matchId, isAuto)
        val current = latest(binding)?.takeIf { it.entry.matchId == matchId }
        val receipt = current?.active(matchId, base.settings.revision, now)
        val exit = current?.exiting(now)
        val pullExit = base.automatic.recentPointPullExit
            ?.takeUnless { window -> current != null && current.entry.startedAt >= window.enterAt }
            ?.let { Active(recentPointPullExit = ObsRosterExit(it.generation, it.exitAt)) }
        if (base.latestLeaderPauseId == null && (current == null ||
                (base.automatic.current == null && receipt == null && exit == null))) return pullExit
        val selection = if (isAuto) auto.presentationSelection()?.takeIf { it.matchId == matchId } ?: return null else null
        val pause = pauseCommand(base, selection?.revision)
        val phase = currentPhase(base, selection?.revision)
        val suppressed = base.phase.kind.takeIf { phaseStopped(binding, phase, current) || current?.takesOverRoster(phase) == true }
        if (current != null && (receipt != null || exit != null) &&
            (current.entry.phaseToken != null ||
                current.stoppedLeaderExit(selection?.revision, now) != null ||
                current.appliesTo(input(leaders.exact(matchId), selection?.revision), pause))) {
            return when (receipt?.kind) {
                null -> Active(suppressedPhase = suppressed, rosterExit = exit)
                ObsPresentationKind.STATS -> Active(stats = receipt, rosterExit = exit)
                ObsPresentationKind.ROSTER, ObsPresentationKind.POINT -> Active(players = receipt, rosterExit = exit)
                ObsPresentationKind.LEADERS -> Active(leaders = leaderPresentation(base, receipt, current), rosterExit = exit)
            }
        }
        val automatic = pause?.pauseReceipt(base, now)
        val pauseExit = pauseExit(base, pause, selection?.revision, now)
        if (automatic != null) return Active(leaders = leaderPresentation(base, automatic, pause), rosterExit = pauseExit)
        return if (suppressed != null || pauseExit != null) Active(suppressedPhase = suppressed, rosterExit = pauseExit) else pullExit
    }

    private fun pauseExit(base: ObsInfographicsBase, pause: Command?, revision: String?, now: Instant): ObsRosterExit? {
        if (pause != null) return pause.exiting(now)
        return base.latestLeaderPauseId?.let { pauseCommand(base.match.id, it, revision)?.stoppedLeaderExit(revision, now) }
    }

    private fun leaderPresentation(base: ObsInfographicsBase, receipt: ObsPresentationReceipt, command: Command) =
        ObsLeaderPresentation(receipt.generation, receipt.startedAt, receipt.expiresAt, receipt.pageSeconds,
            // Ratings and page timing are frozen by the command. Media follows the live player catalog.
            base.withCurrentLeaderPhotos(command.content?.leaders ?:
                mapper.readValue(command.teamsJson, object : TypeReference<List<ObsTeamLeaders>>() {})),
            command.leaderCycles())

    private fun Command.appliesTo(currentInput: String, pause: Command?) =
        input == currentInput || (pause?.input == currentInput && pause.content?.previousPauseInput == input)

    private fun pauseCommand(base: ObsInfographicsBase, selectionRevision: String?): Command? {
        val pause = base.leaderPause ?: return null
        return pauseCommand(base.match.id, pause.id, selectionRevision)
    }

    private fun pauseCommand(matchId: UUID, pauseId: UUID, selectionRevision: String?): Command? {
        val generation = pauseGeneration(matchId, pauseId, selectionRevision != null)
        return find("generation = ?", generation)?.takeIf {
            it.entry.kind == ObsPresentationKind.LEADERS && it.entry.origin == ObsPresentationOrigin.AUTO &&
                it.inSelection(selectionRevision)
        }
    }

    private fun Command.pauseReceipt(base: ObsInfographicsBase, now: Instant): ObsPresentationReceipt? {
        val start = base.leaderPause?.startedAt ?: return null
        val receipt = entry.receipt() ?: return null
        if (content?.leaderMotion == true) return receipt.takeIf { !hidden && now < it.expiresAt }
        // Restore canonical nanoseconds after reading the command's database timestamps.
        val expiresAt = start.plusSeconds(receipt.expiresAt.epochSecond - receipt.startedAt.epochSecond)
        return receipt.copy(startedAt = start, expiresAt = expiresAt).takeIf { !hidden && now >= start && now < expiresAt }
    }

    private fun pauseGeneration(matchId: UUID, eventId: UUID, isAuto: Boolean): UUID =
        UUID.nameUUIDFromBytes("ultistats:obs:pause-leaders:$matchId:$eventId:$isAuto".toByteArray(Charsets.UTF_8))

    private fun currentPhase(base: ObsInfographicsBase, selectionRevision: String?): ObsActivePhase? {
        val phase = base.phase
        val kind = when (phase.kind) {
            "ROSTER" -> ObsPresentationKind.ROSTER
            "LINEUP" -> ObsPresentationKind.POINT
            else -> return null
        }
        val start = phase.startedAt ?: return null
        val generation = base.automatic.current?.generation ?: return null
        val token = obsInfographicsDigest("${base.match.id}|${selectionRevision ?: "EXACT"}|$kind|$generation")
        return ObsActivePhase(kind, start, token)
    }

    private fun pages(kind: ObsPresentationKind, ratings: ObsLeadersSnapshot, base: ObsInfographicsBase): Long =
        when (kind) {
            ObsPresentationKind.STATS -> if (ratings.status == MatchStatus.FINISHED) 1 else 0
            ObsPresentationKind.LEADERS -> if (ratings.status != MatchStatus.PLANNED) slots(ratings.teams) else 0
            ObsPresentationKind.ROSTER, ObsPresentationKind.POINT -> base.playerPages(kind)
        }

    // The match writer invokes this synchronously after validation and flush, under the match lock.
    // The original finish, both generation writes and their deadlines commit or roll back together.
    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    fun autoShowStats(signal: MatchFinishApplied) {
        val matchId = signal.matchId
        val exact = binding(matchId, false)
        val automatic = binding(matchId, true)
        lockBinding(exact)
        lockBinding(automatic)
        val selection = auto.presentationSelection()?.takeIf { it.matchId == matchId }
        val ratings = leaders.exact(matchId)
        check(ratings.status == MatchStatus.FINISHED)
        val policy = settings.get()
        val now = launchTime()
        for ((binding, selectionRevision) in listOf(exact to null, automatic to selection?.revision)) {
            if (binding == automatic && selectionRevision == null) continue
            val entry = panelEntry(matchId, ObsPresentationKind.STATS, ObsPresentationOrigin.AUTO, now,
                policy.statsSeconds, 1, priorExit = null)
            val content = PresentationContent(false, null, emptyList(), statsMotion = true)
            check(append(entry, UUID.randomUUID(), binding, latest(binding), input(ratings, selectionRevision),
                policy.revision, mapper.writeValueAsString(content)))
        }
    }

    // The append writer invokes this inside the match lock. Store the frozen cycle per
    // pause and binding so it cannot advance the manual command stream or restart on reads.
    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    internal fun autoShowPauseLeaders(signal: MatchPauseStarted) {
        val policy = settings.at(signal.startedAt)
        val seconds = policy.leaderPageSeconds
        val (ratings, previousInput) = leaders.read(signal.matchId, signal.previousLogRevision)
        val pages = leaderPages(ratings.teams)
        val count = pages.sumOf { it.second }
        val now = launchTime()
        if (count == 0L || now >= signal.startedAt.plusSeconds(seconds * count)) return
        val selection = auto.presentationSelection()?.takeIf { it.matchId == signal.matchId }
        for (revision in listOf(null, selection?.revision).distinct()) {
            val generation = pauseGeneration(signal.matchId, signal.eventId, revision != null)
            val launch = maxOf(now, signal.startedAt.truncatedTo(ChronoUnit.MICROS))
            val entry = panelEntry(signal.matchId, ObsPresentationKind.LEADERS, ObsPresentationOrigin.AUTO,
                launch, seconds, count, null, pages.size).copy(generation = generation)
            val priorExit = signal.priorPauseId?.let {
                pauseCommand(signal.matchId, it, revision)?.stoppedLeaderExit(revision, now)
            }
            val content = PresentationContent(false, priorExit, ratings.teams,
                previousPauseInput = previousInput?.let { input(it, revision) }, leaderMotion = true)
            // Prefix isolates the frozen cycle from EXACT/AUTO operator command ordinals.
            val storage = "P:${generation.toString().replace("-", "")}"
            check(append(entry, UUID.randomUUID(), storage, null, input(ratings, revision), policy.revision,
                mapper.writeValueAsString(content)))
        }
    }

    // The first committed resume fixes the exit, including when the resume is later undone.
    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    internal fun stopPauseLeaders(signal: MatchPauseEnding) {
        val matchId = signal.matchId
        for (binding in listOf(binding(matchId, false), binding(matchId, true))) lockBinding(binding)
        val selection = auto.presentationSelection()?.takeIf { it.matchId == matchId }
        val now = launchTime()
        val previousInput by lazy { leaders.exact(matchId).inputRevision }
        val settingsRevision by lazy { settings.get().revision }
        for (revision in listOf(null, selection?.revision).distinct()) {
            val pause = pauseCommand(matchId, signal.pauseId, revision)
            val manual = latest(binding(matchId, revision != null))?.takeIf {
                it.entry.matchId == matchId && it.content?.leaderMotion == true && !it.hidden &&
                    it.inSelection(revision) && (it.active(matchId, settingsRevision, now) != null || it.exiting(now) != null) &&
                    it.appliesTo(input(previousInput, revision), pause)
            }
            for (command in listOfNotNull(manual, pause)) {
                if (command.content?.leaderMotion == true && !command.hidden) stop(command, now)
            }
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun show(request: ObsPresentationRequest): ObsPresentationReceipt {
        if (request.expectedSettingsRevision == null || request.expectedSettingsRevision < 0 || !request.expectedInputRevision.matches(revisionPattern)) {
            throw AuthProblem(400, "OBS_PRESENTATION_INVALID_INPUT")
        }
        val isAuto = request.binding == ObsPresentationBinding.AUTO
        val binding = binding(request.expectedMatchId, isAuto)
        retry(request, binding)?.let { return it }
        // Acquire before AUTO or statistics populate the JPA persistence context.
        matches.findByIdForUpdate(request.expectedMatchId) ?: conflict("OBS_PRESENTATION_INPUT_STALE")
        lockBinding(binding)
        retry(request, binding)?.let { return it }
        val previous = latest(binding)
        if (previous?.entry?.generation != request.expectedGeneration) conflict("OBS_PRESENTATION_GENERATION_STALE")

        val selectionRevision = selectionRevision(request.expectedMatchId, isAuto)
        val ratings = leaders.exact(request.expectedMatchId)
        val revision = input(ratings, selectionRevision)
        val base = baseService.read(request.expectedMatchId, clock.instant())
        val currentSettings = base.settings
        if (revision != request.expectedInputRevision || currentSettings.revision != request.expectedSettingsRevision) {
            conflict("OBS_PRESENTATION_INPUT_STALE")
        }

        val slotCount = pages(request.kind, ratings, base)
        if (slotCount == 0L) conflict("OBS_PRESENTATION_NO_${request.kind.name}")
        val seconds = when (request.kind) {
            ObsPresentationKind.LEADERS -> currentSettings.leaderPageSeconds
            ObsPresentationKind.STATS -> currentSettings.statsSeconds
            ObsPresentationKind.ROSTER -> currentSettings.rosterPageSeconds
            ObsPresentationKind.POINT -> currentSettings.pointPageSeconds
        }
        val now = launchTime()
        val pause = pauseCommand(base, selectionRevision)
        val priorExit = previous?.takeIf { it.entry.matchId == ratings.matchId }?.let {
            it.stoppedLeaderExit(selectionRevision, now) ?: it.takeIf { it.appliesTo(revision, pause) }?.interrupt(now)
        } ?: pauseExit(base, pause, selectionRevision, now)
        val roster = request.kind == ObsPresentationKind.ROSTER
        val stats = request.kind == ObsPresentationKind.STATS
        val leader = request.kind == ObsPresentationKind.LEADERS
        val teams = if (leader) ratings.teams else emptyList()
        val grid = when (request.kind) {
            ObsPresentationKind.ROSTER -> base.grids.roster
            ObsPresentationKind.POINT -> base.grids.point
            else -> null
        }
        val entry = panelEntry(ratings.matchId, request.kind, ObsPresentationOrigin.MANUAL, now, seconds, slotCount,
            priorExit, leaderPages(teams).size).copy(grid = grid)
        val rosterPhase = currentPhase(base, selectionRevision)?.takeIf { roster && it.kind == ObsPresentationKind.ROSTER }
        val teamsJson = mapper.writeValueAsString(if (grid != null || stats || leader || priorExit != null)
            PresentationContent(roster, priorExit, teams, rosterPhase?.phaseToken, statsMotion = stats, leaderMotion = leader, grid = grid) else teams)
        if (!append(entry, request.operationId, binding, previous, revision, currentSettings.revision, teamsJson)) {
            // Global operation IDs can race across bindings even though each binding is serialized.
            return retry(request, binding) ?: conflict("OBS_PRESENTATION_GENERATION_STALE")
        }
        return checkNotNull(entry.receipt())
    }

    private fun launchTime() = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private fun panelEntry(
        matchId: UUID, kind: ObsPresentationKind, origin: ObsPresentationOrigin, now: Instant,
        seconds: Int, slots: Long, priorExit: ObsRosterExit?, leaderCategories: Int = 0,
    ): Entry {
        // Announce a fresh entry during the normal 1 s idle poll.
        val moving = kind == ObsPresentationKind.ROSTER || kind == ObsPresentationKind.STATS || leaderCategories > 0
        val start = priorExit?.endsAt ?: if (moving) now.plusMillis(PANEL_NOTICE_MILLIS) else now
        val reading = if (moving) start.plusMillis(PLAYER_MOTION_MILLIS) else start
        val gap = (leaderCategories - 1).coerceAtLeast(0) * 2 * PLAYER_MOTION_MILLIS
        return Entry(UUID.randomUUID(), matchId, kind, origin, reading, reading.plusSeconds(seconds * slots).plusMillis(gap),
            seconds, enterStartedAt = start.takeIf { moving })
    }

    private fun append(
        entry: Entry, operationId: UUID, binding: String, previous: Command?,
        revision: String, settingsRevision: Long, teamsJson: String = "[]",
    ) = jdbc.update(
        """INSERT INTO obs_infographics_presentations
           (generation, operation_id, binding, ordinal, prior_generation, match_id, input_revision, settings_revision,
            started_at, expires_at, page_seconds, teams_json, kind, origin, phase_token, hidden)
           VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING""",
        entry.generation, operationId, binding, (previous?.ordinal ?: 0) + 1, previous?.entry?.generation,
        entry.matchId, revision, settingsRevision, Timestamp.from(entry.startedAt), entry.expiresAt?.let(Timestamp::from),
        entry.pageSeconds, teamsJson, entry.kind.name, entry.origin.name, entry.phaseToken, entry.phaseToken != null,
    ) == 1

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun hide(generation: UUID) {
        val command = find("generation = ?", generation)?.takeIf { it.entry.phaseToken == null } ?: conflict("OBS_PRESENTATION_GENERATION_STALE")
        if (command.entry.kind == ObsPresentationKind.LEADERS && command.entry.origin == ObsPresentationOrigin.AUTO) {
            hidePauseLeader(command)
            return
        }
        lockBinding(command.binding)
        val current = latest(command.binding)?.takeIf { it.entry.generation == generation }
            ?: conflict("OBS_PRESENTATION_GENERATION_STALE")
        if (current.hidden) return
        stop(current, launchTime())
    }

    private fun stop(command: Command, now: Instant) {
        val content = command.content
        val teamsJson = if (command.entry.enterStartedAt != null && content != null)
            mapper.writeValueAsString(content.copy(priorExit = command.interrupt(now))) else command.teamsJson
        jdbc.update("UPDATE obs_infographics_presentations SET hidden = TRUE, teams_json = ? WHERE generation = ?",
            teamsJson, command.entry.generation)
    }

    private fun hidePauseLeader(command: Command) {
        val (generation, matchId) = command.entry
        if (command.hidden) return
        val isAuto = '.' in command.input
        val binding = binding(matchId, isAuto)
        matches.findByIdForUpdate(matchId) ?: conflict("OBS_PRESENTATION_GENERATION_STALE")
        lockBinding(binding)
        val current = find("generation = ?", generation) ?: conflict("OBS_PRESENTATION_GENERATION_STALE")
        if (current.hidden) return
        val now = clock.instant()
        val base = baseService.read(matchId, now)
        val selectionRevision = if (isAuto) auto.presentationSelection()?.takeIf { it.matchId == matchId }?.revision
            ?: conflict("OBS_PRESENTATION_GENERATION_STALE") else null
        val pause = pauseCommand(base, selectionRevision)
        if (pause?.entry?.generation != generation || (pause.pauseReceipt(base, now) == null && pause.exiting(now) == null)) {
            conflict("OBS_PRESENTATION_GENERATION_STALE")
        }
        val manual = latest(binding)
        if (manual?.active(matchId, base.settings.revision, now) != null &&
            manual.appliesTo(input(leaders.exact(matchId), selectionRevision), pause)) {
            conflict("OBS_PRESENTATION_GENERATION_STALE")
        }
        stop(current, launchTime())
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun hidePhase(request: ObsPhaseHideRequest) {
        if (!phaseTokenPattern.matches(request.phaseToken)) throw AuthProblem(400, "OBS_PRESENTATION_INVALID_INPUT")
        val isAuto = request.binding == ObsPresentationBinding.AUTO
        val binding = binding(request.expectedMatchId, isAuto)
        if (retriedPhaseHide(request, binding)) return
        matches.findByIdForUpdate(request.expectedMatchId) ?: conflict("OBS_PRESENTATION_INPUT_STALE")
        lockBinding(binding)
        if (retriedPhaseHide(request, binding)) return
        val previous = latest(binding)
        if (previous?.entry?.generation != request.expectedGeneration) conflict("OBS_PRESENTATION_GENERATION_STALE")

        val selectionRevision = selectionRevision(request.expectedMatchId, isAuto)
        val now = launchTime()
        val base = baseService.read(request.expectedMatchId, now)
        val phase = currentPhase(base, selectionRevision)?.takeIf { it.phaseToken == request.phaseToken }
            ?: conflict("OBS_PRESENTATION_PHASE_STALE")
        val revision = input(leaders.exact(request.expectedMatchId), selectionRevision)
        val pause = pauseCommand(base, selectionRevision)
        if (phaseStopped(binding, phase, previous) || pause?.pauseReceipt(base, now) != null ||
            previous?.takeIf { it.appliesTo(revision, pause) }?.active(request.expectedMatchId, base.settings.revision, now) != null) {
            conflict("OBS_PRESENTATION_PHASE_STALE")
        }
        val entry = Entry(UUID.randomUUID(), request.expectedMatchId, phase.kind, ObsPresentationOrigin.MANUAL,
            now, null, null, phase.phaseToken)
        val outgoing = base.automatic.stop(now)
        val teamsJson = mapper.writeValueAsString(PresentationContent(false, outgoing, emptyList()))
        if (!append(entry, request.operationId, binding, previous, revision, base.settings.revision, teamsJson) &&
            !retriedPhaseHide(request, binding)) conflict("OBS_PRESENTATION_GENERATION_STALE")
    }

    private fun phaseStopped(binding: String, phase: ObsActivePhase?, latest: Command?): Boolean {
        if (phase == null || latest == null) return false
        if (latest.entry.phaseToken == phase.phaseToken) return true
        return jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM obs_infographics_presentations WHERE binding = ? AND phase_token = ?)",
            Boolean::class.java, binding, phase.phaseToken,
        ) == true
    }

    private fun retriedPhaseHide(request: ObsPhaseHideRequest, binding: String): Boolean =
        find("operation_id = ?", request.operationId)?.let {
            if (it.binding != binding || it.entry.matchId != request.expectedMatchId ||
                it.prior != request.expectedGeneration || it.entry.phaseToken != request.phaseToken) {
                conflict("OBS_PRESENTATION_OPERATION_CONFLICT")
            }
            true
        } ?: false

    private fun retry(request: ObsPresentationRequest, binding: String): ObsPresentationReceipt? =
        find("operation_id = ?", request.operationId)?.let {
            if (it.binding != binding || it.entry.matchId != request.expectedMatchId || it.prior != request.expectedGeneration ||
                it.input != request.expectedInputRevision || it.settingsRevision != request.expectedSettingsRevision ||
                it.entry.kind != request.kind || it.entry.origin != ObsPresentationOrigin.MANUAL || it.entry.phaseToken != null) {
                conflict("OBS_PRESENTATION_OPERATION_CONFLICT")
            }
            checkNotNull(it.entry.receipt())
        }

    private fun selectionRevision(matchId: UUID, isAuto: Boolean): String? =
        if (isAuto) auto.presentationSelection()?.takeIf { it.matchId == matchId }?.revision
            ?: conflict("OBS_PRESENTATION_INPUT_STALE") else null

    private fun input(ratings: ObsLeadersSnapshot, selection: String?) = input(ratings.inputRevision, selection)

    private fun input(ratingRevision: String, selection: String?) =
        if (selection == null) ratingRevision else "$ratingRevision.$selection"

    private fun slots(teams: List<ObsTeamLeaders>) =
        leaderPages(teams).sumOf { it.second }

    private fun binding(matchId: UUID, isAuto: Boolean) = if (isAuto) "AUTO" else matchId.toString()

    private fun lockBinding(binding: String) {
        jdbc.update("INSERT INTO obs_infographics_presentation_bindings (binding) VALUES (?) ON CONFLICT DO NOTHING", binding)
        jdbc.queryForObject("SELECT binding FROM obs_infographics_presentation_bindings WHERE binding = ? FOR UPDATE", String::class.java, binding)
    }

    private fun latest(binding: String) = find("binding = ? ORDER BY ordinal DESC LIMIT 1", binding)

    private fun find(predicate: String, value: Any) = jdbc.query(
        "SELECT * FROM obs_infographics_presentations WHERE $predicate",
        { rs, _ ->
            val teamsJson = rs.getString("teams_json")
            val content = teamsJson.takeIf { it.startsWith("{") }?.let { mapper.readValue(it, PresentationContent::class.java) }
            val start = rs.getTimestamp("started_at").toInstant()
            val entry = Entry(rs.getObject("generation", UUID::class.java), rs.getObject("match_id", UUID::class.java),
                ObsPresentationKind.valueOf(rs.getString("kind")), ObsPresentationOrigin.valueOf(rs.getString("origin")),
                start, rs.getTimestamp("expires_at")?.toInstant(),
                rs.getObject("page_seconds", Int::class.javaObjectType), rs.getString("phase_token"),
                start.minusMillis(PLAYER_MOTION_MILLIS).takeIf { content?.let { it.rosterMotion || it.statsMotion || it.leaderMotion } == true },
                content?.grid)
            Command(entry, rs.getString("binding"), rs.getLong("ordinal"), rs.getObject("prior_generation", UUID::class.java),
                rs.getString("input_revision"), rs.getLong("settings_revision"), rs.getBoolean("hidden"), teamsJson, content)
        }, value,
    ).singleOrNull()

    private fun conflict(code: String): Nothing = throw AuthProblem(409, code)

    private companion object {
        fun leaderPages(teams: List<ObsTeamLeaders>) = listOf(
            "attack" to (teams.maxOfOrNull { it.attack.size.toLong() } ?: 0),
            "defense" to (teams.maxOfOrNull { it.defense.size.toLong() } ?: 0),
        ).filter { it.second > 0 }

        val phaseTokenPattern = Regex("[0-9a-f]{64}")
        val revisionPattern = Regex("[0-9a-f]{64}(\\.[0-9a-f]{64})?")
    }
}
