package com.github.mihanizzm.ultistats.obs

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.Nulls
import com.github.mihanizzm.ultistats.model.MatchStatus
import jakarta.validation.constraints.Size
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant
import java.util.UUID

/** Presentation overrides only; empty maps and original order are the reset profile. */
data class ObsScoreboardProfile(
    @field:JsonSetter(nulls = Nulls.FAIL, contentNulls = Nulls.FAIL)
    @field:Size(max = 2) val shortNames: Map<UUID, String> = emptyMap(),
    @field:JsonSetter(nulls = Nulls.FAIL, contentNulls = Nulls.FAIL)
    @field:Size(max = 2) val teamColors: Map<UUID, String> = emptyMap(),
    @field:JsonSetter(nulls = Nulls.FAIL) val swapped: Boolean = false,
)

data class ObsScoreboardTeam(val teamId: UUID, val teamName: String, val photoUrl: String?, val score: Int)
@JsonInclude(JsonInclude.Include.ALWAYS)
data class ObsScoreboardSnapshot(
    val matchId: UUID,
    val teams: List<ObsScoreboardTeam>,
    val status: MatchStatus,
    @field:Schema(types = ["string", "null"], format = "date-time", requiredMode = Schema.RequiredMode.REQUIRED)
    val startedAt: Instant?,
    @field:Schema(types = ["string", "null"], format = "date-time", requiredMode = Schema.RequiredMode.REQUIRED)
    val endedAt: Instant?,
    val serverNow: Instant,
    val profile: ObsScoreboardProfile,
)

enum class ObsScoreboardPauseType { TIMEOUT, HALFTIME, ANNOUNCEMENT }

data class ObsScoreboardPause(
    @field:Schema(description = "ID of the committed start event or standalone announcement interval")
    val id: UUID,
    val type: ObsScoreboardPauseType,
    val startedAt: Instant,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    @field:Schema(
        description = "Match team recorded by the committed timeout start, when known",
        format = "uuid",
        requiredMode = Schema.RequiredMode.NOT_REQUIRED,
    )
    val teamId: UUID? = null,
)

data class ObsScoreboardGoal(val id: UUID, val teamId: UUID, val sequenceNumber: Int)

data class ObsScoreboardGoalMotion(
    val revision: Long,
    val lastInvalidationRevision: Long,
    val lastSequenceNumber: Int,
    @field:Schema(description = "Latest active scoring result per team, when that result is a GOAL or CALLAHAN")
    val latestGoals: List<ObsScoreboardGoal>,
)

data class ObsExactScoreboardSnapshot(
    @get:JsonUnwrapped val scoreboard: ObsScoreboardSnapshot,
    @field:Schema(
        description = "Confirmed open pauses in start time and ID order. Empty for planned and finished matches.",
        requiredMode = Schema.RequiredMode.REQUIRED,
    )
    val activePauses: List<ObsScoreboardPause>,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    @field:Schema(
        description = "Committed journal cursor and goal cues for motion. The team scores remain authoritative.",
        requiredMode = Schema.RequiredMode.NOT_REQUIRED,
    )
    val goalMotion: ObsScoreboardGoalMotion? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    @field:Schema(description = "Active broadcast palette keyed by canonical match-team UUID", requiredMode = Schema.RequiredMode.NOT_REQUIRED)
    val palette: ObsMatchPalette? = null,
)

data class ScoreboardProfileChanged(val matchId: UUID)
