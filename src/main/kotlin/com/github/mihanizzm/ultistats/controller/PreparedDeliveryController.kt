package com.github.mihanizzm.ultistats.controller

import com.github.mihanizzm.ultistats.service.*
import com.github.mihanizzm.ultistats.dto.response.UndoCommandResponse
import com.github.mihanizzm.ultistats.exception.AnnouncementConflictException
import com.github.mihanizzm.ultistats.model.MatchStatus
import com.github.mihanizzm.ultistats.model.events.EventType
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.dao.DataAccessException
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import java.net.URI
import java.util.UUID

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@RequestMapping("/api/v1/matches/{matchId}/offline-preparations/{preparationId}")
internal class PreparedDeliveryController(private val wire: PreparedDeliveryWire, private val delivery: PreparedDeliveryService,
                                          private val domainErrors: ApiExceptionHandler) {
    @PostMapping("/commands", consumes = ["application/json"])
    @Operation(summary = "Deliver one frozen prepared command", description = "Current SPORTS_WRITE, identity and CSRF required. Exact receipt retry is evaluated before fresh delivery guards.")
    @ApiResponses(
        ApiResponse(responseCode = "201", description = "Command atomically committed", content = [Content(schema = Schema(implementation = PreparedReceiptV1::class))]),
        ApiResponse(responseCode = "200", description = "Immutable accepted receipt", content = [Content(schema = Schema(implementation = PreparedReceiptV1::class))]),
        ApiResponse(responseCode = "400", description = "Invalid prepared command request", content = [Content(schema = Schema(implementation = PreparedDeliveryProblemDetail::class))]),
        ApiResponse(responseCode = "409", description = "Prepared or existing domain conflict", content = [Content(schema = Schema(implementation = PreparedDeliveryProblemDetail::class))]),
    )
    fun command(@PathVariable matchId: UUID, @PathVariable preparationId: UUID,
        @io.swagger.v3.oas.annotations.parameters.RequestBody(content = [Content(schema = Schema(implementation = PreparedCommandV1::class))])
        @RequestBody bytes: ByteArray, request: HttpServletRequest): ResponseEntity<*> = respond(request) {
        when (val result = delivery.command(matchId, preparationId, wire.command(bytes), preparedRequestSha256(bytes), request)) {
            is PreparedCommandResult.Accepted -> ResponseEntity.status(if (result.replayed) HttpStatus.OK else HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore()).body(result.receipt)
            is PreparedCommandResult.Rejected -> ResponseEntity.status(HttpStatus.CONFLICT).cacheControl(CacheControl.noStore()).body(
                result.problem.toProblemDetail(HttpStatus.CONFLICT, URI.create(request.requestURI)).apply { setProperty("commandResult", result.commandResult) })
            null -> missing()
        }
    }

    @GetMapping("/receipts/{commandId}")
    @Operation(summary = "Read the immutable original prepared command receipt")
    @ApiResponse(responseCode = "200", description = "Historical accepted receipt", content = [Content(schema = Schema(implementation = PreparedReceiptV1::class))])
    fun receipt(@PathVariable matchId: UUID, @PathVariable preparationId: UUID, @PathVariable commandId: UUID,
                request: HttpServletRequest): ResponseEntity<*> = respond(request) {
        delivery.receipt(matchId, preparationId, commandId, request)?.let { ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(it) } ?: missing()
    }

    @GetMapping("/state")
    @Operation(summary = "Read currently canonical prepared match snapshot", description = "Current snapshot and basis; not a new local capture permit or historical receipt.")
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Current canonical state", content = [Content(schema = Schema(implementation = PreparedSnapshotV1::class))]),
        ApiResponse(responseCode = "409", description = "Unsupported canonical state", content = [Content(schema = Schema(implementation = PreparedDeliveryProblemDetail::class))]),
    )
    fun state(@PathVariable matchId: UUID, @PathVariable preparationId: UUID, request: HttpServletRequest): ResponseEntity<*> = respond(request) {
        delivery.state(matchId, preparationId, request)?.let { ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(it) } ?: missing()
    }

    @PostMapping("/resume", consumes = ["application/json"])
    @Operation(summary = "Explicitly resume prepared delivery with the current same-owner session", description = "No change to the original capture expiry, predecessor or canonical state. Exact historical replay never changes the current delivery session.")
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Immutable resume result", content = [Content(schema = Schema(implementation = PreparedResumeResponse::class))]),
        ApiResponse(responseCode = "400", description = "Invalid resume request", content = [Content(schema = Schema(implementation = PreparedDeliveryProblemDetail::class))]),
        ApiResponse(responseCode = "409", description = "Prepared resume conflict", content = [Content(schema = Schema(implementation = PreparedDeliveryProblemDetail::class))]),
    )
    fun resume(@PathVariable matchId: UUID, @PathVariable preparationId: UUID,
        @io.swagger.v3.oas.annotations.parameters.RequestBody(content = [Content(schema = Schema(implementation = PreparedResumeRequest::class))])
        @RequestBody bytes: ByteArray, request: HttpServletRequest): ResponseEntity<*> = respond(request) {
        delivery.resume(matchId, preparationId, wire.resume(bytes), preparedRequestSha256(bytes), request)?.let {
            ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(it)
        } ?: missing()
    }

    private fun respond(request: HttpServletRequest, action: () -> ResponseEntity<*>): ResponseEntity<*> = try { action() }
    catch (problem: PreparedPermitProblem) {
        ResponseEntity.status(problem.status).cacheControl(CacheControl.noStore()).body(
            ProblemDetail.forStatusAndDetail(problem.status, problem.detail).apply { setProperty("code", problem.code) })
    } catch (problem: PreparedBasisProblem) {
        ResponseEntity.status(HttpStatus.CONFLICT).cacheControl(CacheControl.noStore()).body(
            ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "The canonical match no longer matches the accepted predecessor").apply {
                setProperty("code", "PREPARED_BASE_CONFLICT")
                setProperty("logRevision", problem.position.logRevision)
                setProperty("lastSequenceNumber", problem.position.lastSequenceNumber)
            })
    } catch (problem: PreparedDomainProblem) {
        val body = problem.problem.toProblemDetail(problem.status, URI.create(request.requestURI)).apply {
            problem.batch?.let { setProperty("logRevision", it.logRevision); setProperty("lastSequenceNumber", it.lastSequenceNumber)
                it.eventId?.let { id -> setProperty("eventId", id) }; it.eventIndex?.let { index -> setProperty("eventIndex", index) } }
        }
        ResponseEntity.status(problem.status).cacheControl(CacheControl.noStore()).body(body)
    } catch (problem: PointLineupRejectedException) {
        noStore(domainErrors.rejected(problem, request))
    } catch (problem: PointResultClientRequiredException) {
        noStore(domainErrors.rejected(problem, request))
    } catch (problem: PointCompletionHistoryRejected) {
        noStore(domainErrors.rejected(problem, request))
    } catch (problem: AnnouncementConflictException) {
        noStore(domainErrors.handleAnnouncementConflict(problem, request))
    } catch (problem: EventIdempotencyConflictException) {
        ResponseEntity.status(HttpStatus.CONFLICT).cacheControl(CacheControl.noStore()).body(
            ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "The event ID already exists with a different payload").apply {
                setProperty("code", "EVENT_IDEMPOTENCY_CONFLICT"); setProperty("eventId", problem.eventId)
            })
    } catch (_: DataAccessException) {
        ResponseEntity.internalServerError().cacheControl(CacheControl.noStore()).body(
            ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "The prepared delivery could not be committed"))
    }
    private fun noStore(response: ResponseEntity<ProblemDetail>) = ResponseEntity.status(response.statusCode)
        .headers(response.headers).cacheControl(CacheControl.noStore()).body(response.body)
    private fun missing() = ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore()).build<Void>()
}

internal class PreparedDeliveryProblemDetail : ProblemDetail() {
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED) var code: String? = null
    var currentStatus: MatchStatus? = null
    var currentState: String? = null
    var attemptedEventType: EventType? = null
    var logRevision: Long? = null
    var lastSequenceNumber: Int? = null
    var eventId: UUID? = null
    var eventIndex: Int? = null
    var commandResult: UndoCommandResponse? = null
}
