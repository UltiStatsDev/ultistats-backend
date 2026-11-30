package com.github.mihanizzm.ultistats.obs

import com.fasterxml.jackson.databind.JsonNode
import com.github.mihanizzm.ultistats.exception.InvalidPatchException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.sql.Timestamp

internal const val DEFAULT_INFOGRAPHICS_PAGE_SECONDS = 8
internal const val DEFAULT_INFOGRAPHICS_STATS_SECONDS = 15

@Service
class ObsInfographicsSettingsService(private val jdbc: JdbcTemplate, private val clock: Clock) {
    private val defaults = ObsInfographicsSettings(
        rosterPageSeconds = DEFAULT_INFOGRAPHICS_PAGE_SECONDS,
        pointPageSeconds = DEFAULT_INFOGRAPHICS_PAGE_SECONDS,
        leaderPageSeconds = DEFAULT_INFOGRAPHICS_PAGE_SECONDS,
        statsSeconds = DEFAULT_INFOGRAPHICS_STATS_SECONDS,
    )

    private val mapper = org.springframework.jdbc.core.RowMapper { rs, _ -> ObsInfographicsSettings(
        rs.getInt("roster_page_seconds"), rs.getInt("point_page_seconds"), rs.getInt("leader_page_seconds"), rs.getLong("revision"), rs.getInt("stats_seconds"),
    ) }

    // The seeded singleton has revision zero until the first changed PUT.
    private fun effective(settings: ObsInfographicsSettings) = if (settings.revision == 0L) defaults else settings

    fun get(): ObsInfographicsSettings =
        effective(jdbc.query("SELECT * FROM obs_infographics_settings WHERE id = 1", mapper).single())

    // Reuse the saved revision for the phase epoch, or the baseline when no revision applies.
    fun at(epoch: Instant?): ObsInfographicsSettings = epoch?.let {
        jdbc.query("SELECT * FROM obs_infographics_settings_history WHERE effective_at <= ? ORDER BY revision DESC LIMIT 1", mapper, Timestamp.from(it)).firstOrNull()
    } ?: defaults

    @Transactional
    fun save(body: JsonNode): ObsInfographicsSettings {
        val fields = listOf("rosterPageSeconds", "pointPageSeconds", "leaderPageSeconds")
        if (!body.isObject || fields.any { name ->
            val value = body.get(name)
            value == null || !value.isIntegralNumber || !value.canConvertToInt() || value.intValue() !in 2..15
        }) throw InvalidPatchException("Infographics intervals must be JSON integers from 2 to 15; all three fields are required")
        val stats = body.get("statsSeconds")
        if (stats != null && (!stats.isIntegralNumber || !stats.canConvertToInt() || stats.intValue() <= 0)) {
            throw InvalidPatchException("statsSeconds must be a positive JSON integer")
        }
        val current = effective(jdbc.query("SELECT * FROM obs_infographics_settings WHERE id = 1 FOR UPDATE", mapper).single())
        val next = ObsInfographicsSettings(body[fields[0]].intValue(), body[fields[1]].intValue(), body[fields[2]].intValue(), current.revision,
            stats?.intValue() ?: current.statsSeconds)
        if (next == current) return current
        val changed = next.copy(revision = Math.addExact(current.revision, 1))
        jdbc.update("UPDATE obs_infographics_settings SET roster_page_seconds=?, point_page_seconds=?, leader_page_seconds=?, stats_seconds=?, revision=? WHERE id=1",
            changed.rosterPageSeconds, changed.pointPageSeconds, changed.leaderPageSeconds, changed.statsSeconds, changed.revision)
        jdbc.update("INSERT INTO obs_infographics_settings_history(revision,effective_at,roster_page_seconds,point_page_seconds,leader_page_seconds,stats_seconds) VALUES (?,?,?,?,?,?)",
            changed.revision, Timestamp.from(clock.instant()), changed.rosterPageSeconds, changed.pointPageSeconds, changed.leaderPageSeconds, changed.statsSeconds)
        return changed
    }
}
