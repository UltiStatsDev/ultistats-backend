package com.github.mihanizzm.ultistats.service.statistics

import com.github.mihanizzm.ultistats.model.MatchAnnouncement
import com.github.mihanizzm.ultistats.model.events.AnnouncementStartEvent
import com.github.mihanizzm.ultistats.model.events.EventType.*
import com.github.mihanizzm.ultistats.model.events.OnePlayerEvent
import com.github.mihanizzm.ultistats.model.events.SystemEvent
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import com.github.mihanizzm.ultistats.model.statistics.AnnouncementStatistics
import com.github.mihanizzm.ultistats.model.statistics.MatchStatistics
import com.github.mihanizzm.ultistats.model.statistics.PlayerStatistics
import com.github.mihanizzm.ultistats.model.statistics.TeamStatistics
import org.assertj.core.api.SoftAssertions.assertSoftly
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.UUID

class LegacyAnnouncementTimeTest {
    @Test
    fun `reverse close keeps the later observed substitution time without adding legacy overlap`() {
        val pulling = UUID.randomUUID()
        val receiving = UUID.randomUUID()
        val puller = UUID.randomUUID()
        val holder = UUID.randomUUID()
        val replacement = UUID.randomUUID()
        val receiver = UUID.randomUUID()
        val teams = mapOf(puller to pulling, holder to receiving, replacement to receiving, receiver to receiving)
        val seed = MatchStatistics(teams.keys.map(::PlayerStatistics), listOf(TeamStatistics(pulling), TeamStatistics(receiving)))
        fun at(seconds: Long) = Instant.EPOCH.plusSeconds(seconds)
        val events = listOf(
            OnePlayerEvent(puller, at(0), PULL),
            OnePlayerEvent(holder, at(1), PICKUP),
            AnnouncementStartEvent(pulling, at(3)),
            TwoPlayerEvent(holder, replacement, at(5), PLAYER_SUBSTITUTION),
            SystemEvent(at(2), ANNOUNCEMENT_END),
            TwoPlayerEvent(replacement, receiver, at(9), PASS),
            TwoPlayerEvent(receiver, replacement, at(11), GOAL),
        )
        val standalone = MatchAnnouncement(UUID.randomUUID(), receiving, at(4), at(7))
        val stats = TotalTimeStatisticsAggregator().aggregate(seed, events, teams, listOf(standalone))

        assertSoftly { softly ->
            softly.assertThat(stats.timeStatistics.announcements).containsExactlyInAnyOrderEntriesOf(mapOf(
                pulling to AnnouncementStatistics(1, Duration.ZERO),
                receiving to AnnouncementStatistics(1, Duration.ofSeconds(3)),
            ))
            softly.assertThat(stats.timeStatistics.totalTime).isEqualTo(Duration.ofSeconds(11))
            softly.assertThat(stats.timeStatistics.pureGameTime).isEqualTo(Duration.ofSeconds(8))
            val replacementTime = stats.playerStatistics.single { it.participantId == replacement }.time
            softly.assertThat(replacementTime.totalPossessionTime).isEqualTo(Duration.ofSeconds(2))
            softly.assertThat(replacementTime.averagePossessionTime).isEqualTo(Duration.ofSeconds(2))
        }
    }
}
