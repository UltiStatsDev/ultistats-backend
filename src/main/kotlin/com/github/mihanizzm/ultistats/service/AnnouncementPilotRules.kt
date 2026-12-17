package com.github.mihanizzm.ultistats.service

import com.github.mihanizzm.ultistats.model.MatchAnnouncement
import java.time.Instant
import java.util.UUID

internal fun interface AnnouncementPilotRules {
    fun decide(
        teamIds: List<UUID>, matchStartedAt: Instant, committed: List<MatchAnnouncement>, command: AnnouncementPilotCommand,
    ): AnnouncementPilotVerdict?
}

internal sealed class AnnouncementPilotCommand(val action: String) {
    abstract val id: UUID

    data class Start(val interval: MatchAnnouncement) : AnnouncementPilotCommand("ANNOUNCEMENT_START") {
        override val id: UUID get() = interval.id
    }

    data class End(override val id: UUID, val endedAt: Instant) : AnnouncementPilotCommand("ANNOUNCEMENT_END")

    data class Cancel(override val id: UUID, val cancelledAt: Instant) : AnnouncementPilotCommand("ANNOUNCEMENT_CANCEL")
}

internal sealed interface AnnouncementPilotVerdict {
    data object Accepted : AnnouncementPilotVerdict
    data class Rejected(val reason: String) : AnnouncementPilotVerdict
}
