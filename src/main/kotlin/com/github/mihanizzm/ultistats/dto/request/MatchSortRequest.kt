package com.github.mihanizzm.ultistats.dto.request

import com.github.mihanizzm.ultistats.dto.common.SortDirection
import com.github.mihanizzm.ultistats.dto.common.SortField
import com.github.mihanizzm.ultistats.dto.common.resolveSort
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Schema

enum class MatchSortField(override val field: String) : SortField {
    PLANNED_START_TIMESTAMP("plannedStartTimestamp"),
    STARTED_AT("startedAt"),
    ENDED_AT("endedAt"),
    STATUS("status"),
}

data class MatchSortRequest(
    @field:Parameter(
        description = "Поле сортировки незапланированных матчей. По умолчанию ENDED_AT. " +
            "Запланированные матчи всегда идут первыми по плановому времени начала ASC, без времени — последними в этой группе.",
        schema = Schema(implementation = MatchSortField::class, defaultValue = "ENDED_AT"),
    )
    val sortBy: MatchSortField? = null,
    @field:Parameter(
        description = "Направление сортировки незапланированных матчей. Без sortBy и sortDirection — DESC; " +
            "с явно указанным sortBy и без направления — ASC.",
        schema = Schema(implementation = SortDirection::class, defaultValue = "DESC"),
    )
    val sortDirection: SortDirection? = null,
    @field:Parameter(
        description = "Устаревший формат field:direction. Поля: plannedStartTimestamp, startedAt, endedAt, status. " +
            "Нельзя совмещать с sortBy/sortDirection.",
        example = "plannedStartTimestamp:asc", deprecated = true,
    )
    val sort: String? = null,
) {
    fun toSortParam(parameters: Map<String, Array<String>>) = resolveSort(
        sortBy, sortDirection ?: if (sortBy == null && sort == null) SortDirection.DESC else null,
        sort, MatchSortField.ENDED_AT, MatchSortField.entries, parameters,
    )
}
