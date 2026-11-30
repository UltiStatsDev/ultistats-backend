package com.github.mihanizzm.ultistats.obs

import io.swagger.v3.oas.annotations.media.Schema
import java.util.UUID

data class ObsSharedPalette(val active: Boolean, val colors: ObsPaletteColors) {
    /** Use match_teams.position order before applying any presentation-side swap. */
    fun forTeams(canonicalTeamIds: List<UUID>): ObsMatchPalette? =
        if (active) ObsMatchPalette(
            colors.background, colors.text, colors.caption,
            canonicalTeamIds.zip(listOf(colors.firstTeamAccent, colors.secondTeamAccent)).toMap(),
        ) else null
}

data class ObsPaletteColors(
    @field:Schema(pattern = PALETTE_HEX_PATTERN) val background: String,
    @field:Schema(pattern = PALETTE_HEX_PATTERN) val text: String,
    @field:Schema(pattern = PALETTE_HEX_PATTERN) val caption: String,
    @field:Schema(pattern = PALETTE_HEX_PATTERN) val firstTeamAccent: String,
    @field:Schema(pattern = PALETTE_HEX_PATTERN) val secondTeamAccent: String,
)

internal const val PALETTE_HEX_PATTERN = "^#[0-9A-Fa-f]{6}$"

/** Additive payload for a match that has opted into the shared broadcast palette. */
data class ObsMatchPalette(
    val background: String,
    val text: String,
    val caption: String,
    val teamAccents: Map<UUID, String>,
)
