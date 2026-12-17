package com.github.mihanizzm.ultistats.shadow

import com.github.mihanizzm.ultistats.model.MatchAnnouncement
import com.github.mihanizzm.ultistats.service.AnnouncementPilotCommand
import com.github.mihanizzm.ultistats.service.AnnouncementPilotRules
import com.github.mihanizzm.ultistats.service.AnnouncementPilotVerdict
import org.springframework.stereotype.Component
import org.ultistats.engine.AnnouncementId
import org.ultistats.engine.Command
import org.ultistats.engine.TeamId
import org.ultistats.engine.Transition
import org.ultistats.engine.apply
import org.ultistats.engine.startMatch
import java.time.Instant
import java.util.UUID

@Component
internal class JvmAnnouncementPilot : AnnouncementPilotRules {
    override fun decide(
        teamIds: List<UUID>, matchStartedAt: Instant, committed: List<MatchAnnouncement>, command: AnnouncementPilotCommand,
    ): AnnouncementPilotVerdict? {
        if (teamIds.size != 2) return null
        val (first, second) = teamIds.map { TeamId(it.toString()) }
        var state = startMatch(first, second, emptyMap(), first, matchStartedAt.engineTime())
        // A zero-length interval can precede another start at the same instant, regardless of UUID order.
        val ordered = committed.sortedWith(compareBy<MatchAnnouncement> { it.startedAt }.thenBy { it.endedAt != it.startedAt })
        for (interval in ordered) {
            val id = AnnouncementId(interval.id.toString())
            state = (apply(state, interval.startCommand()) as? Transition.Applied)?.state ?: return null
            interval.endedAt?.let {
                state = (apply(state, Command.EndAnnouncement(id, it.engineTime())) as? Transition.Applied)?.state ?: return null
            }
        }
        val id = AnnouncementId(command.id.toString())
        val candidate = when (command) {
            is AnnouncementPilotCommand.Start -> command.interval.startCommand()
            is AnnouncementPilotCommand.End -> Command.EndAnnouncement(id, command.endedAt.engineTime())
            is AnnouncementPilotCommand.Cancel -> Command.CancelAnnouncement(id, command.cancelledAt.engineTime())
        }
        return when (val result = apply(state, candidate)) {
            is Transition.Applied -> AnnouncementPilotVerdict.Accepted
            is Transition.Rejected -> AnnouncementPilotVerdict.Rejected(result.reason.name)
        }
    }

    private fun MatchAnnouncement.startCommand() = Command.StartAnnouncement(
        AnnouncementId(id.toString()), startTeamId?.let { TeamId(it.toString()) }, startedAt.engineTime(),
    )
}
