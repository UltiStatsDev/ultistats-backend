package com.github.mihanizzm.ultistats.service

import com.github.mihanizzm.ultistats.model.Match
import com.github.mihanizzm.ultistats.model.MatchStatus
import com.github.mihanizzm.ultistats.model.PointLineup
import com.github.mihanizzm.ultistats.model.PointLineupPlayer
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.PointTimeline
import com.github.mihanizzm.ultistats.model.events.StoredEvent
import com.github.mihanizzm.ultistats.validation.match.MatchProblem
import com.github.mihanizzm.ultistats.validation.match.MatchProblemCode
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.UUID

internal data class PilotOpening(
    val pullingTeam: UUID,
    val receivingTeam: UUID,
    val roster: Map<UUID, UUID>,
    val lineup: PointLineup,
    val startedAt: Instant,
)

internal fun interface PilotRules {
    fun open(input: PilotOpening, committed: List<StoredEvent>): PilotBatch?
}

internal fun interface PilotBatch {
    fun append(candidate: StoredEvent): PilotVerdict
}

internal sealed interface PilotVerdict {
    data class Accepted(val score: Map<UUID, Int>) : PilotVerdict
    data class Rejected(val reason: String) : PilotVerdict
}

@Component
class MatchEnginePilot internal constructor(
    @Value("\${ultistats.match.engine.pilot.match-id:}") matchId: String,
    @Value("\${ultistats.match.engine.pilot.pulling-team-id:}") pullingTeamId: String,
    private val rules: ObjectProvider<PilotRules>,
) {
    private val match = matchId.configuredId()
    private val pullingTeam = pullingTeamId.configuredId()
    private val log = LoggerFactory.getLogger(javaClass)

    init {
        require((match == null) == (pullingTeam == null)) { "Match Engine pilot requires both match and pulling team UUIDs" }
    }

    internal fun selects(id: UUID): Boolean = id == match

    internal fun allows(prefix: List<StoredEvent>, candidate: EventType): Boolean =
        prefix.size < opening.size && opening[prefix.size] == candidate &&
            prefix.indices.all { prefix[it].event.type == opening[it] }

    internal fun open(match: Match, journal: ConfirmedJournal?, committed: List<StoredEvent>): PilotBatch? {
        val point = PointTimeline.from(match.id, MatchStatus.IN_PROGRESS, emptyList()).single().pointId
        val lineup = journal?.shadowLineups?.get(point) ?: return null
        val teams = lineup.teams.map { it.teamId }
        val pulling = requireNotNull(pullingTeam)
        if (teams.size != 2 || pulling !in teams || teams.distinct().size != 2) return null
        val roster = journal.shadowRoster
        if (lineup.teams.any { team ->
            team.entries.isEmpty() || team.entries.any { it !is PointLineupPlayer || roster[it.participantId] != team.teamId }
        }) return null
        if (committed.size >= opening.size || !committed.indices.all { committed[it].event.type == opening[it] }) return null
        val startedAt = match.effectiveStartedAt ?: return null
        val input = PilotOpening(pulling, teams.single { it != pulling }, roster, lineup, startedAt)
        return try {
            rules.ifAvailable?.open(input, committed)
        } catch (_: Exception) {
            log.warn("match-engine-pilot could not restore the opening state")
            null
        }
    }

    internal fun decide(batch: PilotBatch?, candidate: StoredEvent): PilotVerdict? {
        if (batch == null) return null
        return try {
            batch.append(candidate).also { verdict ->
                val decision = when (verdict) {
                    is PilotVerdict.Accepted -> "ACCEPTED"
                    is PilotVerdict.Rejected -> verdict.reason
                }
                log.info("match-engine-pilot action={} decision={} eventId={}", candidate.event.type, decision, candidate.id)
            }
        } catch (_: Exception) {
            log.warn("match-engine-pilot could not decide action={}", candidate.event.type)
            null
        }
    }

    internal fun scopeProblem() = MatchProblem(
        MatchProblemCode.MATCH_ENGINE_PILOT_SCOPE, "Match Engine pilot scope",
        "Use v2 batch append for PULL, PICKUP, PASS and GOAL in the first point, in that order. " +
            "Use guarded v2 Undo to remove an observed tail.",
    )

    internal fun unavailableProblem() = MatchProblem(
        MatchProblemCode.MATCH_ENGINE_PILOT_UNAVAILABLE, "Match Engine pilot unavailable",
        "The configured pilot requires Engine 0.4.2, a confirmed roster lineup and a valid opening journal",
    )

    private fun String.configuredId(): UUID? = if (isEmpty()) null else UUID.fromString(this).also {
        require(it.toString().equals(this, ignoreCase = true)) { "Match Engine pilot requires canonical UUIDs" }
    }

    private companion object {
        val opening = listOf(EventType.PULL, EventType.PICKUP, EventType.PASS, EventType.GOAL)
    }
}
