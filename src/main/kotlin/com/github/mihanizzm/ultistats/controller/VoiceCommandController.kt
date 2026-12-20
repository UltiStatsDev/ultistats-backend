package com.github.mihanizzm.ultistats.controller

import com.github.mihanizzm.ultistats.auth.model.AuthPrincipal
import com.github.mihanizzm.ultistats.service.EventIdempotencyConflictException
import com.github.mihanizzm.ultistats.service.EventService
import com.github.mihanizzm.ultistats.service.PointLineupClient
import com.github.mihanizzm.ultistats.service.VoiceCommandResult
import com.github.mihanizzm.ultistats.service.VoiceCommandService
import com.github.mihanizzm.ultistats.service.result.EventBatchResult
import com.github.mihanizzm.ultistats.validation.match.MatchProblem
import com.github.mihanizzm.ultistats.validation.match.MatchProblemCode
import jakarta.servlet.http.HttpServletRequest
import org.springframework.dao.DataAccessException
import org.springframework.http.ProblemDetail
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import java.net.URI
import java.util.UUID
import java.security.MessageDigest
import java.util.HexFormat
import com.github.mihanizzm.ultistats.service.VoiceBatchEnvelope
import com.github.mihanizzm.ultistats.dto.response.VoiceCommandReceiptResponse
import com.github.mihanizzm.ultistats.service.VoiceBatchAction
import com.github.mihanizzm.ultistats.dto.response.VoiceCommandReadResponse
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.ArraySchema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema

@RestController
@RequestMapping("/api/v1/matches/{matchId}/voice-commands")
class VoiceCommandController(private val voice: VoiceCommandService, private val events: EventService) {
    @PostMapping(consumes = ["application/json"])
    @Operation(summary = "Atomically accept a typed voice command and its provenance",
        description = "Requires SPORTS_WRITE, CSRF, authoritative Engine and matching version for a fresh capture. Freeze exact UTF-8 request bytes for recovery.")
    @ApiResponses(
        ApiResponse(responseCode = "201", description = "New capture and typed action committed", content = [Content(schema = Schema(implementation = VoiceCommandReceiptResponse::class))]),
        ApiResponse(responseCode = "200", description = "Immutable exact accepted capture replay", content = [Content(schema = Schema(implementation = VoiceCommandReceiptResponse::class))]),
        ApiResponse(responseCode = "400", description = "Invalid typed capture", content = [Content(schema = Schema(implementation = ProblemDetail::class))]),
        ApiResponse(responseCode = "404", description = "Match or action target not found"),
        ApiResponse(responseCode = "409", description = "Capture conflict or rejected action; durable Undo rejection includes commandResult",
            content = [Content(schema = Schema(oneOf = [EventBatchProblem::class, UndoCommandProblem::class, ProblemDetail::class]))]),
    )
    fun append(@PathVariable matchId: UUID, @io.swagger.v3.oas.annotations.parameters.RequestBody(content = [Content(schema = Schema(implementation = VoiceBatchEnvelope::class))]) @RequestBody body: ByteArray, request: HttpServletRequest): ResponseEntity<*> {
        val actor = (request.getAttribute(AuthPrincipal::class.java.name) as? AuthPrincipal)?.accountId
            ?: return ResponseEntity.status(HttpStatus.FORBIDDEN).build<Void>()
        val command = try { voice.decode(body) } catch (_: IllegalArgumentException) {
            val invalid = MatchProblem(MatchProblemCode.VOICE_CAPTURE_INVALID, "Invalid voice command", "The typed capture envelope is invalid")
            return ResponseEntity.badRequest().body(invalid.toProblemDetail(HttpStatus.BAD_REQUEST, URI.create(request.requestURI)))
        }
        val result = try {
            voice.append(matchId, actor, command, request.pointLineupClient(), request.matchEngineVersion(),
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)))
        } catch (exception: EventIdempotencyConflictException) {
            val snapshot = events.snapshot(matchId, PointLineupClient.POINT_RESULTS, appendOnly = true)
                ?: return ResponseEntity.notFound().build<Void>()
            VoiceCommandResult.Rejected(EventBatchResult.Rejected(
                MatchProblem(MatchProblemCode.EVENT_IDEMPOTENCY_CONFLICT, "Event idempotency conflict", "Event already exists with a different payload"),
                snapshot.lastSequenceNumber, snapshot.logRevision, exception.eventId,
                (command.action as? VoiceBatchAction)?.body?.events?.indexOfFirst { it?.eventId == exception.eventId }?.takeIf { it >= 0 },
            ))
        } catch (_: DataAccessException) {
            // The transactional proxy has rolled back. Do not expose SQL details that can contain speech text.
            return ResponseEntity.internalServerError().cacheControl(CacheControl.noStore()).body(
                ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "The voice command could not be committed"))
        }
        return when (result) {
            VoiceCommandResult.NotFound -> ResponseEntity.notFound().build<Void>()
            is VoiceCommandResult.Accepted -> ResponseEntity.status(if (result.replayed) HttpStatus.OK else HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore()).body(result.receipt)
            is VoiceCommandResult.ActionRejected -> {
                val status = if (result.badRequest) HttpStatus.BAD_REQUEST else HttpStatus.CONFLICT
                val problem = result.problem.toProblemDetail(status, URI.create(request.requestURI)).apply {
                    result.commandResult?.let { setProperty("commandResult", it) }
                }
                ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(problem)
            }
            is VoiceCommandResult.Rejected -> {
                val rejected = result.rejection
                val status = if (rejected.badRequest) HttpStatus.BAD_REQUEST else HttpStatus.CONFLICT
                val problem = rejected.problem.toProblemDetail(status, URI.create(request.requestURI)).apply {
                    setProperty("lastSequenceNumber", rejected.lastSequenceNumber)
                    setProperty("logRevision", rejected.logRevision)
                    rejected.eventId?.let { setProperty("eventId", it) }
                    rejected.eventIndex?.let { setProperty("eventIndex", it) }
                }
                ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(problem)
            }
        }
    }

    @GetMapping("/{captureId}")
    @Operation(summary = "Read the accepted capture, including exact request digest and immutable receipt")
    @ApiResponse(responseCode = "200", description = "Staff-only accepted capture",
        content = [Content(schema = Schema(implementation = VoiceCommandReadResponse::class))])
    fun read(@PathVariable matchId: UUID, @PathVariable captureId: UUID): ResponseEntity<*> =
        voice.find(matchId, captureId)?.let { ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(it) }
            ?: ResponseEntity.notFound().build<Void>()

    @GetMapping
    @Operation(summary = "Read a bounded staff-only list of accepted captures, newest accepted first")
    @ApiResponse(responseCode = "200", description = "Accepted captures",
        content = [Content(array = ArraySchema(schema = Schema(implementation = VoiceCommandReadResponse::class)))])
    fun list(@PathVariable matchId: UUID, @RequestParam(defaultValue = "20") limit: Int,
             @RequestParam(defaultValue = "0") offset: Int): ResponseEntity<*> {
        if (limit !in 1..100 || offset < 0) return ResponseEntity.badRequest().build<Void>()
        return voice.list(matchId, limit, offset)?.let { ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(it) }
            ?: ResponseEntity.notFound().build<Void>()
    }
}
