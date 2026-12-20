package com.github.mihanizzm.ultistats.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.github.mihanizzm.ultistats.dto.request.UndoEventRequest
import com.github.mihanizzm.ultistats.dto.response.UndoCommandResponse
import com.github.mihanizzm.ultistats.dto.response.UndoCommandOutcome
import com.github.mihanizzm.ultistats.dto.response.UndoCommandRejection
import com.github.mihanizzm.ultistats.model.UndoCommandReceipt
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataUndoCommandReceiptRepository
import com.github.mihanizzm.ultistats.service.result.UndoCommandResult
import com.github.mihanizzm.ultistats.dto.request.CreateEventBatchRequest
import com.github.mihanizzm.ultistats.dto.request.CreateEventRequest
import com.github.mihanizzm.ultistats.dto.request.TwoPlayerEventRequest
import com.github.mihanizzm.ultistats.dto.response.EventLogResponse
import com.github.mihanizzm.ultistats.dto.response.EventResponse
import com.github.mihanizzm.ultistats.factory.EventActorSnapshot
import com.github.mihanizzm.ultistats.factory.EventFactory
import com.github.mihanizzm.ultistats.factory.EventCreationResult
import com.github.mihanizzm.ultistats.model.EventBatchReceipt
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataEventBatchReceiptRepository
import com.github.mihanizzm.ultistats.service.result.EventBatchResult
import com.github.mihanizzm.ultistats.dto.response.realtime.MatchRealtimeOperation
import com.github.mihanizzm.ultistats.dto.request.PutPointResultRequest
import com.github.mihanizzm.ultistats.dto.response.PointResultResponse
import com.github.mihanizzm.ultistats.dto.response.TeamEventResponse
import com.github.mihanizzm.ultistats.model.EventEntity
import com.github.mihanizzm.ultistats.model.Match
import com.github.mihanizzm.ultistats.model.MatchStatus
import com.github.mihanizzm.ultistats.model.events.Event
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.StoredEvent
import com.github.mihanizzm.ultistats.model.events.PointTimeline
import com.github.mihanizzm.ultistats.model.events.TeamEvent
import com.github.mihanizzm.ultistats.realtime.MatchRealtimePublisher
import com.github.mihanizzm.ultistats.repository.jpa.PointCompletionApprovalRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataEventRepository
import com.github.mihanizzm.ultistats.repository.jpa.IntroducedPointSlot
import com.github.mihanizzm.ultistats.shadow.CurrentDecision
import com.github.mihanizzm.ultistats.shadow.MatchEngineShadow
import com.github.mihanizzm.ultistats.service.result.EventCommandResult
import com.github.mihanizzm.ultistats.service.result.MatchCommandResult
import com.github.mihanizzm.ultistats.validation.match.MatchLifecycleDecision
import com.github.mihanizzm.ultistats.validation.match.MatchLifecyclePolicy
import com.github.mihanizzm.ultistats.validation.event.EventHolderPolicy
import com.github.mihanizzm.ultistats.validation.event.EventSequenceDecision
import com.github.mihanizzm.ultistats.validation.event.EventSequencePolicy
import com.github.mihanizzm.ultistats.validation.event.EventSequenceViolation
import com.github.mihanizzm.ultistats.validation.event.FirstPickupPolicy
import com.github.mihanizzm.ultistats.validation.match.MatchProblem
import com.github.mihanizzm.ultistats.validation.match.MatchProblemCode
import jakarta.transaction.Transactional
import org.springframework.context.ApplicationEventPublisher
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional as ReadTransaction
import org.springframework.beans.factory.annotation.Value
import java.time.Clock
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.UUID

internal data class MatchPauseStarted(
    val matchId: UUID, val eventId: UUID, val startedAt: Instant, val previousLogRevision: Long?, val priorPauseId: UUID?,
)
internal data class MatchPauseEnding(val matchId: UUID, val pauseId: UUID)

@Service
class EventServiceImpl(
    private val eventRepository: SpringDataEventRepository,
    private val matchService: MatchService,
    private val lifecyclePolicy: MatchLifecyclePolicy,
    private val sequencePolicy: EventSequencePolicy,
    private val realtimePublisher: MatchRealtimePublisher,
    private val eventFactory: EventFactory,
    private val receiptRepository: SpringDataEventBatchReceiptRepository,
    private val undoReceipts: SpringDataUndoCommandReceiptRepository,
    private val objectMapper: ObjectMapper,
    private val possessionChangeWrites: PossessionChangeWrites,
    private val pointLineups: PointLineupEventPolicy,
    private val completionApprovals: PointCompletionApprovalRepository,
    private val completionHistory: PointCompletionHistoryService,
    private val clock: Clock,
    private val applicationEvents: ApplicationEventPublisher,
    private val shadow: MatchEngineShadow,
    private val enginePilot: MatchEnginePilot,
    @Value("\${ultistats.point-results.write-enabled:false}") private val pointResultWritesEnabled: Boolean,
) : EventService {
    @Transactional
    override fun create(event: Event, matchId: UUID, eventId: UUID?): EventCommandResult {
        val match = matchService.getForUpdate(matchId) ?: return EventCommandResult.NotFound
        pointLineups.requireWriteClient(matchId, PointLineupClient.LEGACY)
        if (event.type == EventType.POINT_RESULT) return EventCommandResult.BadRequest(pointResultReadOnly)
        requireDirectCreateSupported(event.type)
        return createLocked(match, event, eventId)
    }

    @Transactional
    override fun create(matchId: UUID, request: CreateEventRequest, client: PointLineupClient): EventCommandResult {
        val match = matchService.getForUpdate(matchId) ?: return EventCommandResult.NotFound
        pointLineups.requireWriteClient(matchId, client)
        if (request.type == EventType.POINT_RESULT) return EventCommandResult.BadRequest(pointResultReadOnly)
        requireDirectCreateSupported(request.type)
        val actors = eventFactory.actorSnapshot(matchId)
        return when (val created = eventFactory.createValidatedFromRequest(request, matchId, actors.teams)) {
            is EventCreationResult.Success -> createLocked(match, created.event, request.eventId, actors)
            is EventCreationResult.Invalid -> {
                shadow.factoryRejected(match, actors, request)
                EventCommandResult.BadRequest(MatchProblem(MatchProblemCode.INVALID_REQUEST, "Invalid event request", created.detail))
            }
        }
    }

    @Transactional
    override fun putPointResult(
        matchId: UUID, pointId: UUID, request: PutPointResultRequest, client: PointLineupClient, engineVersion: String?,
        occurredAt: Instant?,
    ): MatchCommandResult<PointResultResponse> {
        if (!client.supportsPointResults) throw PointResultClientRequiredException()
        val match = matchService.getForUpdate(matchId) ?: return MatchCommandResult.NotFound
        val (id, teamId, revision, sequence) = request
        fun invalid(detail: String) = MatchCommandResult.InvalidRequest(
            MatchProblem(MatchProblemCode.INVALID_REQUEST, "Invalid point result", detail),
        )
        fun conflict(code: MatchProblemCode, detail: String) =
            MatchCommandResult.Conflict(MatchProblem(code, "Point result conflict", detail))

        if (revision < 0 || sequence !in 0..Int.MAX_VALUE.toLong()) {
            return invalid("Nonnegative event log revision and sequence number are required")
        }
        val fingerprint = sha256(if (occurredAt == null) "point-result:v1|$pointId|$teamId|$revision|$sequence"
            else "point-result:v2|$pointId|$teamId|$revision|$sequence|$occurredAt")
        eventRepository.findById(id).orElse(null)?.let { existing ->
            if (existing.matchId == matchId && existing.eventType == EventType.POINT_RESULT &&
                existing.deletedAt == null && existing.creationFingerprint == fingerprint
            ) {
                val journal = activeEvents(matchId).map { it.toStored() }
                val response = pointResultResponse(match, pointId, existing.toStored(), journal, replayed = true)
                if (response != null) return MatchCommandResult.Success(response)
            }
            return MatchCommandResult.Conflict(idempotencyConflict(id))
        }
        enginePilot.clientProblem(engineVersion)?.let { return MatchCommandResult.Conflict(it) }
        if (!pointResultWritesEnabled) {
            return conflict(MatchProblemCode.POINT_RESULT_WRITE_DISABLED, "Point result writes are disabled")
        }
        if (revision != match.eventLogRevision || sequence != lastSequence(matchId).toLong()) {
            return conflict(MatchProblemCode.EVENT_LOG_STALE, "The expected event log position is stale; reload the canonical event log")
        }
        if (match.status != MatchStatus.IN_PROGRESS) {
            return MatchCommandResult.InvalidState(MatchProblem(
                MatchProblemCode.MATCH_NOT_IN_PROGRESS, "Match state conflict",
                "Point results can only be recorded while the match is in progress", match.status,
            ))
        }
        val active = activeEvents(matchId)
        val journal = active.map { it.toStored() }
        if (PointTimeline.from(matchId, match.status, journal).last().pointId != pointId) {
            return conflict(MatchProblemCode.POINT_RESULT_CONFLICT, "Only the current point can receive a result")
        }
        if (!eventFactory.hasTeam(matchId, teamId)) return invalid("The scoring team is not in this match")
        val event = TeamEvent(teamId, occurredAt ?: clock.instant(), EventType.POINT_RESULT)
        val pending = PendingEvent(id, event, requestFingerprint = fingerprint)
        val actors = if (enginePilot.selectsFullMatch(matchId)) eventFactory.actorSnapshot(matchId) else null
        return when (val appended = appendLocked(match, listOf(pending), active, actors, AppendRoute.POINT_RESULT)) {
            is AppendResult.Applied -> {
                val marker = appended.events.single()
                MatchCommandResult.Success(requireNotNull(pointResultResponse(match, pointId, marker, journal + marker, replayed = false)))
            }
            is AppendResult.LineupRejected -> throw appended.problem
            is AppendResult.Rejected -> when (val result = appended.result) {
                is EventCommandResult.InvalidState -> MatchCommandResult.InvalidState(result.problem)
                is EventCommandResult.Conflict -> MatchCommandResult.Conflict(result.problem)
                else -> error("Unexpected point result append rejection")
            }
        }
    }

    private fun pointResultResponse(
        match: Match, pointId: UUID, marker: StoredEvent, journal: List<StoredEvent>, replayed: Boolean,
    ): PointResultResponse? {
        // Include the conceptual successor even if the match was finished since this operation.
        val points = PointTimeline.from(match.id, MatchStatus.IN_PROGRESS, journal)
        val closedIndex = points.indexOfFirst { it.closingEventId == marker.id && it.pointId == pointId }
        if (closedIndex < 0) return null
        return PointResultResponse(
            replayed, EventResponse.from(marker) as TeamEventResponse, pointId,
            points[closedIndex + 1].pointId, logResponse(match, journal),
        )
    }

    private val pointResultReadOnly = MatchProblem(
        MatchProblemCode.POINT_RESULT_READ_ONLY, "Point result is read-only",
        "POINT_RESULT cannot be changed through ordinary event commands",
    )

    private fun requireDirectCreateSupported(type: EventType) {
        if (type == EventType.PLAYER_SUBSTITUTION) substitutionConflict("Use the guarded v2 event batch to record a substitution")
    }

    private fun createLocked(
        match: Match, event: Event, eventId: UUID?, actors: EventActorSnapshot? = null,
    ): EventCommandResult {
        val creationFingerprint = event.creationFingerprint()
        eventId?.let { requestedId ->
            eventRepository.findById(requestedId).orElse(null)?.let { existing ->
                // PATCH clears this immutable request fingerprint; DB timestamp rounding must not invalidate retry.
                return if (
                    existing.matchId == match.id &&
                    existing.deletedAt == null &&
                    existing.creationFingerprint == creationFingerprint
                ) {
                    EventCommandResult.Success(existing.toStored(), replayed = true)
                } else {
                    EventCommandResult.Conflict(idempotencyConflict(requestedId))
                }
            }
        }
        return when (val result = appendLocked(match, listOf(PendingEvent(eventId ?: UUID.randomUUID(), event)), actors = actors)) {
            is AppendResult.Applied -> EventCommandResult.Success(result.events.single())
            is AppendResult.Rejected -> result.result
            is AppendResult.LineupRejected -> throw result.problem
        }
    }

    @Transactional
    override fun snapshot(matchId: UUID, client: PointLineupClient, appendOnly: Boolean): EventLogResponse? {
        val match = matchService.getForUpdate(matchId) ?: return null
        val active = activeEvents(matchId)
        pointLineups.requireReadClient(matchId, active, client)
        if (!appendOnly) requireNoApprovedCompletion(matchId)
        return logResponse(match, active.map { it.toStored() })
    }

    /** Preflight before HTTP body binding. Commands also recheck under their write lock. */
    @Transactional
    override fun requirePointResultCommandClient(matchId: UUID, client: PointLineupClient, batch: Boolean) {
        if (!pointLineups.pointResultClientRequired(matchId, client)) return
        val match = matchService.getForUpdate(matchId) ?: return
        if (!pointLineups.pointResultClientRequired(matchId, client)) return
        val rejection = PointResultClientRequiredException()
        throw if (batch) rejection.forBatch(lastSequence(matchId), match.eventLogRevision) else rejection
    }

    @Transactional
    override fun appendBatch(
        matchId: UUID, request: CreateEventBatchRequest, client: PointLineupClient, engineVersion: String?,
        voice: VoiceBatchValidation?,
    ): EventBatchResult {
        val match = matchService.getForUpdate(matchId) ?: return EventBatchResult.NotFound
        val lastSequence = lastSequence(matchId)
        try {
            pointLineups.requireWriteClient(matchId, client)
        } catch (rejection: PointLineupRejectedException) {
            throw rejection.forBatch(lastSequence, match.eventLogRevision)
        } catch (rejection: PointResultClientRequiredException) {
            throw rejection.forBatch(lastSequence, match.eventLogRevision)
        }
        fun reject(
            problem: MatchProblem, index: Int? = null, badRequest: Boolean = false,
        ) = EventBatchResult.Rejected(
            problem, lastSequence, match.eventLogRevision,
            index?.let { request.events[it]?.eventId }, index, badRequest,
        )
        fun conflict(code: MatchProblemCode, detail: String, index: Int? = null) =
            reject(MatchProblem(code, "Event batch conflict", detail), index)

        if (request.expectedLastSequenceNumber == null || request.expectedLastSequenceNumber < 0 ||
            request.expectedLogRevision == null || request.expectedLogRevision < 0 ||
            request.events.isEmpty() || request.events.size > 100
        ) return reject(MatchProblem(MatchProblemCode.INVALID_REQUEST, "Invalid event batch", "Non-negative bases and 1–100 events are required"), badRequest = true)
        val seen = mutableSetOf<UUID>()
        request.events.forEachIndexed { index, event ->
            if (event?.eventId == null || !seen.add(requireNotNull(event.eventId))) {
                return reject(MatchProblem(MatchProblemCode.INVALID_REQUEST, "Invalid event batch", "Every event requires a unique client eventId"), index, true)
            }
        }
        val substitutionIndex = request.events.indexOfFirst { it?.type == EventType.PLAYER_SUBSTITUTION }
        if (substitutionIndex >= 0 && !client.supportsSubstitutions) {
            throw pointLineups.substitutionClientRequired().forBatch(
                lastSequence, match.eventLogRevision, request.events[substitutionIndex]?.eventId, substitutionIndex,
            )
        }
        val actors = eventFactory.actorSnapshot(matchId)
        val actorTeams = actors.teams.toMutableMap()
        val pending = request.events.filterNotNull().mapIndexed { index, requestEvent ->
            val id = requireNotNull(requestEvent.eventId)
            if (requestEvent.type == EventType.POINT_RESULT) return reject(pointResultReadOnly, index, badRequest = true)
            val createsReserve = requestEvent is TwoPlayerEventRequest && requestEvent.createIncomingReserve != null
            if (requestEvent is TwoPlayerEventRequest && createsReserve) {
                if (!client.supportsIncomingReserves) {
                    throw pointLineups.incomingReserveClientRequired().forBatch(lastSequence, match.eventLogRevision, id, index)
                }
                // Permit typed parsing of the incoming actor and subsequent requests. The
                // locked append validates the outgoing actor, point, and UUID before persisting.
                actorTeams[requestEvent.fromParticipantId]?.let { actorTeams.putIfAbsent(requestEvent.toParticipantId, it) }
            }
            val engineChecksTeam = enginePilot.decidesTeamRelation(matchId, requestEvent.type)
            when (val created = eventFactory.createValidatedFromRequest(
                requestEvent, matchId, actorTeams, validateTeamRelation = !engineChecksTeam,
            )) {
                is EventCreationResult.Success -> PendingEvent(id, created.event, createsReserve)
                is EventCreationResult.Invalid -> {
                    shadow.factoryRejected(match, actors, requestEvent, index)
                    return reject(MatchProblem(MatchProblemCode.INVALID_REQUEST, "Invalid event request", created.detail), index, true)
                }
            }
        }
        val existing = pending.map { eventRepository.findById(it.id).orElse(null) }
        pending.forEachIndexed { index, event ->
            val stored = existing[index]
            if (stored != null && (stored.matchId != matchId || stored.deletedAt != null ||
                    stored.creationFingerprint == null || stored.creationFingerprint != event.fingerprint())) {
                return reject(idempotencyConflict(event.id), index)
            }
        }
        val fingerprint = sha256(pending.joinToString("|") { "${it.id}:${it.fingerprint()}" })
        if (existing.any { it != null }) {
            val receipt = receiptRepository.findByMatchIdAndBaseSequenceNumberAndBaseLogRevision(
                matchId, request.expectedLastSequenceNumber, request.expectedLogRevision,
            )
            if (existing.all { it != null } && receipt?.fingerprint == fingerprint &&
                match.lastEventLogInvalidationRevision <= request.expectedLogRevision + 1 &&
                existing.withIndex().all { (index, stored) -> stored!!.sequenceNumber.toLong() == request.expectedLastSequenceNumber.toLong() + index + 1 }
            ) {
                val stored = existing.map { it!!.toStored() }
                val replay = if (enginePilot.selects(matchId)) {
                    // The original append has these exact sequence numbers and increments the base revision once.
                    EventLogResponse(stored.map(EventResponse::from), stored.last().sequenceNumber, request.expectedLogRevision + 1)
                } else logResponse(match, stored)
                return EventBatchResult.Success(replay, replayed = true)
            }
            return conflict(MatchProblemCode.EVENT_BATCH_CONFLICT, "The batch is partially applied, differs from its original request, or was invalidated by an edit; reload the canonical event log")
        }
        if (request.expectedLastSequenceNumber != lastSequence || request.expectedLogRevision != match.eventLogRevision) {
            return conflict(MatchProblemCode.EVENT_LOG_STALE, "The expected event log position is stale; reload the canonical event log")
        }
        enginePilot.clientProblem(engineVersion)?.let { return reject(it) }
        return when (val appended = appendLocked(match, pending, actors = actors, route = AppendRoute.BATCH, voice = voice)) {
            is AppendResult.LineupRejected -> throw appended.problem.forBatch(
                lastSequence, match.eventLogRevision, pending[appended.index].id, appended.index,
            )
            is AppendResult.Rejected -> {
                val problem = when (val result = appended.result) {
                    is EventCommandResult.Conflict -> result.problem
                    is EventCommandResult.InvalidState -> result.problem
                    else -> error("Unexpected append rejection")
                }
                reject(problem, appended.index)
            }
            is AppendResult.Applied -> {
                receiptRepository.save(EventBatchReceipt(
                    matchId = matchId,
                    baseSequenceNumber = request.expectedLastSequenceNumber,
                    baseLogRevision = request.expectedLogRevision,
                    fingerprint = fingerprint,
                ))
                EventBatchResult.Success(logResponse(match, appended.events))
            }
        }
    }

    private data class PendingEvent(
        val id: UUID, val event: Event, val createsReserve: Boolean = false, val requestFingerprint: String? = null,
    )
    private sealed interface AppendResult {
        data class Applied(val events: List<StoredEvent>) : AppendResult
        data class Rejected(val result: EventCommandResult, val index: Int) : AppendResult
        data class LineupRejected(val problem: PointLineupRejectedException, val index: Int) : AppendResult
    }

    private enum class AppendRoute { SINGLE, BATCH, POINT_RESULT }

    /** Shared append pipeline. Validate every prefix before the first write. Caller holds the match lock. */
    private fun appendLocked(
        match: Match, pending: List<PendingEvent>, active: List<EventEntity> = activeEvents(match.id),
        actors: EventActorSnapshot? = null, route: AppendRoute = AppendRoute.SINGLE,
        voice: VoiceBatchValidation? = null,
    ): AppendResult {
        val pilot = enginePilot.selects(match.id)
        val pilotRoute = route == AppendRoute.BATCH || route == AppendRoute.POINT_RESULT && enginePilot.selectsFullMatch(match.id)
        if (pilot && !pilotRoute) return AppendResult.Rejected(EventCommandResult.Conflict(enginePilot.scopeProblem()), 0)
        val policyMatch = match.toPolicyMatch(active)
        val lineup = pointLineups.journal(match.id)
        val prefix = active.map { it.toStored() }.toMutableList()
        val last = lastSequence(match.id)
        require(last.toLong() + pending.size <= Int.MAX_VALUE) { "Event sequence capacity exceeded" }
        val incomingSlots = mutableListOf<IntroducedPointSlot>()
        val actorTeams by lazy { actors?.teams ?: eventFactory.actorTeams(match.id) }
        val pilotBatch by lazy {
            enginePilot.open(match, lineup, prefix.toList(), actors, pending.map { it.event })
        }
        var pilotScore: Map<UUID, Int>? = null
        var pendingPull: FirstPickupPolicy.PendingPull? = if (pilot) null else prefix.fold(null, FirstPickupPolicy::after)
        var holder: UUID? = if (pilot) null else policyMatch.events.fold(null, EventHolderPolicy::holderAfter)
        pending.forEachIndexed { index, command ->
            fun observeRejected(decision: CurrentDecision) {
                shadow.appendRejected(
                    match, actors, lineup, prefix, active, incomingSlots, command.id, command.event, decision, command.createsReserve,
                )
            }
            fun writeRejected(result: EventCommandResult): AppendResult.Rejected {
                observeRejected(CurrentDecision.WRITE_REJECTED)
                return AppendResult.Rejected(result, index)
            }
            val isSubstitution = command.event.type == EventType.PLAYER_SUBSTITUTION
            if ((isSubstitution && !pointLineups.substitutionsWriteEnabled) ||
                (command.createsReserve && !pointLineups.incomingReservesWriteEnabled)) {
                observeRejected(CurrentDecision.LINEUP_REJECTED)
                return AppendResult.LineupRejected(PointLineupRejectedException(
                    PointLineupProblemCode.POINT_SUBSTITUTION_WRITE_DISABLED, "Point substitution writes are disabled",
                ), index)
            }
            possessionChangeWrites.rejection(command.event.type)?.let {
                return writeRejected(EventCommandResult.Conflict(it))
            }
            lifecyclePolicy.validateEventCreation(policyMatch, command.event.occurredAt).toCommandRejection()
                ?.let { return writeRejected(it) }
            if (pilot && !enginePilot.allows(prefix, command.event.type)) {
                return writeRejected(EventCommandResult.Conflict(enginePilot.scopeProblem()))
            }
            val sequenceError = if (pilot) null else validateSequence(policyMatch.events + command.event)
            if (sequenceError != null && !isSubstitution) return writeRejected(sequenceError)
            val introduction = try {
                if (isSubstitution) {
                    if (sequenceError != null) substitutionConflict(sequenceError.problem.detail)
                    if (lineup == null) substitutionConflict("Confirm the active point before substituting")
                }
                lineup?.validateWrite(match, prefix, command.event,
                    introductionId = command.id.takeIf { command.createsReserve },
                )
            } catch (problem: PointLineupRejectedException) {
                observeRejected(CurrentDecision.LINEUP_REJECTED)
                return AppendResult.LineupRejected(problem, index)
            }
            introduction?.let(incomingSlots::add)
            val staged = StoredEvent(command.id, last + index + 1, command.event)
            if (pilot) {
                var eligibility: VoiceRoleEligibility? = null
                val inspect: ((VoiceRoleEligibility) -> Unit)? = if (voice == null) null else { value -> eligibility = value }
                when (val verdict = enginePilot.decide(pilotBatch, staged, introduction, inspect)) {
                    is PilotVerdict.Accepted -> {
                        pilotScore = verdict.score
                        if (voice != null) {
                            val eligible = eligibility ?: return writeRejected(EventCommandResult.Conflict(enginePilot.unavailableProblem()))
                            val pointId = PointTimeline.pointId(match.id, prefix.lastOrNull { it.event.type.closesPoint }?.id)
                            val teams = actorTeams + incomingSlots.associate { it.slot.slotId to it.slot.teamId }
                            val problem = voice.validate(staged, pointId, teams, actors?.unknownTeams.orEmpty(), introduction, eligible)
                            if (problem != null) return writeRejected(EventCommandResult.Conflict(problem))
                        }
                    }
                    is PilotVerdict.Rejected -> return writeRejected(EventCommandResult.Conflict(
                        enginePilot.rejection(verdict.reason, command.event.type),
                    ))
                    null -> return writeRejected(EventCommandResult.Conflict(enginePilot.unavailableProblem()))
                }
            } else {
                if (EventHolderPolicy.mismatch(holder, command.event) != null) {
                    return writeRejected(holderMismatch(command.id, command.event.type))
                }
                FirstPickupPolicy.violation(pendingPull, staged) { actor ->
                    actorTeams[actor] ?: incomingSlots.firstOrNull { it.slot.slotId == actor }?.slot?.teamId
                }?.let { return writeRejected(firstPickupConflict(it)) }
                pendingPull = FirstPickupPolicy.after(pendingPull, staged)
                holder = EventHolderPolicy.holderAfter(holder, command.event)
            }
            policyMatch.events.add(command.event)
            prefix.add(staged)
        }
        val entities = pending.mapIndexed { index, command ->
            EventEntity.fromDomain(
                command.id, match.id, last + index + 1, command.event, command.fingerprint(),
                lineup?.slotIds.orEmpty(),
            )
        }
        // The entire batch has passed validation. Capture the OBS exit against the state
        // visible before the resume, even when the same batch changes ratings too.
        val resumed = entities.firstOrNull { it.eventType == EventType.TIMEOUT_END || it.eventType == EventType.HALFTIME_END }
        if (resumed != null) {
            val start = if (resumed.eventType == EventType.TIMEOUT_END) EventType.TIMEOUT_START else EventType.HALFTIME_START
            val previousPause = active.lastOrNull { it.eventType != EventType.PLAYER_SUBSTITUTION }
            if (previousPause?.eventType == start) applicationEvents.publishEvent(MatchPauseEnding(match.id, previousPause.id))
        }
        // Sequence numbers and validation follow request order. Acquire global UUID
        // uniqueness in one order across matches to avoid opposite-key deadlock cycles.
        pointLineups.insertIncomingSlots(match.id, incomingSlots)
        entities.sortedBy { it.id }.forEach { entity ->
            try {
                eventRepository.insert(entity)
            } catch (exception: DataIntegrityViolationException) {
                throw EventIdempotencyConflictException(entity.id, exception)
            }
        }
        pointLineups.bindIntroductions(match.id, incomingSlots)
        val previousLogRevision = match.eventLogRevision++
        val acceptedScore = pilotScore
        if (acceptedScore == null) matchService.recalculateScore(match.id)
        else matchService.storeEventScore(match.id, acceptedScore)
        val pause = entities.lastOrNull { it.eventType != EventType.PLAYER_SUBSTITUTION }
        if (pause != null && (pause.eventType == EventType.TIMEOUT_START || pause.eventType == EventType.HALFTIME_START)) {
            val priorPause = active.lastOrNull {
                it.eventType == EventType.TIMEOUT_START || it.eventType == EventType.HALFTIME_START
            }
            applicationEvents.publishEvent(MatchPauseStarted(match.id, pause.id, pause.effectiveOccurredAt,
                previousLogRevision.takeIf { entities.size == 1 }, priorPause?.id))
        }
        realtimePublisher.eventLogChanged(match.id, MatchRealtimeOperation.CREATED, entities.last().id)
        val stored = entities.map { it.toStored() }
        shadow.append(match, actors, lineup, prefix.subList(0, active.size), active, stored, entities, incomingSlots)
        return AppendResult.Applied(stored)
    }

    private fun lastSequence(matchId: UUID): Int =
        eventRepository.findFirstByMatchIdOrderBySequenceNumberDesc(matchId)?.sequenceNumber ?: 0

    private fun logResponse(match: Match, events: List<StoredEvent>) = EventLogResponse(
        events.map(EventResponse::from), lastSequence(match.id), match.eventLogRevision,
    )

    @ReadTransaction(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    override fun get(eventId: UUID, matchId: UUID, client: PointLineupClient): StoredEvent? {
        matchService.getOrThrow(matchId)
        val entity = eventRepository.findByIdAndMatchIdAndDeletedAtIsNull(eventId, matchId)
        pointLineups.requireReadClient(matchId, listOfNotNull(entity), client)
        return entity?.toStored()
    }

    @Transactional
    override fun update(
        eventId: UUID, matchId: UUID, client: PointLineupClient, update: (StoredEvent) -> Event,
    ): EventCommandResult {
        val match = matchService.getForUpdate(matchId) ?: return EventCommandResult.NotFound
        pointLineups.requireWriteClient(matchId, client)
        val existing = eventRepository.findByIdAndMatchIdAndDeletedAtIsNull(eventId, matchId)
            ?: return EventCommandResult.NotFound
        if (enginePilot.locksDirectEdits(match)) return EventCommandResult.Conflict(enginePilot.scopeProblem())
        if (existing.eventType == EventType.POINT_RESULT) return EventCommandResult.BadRequest(pointResultReadOnly)
        if (existing.eventType == EventType.PLAYER_SUBSTITUTION) substitutionConflict("A recorded substitution cannot be edited")
        val event = update(existing.toStored())
        if (event.type == EventType.POINT_RESULT) return EventCommandResult.BadRequest(pointResultReadOnly)
        if (event.type == EventType.PLAYER_SUBSTITUTION) substitutionConflict("A journal edit cannot create a substitution")
        lifecyclePolicy.validateEventUpdate(match).toCommandRejection()?.let { return it }

        require(event.type.canReplace(existing.eventType)) { "Event type can only be refined within the block family" }
        require(event.occurredAt == existing.effectiveOccurredAt) { "Event occurrence time is immutable" }
        possessionChangeWrites.rejection(event.type)?.let { return EventCommandResult.Conflict(it) }
        val active = activeEvents(matchId).map { it.toStored() }
        val lineup = pointLineups.journal(matchId)
        lineup?.validateWrite(match, active.takeWhile { it.id != eventId }, event)
        completionHistory.mutationConflict(match, active, existing.toStored(), event)?.let {
            return EventCommandResult.Conflict(it)
        }
        val proposed = active.map { if (it.id == eventId) it.copy(event = event) else it }
        lineup?.validateSubstitutionEdit(match, active, proposed)
        lineup?.validateRemainingSlots(match, proposed)
        validateSequence(proposed.map { it.event }, requirePointEnded = match.status == MatchStatus.FINISHED)?.let { return it }
        EventHolderPolicy.firstNewMismatch(active, proposed)?.let { return holderMismatch(it.id, it.event.type) }
        if (proposed.any { it.event.type == EventType.PICKUP }) {
            FirstPickupPolicy.firstNewViolation(active, proposed, eventFactory.actorTeams(matchId))
                ?.let { return firstPickupConflict(it) }
        }

        val updated = EventEntity.fromDomain(
            existing.id,
            matchId,
            existing.sequenceNumber,
            event,
            creationFingerprint = null,
            slotIds = lineup?.slotIds.orEmpty(),
        )
        eventRepository.save(updated)
        match.eventLogRevision++
        match.lastEventLogInvalidationRevision = match.eventLogRevision
        matchService.recalculateScore(matchId)
        realtimePublisher.eventLogChanged(matchId, MatchRealtimeOperation.UPDATED, updated.id)
        return EventCommandResult.Success(updated.toStored())
    }

    @Transactional
    override fun remove(eventId: UUID, matchId: UUID, client: PointLineupClient): EventCommandResult {
        val match = matchService.getForUpdate(matchId) ?: return EventCommandResult.NotFound
        pointLineups.requireWriteClient(matchId, client)
        val existing = eventRepository.findByIdAndMatchIdAndDeletedAtIsNull(eventId, matchId)
            ?: return EventCommandResult.NotFound
        if (enginePilot.locksDirectEdits(match)) return EventCommandResult.Conflict(enginePilot.scopeProblem())
        return removeLocked(match, existing)
    }

    @Transactional
    override fun undoLast(matchId: UUID, client: PointLineupClient): EventCommandResult {
        val match = matchService.getForUpdate(matchId) ?: return EventCommandResult.NotFound
        pointLineups.requireWriteClient(matchId, client)
        val existing = eventRepository.findFirstByMatchIdAndDeletedAtIsNullOrderBySequenceNumberDesc(matchId)
            ?: return EventCommandResult.NotFound
        if (enginePilot.locksDirectEdits(match)) return EventCommandResult.Conflict(enginePilot.scopeProblem())
        return when (val result = removeLocked(match, existing, undo = true)) {
            EventCommandResult.Deleted -> EventCommandResult.Success(existing.toStored())
            else -> result
        }
    }

    @Transactional
    override fun undoOutcome(matchId: UUID, commandId: UUID): UndoCommandResponse? {
        // Serialize lookup with an in-flight command holding this match lock.
        matchService.getForUpdate(matchId) ?: return null
        return undoReceipts.findByMatchIdAndCommandId(matchId, commandId)?.outcome()
    }

    // Jackson receipt encoding can throw checked JsonProcessingException after removeLocked.
    // Any failure must roll back the mutation and the durable outcome together.
    @Transactional(rollbackOn = [Exception::class])
    override fun undo(
        matchId: UUID, request: UndoEventRequest, client: PointLineupClient, engineVersion: String?,
    ): UndoCommandResult {
        val commandId = request.commandId
        val expectedTail = request.expectedLastEventId
        val expectedRevision = request.expectedLogRevision
        if (commandId == null || expectedTail == null || expectedRevision == null || expectedRevision < 0) {
            return UndoCommandResult.Invalid(MatchProblem(
                MatchProblemCode.INVALID_REQUEST, "Invalid undo command",
                "commandId, expectedLastEventId and a non-negative expectedLogRevision are required",
            ))
        }
        val match = matchService.getForUpdate(matchId) ?: return UndoCommandResult.NotFound
        pointLineups.requireWriteClient(matchId, client)
        undoReceipts.findByMatchIdAndCommandId(matchId, commandId)?.let { receipt ->
            return if (receipt.expectedLastEventId == expectedTail && receipt.expectedLogRevision == expectedRevision) {
                UndoCommandResult.Recorded(receipt.outcome())
            } else {
                UndoCommandResult.Conflict(MatchProblem(
                    MatchProblemCode.UNDO_COMMAND_CONFLICT, "Undo command identity conflict",
                    "This commandId is already bound to a different undo payload; recover the original command outcome",
                ))
            }
        }
        if (match.status == MatchStatus.IN_PROGRESS) {
            enginePilot.clientProblem(engineVersion)?.let { return UndoCommandResult.Conflict(it) }
        }
        fun record(removed: EventEntity? = null, problem: MatchProblem? = null): UndoCommandResult.Recorded {
            val response = UndoCommandResponse(
                matchId, commandId, expectedTail, expectedRevision,
                if (removed != null) UndoCommandOutcome.APPLIED else UndoCommandOutcome.REJECTED,
                match.eventLogRevision, removed?.id, removed?.sequenceNumber,
                problem?.let { UndoCommandRejection(it.code, it.detail) },
            )
            // Flush failure rolls back deletion, score, revision and AFTER_COMMIT notification too.
            undoReceipts.saveAndFlush(UndoCommandReceipt(
                matchId = matchId, commandId = commandId, expectedLastEventId = expectedTail,
                expectedLogRevision = expectedRevision, resultJson = objectMapper.writeValueAsString(response),
            ))
            return UndoCommandResult.Recorded(response)
        }
        val tail = eventRepository.findFirstByMatchIdAndDeletedAtIsNullOrderBySequenceNumberDesc(matchId)
            ?: return record(problem = MatchProblem(MatchProblemCode.UNDO_LOG_EMPTY, "Empty event log", "There is no active event to undo"))
        if (tail.id != expectedTail || match.eventLogRevision != expectedRevision) {
            return record(problem = MatchProblem(
                MatchProblemCode.EVENT_LOG_STALE, "Stale undo position",
                "The active tail or logRevision differs from the observed undo position",
            ))
        }
        return when (val result = removeLocked(match, tail, undo = true)) {
            EventCommandResult.Deleted -> record(removed = tail)
            is EventCommandResult.Conflict -> record(problem = result.problem)
            is EventCommandResult.InvalidState -> record(problem = result.problem)
            else -> error("Unexpected result while removing a locked undo tail: $result")
        }
    }

    private fun UndoCommandReceipt.outcome(): UndoCommandResponse =
        objectMapper.readValue(resultJson, UndoCommandResponse::class.java)

    /** Both deletion commands hold the match lock for selection, validation and persistence. */
    private fun removeLocked(match: Match, existing: EventEntity, undo: Boolean = false): EventCommandResult {
        if (existing.eventType == EventType.POINT_RESULT) return EventCommandResult.Conflict(pointResultReadOnly)
        val matchId = match.id
        lifecyclePolicy.validateEventDeletion(match).toCommandRejection()?.let { return it }
        val activeEntities = activeEvents(matchId)
        val active = activeEntities.map { it.toStored() }
        completionHistory.mutationConflict(match, active, existing.toStored(), replacement = null)?.let {
            return EventCommandResult.Conflict(it)
        }
        val proposed = active.filterNot { it.id == existing.id }
        val lineup = pointLineups.journal(matchId)
        lineup?.validateSubstitutionEdit(match, active, proposed)
        lineup?.validateRemainingSlots(match, proposed)
        val pilotScore = if (undo && enginePilot.selectsFullMatch(matchId) && enginePilot.locksDirectEdits(match)) {
            if (match.status == MatchStatus.FINISHED && proposed.lastOrNull()?.event?.type?.closesPoint != true) {
                return EventCommandResult.Conflict(MatchProblem(MatchProblemCode.MATCH_NOT_AT_POINT_END,
                    "Match point is not completed", "A finished match must end at a completed point"))
            }
            val batch = enginePilot.open(match, lineup, active, eventFactory.actorSnapshot(matchId))
            when (val verdict = enginePilot.decideUndo(batch, existing.toStored())) {
                is PilotVerdict.Accepted -> verdict.score
                is PilotVerdict.Rejected -> return EventCommandResult.Conflict(enginePilot.rejection(verdict.reason, existing.eventType))
                null -> return EventCommandResult.Conflict(enginePilot.unavailableProblem())
            }
        } else {
            validateSequence(proposed.map { it.event }, requirePointEnded = match.status == MatchStatus.FINISHED)?.let { return it }
            EventHolderPolicy.firstNewMismatch(active, proposed)?.let { return holderMismatch(it.id, it.event.type) }
            if (proposed.any { it.event.type == EventType.PICKUP }) {
                FirstPickupPolicy.firstNewViolation(active, proposed, eventFactory.actorTeams(matchId))
                    ?.let { return firstPickupConflict(it) }
            }
            null
        }

        eventRepository.save(existing.copy(deletedAt = Instant.now()))
        match.eventLogRevision++
        match.lastEventLogInvalidationRevision = match.eventLogRevision
        if (pilotScore == null) matchService.recalculateScore(matchId)
        else matchService.storeEventScore(matchId, pilotScore)
        realtimePublisher.eventLogChanged(matchId, MatchRealtimeOperation.DELETED, existing.id)
        if (undo) shadow.undo(match, lineup, active, activeEntities, existing.id)
        return EventCommandResult.Deleted
    }

    @ReadTransaction(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    override fun getAllEventsOfMatch(matchId: UUID, client: PointLineupClient): List<StoredEvent> {
        matchService.getOrThrow(matchId)
        val active = activeEvents(matchId)
        pointLineups.requireReadClient(matchId, active, client)
        requireNoApprovedCompletion(matchId)
        return active.map { it.toStored() }
    }

    private fun requireNoApprovedCompletion(matchId: UUID) {
        if (completionApprovals.exists(matchId)) throw PointCompletionHistoryRejected(MatchProblem(
            MatchProblemCode.POINT_COMPLETION_HISTORY_REQUIRED,
            "Approved completion history requires a newer journal",
            "Use GET /api/v3/matches/$matchId/events for complete history or GET /api/v2/matches/$matchId/events?view=append for append synchronization.",
        ))
    }

    private fun activeEvents(matchId: UUID) =
        eventRepository.findAllByMatchIdAndDeletedAtIsNullOrderBySequenceNumber(matchId)

    private fun EventEntity.toStored() = StoredEvent(id, sequenceNumber, toDomain())

    private fun Match.toPolicyMatch(activeEvents: List<EventEntity>) = Match(
        id = id,
        teamIds = emptyList(),
        events = activeEvents.map { it.toDomain() }.toMutableList(),
        plannedStartTimestamp = plannedStartTimestamp,
        startedAt = effectiveStartedAt,
        endedAt = effectiveEndedAt,
        deletedAt = deletedAt,
    )

    private fun MatchLifecycleDecision.toCommandRejection(): EventCommandResult? = when (this) {
        MatchLifecycleDecision.Allowed -> null
        is MatchLifecycleDecision.InvalidState -> EventCommandResult.InvalidState(problem)
        is MatchLifecycleDecision.Conflict -> EventCommandResult.Conflict(problem)
    }

    private fun validateSequence(
        events: List<Event>,
        requirePointEnded: Boolean = false,
    ): EventCommandResult.Conflict? = when (val decision = sequencePolicy.validate(events, requirePointEnded)) {
        is EventSequenceDecision.Allowed -> null
        is EventSequenceDecision.Rejected -> EventCommandResult.Conflict(decision.violation.toProblem())
    }

    private fun EventSequenceViolation.toProblem() = MatchProblem(
        code = MatchProblemCode.EVENT_SEQUENCE_VIOLATION,
        title = "Event sequence conflict",
        detail = attemptedType?.let { "$it is not allowed while the event log is in state $currentState" }
            ?: "A finished match event log must end at a completed point; current state is $currentState",
        currentState = currentState,
        attemptedEventType = attemptedType,
    )

    private fun firstPickupConflict(violation: FirstPickupPolicy.Violation) = EventCommandResult.Conflict(MatchProblem(
        code = MatchProblemCode.EVENT_SEQUENCE_VIOLATION,
        title = "Event sequence conflict",
        detail = FirstPickupPolicy.DETAIL,
        currentState = violation.state.code,
        attemptedEventType = EventType.PICKUP,
    ))

    private fun holderMismatch(eventId: UUID, type: EventType) = EventCommandResult.Conflict(MatchProblem(
        code = MatchProblemCode.EVENT_HOLDER_MISMATCH,
        title = "Disc holder conflict",
        detail = "The throwing participant must match the disc holder for $type (event $eventId).",
        attemptedEventType = type,
    ))

    private fun idempotencyConflict(eventId: UUID) = MatchProblem(
        code = MatchProblemCode.EVENT_IDEMPOTENCY_CONFLICT,
        title = "Event idempotency conflict",
        detail = "Event $eventId already exists with a different payload",
    )

    private fun PendingEvent.fingerprint(): String {
        requestFingerprint?.let { return it }
        val original = event.creationFingerprint()
        return if (createsReserve) sha256("$original|createIncomingReserve=true") else original
    }

    private fun Event.creationFingerprint(): String {
        val canonicalPayload = when (this) {
            is com.github.mihanizzm.ultistats.model.events.OnePlayerEvent ->
                listOf(type, occurredAt, participant)
            is com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent ->
                listOf(type, occurredAt, fromParticipant, toParticipant)
            is com.github.mihanizzm.ultistats.model.events.TeamEvent ->
                listOf(type, occurredAt, team)
            is com.github.mihanizzm.ultistats.model.events.AnnouncementStartEvent ->
                listOf(type, occurredAt, team)
            is com.github.mihanizzm.ultistats.model.events.SystemEvent ->
                listOf(type, occurredAt)
        }.joinToString("|")
        return sha256(canonicalPayload)
    }

    private fun sha256(value: String): String = HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8)),
    )
}

class EventIdempotencyConflictException(
    val eventId: UUID,
    cause: Throwable,
) : RuntimeException("Event $eventId already exists", cause)
