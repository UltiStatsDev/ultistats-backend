package com.github.mihanizzm.ultistats.service

import com.github.mihanizzm.ultistats.dto.request.ConfirmPointLineupPlayer
import com.github.mihanizzm.ultistats.dto.request.ConfirmPointLineupRequest
import com.github.mihanizzm.ultistats.dto.request.ConfirmPointLineupTemporary
import com.github.mihanizzm.ultistats.dto.request.IdentifyPointLineupSlotRequest
import com.github.mihanizzm.ultistats.dto.request.PointStarterCorrectionRequest
import com.github.mihanizzm.ultistats.dto.request.UnknownEventCorrectionRequest
import com.github.mihanizzm.ultistats.dto.response.PointLineupResponse
import com.github.mihanizzm.ultistats.dto.response.PointLineupsResponse
import com.github.mihanizzm.ultistats.dto.response.PointStarterCorrectionPreview
import com.github.mihanizzm.ultistats.dto.response.PointStarterCorrectionResponse
import com.github.mihanizzm.ultistats.dto.response.UnknownEventCorrectionPreview
import com.github.mihanizzm.ultistats.dto.response.UnknownEventCorrectionResponse
import com.github.mihanizzm.ultistats.dto.response.realtime.MatchRealtimeOperation
import com.github.mihanizzm.ultistats.model.EventEntity
import com.github.mihanizzm.ultistats.model.Match
import com.github.mihanizzm.ultistats.model.MatchStatus
import com.github.mihanizzm.ultistats.model.MatchParticipantId
import com.github.mihanizzm.ultistats.model.MatchParticipantKind
import com.github.mihanizzm.ultistats.model.PointLineup
import com.github.mihanizzm.ultistats.model.PointLineupPlayer
import com.github.mihanizzm.ultistats.model.PointLineupTeam
import com.github.mihanizzm.ultistats.model.PointLineupTemporary
import com.github.mihanizzm.ultistats.model.PointSubstitutionSlot
import com.github.mihanizzm.ultistats.model.events.PointBoundary
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.OnePlayerEvent
import com.github.mihanizzm.ultistats.model.events.PointStatus
import com.github.mihanizzm.ultistats.model.events.PointTimeline
import com.github.mihanizzm.ultistats.model.events.StoredEvent
import com.github.mihanizzm.ultistats.model.events.afterSubstitution
import com.github.mihanizzm.ultistats.model.events.substitutions
import com.github.mihanizzm.ultistats.realtime.MatchRealtimePublisher
import com.github.mihanizzm.ultistats.repository.jpa.IntroducedPointSlot
import com.github.mihanizzm.ultistats.repository.jpa.PointCompletionApprovalRepository
import com.github.mihanizzm.ultistats.repository.jpa.PointLineupRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataEventRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataMatchParticipantRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataMatchRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataMatchTeamRepository
import com.github.mihanizzm.ultistats.validation.event.EventHolderPolicy
import com.github.mihanizzm.ultistats.validation.event.EventSequenceDecision
import com.github.mihanizzm.ultistats.validation.event.EventSequencePolicy
import com.github.mihanizzm.ultistats.validation.event.FirstPickupPolicy
import java.util.UUID
import java.time.Clock
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

@Service
class PointLineupService(
    private val matches: SpringDataMatchRepository,
    private val matchTeams: SpringDataMatchTeamRepository,
    private val participants: SpringDataMatchParticipantRepository,
    private val events: SpringDataEventRepository,
    private val lineups: PointLineupRepository,
    private val policy: PointLineupEventPolicy,
    private val completionApprovals: PointCompletionApprovalRepository,
    private val clock: Clock,
    private val sequencePolicy: EventSequencePolicy,
    private val possessionChangeWrites: PossessionChangeWrites,
    private val realtimePublisher: MatchRealtimePublisher,
    private val enginePilot: MatchEnginePilot,
    @Value("\${ultistats.point-lineups.write-enabled:false}") private val writesEnabled: Boolean,
    @Value("\${ultistats.point-results.write-enabled:false}") private val pointResultWritesEnabled: Boolean,
) {
    internal fun supportsPreparedDelivery(): Boolean = writesEnabled && policy.substitutionsWriteEnabled &&
        policy.incomingReservesWriteEnabled && pointResultWritesEnabled

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun read(matchId: UUID): PointLineupsResponse? {
        val match = matches.findByIdAndDeletedAtIsNull(matchId) ?: return null
        return project(match, journal(matchId))
    }

    /** Shared read projection for a caller already holding the match lock. */
    internal fun project(match: Match, journal: List<StoredEvent>): PointLineupsResponse {
        val matchId = match.id
        val saved = lineups.list(matchId, teamIds(matchId))
        val points = PointTimeline.from(match.id, match.status, journal)
        val byPoint = PointTimeline.eventsByPoint(points, journal)
        val introduced = lineups.introducedSlots(matchId).groupBy { it.pointId }
        val correctionsEnabled = writesEnabled && !enginePilot.locksDirectEdits(match)
        return PointLineupsResponse(
            match.eventLogRevision, writesEnabled, policy.substitutionsWriteEnabled, policy.incomingReservesWriteEnabled,
            nextLineupEditsWriteEnabled = writesEnabled,
            starterCorrectionsWriteEnabled = correctionsEnabled,
            unknownEventCorrectionsWriteEnabled = correctionsEnabled,
            pointResultsReadSupported = true,
            pointResultsWriteEnabled = pointResultWritesEnabled,
            pointCompletionDraftsReadSupported = true,
            pointCompletionHistoryReadSupported = true,
            pointCompletionApprovalWriteEnabled = pointResultWritesEnabled,
            points = points.map { point ->
                val pointJournal = byPoint[point.pointId].orEmpty()
                val slots = introduced[point.pointId].orEmpty().map { it.slot }
                point.toResponse(saved[point.pointId], pointJournal, slots)
            },
        )
    }

    @Transactional
    fun confirm(
        matchId: UUID, pointId: UUID, request: ConfirmPointLineupRequest, client: PointLineupClient = PointLineupClient.LEGACY,
        engineVersion: String? = null,
    ): PointLineupResponse? {
        val match = matches.findByIdForUpdate(matchId) ?: return null
        policy.requireSubstitutionReadClient(matchId, client)
        val revision = request.expectedLogRevision
        if (revision == null || revision < 0) invalid("expectedLogRevision must be a nonnegative integer")
        val expectedLineupRevision = request.expectedLineupRevision
        if (expectedLineupRevision != null && expectedLineupRevision < 0) {
            invalid("expectedLineupRevision must be a nonnegative integer")
        }
        val journal = journal(matchId)
        val points = PointTimeline.from(match.id, match.status, journal)
        val point = points.firstOrNull { it.pointId == pointId }
            ?: reject(PointLineupProblemCode.POINT_LINEUP_CONFLICT, "Point is no longer canonical for this match")

        val teamIds = teamIds(matchId)
        val requestedTeams = request.teams.associateBy { it.teamId }
        if (request.teams.size != teamIds.size || requestedTeams.keys != teamIds.toSet()) {
            invalid("Include both match teams exactly once")
        }
        val selection = teamIds.map { teamId ->
            PointLineupTeam(teamId, requestedTeams.getValue(teamId).entries.map { entry ->
                when (entry) {
                    is ConfirmPointLineupPlayer -> PointLineupPlayer(entry.participantId)
                    is ConfirmPointLineupTemporary -> PointLineupTemporary(entry.slotId, entry.number)
                }
            })
        }

        val saved = lineups.list(matchId, teamIds)
        val introduced = lineups.introducedSlots(matchId)
        val existing = saved[pointId]
        val pointJournal = PointTimeline.eventsByPoint(points, journal)[pointId].orEmpty()
        val pointSlots = introduced.filter { it.pointId == pointId }.map { it.slot }
        if (expectedLineupRevision == null && existing != null) {
            if (existing.selection() != selection) {
                conflict("A different lineup is already confirmed for this point")
            }
            return point.toResponse(existing, pointJournal, pointSlots)
        }

        if (revision != match.eventLogRevision) reject(PointLineupProblemCode.EVENT_LOG_STALE, "The event log revision has changed")
        if (point.status != PointStatus.NEXT) {
            val detail = if (expectedLineupRevision == null) "Only the next point can receive a new lineup"
                else "Only a confirmed next point can be edited before PULL"
            conflict(detail)
        }
        if (!writesEnabled) reject(PointLineupProblemCode.POINT_LINEUP_WRITE_DISABLED, "Point lineup writes are disabled")
        enginePilot.clientProblem(engineVersion)?.let { reject(PointLineupProblemCode.MATCH_ENGINE_CLIENT_REQUIRED, it.detail) }
        if (expectedLineupRevision != null) {
            return editNext(match, point, selection, saved, introduced, pointJournal, expectedLineupRevision)
        }

        validateSelection(match, selection, saved.values, introduced.mapTo(mutableSetOf()) { it.slot.slotId })?.let { invalid(it) }
        val confirmed = PointLineup(revision = 1, teams = selection)
        lineups.insert(matchId, point, confirmed, clock.instant())
        return point.toResponse(confirmed, pointJournal, pointSlots)
    }

    @Transactional
    fun previewStarterCorrection(
        matchId: UUID, pointId: UUID, request: PointStarterCorrectionRequest, client: PointLineupClient,
    ): PointStarterCorrectionPreview? {
        val match = matches.findByIdForUpdate(matchId) ?: return null
        return prepareStarterCorrection(match, pointId, request, client).correction.preview
    }

    @Transactional
    fun correctStarter(
        matchId: UUID, pointId: UUID, request: PointStarterCorrectionRequest, client: PointLineupClient,
    ): PointStarterCorrectionResponse? {
        val match = matches.findByIdForUpdate(matchId) ?: return null
        requireJournalCorrectionAllowed(match)
        val (point, correction, pointJournal, slots) = prepareStarterCorrection(match, pointId, request, client)
        protectApprovedPoint(matchId, pointId)
        lineups.replaceStarter(matchId, pointId, request.fromParticipantId, request.toParticipantId)
        persistCorrection(match, correction.changedRows, correction.preview.changedEvents.firstOrNull()?.eventId)
        return PointStarterCorrectionResponse(
            match.eventLogRevision, point.toResponse(correction.lineup, pointJournal, slots), correction.preview,
        )
    }

    @Transactional
    fun previewUnknownEventCorrection(
        matchId: UUID, pointId: UUID, request: UnknownEventCorrectionRequest, client: PointLineupClient,
    ): UnknownEventCorrectionPreview? {
        val match = matches.findByIdForUpdate(matchId) ?: return null
        return prepareUnknownEventCorrection(match, pointId, request, client).correction.preview
    }

    @Transactional
    fun correctUnknownEvent(
        matchId: UUID, pointId: UUID, request: UnknownEventCorrectionRequest, client: PointLineupClient,
    ): UnknownEventCorrectionResponse? {
        val match = matches.findByIdForUpdate(matchId) ?: return null
        requireJournalCorrectionAllowed(match)
        val (point, correction, pointJournal, slots) = prepareUnknownEventCorrection(match, pointId, request, client)
        val preview = correction.preview
        preview.starterCorrection?.let { lineups.replaceStarter(matchId, pointId, it.fromParticipantId, it.toParticipantId) }
        persistCorrection(match, correction.changedRows, preview.eventId)
        return UnknownEventCorrectionResponse(
            match.eventLogRevision, point.toResponse(preview.lineup, pointJournal, slots), preview,
        )
    }

    private fun requireJournalCorrectionAllowed(match: Match) {
        if (enginePilot.locksDirectEdits(match)) reject(
            PointLineupProblemCode.MATCH_ENGINE_PILOT_SCOPE, "Direct corrections cannot rewrite this Match Engine journal",
        )
    }

    private fun persistCorrection(match: Match, changedRows: Map<UUID, EventEntity>, eventId: UUID?) {
        events.saveAll(changedRows.values)
        match.eventLogRevision++
        match.lastEventLogInvalidationRevision = match.eventLogRevision
        if (eventId == null) realtimePublisher.matchChanged(match.id)
        else realtimePublisher.eventLogChanged(match.id, MatchRealtimeOperation.UPDATED, eventId)
    }

    private data class PreparedCorrection<T>(
        val point: PointBoundary,
        val correction: T,
        val pointJournal: List<StoredEvent>,
        val slots: List<PointSubstitutionSlot>,
    )

    private fun prepareStarterCorrection(
        match: Match, pointId: UUID, request: PointStarterCorrectionRequest, client: PointLineupClient,
    ): PreparedCorrection<PointStarterCorrection> {
        policy.requireSubstitutionReadClient(match.id, client)
        requireCorrectionRevisions(match, request.expectedLogRevision, request.expectedLineupRevision)
        if (request.fromParticipantId == request.toParticipantId) invalid("The two starter participants must be different")
        val context = correctionContext(match, pointId, request.expectedClosingEventId, request.expectedLineupRevision)
        // Portable lineups apply point-wide uniqueness to identified reserve identities.
        if (context.introduced.any { it.slot.resolvedParticipantId == request.toParticipantId }) {
            conflict("The replacement player is already identified as an incoming reserve in this point")
        }
        val correction = PointStarterCorrection.propose(context.point, context.pointRows, context.lineup,
            request.fromParticipantId, request.toParticipantId, context.rosterTeams)
        val proposedPoint = replayCorrection(match, context, correction.lineup, correction.changedRows)
        EventHolderPolicy.firstNewMismatch(context.pointRows.map { it.toStored() }, proposedPoint)?.let {
            conflict("The correction would create a disc holder mismatch for event ${it.id}")
        }
        validateFirstPickupCorrection(context, proposedPoint, correction.lineup)
        return PreparedCorrection(context.point, correction, proposedPoint, context.allIntroduced.map { it.slot })
    }

    private fun prepareUnknownEventCorrection(
        match: Match, pointId: UUID, request: UnknownEventCorrectionRequest, client: PointLineupClient,
    ): PreparedCorrection<UnknownEventCorrection> {
        policy.requireWriteClient(match.id, client)
        if (client == PointLineupClient.LEGACY) reject(
            PointLineupProblemCode.POINT_LINEUP_CLIENT_REQUIRED, "This correction requires a point-lineup-aware client",
        )
        requireCorrectionRevisions(match, request.expectedLogRevision, request.expectedLineupRevision)
        protectApprovedPoint(match.id, pointId)
        val context = correctionContext(match, pointId, request.expectedClosingEventId, request.expectedLineupRevision)
        val correction = UnknownEventCorrection.propose(
            context.point, context.pointRows, context.lineup, context.confirmedJournal(context.lineup),
            context.rosterTeams, context.unknownTeams, context.introduced, match.playersPerTeam, request,
        )
        for (row in correction.changedRows.values) {
            if (row.eventType == EventType.PLAYER_SUBSTITUTION && !policy.substitutionsWriteEnabled) {
                reject(PointLineupProblemCode.POINT_SUBSTITUTION_WRITE_DISABLED, "Point substitution writes are disabled")
            }
            possessionChangeWrites.rejection(row.eventType)?.let {
                reject(PointLineupProblemCode.POSSESSION_CHANGE_WRITE_DISABLED, it.detail)
            }
        }
        val proposedPoint = replayCorrection(match, context, correction.preview.lineup, correction.changedRows)
        if (correction.changedRows.values.any { it.eventType == EventType.PULL || it.eventType == EventType.BRICK }) {
            val pull = proposedPoint.firstOrNull { it.id == context.point.pullEventId }?.event as? OnePlayerEvent
            if (proposedPoint.any { it.event.type == EventType.BRICK && (it.event as OnePlayerEvent).participant != pull?.participant }) {
                conflict("The correction would separate a BRICK from its PULL")
            }
        }
        validateFirstPickupCorrection(context, proposedPoint, correction.preview.lineup)
        return PreparedCorrection(context.point, correction, proposedPoint, context.allIntroduced.map { it.slot })
    }

    private fun validateFirstPickupCorrection(
        context: CorrectionContext, proposedPoint: List<StoredEvent>, lineup: PointLineup,
    ) {
        // Both correction paths retain each participant and slot's match team.
        val slotTeams = lineup.teams.flatMap { team ->
            team.entries.filterIsInstance<PointLineupTemporary>().map { it.slotId to team.teamId }
        }.toMap() + context.introduced.associate { it.slot.slotId to it.slot.teamId }
        val actorTeams = context.rosterTeams + context.unknownTeams + slotTeams
        FirstPickupPolicy.firstNewViolation(context.pointRows.map { it.toStored() }, proposedPoint, actorTeams)?.let {
            conflict("The correction would create a first-pickup conflict for event ${it.eventId}. ${FirstPickupPolicy.DETAIL}")
        }
    }

    private fun requireCorrectionRevisions(match: Match, logRevision: Long, lineupRevision: Long) {
        if (!writesEnabled) reject(PointLineupProblemCode.POINT_LINEUP_WRITE_DISABLED, "Point lineup writes are disabled")
        if (logRevision < 0 || lineupRevision < 0) invalid("Expected revisions must be nonnegative integers")
        if (match.eventLogRevision != logRevision) {
            reject(PointLineupProblemCode.EVENT_LOG_STALE, "The event log revision has changed")
        }
    }

    private data class CorrectionContext(
        val point: PointBoundary,
        val lineup: PointLineup,
        val rows: List<EventEntity>,
        val pointIndices: IntRange,
        val introduced: List<IntroducedPointSlot>,
        val allIntroduced: List<IntroducedPointSlot>,
        val rosterTeams: Map<UUID, UUID>,
        val unknownTeams: Map<UUID, UUID>,
    ) {
        val pointRows: List<EventEntity> get() = rows.slice(pointIndices)
        fun confirmedJournal(proposed: PointLineup) =
            ConfirmedJournal(mapOf(point.pointId to proposed), unknownTeams.keys, rosterTeams, true, introduced)
    }

    /** Callers hold the same match-row lock as event writes. */
    private fun correctionContext(match: Match, pointId: UUID, closingId: UUID, lineupRevision: Long): CorrectionContext {
        val rows = events.findAllByMatchIdAndDeletedAtIsNullOrderBySequenceNumber(match.id)
        val journal = rows.map { it.toStored() }
        val point = PointTimeline.from(match.id, match.status, journal).firstOrNull { it.pointId == pointId }
            ?: conflict("Point is no longer canonical for this match")
        if (point.status != PointStatus.COMPLETED || point.closingEventId != closingId) {
            conflict("The point must be completed with the expected closing event")
        }
        val saved = lineups.list(match.id, teamIds(match.id))[pointId] ?: conflict("Point has no confirmed lineup")
        if (saved.revision != lineupRevision) conflict("The point lineup revision has changed")

        val openingIndex = rows.indexOfFirst { it.id == point.openingEventId }
        val closingIndex = rows.indexOfFirst { it.id == point.closingEventId }
        val range = (openingIndex + 1)..closingIndex
        val pointEventIds = range.map { rows[it].id }.toSet()
        val allIntroduced = lineups.introducedSlots(match.id).filter { it.pointId == pointId }
        val introduced = allIntroduced.filter { it.slot.introducedByEventId in pointEventIds }
        val roster = participants.findAllByMatchId(match.id)
        val rosterTeams = roster.filter { it.kind == MatchParticipantKind.PLAYER }.associate { it.participantId to it.teamId }
        val unknownTeams = roster.filter { it.kind == MatchParticipantKind.UNKNOWN }.associate { it.participantId to it.teamId }
        return CorrectionContext(point, saved, rows, range, introduced, allIntroduced, rosterTeams, unknownTeams)
    }

    private fun replayCorrection(
        match: Match, context: CorrectionContext, lineup: PointLineup, changedRows: Map<UUID, EventEntity>,
    ): List<StoredEvent> {
        val proposedJournal = context.rows.map { (changedRows[it.id] ?: it).toStored() }
        val proposedPoint = proposedJournal.slice(context.pointIndices)
        val confirmed = context.confirmedJournal(lineup)
        try {
            confirmed.validateSubstitutionPoint(context.point.pointId, proposedPoint)
        } catch (error: PointLineupRejectedException) {
            conflict("The corrected point cannot be replayed: ${error.message}")
        }
        val decision = sequencePolicy.validate(proposedJournal.map { it.event }, requirePointEnded = match.status == MatchStatus.FINISHED)
        if (decision is EventSequenceDecision.Rejected) {
            val violation = decision.violation
            conflict("The corrected journal cannot be replayed at event index ${violation.eventIndex} in state ${violation.currentState}")
        }
        return proposedPoint
    }

    private fun EventEntity.toStored() = StoredEvent(id, sequenceNumber, toDomain())

    @Transactional
    fun identify(
        matchId: UUID, pointId: UUID, slotId: UUID, request: IdentifyPointLineupSlotRequest, client: PointLineupClient = PointLineupClient.LEGACY,
    ): PointLineupResponse? {
        val match = matches.findByIdForUpdate(matchId) ?: return null
        policy.requireSubstitutionReadClient(matchId, client)
        if (request.expectedLineupRevision < 0) invalid("expectedLineupRevision must be a nonnegative integer")
        if (!writesEnabled) reject(PointLineupProblemCode.POINT_LINEUP_WRITE_DISABLED, "Point lineup writes are disabled")
        val journal = journal(matchId)
        val points = PointTimeline.from(match.id, match.status, journal)
        val point = points.firstOrNull { it.pointId == pointId }
            ?: conflict("Point is no longer canonical for this match")
        val pointJournal = PointTimeline.eventsByPoint(points, journal)[pointId].orEmpty()
        val replacements = pointJournal.substitutions()
        val allIntroduced = lineups.introducedSlots(matchId).filter { it.pointId == pointId }.map { it.slot }
        val (introduced, _) = partitionSlots(allIntroduced, pointJournal)
        if (point.status != PointStatus.COMPLETED || point.closingEventId != request.expectedClosingEventId) {
            conflict("The point must be completed with the expected closing event")
        }

        val saved = lineups.list(matchId, teamIds(matchId))[pointId] ?: conflict("Point has no confirmed lineup")
        if (saved.revision != request.expectedLineupRevision) conflict("The point lineup revision has changed")
        val introducedSlot = introduced.firstOrNull { it.slotId == slotId }
        val (team, slot) = saved.teams.firstNotNullOfOrNull { team ->
            val temporary = team.entries.filterIsInstance<PointLineupTemporary>().firstOrNull { it.slotId == slotId }
                ?: introducedSlot?.takeIf { it.teamId == team.teamId }?.asTemporary()
            temporary?.let { team to it }
        } ?: conflict("Temporary slot is not part of this point lineup")

        val candidateId = request.participantId
        if (candidateId == slot.resolvedParticipantId) return point.toResponse(saved, pointJournal, allIntroduced)
        if (candidateId != null) {
            val candidate = participants.findById(MatchParticipantId(matchId, candidateId)).orElse(null)
            if (candidate?.kind != MatchParticipantKind.PLAYER || candidate.teamId != team.teamId) {
                conflict("Player must belong to the slot's match team")
            }
            val occupied = team.entries.any {
                when (it) {
                    is PointLineupPlayer -> it.participantId == candidateId
                    is PointLineupTemporary -> it.resolvedParticipantId == candidateId
                }
            }
            if (occupied || introduced.any { it.resolvedParticipantId == candidateId } ||
                replacements.any { it.toParticipant == candidateId }) {
                conflict("Player already occupies or occupied a place in this point lineup")
            }
        }

        protectApprovedPoint(matchId, pointId)
        lineups.identifySlot(matchId, pointId, slotId, candidateId)
        val updated = saved.copy(revision = saved.revision + 1, teams = saved.teams.map {
            if (it == team) team.copy(entries = team.entries.map { entry ->
                if (entry == slot) slot.copy(resolvedParticipantId = candidateId) else entry
            }) else it
        })
        return point.toResponse(updated, pointJournal, allIntroduced.map {
            if (it.slotId == slotId) it.copy(resolvedParticipantId = candidateId) else it
        })
    }

    private fun protectApprovedPoint(matchId: UUID, pointId: UUID) {
        if (completionApprovals.exists(matchId, pointId)) throw PointCompletionHistoryRejected(approvedMutationProblem())
    }

    private fun editNext(
        match: Match,
        point: PointBoundary,
        selection: List<PointLineupTeam>,
        saved: Map<UUID, PointLineup>,
        introduced: List<IntroducedPointSlot>,
        pointJournal: List<StoredEvent>,
        expectedRevision: Long,
    ): PointLineupResponse {
        val existing = saved[point.pointId] ?: conflict("Point has no confirmed lineup")
        val sameSelection = selection == existing.selection()
        // With the same journal base, a retry can only read back an already-applied selection.
        val replay = sameSelection && expectedRevision > 0 && expectedRevision == existing.revision - 1
        if (expectedRevision != existing.revision && !replay) {
            conflict("The point lineup revision has changed")
        }
        val pointSlots = introduced.filter { it.pointId == point.pointId }.map { it.slot }
        if (sameSelection) return point.toResponse(existing, pointJournal, pointSlots)

        val originalSlots = existing.teams.flatMap { team ->
            team.entries.filterIsInstance<PointLineupTemporary>().map { it.slotId to (team.teamId to it) }
        }.toMap()
        val retainedSlots = mutableSetOf<UUID>()
        val updatedTeams = selection.map { team ->
            team.copy(entries = team.entries.map { entry ->
                val original = (entry as? PointLineupTemporary)?.let { originalSlots[it.slotId] }
                if (original == null) {
                    entry
                } else {
                    val (teamId, slot) = original
                    if (team.teamId != teamId || entry != slot.copy(resolvedParticipantId = null)) {
                        conflict("A retained temporary slot must keep its team and number")
                    }
                    retainedSlots.add(slot.slotId)
                    slot
                }
            })
        }
        validateSelection(match, updatedTeams, (saved - point.pointId).values,
            introduced.mapTo(mutableSetOf()) { it.slot.slotId })?.let { invalid(it) }

        val removedSlots = originalSlots - retainedSlots
        if (removedSlots.values.any { (_, slot) -> slot.resolvedParticipantId != null } ||
            lineups.hasEventSlotReference(match.id, removedSlots.keys)) {
            conflict("A temporary slot with an identification or event history cannot be removed")
        }
        val reservedNumbers = pointSlots.map { it.teamId to it.number }.toSet()
        if (updatedTeams.any { team ->
                team.entries.filterIsInstance<PointLineupTemporary>().any { (team.teamId to it.number) in reservedNumbers }
            }) {
            conflict("An archived incoming reserve already uses the temporary slot number")
        }

        val updated = PointLineup(existing.revision + 1, updatedTeams)
        lineups.replaceSelection(match.id, point.pointId, updated, retainedSlots, removedSlots.keys)
        return point.toResponse(updated, pointJournal, pointSlots)
    }

    // Resolution is an attribution change. The requested selection contains only raw actors.
    private fun PointLineup.selection() = teams.map { team -> team.copy(entries = team.entries.map {
        if (it is PointLineupTemporary) it.copy(resolvedParticipantId = null) else it
    }) }

    private fun validateSelection(
        match: Match, selection: List<PointLineupTeam>, saved: Collection<PointLineup>, usedSlots: MutableSet<UUID>,
    ): String? {
        val roster = participants.findAllByMatchId(match.id).associateBy { it.participantId }
        val usedPlayers = mutableSetOf<UUID>()
        // Include IDs from confirmed points whose opening boundaries were removed.
        saved.forEach { lineup ->
            lineup.teams.forEach { team ->
                team.entries.filterIsInstance<PointLineupTemporary>().mapTo(usedSlots) { it.slotId }
            }
        }
        for (team in selection) {
            if (team.entries.size > match.playersPerTeam) return "Too many entries for team ${team.teamId}"
            val numbers = mutableSetOf<Int>()
            for (entry in team.entries) when (entry) {
                is PointLineupPlayer -> {
                    val player = roster[entry.participantId]
                    if (player?.kind != MatchParticipantKind.PLAYER || player.teamId != team.teamId) {
                        return "Player must belong to the selected match team"
                    }
                    if (!usedPlayers.add(entry.participantId)) return "Duplicate player in lineup"
                }
                is PointLineupTemporary -> {
                    if (entry.resolvedParticipantId?.let { !usedPlayers.add(it) } == true) return "Duplicate player in lineup"
                    if (entry.slotId in roster || !usedSlots.add(entry.slotId)) return "Temporary slot ID is already used in this match"
                    if (entry.number !in 1..match.playersPerTeam || !numbers.add(entry.number)) {
                        return "Temporary slot numbers must be unique per team and within lineup capacity"
                    }
                }
            }
        }
        return null
    }

    private fun teamIds(matchId: UUID) = matchTeams.findAllByMatchIdOrderByPosition(matchId).map { it.teamId }

    private fun journal(matchId: UUID) = events.findAllByMatchIdAndDeletedAtIsNullOrderBySequenceNumber(matchId)
        .map { it.toStored() }

    private fun partitionSlots(
        slots: List<PointSubstitutionSlot>, journal: List<StoredEvent>,
    ): Pair<List<PointSubstitutionSlot>, List<PointSubstitutionSlot>> {
        val activeEvents = journal.map { it.id }.toSet()
        return slots.partition { it.introducedByEventId in activeEvents }
    }

    private fun PointBoundary.toResponse(
        lineup: PointLineup?,
        pointJournal: List<StoredEvent>,
        introduced: List<PointSubstitutionSlot>,
    ): PointLineupResponse {
        val (slots, archivedSlots) = partitionSlots(introduced, pointJournal)
        val incoming = slots.associate { it.slotId to it.asTemporary() }
        val effective = lineup?.teams?.let { initial ->
            pointJournal.substitutions().fold(initial) { teams, replacement ->
                incoming[replacement.toParticipant]?.let { teams.afterSubstitution(replacement, it) }
                    ?: teams.afterSubstitution(replacement)
            }
        }
        return PointLineupResponse(pointId, number, status, pullEventId, closingEventId, lineup, effective, slots, archivedSlots)
    }

    private fun conflict(detail: String): Nothing = reject(PointLineupProblemCode.POINT_LINEUP_CONFLICT, detail)

    private fun invalid(detail: String): Nothing = reject(PointLineupProblemCode.INVALID_REQUEST, detail)

    private fun reject(code: PointLineupProblemCode, detail: String): Nothing =
        throw PointLineupRejectedException(code, detail)
}

enum class PointLineupProblemCode {
    INVALID_REQUEST, EVENT_LOG_STALE, POINT_LINEUP_CONFLICT, POINT_LINEUP_WRITE_DISABLED, POINT_LINEUP_CLIENT_REQUIRED,
    POINT_SUBSTITUTION_WRITE_DISABLED, POINT_SUBSTITUTION_CONFLICT, POSSESSION_CHANGE_WRITE_DISABLED, MATCH_ENGINE_PILOT_SCOPE, MATCH_ENGINE_CLIENT_REQUIRED,
}

class PointLineupRejectedException(
    val code: PointLineupProblemCode,
    detail: String,
    val batch: PointLineupBatchPosition? = null,
) : RuntimeException(detail) {
    fun forBatch(lastSequenceNumber: Int, logRevision: Long, eventId: UUID? = null, eventIndex: Int? = null) =
        PointLineupRejectedException(code, message.orEmpty(), PointLineupBatchPosition(lastSequenceNumber, logRevision, eventId, eventIndex))
}

data class PointLineupBatchPosition(
    val lastSequenceNumber: Int,
    val logRevision: Long,
    val eventId: UUID?,
    val eventIndex: Int?,
)
