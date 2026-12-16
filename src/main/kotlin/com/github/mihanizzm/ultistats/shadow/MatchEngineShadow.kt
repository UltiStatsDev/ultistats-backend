package com.github.mihanizzm.ultistats.shadow

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.github.mihanizzm.ultistats.dto.request.AnnouncementStartRequest
import com.github.mihanizzm.ultistats.dto.request.CreateEventRequest
import com.github.mihanizzm.ultistats.dto.request.OnePlayerEventRequest
import com.github.mihanizzm.ultistats.dto.request.TeamEventRequest
import com.github.mihanizzm.ultistats.dto.request.TwoPlayerEventRequest
import com.github.mihanizzm.ultistats.factory.EventActorSnapshot
import com.github.mihanizzm.ultistats.model.EventEntity
import com.github.mihanizzm.ultistats.model.Match
import com.github.mihanizzm.ultistats.model.MatchStatus
import com.github.mihanizzm.ultistats.model.PointLineup
import com.github.mihanizzm.ultistats.model.PointLineupPlayer
import com.github.mihanizzm.ultistats.model.events.AnnouncementStartEvent
import com.github.mihanizzm.ultistats.model.events.Event
import com.github.mihanizzm.ultistats.model.events.EventCategory
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.OnePlayerEvent
import com.github.mihanizzm.ultistats.model.events.PointStatus
import com.github.mihanizzm.ultistats.model.events.PointTimeline
import com.github.mihanizzm.ultistats.model.events.StoredEvent
import com.github.mihanizzm.ultistats.model.events.TeamEvent
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import com.github.mihanizzm.ultistats.repository.jpa.IntroducedPointSlot
import com.github.mihanizzm.ultistats.service.ConfirmedJournal
import jakarta.annotation.PreDestroy
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Instant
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
    val createsReserve: Boolean = false,
)

internal data class ShadowPrefix(
    val matchId: UUID,
    val roster: Map<UUID, UUID>,
    val lineups: Map<UUID, PointLineup>,
    val events: List<StoredEvent>,
    val unknownTeams: Map<UUID, UUID> = emptyMap(),
    val introducedSlots: List<IntroducedPointSlot> = emptyList(),
    // Only IDs issued by locked validation in the current append, never provisional factory actors.
    val validatedIntroductions: Set<UUID> = emptySet(),
    // Committed records keep actor-column provenance. Staged records use the locked lineup validation.
    val eventSlotIds: Map<UUID, Set<UUID>> = emptyMap(),
    val startedAt: Instant? = null,
)

internal interface ShadowComparator {
    fun compare(prefix: ShadowPrefix, attempt: ShadowAttempt): ShadowReport
}

internal sealed interface ShadowReplayNotice {
    val eventId: UUID
    val code: String
}

internal data class ShadowHistoryDiscrepancy(
    override val eventId: UUID,
    val reason: String,
    val holder: UUID,
    val thrower: UUID,
) : ShadowReplayNotice {
    override val code get() = reason
}

internal data class ShadowLegacyAnnouncementOrder(
    override val eventId: UUID,
    val startEventId: UUID,
    val reason: String,
    val startedAt: Instant,
    val endedAt: Instant,
) : ShadowReplayNotice {
    override val code get() = "LEGACY_ANNOUNCEMENT_ORDER"
}

internal data class ShadowFirstPickupTeam(
    override val eventId: UUID,
    val reason: String,
    val player: UUID,
    val expectedTeam: UUID,
    val actualTeam: UUID,
) : ShadowReplayNotice {
    override val code get() = "FIRST_PICKUP_TEAM"
}

internal data class ShadowIncompletePass(val eventId: UUID, val thrower: UUID)

internal data class ShadowAnnouncementMarker(val id: UUID, val type: EventType, val teamId: UUID?, val at: Instant)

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
    @get:JsonIgnore val replayDiscrepancies: List<ShadowReplayNotice> = emptyList(),
    @get:JsonIgnore val currentReplayDiscrepancies: List<ShadowReplayNotice> = emptyList(),
    val historyEqual: Boolean? = null,
    @get:JsonIgnore val retainedHistoryIds: List<UUID> = emptyList(),
    val engineAnnouncementResume: String? = null,
    @get:JsonIgnore val currentAnnouncementJournal: List<ShadowAnnouncementMarker> = emptyList(),
    @get:JsonIgnore val engineAnnouncementJournal: List<ShadowAnnouncementMarker> = emptyList(),
    val pickupHint: String? = null,
    val enginePickupHint: String? = null,
    val engineReceivingTeam: String? = null,
    @get:JsonIgnore val currentHolderId: UUID? = null,
    @get:JsonIgnore val engineHolderId: UUID? = null,
    @get:JsonIgnore val currentIncompletePasses: List<ShadowIncompletePass> = emptyList(),
    @get:JsonIgnore val engineIncompletePasses: List<ShadowIncompletePass> = emptyList(),
) {
    val historyReasons: List<String>
        get() = (currentReplayDiscrepancies + replayDiscrepancies).map { it.code }.distinct()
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
        prefix: List<StoredEvent>, active: List<EventEntity>, candidates: List<StoredEvent>,
        written: List<EventEntity>, incoming: List<IntroducedPointSlot>,
    ) {
        if (worker == null) return
        val last = candidates.last()
        val decision = CurrentDecision.ACCEPTED
        protect(last.event.type.name, decision) {
            val frame = snapshot(match, actors, lineup, prefix, active, candidates.size, incoming, written)
            val revision = match.eventLogRevision
            val gapReason = captureGap(actors, lineup)
            committed {
                if (frame == null) {
                    emit(gap(last.event.type.name, decision, gapReason))
                } else {
                    var history: ShadowPrefix = frame
                    for ((index, candidate) in candidates.withIndex()) {
                        emit(compare(history, ShadowAttempt(candidate, decision, stagedCount = index)))
                        history = history.copy(events = history.events + candidate)
                    }
                    remember(revision, history)
                }
            }
        }
    }

    internal fun appendRejected(
        match: Match, actors: EventActorSnapshot?, lineup: ConfirmedJournal?,
        prefix: List<StoredEvent>, active: List<EventEntity>, incoming: List<IntroducedPointSlot>,
        id: UUID, event: Event, decision: CurrentDecision, createsReserve: Boolean,
    ) {
        if (worker == null) return
        protect(event.type.name, decision) {
            val stagedCount = prefix.size - active.size
            val frame = snapshot(match, actors, lineup, prefix, active, 1, incoming)?.let { frame ->
                val slotIds = lineup?.slotIds.orEmpty()
                val staged = (prefix.drop(active.size) + StoredEvent(id, 0, event)).associate { record ->
                    record.id to record.event.actorIds().filter(slotIds::contains).toSet()
                }
                frame.copy(eventSlotIds = frame.eventSlotIds + staged)
            }
            val gapReason = captureGap(actors, lineup)
            val attempt = ShadowAttempt(StoredEvent(id, 0, event), decision, stagedCount = stagedCount, createsReserve = createsReserve)
            enqueue {
                emit(if (frame == null) gap(event.type.name, decision, gapReason) else compare(frame, attempt))
            }
        }
    }

    private fun captureGap(actors: EventActorSnapshot?, lineup: ConfirmedJournal?) =
        if (actors == null && lineup == null) "ROSTER_UNAVAILABLE" else "REPLAY_LIMIT"

    internal fun factoryRejected(match: Match, actors: EventActorSnapshot, request: CreateEventRequest, index: Int = 0) {
        if (worker == null) return
        protect(request.type.name, CurrentDecision.FACTORY_REJECTED) {
            val matchId = match.id
            val revision = match.eventLogRevision
            val inProgress = match.status == MatchStatus.IN_PROGRESS
            val startedAt = match.effectiveStartedAt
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
                request is AnnouncementStartRequest && type == EventType.ANNOUNCEMENT_START ->
                    AnnouncementStartEvent(request.teamId, request.occurredAt)
                else -> null
            }
            val candidateId = request.eventId ?: UUID.randomUUID()
            val actorIds = candidate?.actorIds().orEmpty()
            val unknownTeams = actors.unknownTeams
            val unknownActor = actorIds.any(unknownTeams::containsKey)
            val slotActor = actorIds.any(actors.slotIds::contains)
            val createsReserve = request is TwoPlayerEventRequest && request.createIncomingReserve != null
            enqueue {
                val current = CurrentDecision.FACTORY_REJECTED
                val cached = recent[matchId]?.takeIf {
                    index == 0 && inProgress && it.factorySafe && it.revision == revision &&
                        it.prefix.roster == roster && it.prefix.unknownTeams == unknownTeams
                }
                if (candidate == null) {
                    emit(gap(type.name, current, "UNSUPPORTED_FACTORY_INPUT"))
                } else if (unknownActor) {
                    emit(gap(type.name, current, "UNKNOWN_ACTOR"))
                } else if (createsReserve || slotActor) {
                    emit(gap(type.name, current, "FACTORY_SLOT_CONTEXT_UNAVAILABLE"))
                } else if (cached == null) {
                    emit(gap(type.name, current, "FACTORY_PREFIX_UNAVAILABLE"))
                } else if (cached.prefix.events.any { it.id == candidateId }) {
                    emit(gap(type.name, current, "EVENT_ID_IN_PREFIX"))
                } else {
                    val attempt = ShadowAttempt(StoredEvent(candidateId, 0, candidate), current)
                    emit(compare(cached.prefix.copy(startedAt = startedAt), attempt))
                }
            }
        }
    }

    internal fun undo(
        match: Match, lineup: ConfirmedJournal?, prefix: List<StoredEvent>, active: List<EventEntity>, removedId: UUID,
    ) {
        if (worker == null) return
        val action = "UNDO"
        val current = CurrentDecision.ACCEPTED
        protect(action, current) {
            val matchId = match.id
            val revision = match.eventLogRevision
            val frame = snapshot(match, null, lineup, prefix, active, 0)
            val startedAt = match.effectiveStartedAt
            val absentJournal = prefix.takeIf { lineup == null && it.size <= MAX_EVENTS }?.toList()
            val activeSlotIds = if (absentJournal == null) emptyMap() else active.associate { it.id to it.slotIds() }
            val removed = prefix.lastOrNull()?.takeIf { it.id == removedId }
            val gapReason = if (absentJournal == null) "REPLAY_LIMIT" else "ROSTER_UNAVAILABLE"
            committed {
                val cached = recent[matchId]?.takeIf { it.revision < revision }
                if (cached != null) recent.remove(matchId)
                // The locked Undo knows lineup absence. Borrow only a roster from the identical
                // pre-Undo journal, never a possibly stale NEXT lineup from an earlier request.
                val observed = frame ?: cached?.takeIf {
                    it.revision == revision - 1 && it.prefix.events == absentJournal
                }?.let { cachedFrame ->
                    ShadowPrefix(matchId, cachedFrame.prefix.roster, emptyMap(), cachedFrame.prefix.events,
                        unknownTeams = cachedFrame.prefix.unknownTeams, eventSlotIds = activeSlotIds,
                        startedAt = startedAt)
                }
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
        match: Match, actors: EventActorSnapshot?, lineup: ConfirmedJournal?, events: List<StoredEvent>,
        active: List<EventEntity>, pending: Int, incoming: List<IntroducedPointSlot> = emptyList(),
        written: List<EventEntity> = emptyList(),
    ): ShadowPrefix? {
        val roster = if (actors == null) lineup?.shadowRoster else actors.playerTeams(MAX_ACTORS)
        val lineups = lineup?.shadowLineups.orEmpty()
        val unknownTeams = actors?.unknownTeams ?: lineup?.shadowUnknownTeams.orEmpty()
        val historicalSlots = lineup?.shadowIntroducedSlots.orEmpty()
        if (roster == null || roster.size + unknownTeams.size > MAX_ACTORS || events.size + pending > MAX_EVENTS ||
            historicalSlots.size + incoming.size > MAX_ACTORS || lineups.size > MAX_EVENTS ||
            lineups.values.any { it.teams.sumOf { team -> team.entries.size } > MAX_ACTORS }
        ) return null
        return ShadowPrefix(
            match.id, roster.toMap(), lineups.mapValues { (_, saved) ->
                saved.copy(teams = saved.teams.map { it.copy(entries = it.entries.toList()) })
            }, events.toList(), unknownTeams.toMap(), historicalSlots + incoming,
            incoming.map { it.slot.introducedByEventId }.toSet(),
            (active + written).associate { it.id to it.slotIds() },
            startedAt = match.effectiveStartedAt,
        )
    }

    private fun EventEntity.slotIds(): Set<UUID> = listOfNotNull(fromSlotId, toSlotId).toSet()

    private fun remember(revision: Long, frame: ShadowPrefix) {
        val point = PointTimeline.from(frame.matchId, MatchStatus.IN_PROGRESS, frame.events).last()
        val factorySafe = point.status == PointStatus.ACTIVE && point.pointId in frame.lineups &&
            frame.introducedSlots.isEmpty() && frame.eventSlotIds.values.all { it.isEmpty() } &&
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

internal fun Event.actorIds(): List<UUID> = when (this) {
    is OnePlayerEvent -> listOf(participant)
    is TwoPlayerEvent -> listOf(fromParticipant, toParticipant)
    else -> emptyList()
}
