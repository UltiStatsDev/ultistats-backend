package com.github.mihanizzm.ultistats.facade

import com.github.mihanizzm.ultistats.dto.response.statistics.MatchStatisticsResponse
import com.github.mihanizzm.ultistats.export.StatisticsZipExporter
import com.github.mihanizzm.ultistats.mapper.StatisticsResponseMapper
import com.github.mihanizzm.ultistats.service.MatchService
import com.github.mihanizzm.ultistats.service.statistics.StatisticsService
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

internal data class StatisticsWithOrdinaryPassAttempts(
    val response: MatchStatisticsResponse,
    val ordinaryPassAttemptsByParticipantId: Map<UUID, Long>,
)

@Component
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class StatisticsFacade(
    private val matchService: MatchService,
    private val statisticsService: StatisticsService,
    private val responseMapper: StatisticsResponseMapper,
    private val zipExporter: StatisticsZipExporter,
) {
    fun get(matchId: UUID): MatchStatisticsResponse? = getWithOrdinaryPassAttempts(matchId)?.response

    internal fun getWithOrdinaryPassAttempts(matchId: UUID): StatisticsWithOrdinaryPassAttempts? {
        val match = matchService.get(matchId) ?: return null
        val statistics = statisticsService.recalculateMatchStatistics(match)
        return StatisticsWithOrdinaryPassAttempts(
            responseMapper.toResponse(match, statistics),
            statistics.ordinaryPassAttemptsByParticipantId,
        )
    }

    fun export(matchId: UUID): ByteArray? = get(matchId)?.let(zipExporter::export)
}
