package com.github.mihanizzm.ultistats.dto.request

import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant
import java.util.UUID

data class StartMatchRequest(
    val timestamp: Instant,
    @field:Schema(
        types = ["string", "null"], format = "uuid",
        description = "The match team selected to pull first. Required for new authoritative matches; optional outside that mode.",
    )
    val firstPullingTeamId: UUID? = null,
)
