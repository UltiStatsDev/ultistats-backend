package com.github.mihanizzm.ultistats.model.statistics

import java.util.UUID

data class MatchStatistics(
    val playerStatistics: List<PlayerStatistics>,
    val teamStatistics: List<TeamStatistics>,
    val timeStatistics: MatchTimeStatistics = MatchTimeStatistics(),
    val ordinaryPassAttemptsByParticipantId: Map<UUID, Long> = emptyMap(),
)
