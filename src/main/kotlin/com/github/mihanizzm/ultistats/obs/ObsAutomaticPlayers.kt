package com.github.mihanizzm.ultistats.obs

import com.github.mihanizzm.ultistats.dto.response.PointLineupResponse
import com.github.mihanizzm.ultistats.model.EventEntity
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.PointStatus
import java.time.Instant
import java.util.UUID

internal const val PLAYER_MOTION_MILLIS = 350L
internal const val AUTO_LINEUP_MIN_SECONDS = 5L
internal const val AUTO_LINEUP_MAX_SECONDS = 10L
private const val POINT_PULL_EXIT_CATCH_UP_MILLIS = 1000L

internal data class ObsAutomaticPlayers(
    val current: PlayerWindow? = null,
    val exit: ObsRosterExit? = null,
    val recentPointPullExit: PlayerWindow? = null,
) {
    // Only a waiting lineup can be cancelled without replacing the outgoing graphic.
    fun stop(now: Instant) = exit ?: current?.takeIf { now >= it.enterAt }?.let { ObsRosterExit(it.generation, now) }
}

internal data class PlayerWindow(
    val generation: UUID,
    val kind: ObsPresentationKind,
    val enterAt: Instant,
    val exitAt: Instant,
    val grid: ObsPlayerGrid,
) {
    val readingAt: Instant get() = enterAt.plusMillis(PLAYER_MOTION_MILLIS)
    val goneAt: Instant get() = exitAt.plusMillis(PLAYER_MOTION_MILLIS)

    fun receipt(matchId: UUID, pageSeconds: Int) =
        ObsPresentationReceipt(generation, matchId, readingAt, exitAt, pageSeconds, kind, ObsPresentationOrigin.AUTO, enterAt, grid)
}

/** Rebuilds the same schedule on every poll using canonical point identities and saved times. */
internal fun automaticPlayers(
    matchId: UUID,
    startedAt: Instant,
    now: Instant,
    rosterSeconds: Long,
    grids: ObsPlayerGridHistory,
    points: List<PointLineupResponse>,
    confirmations: Map<UUID, Instant>,
    journal: List<EventEntity>,
): ObsAutomaticPlayers {
    val byId = journal.associateBy { it.id }
    val firstPlay = journal.firstOrNull {
        it.eventType != EventType.ANNOUNCEMENT_START && it.eventType != EventType.ANNOUNCEMENT_END
    }?.effectiveOccurredAt
    var availableAt = startedAt
    var current: PlayerWindow? = null
    var outgoing: ObsRosterExit? = null
    var recentPointPullExit: PlayerWindow? = null

    fun project(window: PlayerWindow, canShow: Boolean) {
        if (window.exitAt <= window.enterAt) return
        availableAt = window.goneAt
        if (canShow && now < window.exitAt) current = window
        if (now >= window.exitAt && now < window.goneAt) outgoing = ObsRosterExit(window.generation, window.exitAt)
    }

    if (rosterSeconds > 0) {
        val rosterEnd = startedAt.plusMillis(PLAYER_MOTION_MILLIS).plusSeconds(rosterSeconds)
        val firstConfirmation = points.firstOrNull()?.pointId?.let(confirmations::get)
        val exit = listOfNotNull(rosterEnd, firstPlay, firstConfirmation).min()
        project(PlayerWindow(autoGeneration(matchId, startedAt, null), ObsPresentationKind.ROSTER, startedAt, exit,
            grids.at(startedAt).roster), true)
    }

    for (point in points) {
        val confirmation = confirmations[point.pointId] ?: continue
        if (point.lineup == null) continue
        val enter = maxOf(confirmation, availableAt)
        val reading = enter.plusMillis(PLAYER_MOTION_MILLIS)
        val firstAllowedExit = reading.plusSeconds(AUTO_LINEUP_MIN_SECONDS)
        val lastAllowedExit = reading.plusSeconds(AUTO_LINEUP_MAX_SECONDS)
        val pull = byId[point.pullEventId]?.effectiveOccurredAt
        val normalExit = pull?.coerceIn(firstAllowedExit, lastAllowedExit) ?: lastAllowedExit
        val closing = byId[point.closingEventId]?.effectiveOccurredAt
        val exit = minOf(normalExit, closing ?: normalExit)
        val window = PlayerWindow(autoGeneration(matchId, confirmation, point.pointId), ObsPresentationKind.POINT, enter, exit,
            grids.at(confirmation).point)
        val pointOpen = point.status != PointStatus.COMPLETED
        project(window, pointOpen)
        // Carry only a PULL which actually shortened this lineup's reading window.
        if (pointOpen && closing == null && pull != null && pull < lastAllowedExit &&
            now >= window.goneAt && now < window.goneAt.plusMillis(POINT_PULL_EXIT_CATCH_UP_MILLIS)) {
            recentPointPullExit = window
        }
    }
    return ObsAutomaticPlayers(current, outgoing, recentPointPullExit.takeIf { current == null && outgoing == null })
}

private fun autoGeneration(matchId: UUID, anchor: Instant, pointId: UUID?) =
    UUID.nameUUIDFromBytes("ultistats:obs:automatic-players:$matchId:$anchor:$pointId".toByteArray())
