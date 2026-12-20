package com.github.mihanizzm.ultistats.service

import com.github.mihanizzm.ultistats.factory.EventFactory
import com.github.mihanizzm.ultistats.repository.ListPage
import com.github.mihanizzm.ultistats.repository.ListPageRequest
import com.github.mihanizzm.ultistats.repository.jpa.ListQueryRepository
import com.github.mihanizzm.ultistats.dto.request.MatchFilterRequest
import com.github.mihanizzm.ultistats.exception.EntityNotFoundException
import com.github.mihanizzm.ultistats.model.Match
import com.github.mihanizzm.ultistats.model.MatchParticipant
import com.github.mihanizzm.ultistats.model.MatchParticipantKind
import com.github.mihanizzm.ultistats.model.MatchTeam
import com.github.mihanizzm.ultistats.model.TeamScore
import com.github.mihanizzm.ultistats.model.events.StoredEvent
import com.github.mihanizzm.ultistats.model.events.scoringTeam
import com.github.mihanizzm.ultistats.realtime.MatchRealtimePublisher
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataEventRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataMatchParticipantRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataMatchRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataMatchTeamRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataPlayerRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataTeamRepository
import com.github.mihanizzm.ultistats.service.result.MatchCommandResult
import com.github.mihanizzm.ultistats.service.patch.FieldPatch
import com.github.mihanizzm.ultistats.service.patch.MatchPatch
import com.github.mihanizzm.ultistats.validation.event.EventSequenceDecision
import com.github.mihanizzm.ultistats.validation.event.EventSequencePolicy
import com.github.mihanizzm.ultistats.validation.match.MatchLifecycleDecision
import com.github.mihanizzm.ultistats.validation.match.MatchLifecyclePolicy
import com.github.mihanizzm.ultistats.validation.match.MatchProblem
import com.github.mihanizzm.ultistats.validation.match.MatchProblemCode
import com.github.mihanizzm.ultistats.repository.jpa.PointLineupRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataTeamPlayerRepository
import jakarta.transaction.Transactional
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID

// Synchronous lifecycle work receives this only after the validated finish has been flushed.
data class MatchFinishApplied internal constructor(val matchId: UUID)

@Service
class MatchServiceImpl(
    private val listQueries: ListQueryRepository,
    private val matchRepository: SpringDataMatchRepository,
    private val matchTeamRepository: SpringDataMatchTeamRepository,
    private val matchParticipantRepository: SpringDataMatchParticipantRepository,
    private val teamPlayerRepository: SpringDataTeamPlayerRepository,
    private val playerRepository: SpringDataPlayerRepository,
    private val eventRepository: SpringDataEventRepository,
    private val teamRepository: SpringDataTeamRepository,
    private val lifecyclePolicy: MatchLifecyclePolicy,
    private val sequencePolicy: EventSequencePolicy,
    private val announcements: MatchAnnouncementService,
    private val realtimePublisher: MatchRealtimePublisher,
    private val applicationEvents: ApplicationEventPublisher,
    private val pointLineups: PointLineupRepository,
    private val pointLineupEventPolicy: PointLineupEventPolicy,
    private val eventFactory: EventFactory,
    private val enginePilot: MatchEnginePilot,
) : MatchService {
    override fun get(matchId: UUID): Match? =
        matchRepository.findByIdAndDeletedAtIsNull(matchId)?.hydrate(includeEvents = true)

    override fun getOrThrow(matchId: UUID): Match = get(matchId)
        ?: throw EntityNotFoundException("Match $matchId not found")

    @Transactional
    override fun create(match: Match) {
        matchRepository.save(match)
        replaceParticipants(match.id, match.teamIds)
    }

    @Transactional
    override fun update(
        matchId: UUID,
        teamIds: List<UUID>?,
        plannedStartTimestamp: Instant?,
        playersPerTeam: Int?,
    ): MatchCommandResult<Match> = updateLocked(
        matchId,
        MatchPatch(
            teamIds = teamIds?.let { FieldPatch.Value(it) } ?: FieldPatch.Omitted,
            plannedStartTimestamp = plannedStartTimestamp?.let { FieldPatch.Value(it) } ?: FieldPatch.Omitted,
            playersPerTeam = playersPerTeam?.let { FieldPatch.Value(it) } ?: FieldPatch.Omitted,
        ),
        rejectEmptyPatch = false,
    )

    @Transactional
    override fun patch(matchId: UUID, patch: MatchPatch): MatchCommandResult<Match> =
        updateLocked(matchId, patch, rejectEmptyPatch = true)

    private fun updateLocked(
        matchId: UUID,
        patch: MatchPatch,
        rejectEmptyPatch: Boolean,
    ): MatchCommandResult<Match> {
        val match = getForUpdate(matchId)?.hydrate(includeEvents = true) ?: return MatchCommandResult.NotFound
        if (rejectEmptyPatch && patch.isEmpty()) {
            return invalidRequest("Patch request must contain at least one supported field")
        }
        val updatedTeamIds = when (val teamIds = patch.teamIds) {
            FieldPatch.Omitted -> match.teamIds
            FieldPatch.Null -> return invalidRequest("'teamIds' cannot be null")
            is FieldPatch.Value -> teamIds.value
        }
        val updatedPlayersPerTeam = when (val playersPerTeam = patch.playersPerTeam) {
            FieldPatch.Omitted -> match.playersPerTeam
            FieldPatch.Null -> return invalidRequest("'playersPerTeam' cannot be null")
            is FieldPatch.Value -> playersPerTeam.value
        }
        val updatedPlannedStartTimestamp = when (val plannedStartTimestamp = patch.plannedStartTimestamp) {
            FieldPatch.Omitted -> match.plannedStartTimestamp
            FieldPatch.Null -> null
            is FieldPatch.Value -> plannedStartTimestamp.value
        }
        invalidTeamSelection(updatedTeamIds, updatedTeamIds != match.teamIds && match.events.isNotEmpty())?.let { return it }
        invalidPlayersPerTeam(updatedPlayersPerTeam)?.let { return it }
        lifecyclePolicy.validateUpdate(match).toCommandRejection()?.let { return it }

        val updatedMatch = match.copy(
            teamIds = updatedTeamIds,
            plannedStartTimestamp = updatedPlannedStartTimestamp,
            playersPerTeam = updatedPlayersPerTeam,
        )
        matchRepository.save(updatedMatch)
        if (updatedTeamIds != match.teamIds) replaceParticipants(matchId, updatedTeamIds)
        realtimePublisher.matchChanged(matchId)
        return MatchCommandResult.Success(readHydratedForUpdate(matchId))
    }

    @Transactional
    override fun update(match: Match): MatchCommandResult<Match> =
        update(match.id, match.teamIds, match.plannedStartTimestamp, match.playersPerTeam)

    @Transactional
    override fun delete(matchId: UUID) {
        getForUpdate(matchId)?.hydrate(includeEvents = true)?.let {
            val deletedAt = Instant.now()
            eventRepository.findAllByMatchIdAndDeletedAtIsNull(matchId).forEach { event ->
                eventRepository.save(event.copy(deletedAt = deletedAt))
            }
            matchRepository.save(it.copy(deletedAt = deletedAt))
        }
    }

    override fun getAll(): List<Match> =
        matchRepository.findAllByDeletedAtIsNull().map { it.hydrate(includeEvents = false) }

    override fun findAllFiltered(filter: MatchFilterRequest): List<Match> =
        getAll().filter { match ->
            (filter.teamId == null || filter.teamId in match.teamIds) &&
                (filter.status == null || filter.status == match.status) &&
                (filter.dateFrom == null || match.plannedStartTimestamp?.let { it >= filter.dateFrom } == true) &&
                (filter.dateTo == null || match.plannedStartTimestamp?.let { it <= filter.dateTo } == true)
        }

    override fun findPage(filter: MatchFilterRequest, request: ListPageRequest): ListPage<Match> =
        listQueries.matches(filter, request).let { result ->
            result.copy(content = result.content.map { it.hydrate(includeEvents = false) })
        }

    override fun count(): Long = matchRepository.countByDeletedAtIsNull()

    override fun countFiltered(filter: MatchFilterRequest): Long = listQueries.countMatches(filter)

    @Transactional
    override fun recalculateScore(matchId: UUID) {
        // Events are the source of truth; match_teams.score is a cache for fast match lists.
        // Player-to-team attribution comes from the match roster snapshot, not the current roster.
        val match = getOrThrow(matchId)
        val scores = match.teamIds.associateWith { 0 }.toMutableMap()
        val teamByParticipantId = match.participantsByTeam.flatMap { (teamId, participants) ->
            participants.map { it.participantId to teamId }
        }.toMap() + pointLineups.slots(matchId).mapValues { it.value.teamId }
        match.events.forEach { event ->
            val teamId = event.scoringTeam(teamByParticipantId::get) ?: return@forEach
            scores.computeIfPresent(teamId) { _, score -> score + 1 }
        }
        storeEventScore(matchId, scores)
    }

    @Transactional
    override fun storeEventScore(matchId: UUID, scores: Map<UUID, Int>) {
        matchTeamRepository.findAllByMatchIdOrderByPosition(matchId).forEach {
            it.score = scores.getValue(it.teamId)
            matchTeamRepository.save(it)
        }
    }

    @Transactional
    override fun startMatch(
        matchId: UUID, timestamp: Instant, client: PointLineupClient, engineVersion: String?,
        firstPullingTeamId: UUID?,
    ): MatchCommandResult<Match> {
        val locked = getForUpdate(matchId) ?: return MatchCommandResult.NotFound
        pointLineupEventPolicy.requirePointResultClient(matchId, client)
        val match = locked.hydrate(includeEvents = true)
        lifecyclePolicy.validateStart(match, timestamp).toCommandRejection()?.let { return it }
        enginePilot.clientProblem(engineVersion)?.let { return MatchCommandResult.Conflict(it) }

        if (firstPullingTeamId == null && enginePilot.requiresFirstPullingTeam()) {
            return invalidRequest("First pulling team must be selected for an authoritative match")
        }
        if (firstPullingTeamId != null && firstPullingTeamId !in match.teamIds) {
            return invalidRequest("First pulling team must belong to the match")
        }
        matchRepository.save(match.copy(
            startedAt = timestamp,
            originalStartedAtSecond = timestamp.epochSecond,
            originalStartedAtNano = timestamp.nano,
            firstPullingTeamId = firstPullingTeamId,
        ))
        realtimePublisher.matchChanged(matchId)
        return MatchCommandResult.Success(readHydratedForUpdate(matchId))
    }

    @Transactional
    override fun endMatch(
        matchId: UUID, timestamp: Instant, client: PointLineupClient, engineVersion: String?,
    ): MatchCommandResult<Match> {
        val locked = getForUpdate(matchId) ?: return MatchCommandResult.NotFound
        pointLineupEventPolicy.requirePointResultClient(matchId, client)
        val match = locked.hydrate(includeEvents = true)
        lifecyclePolicy.validateFinish(match, timestamp).toCommandRejection()?.let { return it }
        enginePilot.clientProblem(engineVersion)?.let { return MatchCommandResult.Conflict(it) }
        val openState = if (enginePilot.selectsFullMatch(matchId)) {
            val journal = eventRepository.findAllByMatchIdAndDeletedAtIsNullOrderBySequenceNumber(matchId)
                .map { StoredEvent(it.id, it.sequenceNumber, it.toDomain()) }
            val batch = enginePilot.open(match, pointLineupEventPolicy.journal(matchId), journal, eventFactory.actorSnapshot(matchId))
            val pointEnded = batch?.pointEnded() ?: return MatchCommandResult.Conflict(enginePilot.unavailableProblem())
            if (pointEnded) null else "ENGINE_POINT_NOT_ENDED"
        } else {
            when (val sequence = sequencePolicy.validate(match.events, requirePointEnded = true)) {
                is EventSequenceDecision.Allowed -> null
                is EventSequenceDecision.Rejected -> sequence.violation.currentState
            }
        }
        if (openState != null) return MatchCommandResult.Conflict(MatchProblem(
            code = MatchProblemCode.MATCH_NOT_AT_POINT_END,
            title = "Match point is not completed",
            detail = "A match can be finished only after a completed point; current state is $openState",
            currentStatus = match.status,
            currentState = openState,
        ))

        announcements.closeAtFinish(match, timestamp)?.let { return it }
        // A synchronous finish subscriber selects the OBS source from the persisted lifecycle.
        matchRepository.saveAndFlush(match.copy(endedAt = timestamp, originalEndedAtSecond = timestamp.epochSecond, originalEndedAtNano = timestamp.nano))
        val finished = readHydratedForUpdate(matchId)
        applicationEvents.publishEvent(MatchFinishApplied(matchId))
        realtimePublisher.matchFinished(matchId)
        return MatchCommandResult.Success(finished)
    }

    @Transactional(Transactional.TxType.MANDATORY)
    override fun getForUpdate(matchId: UUID): Match? = matchRepository.findByIdForUpdate(matchId)

    private fun Match.hydrate(includeEvents: Boolean): Match {
        // The API still consumes Match as an aggregate. Rebuild its transient read fields from
        // normalized tables while avoiding the much larger event query on match-list requests.
        val matchTeams = matchTeamRepository.findAllByMatchIdOrderByPosition(id)
        val matchParticipants = matchParticipantRepository.findAllByMatchId(id)
        val events = if (includeEvents) {
            eventRepository.findAllByMatchIdAndDeletedAtIsNullOrderBySequenceNumber(id)
                .map { it.toDomain() }
                .toMutableList()
        } else {
            mutableListOf()
        }
        return copy(
            teamIds = matchTeams.map { it.teamId },
            teamNamesById = matchTeams.associate { it.teamId to it.teamName },
            teamScores = matchTeams.map { TeamScore(it.teamId, it.score) }.toMutableList(),
            participantsByTeam = matchParticipants
                .sortedWith(
                    compareBy<MatchParticipant> { it.kind == MatchParticipantKind.UNKNOWN }
                        .thenBy { it.number ?: Int.MAX_VALUE }
                        .thenBy { it.unknownSlot ?: 0 },
                )
                .groupBy { it.teamId },
            events = events,
            eventCount = if (includeEvents) events.size else
                eventRepository.countByMatchIdAndDeletedAtIsNull(id).toInt(),
        )
    }

    private fun replaceParticipants(matchId: UUID, teamIds: List<UUID>) {
        // Preserve the request order in match_teams.position and snapshot current memberships.
        // The snapshot keeps historical event attribution stable after later roster changes.
        val existingTeams = matchTeamRepository.findAllByMatchIdOrderByPosition(matchId)
        if (existingTeams.map { it.teamId } == teamIds) return
        matchParticipantRepository.deleteAllByMatchId(matchId)
        matchParticipantRepository.flush()
        matchTeamRepository.deleteAllByMatchId(matchId)
        matchTeamRepository.flush()
        val teamsById = teamRepository.findAllByIdInAndDeletedAtIsNull(teamIds).associateBy { it.id }
        matchTeamRepository.saveAll(teamIds.mapIndexed { index, teamId ->
            MatchTeam(
                matchId = matchId,
                teamId = teamId,
                teamName = teamsById.getValue(teamId).name,
                position = index + 1,
            )
        })
        val membershipsByTeam = teamIds.associateWith(teamPlayerRepository::findAllByTeamIdAndDeletedAtIsNull)
        val playersById = playerRepository.findAllByIdInAndDeletedAtIsNull(
            membershipsByTeam.values.flatten().map { it.playerId }.distinct(),
        ).associateBy { it.id }
        val participants = teamIds.flatMap { teamId ->
            val players = membershipsByTeam.getValue(teamId).mapNotNull { membership ->
                playersById[membership.playerId]?.let { player ->
                    MatchParticipant.player(
                        matchId = matchId,
                        teamId = teamId,
                        playerId = player.id,
                        firstName = player.firstName,
                        lastName = player.lastName,
                        number = membership.number,
                    )
                }
            }
            players + (1..2).map { slot -> MatchParticipant.unknown(matchId, teamId, slot) }
        }
        matchParticipantRepository.saveAll(participants)
    }

    private fun invalidTeamSelection(teamIds: List<UUID>, changingTeamsWithActiveEvents: Boolean): MatchCommandResult.InvalidRequest? =
        when {
            teamIds.size != 2 || teamIds.distinct().size != 2 -> invalidRequest(
                "A match must have exactly two distinct teams",
            )
            teamRepository.findAllByIdInAndDeletedAtIsNull(teamIds).size != teamIds.size -> invalidRequest(
                "All selected teams must exist and be active",
            )
            changingTeamsWithActiveEvents -> invalidRequest("Teams cannot be changed after events have been recorded")
            else -> null
        }

    private fun invalidPlayersPerTeam(playersPerTeam: Int?): MatchCommandResult.InvalidRequest? =
        if (playersPerTeam != null && playersPerTeam < Match.MIN_PLAYERS_PER_TEAM) {
            invalidRequest("Players per team must be at least ${Match.MIN_PLAYERS_PER_TEAM}")
        } else {
            null
        }

    private fun invalidRequest(detail: String) = MatchCommandResult.InvalidRequest(
        MatchProblem(MatchProblemCode.INVALID_REQUEST, "Invalid match request", detail),
    )

    private fun MatchLifecycleDecision.toCommandRejection(): MatchCommandResult<Nothing>? = when (this) {
        MatchLifecycleDecision.Allowed -> null
        is MatchLifecycleDecision.InvalidState -> MatchCommandResult.InvalidState(problem)
        is MatchLifecycleDecision.Conflict -> MatchCommandResult.Conflict(problem)
    }

    private fun readHydratedForUpdate(matchId: UUID): Match =
        requireNotNull(getForUpdate(matchId)) { "Locked match $matchId disappeared" }.hydrate(includeEvents = true)
}
