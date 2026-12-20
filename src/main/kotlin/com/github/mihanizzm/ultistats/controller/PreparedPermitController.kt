package com.github.mihanizzm.ultistats.controller

import com.github.mihanizzm.ultistats.service.PreparedPermitProblem
import com.github.mihanizzm.ultistats.service.PreparedPermitReceipt
import com.github.mihanizzm.ultistats.service.PreparedPermitRequest
import com.github.mihanizzm.ultistats.service.PreparedPermitService
import com.github.mihanizzm.ultistats.service.preparedRequestSha256
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import jakarta.servlet.http.HttpServletRequest
import org.springframework.dao.DataAccessException
import org.springframework.dao.DuplicateKeyException
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
internal class PreparedPermitController(private val permits: PreparedPermitService) {
    @PostMapping("/api/v1/matches/{matchId}/offline-preparations", consumes = ["application/json"])
    @Operation(summary = "Prepare a signed local match capture permit",
        description = "SPORTS_WRITE and current identity/CSRF are required. The permit only enables local capture. Freeze exact UTF-8 bytes for immutable same-owner recovery; fresh grants require the complete v1 dispatcher.")
    @ApiResponses(
        ApiResponse(responseCode = "201", description = "Independent new preparation", content = [Content(schema = Schema(implementation = PreparedPermitReceipt::class))]),
        ApiResponse(responseCode = "200", description = "Immutable exact original preparation", content = [Content(schema = Schema(implementation = PreparedPermitReceipt::class))]),
        ApiResponse(responseCode = "400", description = "Invalid request", content = [Content(schema = Schema(implementation = PreparedPermitProblemDetail::class))]),
        ApiResponse(responseCode = "401", description = "Current authentication is required", content = [Content(schema = Schema(implementation = ProblemDetail::class))]),
        ApiResponse(responseCode = "403", description = "Trusted transport, authority or CSRF denied", content = [Content(schema = Schema(implementation = ProblemDetail::class))]),
        ApiResponse(responseCode = "404", description = "Match not found"),
        ApiResponse(responseCode = "409", description = "Request, prior preparation, scope or canonical state conflict", content = [Content(schema = Schema(implementation = PreparedPermitProblemDetail::class))]),
        ApiResponse(responseCode = "503", description = "Complete delivery or signer prerequisites unavailable", content = [Content(schema = Schema(implementation = PreparedPermitProblemDetail::class))]),
    )
    fun prepare(@PathVariable matchId: UUID,
        @io.swagger.v3.oas.annotations.parameters.RequestBody(content = [Content(schema = Schema(implementation = PreparedPermitRequest::class))])
        @RequestBody bytes: ByteArray, request: HttpServletRequest): ResponseEntity<*> = try {
        val decoded = permits.decode(bytes)
        val result = permits.prepare(matchId, decoded, preparedRequestSha256(bytes), request)
        if (result == null) ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore()).build<Void>()
        else ResponseEntity.status(if (result.replayed) HttpStatus.OK else HttpStatus.CREATED)
            .cacheControl(CacheControl.noStore()).body(result.receipt)
    } catch (problem: PreparedPermitProblem) {
        val body = ProblemDetail.forStatusAndDetail(problem.status, problem.detail).apply {
            setProperty("code", problem.code)
            if (problem.code == "PREPARED_PREVIOUS_PREPARATION_CONFLICT") setProperty("latestPreparationId", problem.latestPreparationId)
        }
        ResponseEntity.status(problem.status).cacheControl(CacheControl.noStore()).body(body)
    } catch (_: DuplicateKeyException) {
        ResponseEntity.status(HttpStatus.CONFLICT).cacheControl(CacheControl.noStore()).body(
            ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "The request ID already identifies a different preparation request").apply {
                setProperty("code", "PREPARED_REQUEST_CONFLICT")
            })
    } catch (_: DataAccessException) {
        ResponseEntity.internalServerError().cacheControl(CacheControl.noStore()).body(
            ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "The preparation could not be committed"))
    }
}

internal class PreparedPermitProblemDetail : ProblemDetail() {
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "Stable prepared request or readiness conflict code")
    var code: String? = null
    @field:Schema(description = "Latest preparation of the currently authorized same owner, only when acknowledgment conflicts.")
    var latestPreparationId: UUID? = null
}
