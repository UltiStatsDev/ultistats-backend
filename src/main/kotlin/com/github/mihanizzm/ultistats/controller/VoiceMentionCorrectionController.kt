package com.github.mihanizzm.ultistats.controller

import com.github.mihanizzm.ultistats.auth.model.AuthPrincipal
import com.github.mihanizzm.ultistats.service.VoiceCorrectionRejected
import com.github.mihanizzm.ultistats.service.VoiceMentionCorrectionRequest
import com.github.mihanizzm.ultistats.service.VoiceMentionCorrectionResponse
import com.github.mihanizzm.ultistats.service.VoiceMentionCorrectionService
import com.github.mihanizzm.ultistats.validation.match.MatchProblem
import com.github.mihanizzm.ultistats.validation.match.MatchProblemCode
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import jakarta.servlet.http.HttpServletRequest
import org.springframework.dao.DataAccessException
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import java.net.URI
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

@RestController
@RequestMapping("/api/v2/matches/{matchId}/voice-mentions/{mentionId}/correction")
class VoiceMentionCorrectionController(private val corrections: VoiceMentionCorrectionService) {
    @PutMapping(consumes = ["application/json"], produces = ["application/json", "application/problem+json"])
    @Operation(summary = "Identify one accepted UNKNOWN voice mention and its linked roles", description =
        "Requires SPORTS_WRITE and CSRF, authoritative matching Engine for new corrections. Freeze exact UTF-8 bytes for replay.")
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Immutable accepted correction receipt", content = [Content(mediaType = "application/json", schema = Schema(implementation = VoiceMentionCorrectionResponse::class))]),
        ApiResponse(responseCode = "400", description = "Invalid correction payload", content = [Content(mediaType = "application/problem+json", schema = Schema(implementation = ProblemDetail::class))]),
        ApiResponse(responseCode = "404", description = "Match or mention not found"),
        ApiResponse(responseCode = "409", description = "Correction conflict or rejected Engine replay", content = [Content(mediaType = "application/problem+json", schema = Schema(implementation = ProblemDetail::class))]),
    )
    fun correct(@PathVariable matchId: UUID, @PathVariable mentionId: UUID,
        @io.swagger.v3.oas.annotations.parameters.RequestBody(content = [Content(schema = Schema(implementation = VoiceMentionCorrectionRequest::class))])
        @RequestBody body: ByteArray, request: HttpServletRequest): ResponseEntity<*> {
        val actor = (request.getAttribute(AuthPrincipal::class.java.name) as? AuthPrincipal)?.accountId
            ?: return ResponseEntity.status(HttpStatus.FORBIDDEN).build<Void>()
        fun problem(status: HttpStatus, problem: MatchProblem) = ResponseEntity.status(status).cacheControl(CacheControl.noStore())
            .body(problem.toProblemDetail(status, URI.create(request.requestURI)))
        val command = try { corrections.decode(body) } catch (_: IllegalArgumentException) {
            return problem(HttpStatus.BAD_REQUEST, MatchProblem(MatchProblemCode.VOICE_CORRECTION_INVALID,
                "Invalid voice correction", "The typed correction payload is invalid"))
        }
        return try {
            val result = corrections.correct(matchId, mentionId, actor, command,
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)), request.pointLineupClient(), request.matchEngineVersion())
            if (result == null) ResponseEntity.notFound().build<Void>()
            else ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result)
        } catch (rejection: VoiceCorrectionRejected) {
            problem(HttpStatus.CONFLICT, rejection.problem)
        } catch (_: DataAccessException) {
            ResponseEntity.internalServerError().cacheControl(CacheControl.noStore()).body(
                ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "The voice correction could not be committed"))
        }
    }
}
