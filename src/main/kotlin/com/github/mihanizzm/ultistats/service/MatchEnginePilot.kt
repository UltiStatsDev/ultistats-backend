package com.github.mihanizzm.ultistats.service

import com.github.mihanizzm.ultistats.factory.EventActorSnapshot
import com.github.mihanizzm.ultistats.model.Match
import com.github.mihanizzm.ultistats.model.MatchStatus
import com.github.mihanizzm.ultistats.model.PointLineup
import com.github.mihanizzm.ultistats.model.PointLineupPlayer
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.PointTimeline
import com.github.mihanizzm.ultistats.model.events.StoredEvent
import com.github.mihanizzm.ultistats.repository.jpa.IntroducedPointSlot
import com.github.mihanizzm.ultistats.validation.match.MatchProblem
import com.github.mihanizzm.ultistats.validation.match.MatchProblemCode
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.UUID

internal data class PilotOpening(
    val pullingTeam: UUID?,
    val teams: Set<UUID>,
    val roster: Map<UUID, UUID>,
    val matchId: UUID,
    val fullMatch: Boolean,
    val lineups: Map<UUID, PointLineup>,
    val unknownTeams: Map<UUID, UUID>,
    val introductions: List<IntroducedPointSlot>,
    val startedAt: Instant,
)

internal fun interface PilotRules {
    fun open(input: PilotOpening, committed: List<StoredEvent>): PilotBatch?
    fun validatesCorrection(input: PilotOpening, original: List<StoredEvent>, proposed: List<StoredEvent>,
                            changes: List<VoiceRoleChange>): Boolean? = null
}

internal fun interface PilotBatch {
    fun append(candidate: StoredEvent, introduction: IntroducedPointSlot?): PilotVerdict?
    fun appendVoice(candidate: StoredEvent, introduction: IntroducedPointSlot?, inspect: (VoiceRoleEligibility) -> Unit): PilotVerdict? = null
    fun undo(tail: StoredEvent): PilotVerdict? = null
    fun pointEnded(): Boolean? = null
}

internal sealed interface PilotVerdict {
    data class Accepted(val score: Map<UUID, Int>) : PilotVerdict
    data class Rejected(val reason: String) : PilotVerdict
}

@Component
class MatchEnginePilot internal constructor(
    @Value("\${ultistats.match.engine.pilot.match-id:}") matchId: String,
    @Value("\${ultistats.match.engine.pilot.pulling-team-id:}") pullingTeamId: String,
    @Value("\${ultistats.match.engine.pilot.mode:first-point}") mode: String,
    @Value("\${ultistats.match.engine.authoritative.enabled:false}") private val authoritative: Boolean,
    private val rules: ObjectProvider<PilotRules>,
    private val announcementRules: ObjectProvider<AnnouncementPilotRules>,
) : SmartInitializingSingleton {
    private val match = matchId.configuredId()
    private val pullingTeam = pullingTeamId.configuredId()
    private val fullMatch = authoritative || mode == "full-match"
    private val log = LoggerFactory.getLogger(javaClass)

    init {
        require(mode in setOf("first-point", "full-match")) { "Unknown Match Engine pilot mode" }
        require(mode != "full-match" || match != null) { "Full-match pilot requires an explicit match UUID" }
        require(!authoritative || match == null) { "Authoritative mode and a UUID pilot cannot run together" }
        require((match == null) == (pullingTeam == null)) { "Match Engine pilot requires both match and pulling team UUIDs" }
    }

    override fun afterSingletonsInstantiated() {
        check(!authoritative || (rules.ifAvailable != null && announcementRules.ifAvailable != null)) {
            "Authoritative Match Engine requires the pinned JVM $VERSION adapters"
        }
    }

    internal fun discoveryMode(id: UUID): String = when {
        authoritative -> "authoritative"
        isUuidPilot(id) -> "pilot"
        else -> "off"
    }

    /** Installation-wide selected authoritative adapter; a UUID pilot cannot serve offline preparation. */
    internal fun authoritativeVersion(): String? =
        VERSION.takeIf { authoritative && rules.ifAvailable != null && announcementRules.ifAvailable != null }

    internal fun clientProblem(version: String?): MatchProblem? =
        if (authoritative && version != VERSION) MatchProblem(
            MatchProblemCode.MATCH_ENGINE_CLIENT_REQUIRED, "Match Engine client required",
            "New authoritative writes require Match Engine $VERSION",
        ) else null

    internal fun requiresFirstPullingTeam(): Boolean = authoritative

    internal fun isUuidPilot(id: UUID): Boolean = id == match

    internal fun selects(id: UUID): Boolean = authoritative || isUuidPilot(id)

    internal fun locksDirectEdits(match: Match): Boolean =
        isUuidPilot(match.id) || authoritative && match.status == MatchStatus.IN_PROGRESS

    internal fun selectsFullMatch(id: UUID): Boolean = selects(id) && fullMatch

    internal fun locksFullMatch(match: Match): Boolean = fullMatch && locksDirectEdits(match)

    internal fun decidesTeamRelation(id: UUID, type: EventType): Boolean =
        selects(id) && (type == EventType.PASS || type == EventType.GOAL ||
            fullMatch && type in defensivePlays)

    internal fun allows(prefix: List<StoredEvent>, candidate: EventType): Boolean =
        if (fullMatch) candidate in supportedPlays && candidate !in historicalBlocks else
            prefix.size < opening.size && opening[prefix.size] == candidate &&
                prefix.indices.all { prefix[it].event.type == opening[it] }

    internal fun open(
        match: Match, journal: ConfirmedJournal?, committed: List<StoredEvent>, actors: EventActorSnapshot?,
    ): PilotBatch? {
        val input = opening(match, journal, committed, actors) ?: return null
        return try {
            rules.ifAvailable?.open(input, committed)
        } catch (_: Exception) {
            log.warn("match-engine-pilot could not restore the opening state")
            null
        }
    }

    internal fun validatesCorrection(
        match: Match, journal: ConfirmedJournal?, original: List<StoredEvent>, proposed: List<StoredEvent>,
        actors: EventActorSnapshot, changes: List<VoiceRoleChange>,
    ): Boolean? {
        if (!authoritative) return null
        val input = opening(match, journal, original, actors) ?: return null
        return try {
            rules.ifAvailable?.validatesCorrection(input, original, proposed, changes)
        } catch (_: Exception) {
            log.warn("match-engine could not validate the linked correction")
            null
        }
    }

    private fun opening(
        match: Match, journal: ConfirmedJournal?, committed: List<StoredEvent>, actors: EventActorSnapshot?,
    ): PilotOpening? {
        val lineups = journal?.shadowLineups.orEmpty()
        if (!fullMatch) {
            val lineup = lineups[PointTimeline.pointId(match.id, null)] ?: return null
            val roster = journal?.shadowRoster ?: return null
            if (lineup.teams.any { team ->
                team.entries.isEmpty() || team.entries.any { it !is PointLineupPlayer || roster[it.participantId] != team.teamId }
            }) return null
            if (committed.size >= opening.size || !committed.indices.all { committed[it].event.type == opening[it] }) return null
        } else if (committed.any { it.event.type !in supportedPlays }) return null

        val roster = journal?.shadowRoster ?: actors?.playerTeams(Int.MAX_VALUE) ?: return null
        val unknown = if (fullMatch) journal?.shadowUnknownTeams ?: actors?.unknownTeams.orEmpty() else emptyMap()
        val teams = (roster.values + unknown.values).toSet()
        if (teams.size != 2) return null
        val pulling = if (authoritative) match.firstPullingTeamId else requireNotNull(pullingTeam)
        if (pulling != null && pulling !in teams) return null
        val startedAt = match.effectiveStartedAt ?: return null
        return PilotOpening(pulling, teams, roster, match.id, fullMatch,
            lineups, unknown, journal?.shadowIntroducedSlots.orEmpty(), startedAt)
    }

    internal fun decide(
        batch: PilotBatch?, candidate: StoredEvent, introduction: IntroducedPointSlot?,
        inspect: ((VoiceRoleEligibility) -> Unit)? = null,
    ): PilotVerdict? = observe(candidate, candidate.event.type.name) {
        if (inspect == null) batch?.append(candidate, introduction) else batch?.appendVoice(candidate, introduction, inspect)
    }

    internal fun decideUndo(batch: PilotBatch?, tail: StoredEvent): PilotVerdict? =
        observe(tail, "UNDO") { batch?.undo(tail) }

    private inline fun observe(event: StoredEvent, action: String, decision: () -> PilotVerdict?): PilotVerdict? =
        try {
            decision()?.also { verdict ->
                val reason = when (verdict) {
                    is PilotVerdict.Accepted -> "ACCEPTED"
                    is PilotVerdict.Rejected -> verdict.reason
                }
                log.info("match-engine-pilot action={} decision={} eventId={}", action, reason, event.id)
            }
        } catch (_: Exception) {
            log.warn("match-engine-pilot could not decide action={}", action)
            null
        }

    internal fun rejection(reason: String, type: EventType) = MatchProblem(
        MatchProblemCode.MATCH_ENGINE_PILOT_REJECTED, "Match Engine rejected the event", reason,
        attemptedEventType = type,
    )

    internal fun scopeProblem() = MatchProblem(
        MatchProblemCode.MATCH_ENGINE_PILOT_SCOPE, "Match Engine pilot scope",
        if (fullMatch) "Use v2 events and guarded Undo for play, or the dedicated point-result command."
        else "Use v2 batch append for PULL, PICKUP, PASS and GOAL in the first point, in that order. " +
            "Use guarded v2 Undo to remove an observed tail.",
    )

    internal fun unavailableProblem() = MatchProblem(
        MatchProblemCode.MATCH_ENGINE_PILOT_UNAVAILABLE, "Match Engine pilot unavailable",
        "The configured pilot requires a matching Engine adapter and a valid journal and lineup snapshot",
    )

    private fun String.configuredId(): UUID? = if (isEmpty()) null else UUID.fromString(this).also {
        require(it.toString().equals(this, ignoreCase = true)) { "Match Engine pilot requires canonical UUIDs" }
    }

    companion object {
        const val VERSION = "0.6.0"
        private val opening = listOf(EventType.PULL, EventType.PICKUP, EventType.PASS, EventType.GOAL)
        private val defensivePlays = setOf(EventType.BLOCK, EventType.INTERCEPTION, EventType.CALLAHAN)
        private val historicalBlocks = setOf(EventType.BLOCK_MARKER, EventType.BLOCK_FIELD)
        private val supportedPlays = opening.toSet() + defensivePlays + historicalBlocks + setOf(
            EventType.BRICK, EventType.INCOMPLETE_PASS, EventType.POSSESSION_SET, EventType.PLAYER_SUBSTITUTION,
            EventType.TIMEOUT_START, EventType.TIMEOUT_END, EventType.ANNOUNCEMENT_START, EventType.ANNOUNCEMENT_END,
            EventType.HALFTIME_START, EventType.HALFTIME_END, EventType.POINT_RESULT,
        )
    }
}
