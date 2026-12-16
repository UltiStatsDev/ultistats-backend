package com.github.mihanizzm.ultistats.shadow

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.github.mihanizzm.ultistats.dto.request.CreateEventRequest
import com.github.mihanizzm.ultistats.dto.request.OnePlayerEventRequest
import com.github.mihanizzm.ultistats.dto.request.TeamEventRequest
import com.github.mihanizzm.ultistats.dto.request.TwoPlayerEventRequest
import com.github.mihanizzm.ultistats.factory.EventActorSnapshot
import com.github.mihanizzm.ultistats.model.Match
import com.github.mihanizzm.ultistats.model.MatchStatus
import com.github.mihanizzm.ultistats.model.PointLineup
import com.github.mihanizzm.ultistats.model.PointLineupPlayer
import com.github.mihanizzm.ultistats.model.events.Event
import com.github.mihanizzm.ultistats.model.events.EventCategory
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.OnePlayerEvent
import com.github.mihanizzm.ultistats.model.events.PointStatus
import com.github.mihanizzm.ultistats.model.events.PointTimeline
import com.github.mihanizzm.ultistats.model.events.StoredEvent
import com.github.mihanizzm.ultistats.model.events.TeamEvent
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import com.github.mihanizzm.ultistats.service.ConfirmedJournal
import jakarta.annotation.PreDestroy
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal enum class CurrentDecision { ACCEPTED, FACTORY_REJECTED, WRITE_REJECTED, LINEUP_REJECTED }

internal data class ShadowAttempt(
    val candidate: StoredEvent,
    val current: CurrentDecision,
    val undo: Boolean = false,
    val stagedCount: Int = 0,
)

internal data class ShadowPrefix(
    val matchId: UUID,
    val roster: Map<UUID, UUID>,
    val lineups: Map<UUID, PointLineup>,
    val events: List<StoredEvent>,
)

internal interface ShadowComparator {
    fun compare(prefix: ShadowPrefix, attempt: ShadowAttempt): ShadowReport
}

/** The local output schema. Keep user data and exception content out of these fields. */
internal data class ShadowReport(
    val action: String,
    val current: CurrentDecision,
    val outcome: String,
    val reason: String? = null,
    val engine: String? = null,
    val compared: List<String> = emptyList(),
    val currentPhase: String? = null,
    val enginePhase: String? = null,
    @get:JsonIgnore val currentScore: List<Int>? = null,
    @get:JsonIgnore val engineScore: List<Int>? = null,
    val engineHolder: String? = null,
    val enginePossession: String? = null,
    val enginePullingTeam: String? = null,
    val engineLineup: String? = null,
    val inputLineup: String? = null,
    val engineTimeoutResume: String? = null,
    val openingPullDirection: String? = null,
    val prefixOrigin: String? = null,
    @get:JsonIgnore val replayDiscrepancies: Map<UUID, String> = emptyMap(),
    @get:JsonIgnore val retainedHistoryIds: List<UUID> = emptyList(),
) {
    val historyReasons: List<String> get() = replayDiscrepancies.values.distinct()
    val scoreEqual: Boolean? get() = currentScore?.let { it == engineScore }
}

@Component
class MatchEngineShadow internal constructor(comparators: ObjectProvider<ShadowComparator>, json: ObjectMapper) {
    private val comparator = comparators.ifAvailable
    private val reportWriter = json.writer().without(SerializationFeature.INDENT_OUTPUT)
    private val skipped = AtomicInteger()
    private val worker = comparator?.let {
        ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, ArrayBlockingQueue(16), { work ->
            Thread(work, "match-engine-shadow").apply { isDaemon = true }
        }, { _, _ -> skipped.updateAndGet { count -> if (count < Int.MAX_VALUE) count + 1 else count } })
    }

    private data class Committed(val revision: Long, val prefix: ShadowPrefix, val factorySafe: Boolean)

    // Accessed only by the single shadow worker.
    private val recent = LinkedHashMap<UUID, Committed>()

    internal fun append(
        match: Match, actors: EventActorSnapshot?, lineup: ConfirmedJournal?,
        prefix: List<StoredEvent>, candidates: List<StoredEvent>,
    ) = append(match, actors, lineup, prefix, candidates, CurrentDecision.ACCEPTED)

    internal fun appendRejected(
        match: Match, actors: EventActorSnapshot?, lineup: ConfirmedJournal?,
        prefix: List<StoredEvent>, id: UUID, event: Event, decision: CurrentDecision, stagedCount: Int,
    ) {
        if (worker == null) return
        append(match, actors, lineup, prefix, listOf(StoredEvent(id, 0, event)), decision, stagedCount)
    }

    private fun append(
        match: Match, actors: EventActorSnapshot?, lineup: ConfirmedJournal?,
        prefix: List<StoredEvent>, candidates: List<StoredEvent>, decision: CurrentDecision, stagedCount: Int = 0,
    ) {
        if (worker == null) return
        val last = candidates.last()
        protect(last.event.type.name, decision) {
            val roster = if (actors == null) lineup?.shadowRoster else actors.playerTeams(MAX_ACTORS)
            val lineups = lineup?.shadowLineups.orEmpty()
            val frame = snapshot(match.id, roster, lineups, prefix, candidates.size)
            val revision = match.eventLogRevision
            val gapReason = if (actors == null && roster == null) "ROSTER_UNAVAILABLE" else "REPLAY_LIMIT"
            val work: () -> Unit = {
                if (frame == null) {
                    emit(gap(last.event.type.name, decision, gapReason))
                } else {
                    var history: ShadowPrefix = frame
                    for ((index, candidate) in candidates.withIndex()) {
                        val attempt = ShadowAttempt(candidate, decision, stagedCount = stagedCount + index)
                        emit(compare(history, attempt))
                        if (decision == CurrentDecision.ACCEPTED) history = history.copy(events = history.events + candidate)
                    }
                    if (decision == CurrentDecision.ACCEPTED) remember(revision, history)
                }
            }
            if (decision == CurrentDecision.ACCEPTED) committed(work) else enqueue(work)
        }
    }

    internal fun factoryRejected(match: Match, actors: EventActorSnapshot, request: CreateEventRequest, index: Int = 0) {
        if (worker == null) return
        protect(request.type.name, CurrentDecision.FACTORY_REJECTED) {
            val matchId = match.id
            val revision = match.eventLogRevision
            val inProgress = match.status == MatchStatus.IN_PROGRESS
            val roster = actors.playerTeams(MAX_ACTORS)
            val type = request.type
            val candidate = when {
                request is OnePlayerEventRequest && type.category == EventCategory.ONE_PLAYER ->
                    OnePlayerEvent(request.participantId, request.occurredAt, type)
                request is TwoPlayerEventRequest && type.category == EventCategory.TWO_PLAYER &&
                    request.fromParticipantId != request.toParticipantId ->
                    TwoPlayerEvent(request.fromParticipantId, request.toParticipantId, request.occurredAt, type)
                request is TeamEventRequest && (type == EventType.TIMEOUT_START || type == EventType.TIMEOUT_END) ->
                    TeamEvent(request.teamId, request.occurredAt, type)
                else -> null
            }
            val candidateId = request.eventId ?: UUID.randomUUID()
            enqueue {
                val current = CurrentDecision.FACTORY_REJECTED
                val cached = recent[matchId]?.takeIf {
                    index == 0 && inProgress && it.factorySafe && it.revision == revision && it.prefix.roster == roster
                }
                if (candidate == null) {
                    emit(gap(type.name, current, "UNSUPPORTED_FACTORY_INPUT"))
                } else if (cached == null) {
                    emit(gap(type.name, current, "FACTORY_PREFIX_UNAVAILABLE"))
                } else if (cached.prefix.events.any { it.id == candidateId }) {
                    emit(gap(type.name, current, "EVENT_ID_IN_PREFIX"))
                } else {
                    val attempt = ShadowAttempt(StoredEvent(candidateId, 0, candidate), current)
                    emit(compare(cached.prefix, attempt))
                }
            }
        }
    }

    internal fun undo(match: Match, lineup: ConfirmedJournal?, prefix: List<StoredEvent>, removedId: UUID) {
        if (worker == null) return
        val action = "UNDO"
        val current = CurrentDecision.ACCEPTED
        protect(action, current) {
            val matchId = match.id
            val revision = match.eventLogRevision
            val frame = snapshot(matchId, lineup?.shadowRoster, lineup?.shadowLineups.orEmpty(), prefix, 0)
            val absentJournal = prefix.takeIf { lineup == null && it.size <= MAX_EVENTS }?.toList()
            val removed = prefix.lastOrNull()?.takeIf { it.id == removedId }
            val gapReason = if (absentJournal == null) "REPLAY_LIMIT" else "ROSTER_UNAVAILABLE"
            committed {
                val cached = recent[matchId]?.takeIf { it.revision < revision }
                if (cached != null) recent.remove(matchId)
                // The locked Undo knows lineup absence. Borrow only a roster from the identical
                // pre-Undo journal, never a possibly stale NEXT lineup from an earlier request.
                val observed = frame ?: cached?.takeIf {
                    it.revision == revision - 1 && it.prefix.events == absentJournal
                }?.let { it.prefix.copy(lineups = emptyMap()) }
                val result = when {
                    removed == null -> gap(action, current, "UNSUPPORTED_UNDO")
                    observed == null -> gap(action, current, gapReason)
                    else -> {
                        compare(observed, ShadowAttempt(removed, current, undo = true)).also {
                            remember(revision, observed.copy(events = observed.events.dropLast(1)))
                        }
                    }
                }
                emit(result)
            }
        }
    }

    private fun snapshot(
        matchId: UUID, roster: Map<UUID, UUID>?, lineups: Map<UUID, PointLineup>, events: List<StoredEvent>, pending: Int,
    ): ShadowPrefix? {
        if (roster == null || roster.size > MAX_ACTORS || events.size + pending > MAX_EVENTS ||
            lineups.size > MAX_EVENTS || lineups.values.any { it.teams.sumOf { team -> team.entries.size } > MAX_ACTORS }
        ) return null
        return ShadowPrefix(matchId, roster, lineups, events.toList())
    }

    private fun remember(revision: Long, frame: ShadowPrefix) {
        val point = PointTimeline.from(frame.matchId, MatchStatus.IN_PROGRESS, frame.events).last()
        val factorySafe = point.status == PointStatus.ACTIVE && point.pointId in frame.lineups &&
            frame.lineups.values.all { lineup -> lineup.teams.all { team -> team.entries.all { it is PointLineupPlayer } } }
        // Confirm/edit cannot change ACTIVE selections. Starter corrections bump the event
        // revision, and slot identification is outside this roster-only cached subset.
        if (recent[frame.matchId]?.revision?.let { it >= revision } == true) return
        recent.remove(frame.matchId)
        if (recent.size == 8) recent.remove(recent.keys.first())
        recent[frame.matchId] = Committed(revision, frame, factorySafe)
    }

    private fun committed(action: () -> Unit) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return
        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            override fun afterCommit() = enqueue(action)
        })
    }

    private fun enqueue(action: () -> Unit) {
        // The worker has no transaction or DB access. Saturation drops diagnostics only.
        worker?.execute {
            val dropped = skipped.getAndSet(0)
            if (dropped > 0) System.err.println("match-engine-shadow-dropped $dropped")
            action()
        }
    }

    private inline fun protect(action: String, current: CurrentDecision, block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
            captureFailed(action, current)
        } catch (_: LinkageError) {
            captureFailed(action, current)
        }
    }

    private fun captureFailed(action: String, current: CurrentDecision) {
        val report = { emit(gap(action, current, "CAPTURE_FAILURE", "ERROR")) }
        runCatching { if (current == CurrentDecision.ACCEPTED) committed(report) else enqueue(report) }
    }

    private fun compare(prefix: ShadowPrefix, attempt: ShadowAttempt): ShadowReport {
        val action = if (attempt.undo) "UNDO" else attempt.candidate.event.type.name
        val result = try {
            requireNotNull(comparator).compare(prefix, attempt)
        } catch (_: Exception) {
            gap(action, attempt.current, "ADAPTER_FAILURE", "ERROR")
        } catch (_: LinkageError) {
            gap(action, attempt.current, "ADAPTER_FAILURE", "ERROR")
        }
        return result.copy(prefixOrigin = if (attempt.stagedCount > 0) "VALIDATED_BATCH" else "COMMITTED")
    }

    private fun emit(result: ShadowReport) {
        // Direct local stderr avoids the application logging pipeline and its Sentry appender.
        try {
            System.err.println("match-engine-shadow " + reportWriter.writeValueAsString(result))
        } catch (_: Exception) {
            System.err.println("match-engine-shadow-output-error")
        }
    }

    @PreDestroy
    fun shutdown() {
        worker?.shutdownNow()
    }

    private companion object {
        const val MAX_EVENTS = 128
        const val MAX_ACTORS = 256
    }
}

internal fun gap(action: String, current: CurrentDecision, reason: String, outcome: String = "GAP") =
    ShadowReport(action, current, outcome, reason)
