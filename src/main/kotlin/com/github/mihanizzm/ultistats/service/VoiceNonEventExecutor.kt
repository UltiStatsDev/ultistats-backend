package com.github.mihanizzm.ultistats.service

import com.github.mihanizzm.ultistats.controller.AnnouncementCancellationResponse
import com.github.mihanizzm.ultistats.controller.toResponse
import com.github.mihanizzm.ultistats.dto.response.UndoCommandOutcome
import com.github.mihanizzm.ultistats.repository.jpa.MatchAnnouncementRepository
import com.github.mihanizzm.ultistats.service.result.MatchCommandResult
import com.github.mihanizzm.ultistats.service.result.UndoCommandResult
import com.github.mihanizzm.ultistats.validation.match.MatchProblem
import com.github.mihanizzm.ultistats.validation.match.MatchProblemCode
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.UUID

internal sealed interface VoiceActionExecution {
    data class Accepted(val result: Any, val links: VoiceActionLinks) : VoiceActionExecution
    data class Rejected(val result: VoiceCommandResult) : VoiceActionExecution
}

/** Caller owns the existing match lock and the provenance transaction. */
@Component
class VoiceNonEventExecutor(
    private val events: EventService,
    private val announcements: MatchAnnouncementService,
    private val intervals: MatchAnnouncementRepository,
) {
    internal fun execute(
        matchId: UUID, accountId: UUID, action: VoiceAction, time: Instant, client: PointLineupClient, version: String?,
    ): VoiceActionExecution = when (action) {
        is VoiceBatchAction -> error("Event batches use the locked staged pipeline")
        is VoiceUndoAction -> undo(matchId, action, client, version)
        is VoicePointResultAction -> matchResult(events.putPointResult(matchId, action.pointId, action.body, client, version, time)) {
            if (it.replayed) attached()
            else VoiceActionExecution.Accepted(it, VoiceActionLinks(operationId = it.marker.id, pointId = it.pointId))
        }
        is VoiceAnnouncementStartAction -> matchResult(
            announcements.start(matchId, action.body.id, action.body.teamId, action.body.startedAt, version),
        ) {
            if (!it.created) attached()
            else VoiceActionExecution.Accepted(it.interval.toResponse(), VoiceActionLinks(announcementId = it.interval.id))
        }
        is VoiceAnnouncementEndAction -> {
            if (intervals.find(matchId, action.announcementId)?.endedAt == action.body.endedAt) attached()
            else matchResult(announcements.end(matchId, action.announcementId, action.body.endedAt, version)) {
                VoiceActionExecution.Accepted(it.toResponse(), VoiceActionLinks(announcementId = it.id))
            }
        }
        is VoiceAnnouncementCancelAction -> {
            if (intervals.findCancelledAt(matchId, action.announcementId) != null) attached()
            else matchResult(announcements.cancel(matchId, action.announcementId, accountId, version)) {
                VoiceActionExecution.Accepted(AnnouncementCancellationResponse(action.announcementId, it),
                    VoiceActionLinks(announcementId = action.announcementId))
            }
        }
    }

    private fun undo(matchId: UUID, action: VoiceUndoAction, client: PointLineupClient, version: String?): VoiceActionExecution {
        val existing = action.body.commandId?.let { events.undoOutcome(matchId, it) }
        if (existing?.outcome == UndoCommandOutcome.APPLIED) return attached()
        return when (val outcome = events.undo(matchId, action.body, client, version)) {
            UndoCommandResult.NotFound -> VoiceActionExecution.Rejected(VoiceCommandResult.NotFound)
            is UndoCommandResult.Invalid -> rejected(outcome.problem, badRequest = true)
            is UndoCommandResult.Conflict -> rejected(outcome.problem)
            is UndoCommandResult.Recorded -> {
                val response = outcome.response
                if (response.outcome == UndoCommandOutcome.APPLIED) {
                    VoiceActionExecution.Accepted(response, VoiceActionLinks(commandId = response.commandId, removedEventId = response.removedEventId))
                } else {
                    val rejection = requireNotNull(response.rejection)
                    VoiceActionExecution.Rejected(VoiceCommandResult.ActionRejected(
                        MatchProblem(rejection.code, "Undo command rejected", rejection.detail), commandResult = response,
                    ))
                }
            }
        }
    }

    private fun <T> matchResult(result: MatchCommandResult<T>, accepted: (T) -> VoiceActionExecution): VoiceActionExecution =
        when (result) {
            is MatchCommandResult.Success -> accepted(result.value)
            MatchCommandResult.NotFound -> VoiceActionExecution.Rejected(VoiceCommandResult.NotFound)
            is MatchCommandResult.InvalidRequest -> rejected(result.problem, badRequest = true)
            is MatchCommandResult.InvalidState -> rejected(result.problem)
            is MatchCommandResult.Conflict -> rejected(result.problem)
        }

    private fun attached() = rejected(MatchProblem(MatchProblemCode.VOICE_CAPTURE_CONFLICT, "Voice command conflict",
        "The action was already accepted"))

    private fun rejected(problem: MatchProblem, badRequest: Boolean = false) =
        VoiceActionExecution.Rejected(VoiceCommandResult.ActionRejected(problem, badRequest))
}
