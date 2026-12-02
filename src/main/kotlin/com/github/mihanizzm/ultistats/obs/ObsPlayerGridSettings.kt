package com.github.mihanizzm.ultistats.obs

import com.fasterxml.jackson.annotation.JsonValue
import com.fasterxml.jackson.databind.JsonNode
import com.github.mihanizzm.ultistats.auth.security.AuthProblem
import com.github.mihanizzm.ultistats.exception.InvalidPatchException
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.*
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.util.UUID

enum class ObsPlayerGrid(@get:JsonValue val wire: String, val rows: Int, val columns: Int) {
    ONE_BY_FIVE("1x5", 1, 5), TWO_BY_FIVE("2x5", 2, 5), ONE_BY_SEVEN("1x7", 1, 7), TWO_BY_SEVEN("2x7", 2, 7);

    val capacity: Int get() = rows * columns
    fun pages(players: Int): Long = (players + capacity - 1L) / capacity

    companion object {
        fun parse(wire: String?) = entries.firstOrNull { it.wire == wire }
            ?: throw InvalidPatchException("Grid must be one of 1x5, 2x5, 1x7, 2x7")
    }
}

data class ObsPlayerGrids(val roster: ObsPlayerGrid = ObsPlayerGrid.TWO_BY_FIVE, val point: ObsPlayerGrid = ObsPlayerGrid.TWO_BY_FIVE)

internal class ObsPlayerGridHistory(private val revisions: List<Pair<Instant, ObsPlayerGrids>>) {
    val current: ObsPlayerGrids get() = revisions.firstOrNull()?.second ?: ObsPlayerGrids()
    fun at(epoch: Instant?): ObsPlayerGrids = revisions.firstOrNull { epoch != null && it.first <= epoch }?.second ?: ObsPlayerGrids()
}

@Service
class ObsPlayerGridSettings(private val jdbc: JdbcTemplate, private val clock: Clock) {
    internal fun history(matchId: UUID) = ObsPlayerGridHistory(jdbc.query(
        "SELECT effective_at, roster_grid, point_grid FROM obs_player_grid_history WHERE match_id = ? ORDER BY id DESC",
        { rs, _ -> rs.getTimestamp(1).toInstant() to ObsPlayerGrids(ObsPlayerGrid.parse(rs.getString(2)), ObsPlayerGrid.parse(rs.getString(3))) }, matchId,
    ))

    @Transactional(readOnly = true)
    fun get(matchId: UUID): ObsPlayerGrids {
        requireMatch(matchId, false)
        return history(matchId).current
    }

    @Transactional
    fun save(matchId: UUID, body: JsonNode): ObsPlayerGrids {
        if (!body.isObject || body.isEmpty || body.fieldNames().asSequence().any { it != "roster" && it != "point" }) {
            throw InvalidPatchException("Supply roster, point or both grid values")
        }
        val roster = body.get("roster")?.let { ObsPlayerGrid.parse(it.textValue()) }
        val point = body.get("point")?.let { ObsPlayerGrid.parse(it.textValue()) }
        requireMatch(matchId, true)
        val current = history(matchId).current
        val next = ObsPlayerGrids(roster ?: current.roster, point ?: current.point)
        if (next != current) jdbc.update(
            "INSERT INTO obs_player_grid_history(match_id, effective_at, roster_grid, point_grid) VALUES (?, ?, ?, ?)",
            matchId, Timestamp.from(clock.instant()), next.roster.wire, next.point.wire,
        )
        return next
    }

    private fun requireMatch(matchId: UUID, lock: Boolean) {
        val query = "SELECT id FROM matches WHERE id = ? AND deleted_at IS NULL" + if (lock) " FOR UPDATE" else ""
        if (jdbc.query(query, { rs, _ -> rs.getObject(1, UUID::class.java) }, matchId).isEmpty()) {
            throw AuthProblem(404, "OBS_SOURCE_MATCH_NOT_FOUND")
        }
    }
}

@RestController
@RequestMapping("/api/v1/obs/infographics/grids/{matchId}")
@SecurityRequirement(name = "staffSession")
class ObsPlayerGridController(private val settings: ObsPlayerGridSettings) {
    @GetMapping
    fun get(@PathVariable matchId: UUID) = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(settings.get(matchId))

    @PutMapping
    fun put(@PathVariable matchId: UUID, @RequestBody body: JsonNode) =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(settings.save(matchId, body))
}
