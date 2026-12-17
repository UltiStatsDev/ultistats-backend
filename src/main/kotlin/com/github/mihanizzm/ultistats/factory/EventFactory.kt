package com.github.mihanizzm.ultistats.factory

import com.github.mihanizzm.ultistats.model.MatchParticipant
import com.github.mihanizzm.ultistats.model.MatchParticipantKind
import com.github.mihanizzm.ultistats.dto.request.AnnouncementStartRequest
import com.github.mihanizzm.ultistats.dto.request.CreateEventRequest
import com.github.mihanizzm.ultistats.dto.request.OnePlayerEventRequest
import com.github.mihanizzm.ultistats.dto.request.SystemEventRequest
import com.github.mihanizzm.ultistats.dto.request.TeamEventRequest
import com.github.mihanizzm.ultistats.dto.request.TwoPlayerEventRequest
import com.github.mihanizzm.ultistats.model.events.AnnouncementStartEvent
import com.github.mihanizzm.ultistats.model.events.Event
import com.github.mihanizzm.ultistats.model.events.EventCategory
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.OnePlayerEvent
import com.github.mihanizzm.ultistats.model.events.SystemEvent
import com.github.mihanizzm.ultistats.model.events.TeamEvent
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import com.github.mihanizzm.ultistats.repository.jpa.PointLineupRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataMatchParticipantRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataMatchTeamRepository
import org.springframework.stereotype.Component
import java.util.UUID

@Component
class EventFactory(
    private val matchParticipantRepository: SpringDataMatchParticipantRepository,
    private val matchTeamRepository: SpringDataMatchTeamRepository,
    private val pointLineups: PointLineupRepository,
) {
    fun createFromRequest(request: CreateEventRequest, matchId: UUID): Event? =
        when (val result = createValidatedFromRequest(request, matchId)) {
            is EventCreationResult.Success -> result.event
            is EventCreationResult.Invalid -> null
        }

    fun actorTeams(matchId: UUID): Map<UUID, UUID> = actorSnapshot(matchId).teams

    internal fun actorSnapshot(matchId: UUID): EventActorSnapshot = EventActorSnapshot(
        matchParticipantRepository.findAllByMatchId(matchId),
        pointLineups.slots(matchId).mapValues { it.value.teamId },
    )

    fun createValidatedFromRequest(
        request: CreateEventRequest,
        matchId: UUID,
        teamByParticipantId: Map<UUID, UUID> = actorTeams(matchId),
        validateTeamRelation: Boolean = true,
    ): EventCreationResult {
        return when (request) {
            is OnePlayerEventRequest -> {
                if (request.type.category != EventCategory.ONE_PLAYER) {
                    return invalid("Event type ${request.type} is not valid for a one-player request")
                }
                if (request.participantId !in teamByParticipantId) {
                    return invalid("Participant ${request.participantId} is not part of match $matchId")
                }
                EventCreationResult.Success(OnePlayerEvent(request.participantId, request.occurredAt, request.type))
            }
            is TwoPlayerEventRequest -> {
                if (request.type.category != EventCategory.TWO_PLAYER) {
                    return invalid("Event type ${request.type} is not valid for a two-player request")
                }
                if (request.fromParticipantId == request.toParticipantId) {
                    return invalid("Event participants must be different")
                }
                val fromTeam = teamByParticipantId[request.fromParticipantId]
                    ?: return invalid("Participant ${request.fromParticipantId} is not part of match $matchId")
                val toTeam = teamByParticipantId[request.toParticipantId]
                    ?: return invalid("Participant ${request.toParticipantId} is not part of match $matchId")
                val sameTeamRequired = request.type in SAME_TEAM_TYPES
                if (validateTeamRelation && sameTeamRequired != (fromTeam == toTeam)) {
                    val relation = if (sameTeamRequired) "the same match team" else "opposing match teams"
                    return invalid("${request.type} requires participants from $relation")
                }
                EventCreationResult.Success(
                    TwoPlayerEvent(
                        request.fromParticipantId,
                        request.toParticipantId,
                        request.occurredAt,
                        request.type,
                    ),
                )
            }
            is TeamEventRequest -> {
                if (request.type.category != EventCategory.TEAM) {
                    return invalid("Event type ${request.type} is not valid for a team request")
                }
                if (!hasTeam(matchId, request.teamId)) return invalid("Team ${request.teamId} is not part of match $matchId")
                EventCreationResult.Success(TeamEvent(request.teamId, request.occurredAt, request.type))
            }
            is AnnouncementStartRequest -> {
                if (request.type != EventType.ANNOUNCEMENT_START) {
                    return invalid("Event type ${request.type} is not valid for an announcement start request")
                }
                val team = request.teamId
                if (team != null && !hasTeam(matchId, team)) return invalid("Team $team is not part of match $matchId")
                EventCreationResult.Success(AnnouncementStartEvent(team, request.occurredAt))
            }
            is SystemEventRequest -> {
                if (request.type.category != EventCategory.SYSTEM) {
                    return invalid("Event type ${request.type} is not valid for a system request")
                }
                EventCreationResult.Success(SystemEvent(request.occurredAt, request.type))
            }
        }
    }

    internal fun hasTeam(matchId: UUID, teamId: UUID): Boolean =
        matchTeamRepository.findAllByMatchIdOrderByPosition(matchId).any { it.teamId == teamId }

    private fun invalid(detail: String) = EventCreationResult.Invalid(detail)

    private companion object {
        val SAME_TEAM_TYPES = setOf(EventType.PASS, EventType.GOAL, EventType.PLAYER_SUBSTITUTION)
    }
}

internal class EventActorSnapshot(private val participants: List<MatchParticipant>, slots: Map<UUID, UUID>) {
    val slotIds: Set<UUID> = slots.keys
    val unknownTeams: Map<UUID, UUID>
        get() = participants.asSequence().filter { it.kind == MatchParticipantKind.UNKNOWN }
            .associate { it.participantId to it.teamId }
    val teams: Map<UUID, UUID> = participants.associate { it.participantId to it.teamId } + slots

    fun playerTeams(limit: Int): Map<UUID, UUID>? {
        if (participants.size > limit) return null
        return participants.asSequence().filter { it.kind == MatchParticipantKind.PLAYER }
            .associate { it.participantId to it.teamId }
    }
}
