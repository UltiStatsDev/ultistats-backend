package com.github.mihanizzm.ultistats.service

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.mihanizzm.ultistats.auth.model.AuthPermission
import com.github.mihanizzm.ultistats.auth.model.AuthPrincipal
import com.github.mihanizzm.ultistats.auth.repository.AuthTransactionFence
import com.github.mihanizzm.ultistats.auth.security.AuthProblem
import com.github.mihanizzm.ultistats.auth.security.AuthRequestAccess
import com.github.mihanizzm.ultistats.dto.request.MatchTimestampRequest
import com.github.mihanizzm.ultistats.dto.request.StartMatchRequest
import com.github.mihanizzm.ultistats.dto.request.ConfirmPointLineupRequest
import com.github.mihanizzm.ultistats.dto.request.PutPointResultRequest
import com.github.mihanizzm.ultistats.dto.response.UndoCommandResponse
import com.github.mihanizzm.ultistats.dto.response.PointResultResponse
import com.github.mihanizzm.ultistats.controller.AnnouncementResponse
import com.github.mihanizzm.ultistats.controller.AnnouncementCancellationResponse
import com.github.mihanizzm.ultistats.dto.response.MatchResponse
import com.github.mihanizzm.ultistats.facade.MatchFacade
import com.github.mihanizzm.ultistats.model.MatchStatus
import com.github.mihanizzm.ultistats.repository.jpa.MatchAnnouncementRepository
import com.github.mihanizzm.ultistats.offline.PreparedCanonicalJson
import com.github.mihanizzm.ultistats.service.result.EventBatchResult
import com.github.mihanizzm.ultistats.service.result.MatchCommandResult
import com.github.mihanizzm.ultistats.validation.match.MatchProblem
import com.github.mihanizzm.ultistats.validation.match.MatchProblemCode
import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.beans.factory.ObjectProvider
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.util.UUID

internal class PreparedDomainProblem(val status: HttpStatus, val problem: MatchProblem, val batch: EventBatchResult.Rejected? = null) : RuntimeException(problem.code.name)
internal class PreparedBasisProblem(val position: PreparedPositionV1) : RuntimeException("PREPARED_BASE_CONFLICT")
internal sealed interface PreparedCommandResult {
    data class Accepted(val receipt: JsonNode, val replayed: Boolean) : PreparedCommandResult
    data class Rejected(val problem: MatchProblem, val commandResult: UndoCommandResponse) : PreparedCommandResult
}

@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
internal class PreparedDeliveryService(
    private val matches: MatchService,
    private val facade: MatchFacade,
    private val events: EventService,
    private val announcements: MatchAnnouncementRepository,
    private val lineups: PointLineupService,
    private val nonEvents: VoiceNonEventExecutor,
    private val voice: VoiceCommandService,
    private val corrections: VoiceMentionCorrectionService,
    private val wire: PreparedDeliveryWire,
    private val snapshots: PreparedMatchSnapshotService,
    private val engine: MatchEnginePilot,
    private val readiness: ObjectProvider<PreparedDeliverySupport>,
    private val fence: AuthTransactionFence,
    private val access: AuthRequestAccess,
    private val jdbc: JdbcTemplate,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
    private val json = mapper.copy().setSerializationInclusion(JsonInclude.Include.ALWAYS)
    private data class Preparation(val profile: UUID, val session: UUID, val ordinal: Long, val commandId: UUID?, val basis: PreparedMatchBasis,
                                   val allowed: Set<PreparedActionKind>, val engineVersion: String)
    private sealed interface DispatchResult
    private data class Applied(val response: Any, val links: PreparedCanonicalLinks) : DispatchResult
    private data class RejectedUndo(val problem: MatchProblem, val commandResult: UndoCommandResponse) : DispatchResult

    @Transactional(rollbackFor = [Exception::class])
    fun command(matchId: UUID, preparationId: UUID, command: PreparedCommandV1, fingerprint: String,
                request: HttpServletRequest): PreparedCommandResult? {
        val principal = refreshedPrincipal(request)
        val prep = lock(matchId, preparationId, principal) ?: return null
        if (preparationId != command.preparationId) conflict("PREPARED_COMMAND_CONFLICT", "The command preparation does not match the route")
        exactReceipt(preparationId, command.commandId, fingerprint)?.let { return PreparedCommandResult.Accepted(it, true) }
        if (principal.sessionId != prep.session) conflict("PREPARED_SCOPE_MISMATCH", "Resume delivery with the current same-owner session")
        if (prep.ordinal == PREPARED_MAX_COUNTER) unsupportedCounter()
        if (command.ordinal != prep.ordinal + 1 || command.predecessor != prep.commandId)
            conflict("PREPARED_PREDECESSOR_CONFLICT", "The command does not follow the accepted predecessor")
        if (command.engineVersion != prep.engineVersion || command.engineVersion != engine.authoritativeVersion() ||
            request.getHeaders("X-UltiStats-Match-Engine-Version").toList() != listOf(command.engineVersion))
            conflict("PREPARED_ENGINE_REQUIRED", "The current authoritative Match Engine and matching client are required")
        if (command.protocolVersion != PreparedPermitProtocol.VERSION || command.pointLineupCapability != PreparedPermitProtocol.POINT_LINEUP_CAPABILITY ||
            request.getHeaders("X-UltiStats-Point-Lineups").toList() != listOf(command.pointLineupCapability.toString()) ||
            command.action.kind !in prep.allowed || readiness.ifAvailable?.supportedActions() != PreparedActionKind.entries.toSet())
            conflict("PREPARED_SCOPE_MISMATCH", "The prepared action, protocol or point lineup capability is unavailable")
        val before = currentBasis(matchId, prep)
        if (command.expected != prep.basis.position || before != prep.basis) throw PreparedBasisProblem(before.position)
        if (before.position.status == MatchStatus.FINISHED) conflict("PREPARED_SCOPE_MISMATCH", "A finished prepared match cannot receive new commands")
        val applied = when (val outcome = dispatch(matchId, command, before.position, principal.accountId)) {
            is Applied -> outcome
            is RejectedUndo -> {
                // The ordinary rejected Undo receipt is durable. It is not an accepted prepared command.
                check(currentBasis(matchId, prep) == before)
                return PreparedCommandResult.Rejected(outcome.problem, outcome.commandResult)
            }
        }
        val after = currentBasis(matchId, prep)
        val links = when (command.action) {
            is PreparedStart -> applied.links.copy(pointId = after.position.pointId)
            is PreparedBatch -> applied.links.copy(nextPointId = after.position.pointId.takeIf { it != before.position.pointId })
            is PreparedVoice -> if ((applied.response as JsonNode)["actionKind"].asText() == "EVENT_BATCH")
                applied.links.copy(nextPointId = after.position.pointId.takeIf { it != before.position.pointId }) else applied.links
            is PreparedEnd, is PreparedControlAction, is PreparedVoiceCorrection -> applied.links
        }
        val receipt = canonical(PreparedReceiptV1(preparationId, command.commandId, command.ordinal, command.predecessor,
            command.action.kind, fingerprint, clock.instant(), applied.response, after.position, links))
        val basis = canonical(after)
        jdbc.update("""INSERT INTO offline_command_receipts (preparation_id,command_id,ordinal,predecessor,delivery_session_id,captured_at,request_sha256,receipt_json,after_basis_json)
            VALUES (?,?,?,?,?,?,?,?,?)""", preparationId, command.commandId, command.ordinal, command.predecessor, principal.sessionId, command.capturedAt.toString(), fingerprint, receipt, basis)
        check(jdbc.update("UPDATE offline_preparations SET head_ordinal=?,head_command_id=?,head_basis_json=? WHERE preparation_id=?",
            command.ordinal, command.commandId, basis, preparationId) == 1)
        return PreparedCommandResult.Accepted(mapper.readTree(receipt), false)
    }

    @Transactional
    fun receipt(matchId: UUID, preparationId: UUID, commandId: UUID, request: HttpServletRequest): JsonNode? {
        val principal = refreshedReadPrincipal(request)
        lock(matchId, preparationId, principal) ?: return null
        return jdbc.query("SELECT receipt_json FROM offline_command_receipts WHERE preparation_id=? AND command_id=?",
            { row, _ -> mapper.readTree(row.getString(1)) }, preparationId, commandId).singleOrNull()
    }

    @Transactional
    fun state(matchId: UUID, preparationId: UUID, request: HttpServletRequest): JsonNode? {
        val principal = refreshedReadPrincipal(request)
        lock(matchId, preparationId, principal) ?: return null
        return try { snapshots.read(matchId)?.let { mapper.readTree(it.snapshotBytes) } }
        catch (_: IllegalArgumentException) { unsupportedCounter() }
    }

    @Transactional(rollbackFor = [Exception::class])
    fun resume(matchId: UUID, preparationId: UUID, command: PreparedResumeRequest, fingerprint: String,
               request: HttpServletRequest): JsonNode? {
        val principal = refreshedPrincipal(request)
        val prep = lock(matchId, preparationId, principal) ?: return null
        if (command.preparationId != preparationId) conflict("PREPARED_COMMAND_CONFLICT", "The resume preparation does not match the route")
        jdbc.query("SELECT request_sha256,receipt_json FROM offline_resume_receipts WHERE preparation_id=? AND request_id=?",
            { row, _ ->
                if (row.getString(1) != fingerprint) conflict("PREPARED_COMMAND_CONFLICT", "The resume ID already identifies a different request")
                mapper.readTree(row.getString(2))
            }, preparationId, command.requestId).singleOrNull()?.let { return it }
        if (command.browserProfileId != prep.profile) conflict("PREPARED_SCOPE_MISMATCH", "The prepared browser profile differs")
        val head = PreparedHeadV1(prep.ordinal, prep.commandId, prep.basis.stateFingerprint)
        if (command.expectedHead != head) conflict("PREPARED_PREDECESSOR_CONFLICT", "The resume head differs from the accepted predecessor")
        val current = currentBasis(matchId, prep)
        if (current != prep.basis) throw PreparedBasisProblem(current.position)
        val receipt = canonical(PreparedResumeResponse(preparationId, head, current.position))
        jdbc.update("INSERT INTO offline_resume_receipts (preparation_id,request_id,delivery_session_id,request_sha256,receipt_json) VALUES (?,?,?,?,?)",
            preparationId, command.requestId, principal.sessionId, fingerprint, receipt)
        check(jdbc.update("UPDATE offline_preparations SET delivery_session_id=? WHERE preparation_id=?", principal.sessionId, preparationId) == 1)
        return mapper.readTree(receipt)
    }

    /** The unsafe domain transaction advisor refreshes authority before acquiring the match lock. */
    private fun refreshedPrincipal(request: HttpServletRequest): AuthPrincipal =
        request.getAttribute(AuthPrincipal::class.java.name) as? AuthPrincipal ?: throw AuthProblem(403, "AUTH_PERMISSION_DENIED")

    /** Safe verbs are not intercepted by the unsafe domain advisor. Keep their authority check in this same transaction. */
    private fun refreshedReadPrincipal(request: HttpServletRequest): AuthPrincipal {
        fence.acquire(false)
        return access.requirePermission(request, AuthPermission.SPORTS_WRITE).also { access.validateExpectedIdentity(request, it) }
    }

    private fun lock(matchId: UUID, preparationId: UUID, principal: AuthPrincipal): Preparation? {
        matches.getForUpdate(matchId) ?: return null
        return jdbc.query("SELECT * FROM offline_preparations WHERE preparation_id=? AND match_id=? FOR UPDATE", { row, _ ->
            if (row.getObject("installation_id", UUID::class.java) != principal.installationId ||
                row.getObject("owner_account_id", UUID::class.java) != principal.accountId) throw AuthProblem(403, "AUTH_PERMISSION_DENIED")
            val grant = mapper.readTree(row.getString("receipt_json"))["grant"]
            Preparation(row.getObject("browser_profile_id", UUID::class.java), row.getObject("delivery_session_id", UUID::class.java),
                row.getLong("head_ordinal"), row.getObject("head_command_id", UUID::class.java),
                mapper.readValue(row.getString("head_basis_json"), PreparedMatchBasis::class.java),
                grant["allowed"].map { PreparedActionKind.valueOf(it.asText()) }.toSet(), grant["engineVersion"].asText())
        }, preparationId, matchId).singleOrNull()
    }

    private fun exactReceipt(preparationId: UUID, commandId: UUID, fingerprint: String): JsonNode? =
        jdbc.query("SELECT request_sha256,receipt_json FROM offline_command_receipts WHERE preparation_id=? AND command_id=?", { row, _ ->
            if (row.getString(1) != fingerprint) conflict("PREPARED_COMMAND_CONFLICT", "The command ID already identifies a different request")
            mapper.readTree(row.getString(2))
        }, preparationId, commandId).singleOrNull()

    private fun currentBasis(matchId: UUID, prep: Preparation): PreparedMatchBasis = try {
        requireNotNull(snapshots.basis(matchId, prep.basis.journal))
    } catch (_: IllegalArgumentException) { unsupportedCounter() }

    private fun dispatch(matchId: UUID, command: PreparedCommandV1, before: PreparedPositionV1, accountId: UUID): DispatchResult {
        val client = PointLineupClient.POINT_RESULTS
        val version = command.engineVersion
        return when (val action = command.action) {
            is PreparedStart -> {
                if (before.status != MatchStatus.PLANNED) conflict("PREPARED_SCOPE_MISMATCH", "Only a planned match can receive a new start")
                val result = accepted(facade.startMatch(matchId, StartMatchRequest(action.timestamp, action.firstPullingTeamId), client, version))
                Applied(result, PreparedCanonicalLinks(startTimestamp = result.startedAt))
            }
            is PreparedEnd -> {
                if (before.status != MatchStatus.IN_PROGRESS) conflict("PREPARED_SCOPE_MISMATCH", "Only an active match can receive a new end")
                val open = announcements.list(matchId).singleOrNull { it.endedAt == null }
                val result = accepted(facade.endMatch(matchId, MatchTimestampRequest(action.timestamp), client, version))
                val ended = open?.let { requireNotNull(announcements.find(matchId, it.id)) }
                Applied(result, PreparedCanonicalLinks(endTimestamp = result.endedAt, announcementId = ended?.id,
                    announcementEndedAt = ended?.endedAt))
            }
            is PreparedVoice -> spoken(matchId, action, before, accountId, client, version, command.capturedAt)
            is PreparedVoiceCorrection -> correction(matchId, action, before, accountId, client, version, command.capturedAt)
            is PreparedControlAction -> control(matchId, action, before, accountId, client, version, command.capturedAt)
            is PreparedBatch -> {
                if (before.status != MatchStatus.IN_PROGRESS) conflict("PREPARED_SCOPE_MISMATCH", "Only an active match can receive new events")
                if (action.body.expectedLastSequenceNumber != before.lastSequenceNumber || action.body.expectedLogRevision != before.logRevision) throw PreparedBasisProblem(before)
                if (before.logRevision == PREPARED_MAX_COUNTER || before.lastSequenceNumber > Int.MAX_VALUE - action.body.events.size) unsupportedCounter()
                when (val result = events.appendBatch(matchId, action.body, client, version)) {
                    is EventBatchResult.Success -> {
                        if (result.replayed) conflict("PREPARED_COMMAND_CONFLICT", "The event batch was already accepted")
                        Applied(result.response, PreparedCanonicalLinks(eventIds = result.response.events.map { it.id }, pointId = before.pointId))
                    }
                    is EventBatchResult.Rejected -> throw PreparedDomainProblem(if (result.badRequest) HttpStatus.BAD_REQUEST else HttpStatus.CONFLICT, result.problem, result)
                    EventBatchResult.NotFound -> conflict("PREPARED_SCOPE_MISMATCH", "The event batch match is unavailable")
                }
            }
        }
    }

    private fun control(matchId: UUID, action: PreparedControlAction, before: PreparedPositionV1, accountId: UUID,
                        client: PointLineupClient, version: String, capturedAt: java.time.Instant): DispatchResult {
        if (before.status != MatchStatus.IN_PROGRESS) conflict("PREPARED_SCOPE_MISMATCH", "Only an active match can receive prepared controls")
        if (action is PreparedLineupConfirm) {
            if (action.pointId != before.pointId || action.expectedLineupRevision != before.lineupRevision) throw PreparedBasisProblem(before)
            val result = lineups.confirm(matchId, action.pointId,
                ConfirmPointLineupRequest(before.logRevision, action.selection, action.expectedLineupRevision), client, version)
                ?: throw PreparedDomainProblem(HttpStatus.NOT_FOUND, MatchProblem(MatchProblemCode.RESOURCE_NOT_FOUND, "Point not found", "The point is unavailable"))
            return Applied(result, PreparedCanonicalLinks(pointId = result.pointId, lineupRevision = requireNotNull(result.lineup).revision))
        }
        // Use the ordinary locked action executor's preaccepted-operation checks and actual domain results.
        // This path does not create voice metadata or a capture receipt.
        val (operation, time) = when (action) {
            is PreparedPointResult -> {
                val body = action.body
                if (action.pointId != before.pointId || body.expectedLogRevision != before.logRevision ||
                    body.expectedLastSequenceNumber != before.lastSequenceNumber.toLong()) throw PreparedBasisProblem(before)
                if (before.logRevision == PREPARED_MAX_COUNTER || before.lastSequenceNumber == Int.MAX_VALUE) unsupportedCounter()
                VoicePointResultAction(action.pointId, PutPointResultRequest(body.operationId, body.scoringTeamId,
                    body.expectedLogRevision, body.expectedLastSequenceNumber)) to body.occurredAt
            }
            is PreparedUndo -> {
                if (action.body.expectedLastEventId != before.activeTailId || action.body.expectedLogRevision != before.logRevision) throw PreparedBasisProblem(before)
                if (before.logRevision == PREPARED_MAX_COUNTER) unsupportedCounter()
                VoiceUndoAction(action.body) to capturedAt
            }
            is PreparedAnnouncementStart -> VoiceAnnouncementStartAction(action.body) to action.body.startedAt
            is PreparedAnnouncementEnd -> VoiceAnnouncementEndAction(action.announcementId, action.body) to action.body.endedAt
            is PreparedAnnouncementCancel -> VoiceAnnouncementCancelAction(action.announcementId) to capturedAt
            is PreparedLineupConfirm -> error("Lineup handled directly")
        }
        return when (val execution = nonEvents.execute(matchId, accountId, operation, time, client, version)) {
            is VoiceActionExecution.Accepted -> {
                val links = when (val result = execution.result) {
                    is PointResultResponse -> PreparedCanonicalLinks(eventIds = listOf(result.marker.id), pointId = result.pointId, nextPointId = result.nextPointId)
                    is UndoCommandResponse -> PreparedCanonicalLinks(removedEventId = requireNotNull(result.removedEventId))
                    is AnnouncementResponse -> PreparedCanonicalLinks(announcementId = result.id,
                        startTimestamp = result.startedAt.takeIf { action is PreparedAnnouncementStart }, announcementEndedAt = result.endedAt)
                    is AnnouncementCancellationResponse -> PreparedCanonicalLinks(announcementId = result.id)
                    else -> error("Unexpected prepared control response")
                }
                Applied(execution.result, links)
            }
            is VoiceActionExecution.Rejected -> voiceRejected(execution.result)
        }
    }

    private fun spoken(matchId: UUID, action: PreparedVoice, before: PreparedPositionV1, accountId: UUID,
                       client: PointLineupClient, version: String, capturedAt: Instant): DispatchResult {
        if (before.status != MatchStatus.IN_PROGRESS) conflict("PREPARED_SCOPE_MISMATCH", "Only an active match can receive voice input")
        val bytes = action.wire.toByteArray(Charsets.UTF_8)
        val envelope = wire.voice(bytes, voice)
        if (voice.captureIdentityUsed(matchId, envelope.captureId)) alreadyAccepted()
        if (envelope.utteranceStartedAt != capturedAt) conflict("PREPARED_SCOPE_MISMATCH", "Capture time differs from the original voice utterance")
        when (val operation = envelope.action) {
            is VoiceBatchAction -> {
                if (operation.body.expectedLastSequenceNumber != before.lastSequenceNumber || operation.body.expectedLogRevision != before.logRevision) throw PreparedBasisProblem(before)
                if (before.logRevision == PREPARED_MAX_COUNTER || before.lastSequenceNumber > Int.MAX_VALUE - operation.body.events.size) unsupportedCounter()
            }
            is VoicePointResultAction -> {
                if (operation.pointId != before.pointId || operation.body.expectedLogRevision != before.logRevision ||
                    operation.body.expectedLastSequenceNumber != before.lastSequenceNumber.toLong()) throw PreparedBasisProblem(before)
                if (before.logRevision == PREPARED_MAX_COUNTER || before.lastSequenceNumber == Int.MAX_VALUE) unsupportedCounter()
            }
            is VoiceUndoAction -> {
                if (operation.body.expectedLastEventId != before.activeTailId || operation.body.expectedLogRevision != before.logRevision) throw PreparedBasisProblem(before)
                if (before.logRevision == PREPARED_MAX_COUNTER) unsupportedCounter()
            }
            is VoiceAnnouncementStartAction, is VoiceAnnouncementEndAction, is VoiceAnnouncementCancelAction -> Unit
        }
        return when (val accepted = voice.append(matchId, accountId, envelope, client, version, preparedRequestSha256(bytes))) {
            is VoiceCommandResult.Accepted -> {
                if (accepted.replayed) alreadyAccepted()
                val receipt = accepted.receipt
                val result = receipt["result"]
                val captureId = receipt.uuid("captureId").also { check(it == envelope.captureId) }
                val links = when (envelope.action) {
                    is VoiceBatchAction -> PreparedCanonicalLinks(eventIds = result["events"].map { it.uuid("id") }, pointId = before.pointId)
                    is VoicePointResultAction -> PreparedCanonicalLinks(eventIds = listOf(result["marker"].uuid("id")),
                        pointId = result.uuid("pointId"), nextPointId = result.uuid("nextPointId"))
                    is VoiceUndoAction -> PreparedCanonicalLinks(removedEventId = result.uuid("removedEventId"))
                    is VoiceAnnouncementStartAction -> PreparedCanonicalLinks(announcementId = result.uuid("id"), startTimestamp = Instant.parse(result["startedAt"].asText()))
                    is VoiceAnnouncementEndAction -> PreparedCanonicalLinks(announcementId = result.uuid("id"), announcementEndedAt = Instant.parse(result["endedAt"].asText()))
                    is VoiceAnnouncementCancelAction -> PreparedCanonicalLinks(announcementId = result.uuid("id"))
                }
                Applied(receipt, links.copy(captureId = captureId))
            }
            else -> voiceRejected(accepted)
        }
    }

    private fun correction(matchId: UUID, action: PreparedVoiceCorrection, before: PreparedPositionV1, accountId: UUID,
                           client: PointLineupClient, version: String, capturedAt: Instant): DispatchResult {
        if (before.status != MatchStatus.IN_PROGRESS) conflict("PREPARED_SCOPE_MISMATCH", "Only an active match can receive a prepared correction")
        val bytes = action.wire.toByteArray(Charsets.UTF_8)
        val request = wire.correction(bytes, corrections)
        if (corrections.correctionIdentityUsed(matchId, request.correctionId)) alreadyAccepted()
        if (request.voiceCapture?.utteranceStartedAt?.let { it != capturedAt } == true)
            conflict("PREPARED_SCOPE_MISMATCH", "Capture time differs from the original clarification utterance")
        if (request.expectedLogRevision != before.logRevision) throw PreparedBasisProblem(before)
        if (before.logRevision == PREPARED_MAX_COUNTER) unsupportedCounter()
        // B2 derives the identified point and validates that point's nullable lineup revision and role chain.
        val result = try { corrections.correct(matchId, action.mentionId, accountId, request, preparedRequestSha256(bytes), client, version) }
        catch (rejection: VoiceCorrectionRejected) { throw PreparedDomainProblem(HttpStatus.CONFLICT, rejection.problem) }
            ?: missingOperation()
        return Applied(result, PreparedCanonicalLinks(eventIds = result["changes"].map { it.uuid("eventId") }.distinct(),
            pointId = result.uuid("pointId"), lineupRevision = result["lineupRevision"].takeUnless(JsonNode::isNull)?.longValue(),
            captureId = result["voiceCaptureId"].takeUnless(JsonNode::isNull)?.let { UUID.fromString(it.asText()) }, correctionId = result.uuid("correctionId")))
    }

    private fun voiceRejected(result: VoiceCommandResult): DispatchResult = when (result) {
        is VoiceCommandResult.ActionRejected -> {
            if (result.problem.code == MatchProblemCode.VOICE_CAPTURE_CONFLICT) alreadyAccepted()
            result.commandResult?.let { RejectedUndo(result.problem, it) }
                ?: throw PreparedDomainProblem(if (result.badRequest) HttpStatus.BAD_REQUEST else HttpStatus.CONFLICT, result.problem)
        }
        is VoiceCommandResult.Rejected -> {
            if (result.rejection.problem.code == MatchProblemCode.VOICE_CAPTURE_CONFLICT) alreadyAccepted()
            throw PreparedDomainProblem(if (result.rejection.badRequest) HttpStatus.BAD_REQUEST else HttpStatus.CONFLICT, result.rejection.problem, result.rejection)
        }
        VoiceCommandResult.NotFound -> missingOperation()
        is VoiceCommandResult.Accepted -> error("Unexpected accepted voice response")
    }

    private fun JsonNode.uuid(field: String): UUID = UUID.fromString(get(field).asText())
    private fun alreadyAccepted(): Nothing = conflict("PREPARED_COMMAND_CONFLICT", "The operation was already accepted")
    private fun missingOperation(): Nothing = throw PreparedDomainProblem(HttpStatus.NOT_FOUND,
        MatchProblem(MatchProblemCode.RESOURCE_NOT_FOUND, "Prepared operation not found", "The operation target is unavailable"))

    private fun accepted(result: MatchCommandResult<MatchResponse>): MatchResponse = when (result) {
        is MatchCommandResult.Success -> result.value
        is MatchCommandResult.InvalidRequest -> throw PreparedDomainProblem(HttpStatus.BAD_REQUEST, result.problem)
        is MatchCommandResult.InvalidState -> throw PreparedDomainProblem(HttpStatus.CONFLICT, result.problem)
        is MatchCommandResult.Conflict -> throw PreparedDomainProblem(HttpStatus.CONFLICT, result.problem)
        MatchCommandResult.NotFound -> conflict("PREPARED_SCOPE_MISMATCH", "The lifecycle match is unavailable")
    }

    private fun canonical(value: Any): String = try {
        PreparedCanonicalJson.encode(json.valueToTree<JsonNode>(value)).toString(Charsets.UTF_8)
    } catch (_: IllegalArgumentException) { unsupportedCounter() }
    private fun conflict(code: String, detail: String): Nothing = throw PreparedPermitProblem(HttpStatus.CONFLICT, code, detail)
    private fun unsupportedCounter(): Nothing = conflict("PREPARED_COUNTER_UNSUPPORTED", "The canonical match state cannot be represented losslessly in prepared v1")
}
