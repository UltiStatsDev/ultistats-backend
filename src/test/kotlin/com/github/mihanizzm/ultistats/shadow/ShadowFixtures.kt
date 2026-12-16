package com.github.mihanizzm.ultistats.shadow

import com.github.mihanizzm.ultistats.dto.request.ConfirmPointLineupPlayer
import com.github.mihanizzm.ultistats.dto.request.ConfirmPointLineupRequest
import com.github.mihanizzm.ultistats.dto.request.ConfirmPointLineupTeam
import com.github.mihanizzm.ultistats.dto.request.ConfirmPointLineupTemporary
import com.github.mihanizzm.ultistats.dto.request.CreateEventRequest
import com.github.mihanizzm.ultistats.dto.request.OnePlayerEventRequest
import com.github.mihanizzm.ultistats.dto.request.TwoPlayerEventRequest
import com.github.mihanizzm.ultistats.model.Match
import com.github.mihanizzm.ultistats.model.Player
import com.github.mihanizzm.ultistats.model.Team
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.EventType.*
import com.github.mihanizzm.ultistats.service.EventService
import com.github.mihanizzm.ultistats.service.MatchService
import com.github.mihanizzm.ultistats.service.PlayerService
import com.github.mihanizzm.ultistats.service.PointLineupClient.LINEUPS
import com.github.mihanizzm.ultistats.service.PointLineupService
import com.github.mihanizzm.ultistats.service.TeamPlayerService
import com.github.mihanizzm.ultistats.service.TeamService
import com.github.mihanizzm.ultistats.service.result.EventCommandResult
import com.github.mihanizzm.ultistats.service.statistics.StatisticsService
import java.time.Instant
import java.util.UUID
import kotlin.test.assertIs

internal val SHADOW_START: Instant = Instant.parse("2026-10-15T09:00:00Z")

internal class ShadowFixtures(
    private val teams: TeamService,
    private val players: PlayerService,
    private val memberships: TeamPlayerService,
    private val matches: MatchService,
    private val events: EventService,
    private val lineups: PointLineupService,
    private val statistics: StatisticsService,
) {
    fun create(): Fixture {
        val names = listOf(listOf("W22", "W10", "W7", "W5"), listOf("N11", "N10", "N9", "N8"))
        val teamIds = names.map { group ->
            val team = UUID.randomUUID()
            teams.create(Team(team, group.first().take(1)))
            for (name in group) {
                val player = UUID.randomUUID()
                players.create(Player(player, name, "Synthetic"))
                memberships.add(team, player, name.drop(1).toInt())
            }
            team
        }
        val match = UUID.randomUUID()
        matches.create(Match(match, teamIds, playersPerTeam = 3))
        matches.startMatch(match, SHADOW_START)
        val roster = matches.getOrThrow(match).participantsByTeam
        val actors = names.zip(teamIds).flatMap { (group, team) ->
            group.map { name -> name to roster.getValue(team).single { it.number == name.drop(1).toInt() }.participantId }
        }.toMap()
        return Fixture(match, teamIds, actors)
    }

    inner class Fixture(val match: UUID, val teamIds: List<UUID>, val actors: Map<String, UUID>) {
        fun log() = requireNotNull(events.snapshot(match, LINEUPS))
        val roster = teamIds.zip(listOf("W", "N")).flatMap { (team, side) ->
            actors.filterKeys { it.startsWith(side) }.values.map { it to team }
        }.toMap()
        fun stats() = statistics.recalculateMatchStatistics(matches.getOrThrow(match))
        fun score() = matches.getOrThrow(match).teamScores.let { scores -> teamIds.map { id -> scores.single { it.teamId == id }.score } }
        fun one(type: EventType, from: String, n: Long) =
            OnePlayerEventRequest(type, SHADOW_START.plusSeconds(n), actors.getValue(from), UUID.randomUUID())
        fun two(type: EventType, from: String, to: String, n: Long) =
            TwoPlayerEventRequest(type, SHADOW_START.plusSeconds(n), actors.getValue(from), actors.getValue(to), UUID.randomUUID())
        fun create(request: CreateEventRequest) = events.create(match, request, LINEUPS)
        fun accept(request: CreateEventRequest) = assertIs<EventCommandResult.Success>(create(request)).event
        fun reachPickup(after: (String) -> Unit) {
            confirm()
            for ((request, step) in listOf(
                one(PULL, "N11", 1) to "PULL N11", one(BRICK, "N11", 2) to "BRICK N11",
                one(PICKUP, "W22", 3) to "PICKUP W22",
            )) {
                accept(request)
                after(step)
            }
        }
        fun reachNext(after: (String) -> Unit) {
            reachPickup(after)
            accept(two(PASS, "W22", "W10", 4))
            after("PASS W22 to W10")
            accept(two(GOAL, "W10", "W7", 5))
            after("GOAL W10 to W7")
        }
        fun confirm(next: Boolean = false, temporary: Boolean = false, third: Boolean = false, expectedLineup: Long? = null) {
            val state = requireNotNull(lineups.read(match))
            val selection = if (next || third) listOf("W22", "W10", "W5") else listOf("W22", "W10", "W7")
            lineups.confirm(match, state.points.last().pointId, ConfirmPointLineupRequest(
                state.logRevision,
                teamIds.zip(listOf(selection, listOf("N11", "N10", if (third) "N8" else "N9"))).map { (team, names) ->
                    val entries = names.map { ConfirmPointLineupPlayer(actors.getValue(it)) }
                    ConfirmPointLineupTeam(team, if (temporary && team == teamIds.first()) {
                        entries.drop(1) + ConfirmPointLineupTemporary(UUID.randomUUID(), 1)
                    } else entries)
                },
                expectedLineupRevision = expectedLineup,
            ), LINEUPS)
        }
    }

}
