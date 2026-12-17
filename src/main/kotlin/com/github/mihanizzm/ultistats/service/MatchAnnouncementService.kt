package com.github.mihanizzm.ultistats.service

import com.github.mihanizzm.ultistats.exception.AnnouncementConflictCode
import com.github.mihanizzm.ultistats.exception.AnnouncementConflictException
import com.github.mihanizzm.ultistats.model.Match
import com.github.mihanizzm.ultistats.model.MatchAnnouncement
import com.github.mihanizzm.ultistats.model.MatchStatus
import com.github.mihanizzm.ultistats.realtime.MatchRealtimePublisher
import com.github.mihanizzm.ultistats.repository.jpa.MatchAnnouncementRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataMatchRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataMatchTeamRepository
import com.github.mihanizzm.ultistats.service.result.MatchCommandResult
import com.github.mihanizzm.ultistats.validation.match.MatchProblem
import com.github.mihanizzm.ultistats.validation.match.MatchProblemCode
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.util.UUID

@Service
class MatchAnnouncementService internal constructor(
    private val matches: SpringDataMatchRepository,
    private val teams: SpringDataMatchTeamRepository,
    private val announcements: MatchAnnouncementRepository,
    private val realtime: MatchRealtimePublisher,
    private val clock: Clock,
    private val enginePilot: MatchEnginePilot,
    private val pilotRules: ObjectProvider<AnnouncementPilotRules>,
    @Value("\${ultistats.announcements.write-enabled:false}") val startEnabled: Boolean,
) {
    data class StartResult(val interval: MatchAnnouncement, val created: Boolean)

    private val log = LoggerFactory.getLogger(javaClass)

    @Transactional(readOnly = true)
    fun list(matchId: UUID): List<MatchAnnouncement>? =
        matches.findByIdAndDeletedAtIsNull(matchId)?.let { announcements.list(matchId) }

    @Transactional
    fun start(
        matchId: UUID, id: UUID, teamId: UUID?, startedAt: Instant, engineVersion: String? = null,
    ): MatchCommandResult<StartResult> {
        val match = matches.findByIdForUpdate(matchId) ?: return MatchCommandResult.NotFound
        rejectCancelled(matchId, id)
        val intervals = announcements.list(matchId)
        intervals.firstOrNull { it.id == id }?.let { existing ->
            if (existing.startTeamId == teamId && existing.startedAt == startedAt) {
                return MatchCommandResult.Success(StartResult(existing, created = false))
            }
            throw AnnouncementConflictException(AnnouncementConflictCode.ANNOUNCEMENT_CONFLICT, "Announcement ID already has a different start")
        }
        requireNewIntervalsEnabled()
        if (match.status != MatchStatus.IN_PROGRESS) {
            return MatchCommandResult.InvalidState(
                MatchProblem(MatchProblemCode.MATCH_NOT_IN_PROGRESS, "Match state conflict",
                    "Announcements can start only during an in-progress match", match.status),
            )
        }
        enginePilot.clientProblem(engineVersion)?.let { return MatchCommandResult.Conflict(it) }
        val interval = MatchAnnouncement(id, teamId, startedAt)
        if (enginePilot.selectsFullMatch(matchId)) {
            pilotRejection(match, AnnouncementPilotCommand.Start(interval), intervals)?.let { return it }
        } else {
            legacyStartRejection(match, interval, intervals)?.let { return it }
        }
        announcements.insert(matchId, interval)
        realtime.matchChanged(matchId)
        return MatchCommandResult.Success(StartResult(interval, created = true))
    }

    @Transactional
    fun end(matchId: UUID, id: UUID, endedAt: Instant, engineVersion: String? = null): MatchCommandResult<MatchAnnouncement> {
        val match = matches.findByIdForUpdate(matchId) ?: return MatchCommandResult.NotFound
        rejectCancelled(matchId, id)
        val existing = announcements.find(matchId, id) ?: return MatchCommandResult.NotFound
        if (existing.endedAt == endedAt) return MatchCommandResult.Success(existing)
        if (existing.endedAt != null) {
            throw AnnouncementConflictException(AnnouncementConflictCode.ANNOUNCEMENT_CONFLICT, "Announcement already has a different end")
        }
        if (match.status == MatchStatus.IN_PROGRESS) {
            enginePilot.clientProblem(engineVersion)?.let { return MatchCommandResult.Conflict(it) }
        }
        if (!enginePilot.locksFullMatch(match) && endedAt.isBefore(existing.startedAt)) {
            return invalid("Announcement cannot end before it starts")
        }
        if (match.effectiveEndedAt?.isBefore(endedAt) == true) {
            return invalid("Announcement cannot end after the match")
        }
        pilotRejection(match, AnnouncementPilotCommand.End(id, endedAt))?.let { return it }
        announcements.end(matchId, id, endedAt)
        realtime.matchChanged(matchId)
        return MatchCommandResult.Success(existing.copy(endedAt = endedAt))
    }

    @Transactional
    fun cancel(
        matchId: UUID, id: UUID, actorAccountId: UUID? = null, engineVersion: String? = null,
    ): MatchCommandResult<Instant> {
        val match = matches.findByIdForUpdate(matchId) ?: return MatchCommandResult.NotFound
        announcements.findCancelledAt(matchId, id)?.let { return MatchCommandResult.Success(it) }
        val existing = announcements.find(matchId, id) ?: return MatchCommandResult.NotFound
        if (existing.endedAt != null) {
            throw AnnouncementConflictException(
                AnnouncementConflictCode.ANNOUNCEMENT_NOT_OPEN, "Only an open announcement can be cancelled",
            )
        }
        if (!startEnabled) {
            throw AnnouncementConflictException(
                AnnouncementConflictCode.ANNOUNCEMENT_WRITE_DISABLED, "Cancelling announcements is disabled",
            )
        }
        if (match.status == MatchStatus.IN_PROGRESS) {
            enginePilot.clientProblem(engineVersion)?.let { return MatchCommandResult.Conflict(it) }
        }
        val cancelledAt = clock.instant()
        pilotRejection(match, AnnouncementPilotCommand.Cancel(id, cancelledAt))?.let { return it }
        announcements.moveToCancellationAudit(matchId, id, cancelledAt, actorAccountId)
        realtime.matchChanged(matchId)
        return MatchCommandResult.Success(cancelledAt)
    }

    @Transactional
    fun correctTeam(
        matchId: UUID, id: UUID, teamId: UUID?, expectedAttributionRevision: Long,
    ): MatchCommandResult<MatchAnnouncement> {
        val match = matches.findByIdForUpdate(matchId) ?: return MatchCommandResult.NotFound
        val existing = announcements.find(matchId, id) ?: return MatchCommandResult.NotFound
        if (!startEnabled) {
            throw AnnouncementConflictException(
                AnnouncementConflictCode.ANNOUNCEMENT_WRITE_DISABLED, "Correcting announcement teams is disabled",
            )
        }
        if (existing.endedAt == null) {
            throw AnnouncementConflictException(
                AnnouncementConflictCode.ANNOUNCEMENT_NOT_CLOSED, "Only closed announcements can be corrected",
            )
        }
        if (match.status != MatchStatus.FINISHED) {
            return MatchCommandResult.InvalidState(
                MatchProblem(MatchProblemCode.MATCH_NOT_FINISHED, "Match state conflict",
                    "Announcement teams can be corrected only after the match finishes", match.status),
            )
        }
        if (existing.attributionRevision != expectedAttributionRevision) {
            throw AnnouncementConflictException(
                AnnouncementConflictCode.ANNOUNCEMENT_ATTRIBUTION_STALE,
                "Announcement attribution changed. Read the current announcement before trying again",
            )
        }
        if (teamId != null && teams.findAllByMatchIdOrderByPosition(matchId).none { it.teamId == teamId }) {
            return invalid("Announcement team is not a team in this match")
        }
        if (existing.teamId == teamId) return MatchCommandResult.Success(existing)
        announcements.correctTeam(matchId, id, teamId)
        realtime.matchChanged(matchId)
        return MatchCommandResult.Success(existing.copy(
            teamId = teamId, attributionRevision = existing.attributionRevision + 1, originalTeamId = existing.startTeamId,
        ))
    }

    /** Called only after gameplay finish validation, under the caller's match row lock. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun closeAtFinish(match: Match, endedAt: Instant): MatchCommandResult<Nothing>? {
        val intervals = announcements.list(match.id)
        if (intervals.any { (it.endedAt ?: it.startedAt).isAfter(endedAt) }) {
            throw AnnouncementConflictException(AnnouncementConflictCode.ANNOUNCEMENT_CONFLICT, "Match cannot finish before its announcement boundary")
        }
        val open = intervals.singleOrNull { it.endedAt == null } ?: return null
        pilotRejection(match, AnnouncementPilotCommand.End(open.id, endedAt), intervals)?.let { return it }
        announcements.end(match.id, open.id, endedAt)
        return null
    }

    fun requireNewIntervalsEnabled() {
        if (!startEnabled) {
            throw AnnouncementConflictException(AnnouncementConflictCode.ANNOUNCEMENT_WRITE_DISABLED, "Starting announcements is disabled")
        }
    }

    private fun rejectCancelled(matchId: UUID, id: UUID) {
        if (announcements.findCancelledAt(matchId, id) != null) {
            throw AnnouncementConflictException(
                AnnouncementConflictCode.ANNOUNCEMENT_CONFLICT, "Announcement was cancelled",
            )
        }
    }

    private fun legacyStartRejection(
        match: Match, interval: MatchAnnouncement, intervals: List<MatchAnnouncement>,
    ): MatchCommandResult<Nothing>? {
        if (interval.teamId != null && teams.findAllByMatchIdOrderByPosition(match.id).none { it.teamId == interval.teamId }) {
            return invalid("Announcement team is not a team in this match")
        }
        if (interval.startedAt.isBefore(requireNotNull(match.effectiveStartedAt))) {
            return invalid("Announcement cannot start before the match")
        }
        if (intervals.any { it.endedAt == null }) throw alreadyOpen()
        if (intervals.any { it.endedAt?.isAfter(interval.startedAt) == true }) {
            return invalid("Announcement cannot start before the previous announcement ends")
        }
        return null
    }

    private fun pilotRejection(
        match: Match, command: AnnouncementPilotCommand, intervals: List<MatchAnnouncement>? = null,
    ): MatchCommandResult<Nothing>? {
        if (!enginePilot.locksFullMatch(match)) return null
        val unavailable = MatchCommandResult.Conflict(enginePilot.unavailableProblem())
        val matchStart = match.effectiveStartedAt ?: return unavailable
        val teamIds = teams.findAllByMatchIdOrderByPosition(match.id).map { it.teamId }
        val committed = intervals ?: announcements.list(match.id)
        val verdict = try {
            pilotRules.ifAvailable?.decide(teamIds, matchStart, committed, command)
        } catch (_: Exception) {
            log.warn("match-engine-pilot could not decide standalone announcement action={}", command.action)
            null
        } ?: return unavailable
        val decision = when (verdict) {
            AnnouncementPilotVerdict.Accepted -> "ACCEPTED"
            is AnnouncementPilotVerdict.Rejected -> verdict.reason
        }
        log.info("match-engine-pilot action={} decision={} announcementId={}", command.action, decision, command.id)
        if (verdict == AnnouncementPilotVerdict.Accepted) return null
        return when (decision) {
            "INVALID_ANNOUNCEMENT_TEAM" -> invalid("Announcement team is not a team in this match")
            "ANNOUNCEMENT_BEFORE_MATCH_START" -> invalid("Announcement cannot start before the match")
            "ANNOUNCEMENT_ALREADY_OPEN" -> throw alreadyOpen()
            "ANNOUNCEMENT_OVERLAP" -> invalid("Announcement cannot start before the previous announcement ends")
            "ANNOUNCEMENT_END_BEFORE_START" -> invalid("Announcement cannot end before it starts")
            else -> MatchCommandResult.Conflict(MatchProblem(
                MatchProblemCode.MATCH_ENGINE_PILOT_REJECTED, "Match Engine rejected the announcement", decision,
            ))
        }
    }

    private fun alreadyOpen() = AnnouncementConflictException(
        AnnouncementConflictCode.ANNOUNCEMENT_ALREADY_OPEN, "An announcement is already open",
    )

    private fun invalid(detail: String) =
        MatchCommandResult.InvalidRequest(MatchProblem(MatchProblemCode.INVALID_REQUEST, "Invalid announcement", detail))
}
