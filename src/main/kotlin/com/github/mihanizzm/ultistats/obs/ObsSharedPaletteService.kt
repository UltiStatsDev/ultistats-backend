package com.github.mihanizzm.ultistats.obs

import com.fasterxml.jackson.databind.JsonNode
import com.github.mihanizzm.ultistats.exception.InvalidPatchException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
class ObsSharedPaletteService(private val jdbc: JdbcTemplate) {
    private val hexColor = Regex(PALETTE_HEX_PATTERN)
    private val mapper = RowMapper { rs, _ ->
        ObsSharedPalette(
            rs.getBoolean("active"),
            ObsPaletteColors(
                rs.getString("background"), rs.getString("main_text"), rs.getString("caption"),
                rs.getString("first_team_accent"), rs.getString("second_team_accent"),
            ),
        )
    }

    fun get(): ObsSharedPalette = jdbc.query("SELECT * FROM obs_shared_palette WHERE id = 1", mapper).single()

    @Transactional
    fun save(body: JsonNode): ObsSharedPalette {
        val active = body.path("active")
        val value = body.path("colors")
        if (!active.isBoolean || !value.isObject) {
            throw InvalidPatchException("Shared palette requires a boolean active flag and a colors object")
        }
        fun color(name: String): String {
            val text = value.path(name).textValue()
            if (text == null || !hexColor.matches(text)) throw InvalidPatchException("$name must be a #RRGGBB color")
            return text.uppercase()
        }
        val colors = ObsPaletteColors(
            color("background"), color("text"), color("caption"), color("firstTeamAccent"), color("secondTeamAccent"),
        )
        // One update serializes concurrent saves on the singleton row. Return the values of this save.
        val updated = jdbc.update(
            """UPDATE obs_shared_palette SET active=?, background=?, main_text=?, caption=?,
                first_team_accent=?, second_team_accent=? WHERE id=1""",
            active.booleanValue(), colors.background, colors.text, colors.caption, colors.firstTeamAccent, colors.secondTeamAccent,
        )
        check(updated == 1) { "Missing OBS shared palette row" }
        return ObsSharedPalette(active.booleanValue(), colors)
    }
}
