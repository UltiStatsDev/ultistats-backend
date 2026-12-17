package com.github.mihanizzm.ultistats.shadow

import com.github.mihanizzm.ultistats.model.events.StoredEvent
import com.github.mihanizzm.ultistats.service.PilotBatch
import com.github.mihanizzm.ultistats.service.PilotOpening
import com.github.mihanizzm.ultistats.service.PilotRules
import com.github.mihanizzm.ultistats.service.PilotVerdict
import org.springframework.stereotype.Component
import org.ultistats.engine.Command
import org.ultistats.engine.LineupRead
import org.ultistats.engine.LineupSnapshot
import org.ultistats.engine.MatchState
import org.ultistats.engine.TeamId
import org.ultistats.engine.Transition
import org.ultistats.engine.apply
import org.ultistats.engine.startMatch
import java.util.UUID

@Component
internal class JvmMatchEnginePilot : PilotRules {
    override fun open(input: PilotOpening, committed: List<StoredEvent>): PilotBatch? {
        val pulling = TeamId(input.pullingTeam.toString())
        val receiving = TeamId(input.receivingTeam.toString())
        val roster = input.roster.map { (player, team) -> player.participant() to TeamId(team.toString()) }.toMap()
        val initial = startMatch(receiving, pulling, roster, pulling, input.startedAt.engineTime())
        val lineup = LineupSnapshot(initial.boundary, input.lineup.revision, input.lineup.teams.activeActors(), emptyList())
        val observed = apply(initial, Command.ObserveLineup(initial.boundary, LineupRead.Confirmed(lineup)))
        var state = (observed as? Transition.Applied)?.state ?: return null
        for (stored in committed) {
            state = (record(state, stored) as? Transition.Applied)?.state ?: return null
        }
        return PilotBatch { candidate ->
            when (val result = record(state, candidate)) {
                is Transition.Rejected -> PilotVerdict.Rejected(result.reason.name)
                is Transition.Applied -> {
                    state = result.state
                    PilotVerdict.Accepted(state.score.mapKeys { (team, _) -> UUID.fromString(team.value) })
                }
            }
        }
    }

    private fun record(state: MatchState, stored: StoredEvent): Transition {
        val event = stored.engineEvent(state)
        return apply(state, Command.Record(event.id, event.boundary, event.lineupVersion, event.play, occurredAt = event.occurredAt))
    }
}
