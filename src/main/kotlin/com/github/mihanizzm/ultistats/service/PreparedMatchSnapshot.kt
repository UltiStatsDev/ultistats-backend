package com.github.mihanizzm.ultistats.service

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.mihanizzm.ultistats.auth.service.AuthService
import com.github.mihanizzm.ultistats.dto.response.EventLogResponse
import com.github.mihanizzm.ultistats.dto.response.EventResponse
import com.github.mihanizzm.ultistats.dto.response.MatchParticipantResponse
import com.github.mihanizzm.ultistats.dto.response.MatchResponse
import com.github.mihanizzm.ultistats.dto.response.MatchTeamResponse
import com.github.mihanizzm.ultistats.dto.response.PointLineupsResponse
import com.github.mihanizzm.ultistats.model.EventEntity
import com.github.mihanizzm.ultistats.model.Match
import com.github.mihanizzm.ultistats.model.MatchAnnouncement
import com.github.mihanizzm.ultistats.model.MatchStatus
import com.github.mihanizzm.ultistats.model.PointSubstitutionSlot
import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.StoredEvent
import com.github.mihanizzm.ultistats.offline.PreparedCanonicalJson
import com.github.mihanizzm.ultistats.repository.jpa.MatchAnnouncementRepository
import com.github.mihanizzm.ultistats.repository.jpa.PointCompletionApprovalRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataEventRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataMatchParticipantRepository
import com.github.mihanizzm.ultistats.repository.jpa.SpringDataMatchTeamRepository
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.persistence.EntityManager
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

internal data class PreparedPositionV1(
    val status: MatchStatus,
    val logRevision: Long,
    val lastSequenceNumber: Int,
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED, types = ["string", "null"], format = "uuid")
    val activeTailId: UUID?,
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED, types = ["string", "null"], format = "uuid")
    val pointId: UUID?,
    @field:Schema(requiredMode = Schema.RequiredMode.REQUIRED, types = ["integer", "null"], format = "int64")
    val lineupRevision: Long?,
    val stateFingerprint: String,
)

internal data class PreparedCapabilitiesV1(
    val protocolVersion: Int = 1,
    val engineVersion: String?,
    val engineMode: String,
    val pointLineupCapability: Int = 4,
    val standaloneAnnouncementsWriteEnabled: Boolean,
    val possessionChangeWriteEnabled: Boolean,
)

internal data class PreparedApprovedPointV1(val pointId: UUID, val closingEventId: UUID, val insertionsDigest: String)
internal data class PreparedPointLineupsV1(
    @get:JsonUnwrapped val canonical: PointLineupsResponse,
    val approvedPoints: List<PreparedApprovedPointV1>,
)

internal data class PreparedSnapshotV1(
    val schema: Int = 1,
    val installationId: UUID,
    val matchId: UUID,
    val match: MatchResponse,
    val journal: EventLogResponse,
    val pointLineups: PreparedPointLineupsV1,
    val announcements: List<MatchAnnouncement>,
    val slotReservations: SlotReservationsV1,
    val voiceReferences: PreparedVoiceReferencesV1,
    val position: PreparedPositionV1,
    val capabilities: PreparedCapabilitiesV1,
)

internal data class PreparedJournalPosition(
    val logRevision: Long,
    val invalidationRevision: Long,
    val lastSequenceNumber: Int,
    val activeTailId: UUID?,
)

/** This memo comes only from the server's previously accepted basis, never from client input. */
internal data class PreparedJournalBasis(val matchId: UUID, val position: PreparedJournalPosition, val digest: String)
internal data class PreparedMatchBasis(val journal: PreparedJournalBasis, val position: PreparedPositionV1) {
    @get:JsonIgnore val stateFingerprint: String get() = position.stateFingerprint
}
internal data class PreparedSnapshotRead(
    val snapshot: PreparedSnapshotV1,
    val snapshotBytes: ByteArray,
    val snapshotDigest: String,
    val basis: PreparedMatchBasis,
)

@Service
internal class PreparedMatchSnapshotService(
    private val matches: MatchService,
    private val teams: SpringDataMatchTeamRepository,
    private val participants: SpringDataMatchParticipantRepository,
    private val events: SpringDataEventRepository,
    private val pointLineups: PointLineupService,
    private val reservations: PreparedSlotReservationsReader,
    private val approvals: PointCompletionApprovalRepository,
    private val announcementRepository: MatchAnnouncementRepository,
    private val announcements: MatchAnnouncementService,
    private val voiceReferences: PreparedVoiceReferencesReader,
    private val engine: MatchEnginePilot,
    private val possessionChange: PossessionChangeWrites,
    private val auth: AuthService,
    private val entityManager: EntityManager,
    mapper: ObjectMapper,
) {
    private val json = mapper.copy().setSerializationInclusion(JsonInclude.Include.ALWAYS)

    /** Internal query-only entry points. Future protected endpoints must hold the existing authority fence. */
    @Transactional
    fun read(matchId: UUID): PreparedSnapshotRead? = project(matchId, null, includeSnapshot = true)?.snapshot

    @Transactional
    fun basis(matchId: UUID, previousJournal: PreparedJournalBasis? = null): PreparedMatchBasis? =
        project(matchId, previousJournal, includeSnapshot = false)?.basis

    private data class Projection(val basis: PreparedMatchBasis, val snapshot: PreparedSnapshotRead?)

    private fun project(matchId: UUID, previous: PreparedJournalBasis?, includeSnapshot: Boolean): Projection? {
        val match = matches.getForUpdate(matchId) ?: return null
        // The same outer transaction may have just applied a command. Flush before JDBC projection reads.
        entityManager.flush()
        val journalPosition = PreparedJournalPosition(match.eventLogRevision, match.lastEventLogInvalidationRevision,
            events.findFirstByMatchIdOrderBySequenceNumberDesc(matchId)?.sequenceNumber ?: 0,
            events.findFirstByMatchIdAndDeletedAtIsNullOrderBySequenceNumberDesc(matchId)?.id)
        val reuseJournal = !includeSnapshot && previous?.matchId == matchId && previous.position == journalPosition
        val rows = if (reuseJournal) {
            // Only these active event types are consumed by the existing point timeline and lineup projection.
            events.findAllByMatchIdAndDeletedAtIsNullAndEventTypeInOrderBySequenceNumber(matchId, pointEventTypes)
        } else events.findAllByMatchIdAndDeletedAtIsNullOrderBySequenceNumber(matchId)
        val stored = rows.map { StoredEvent(it.id, it.sequenceNumber, it.toDomain()) }
        val journal = if (reuseJournal) requireNotNull(previous) else PreparedJournalBasis(matchId, journalPosition,
            digest(rows.map(::journalEntry)))
        val projectedLineups = pointLineups.project(match, stored)
        val lineupProjection = projectedLineups.copy(points = projectedLineups.points.map { point ->
            point.copy(substitutionSlots = point.substitutionSlots.sortedWith(slotOrder),
                archivedSubstitutionSlots = point.archivedSubstitutionSlots.sortedWith(slotOrder))
        })
        val point = lineupProjection.points.lastOrNull().takeIf { match.status == MatchStatus.IN_PROGRESS }
        val slotReservations = requireNotNull(reservations.read(matchId))
        val approvedPoints = approvals.findAll(matchId).sortedBy { it.pointId.toString() }.map {
            PreparedApprovedPointV1(it.pointId, it.closingEventId, sha256(it.insertionPayload.toByteArray(Charsets.UTF_8)))
        }
        val lineupState = PreparedPointLineupsV1(lineupProjection, approvedPoints)
        val intervals = announcementRepository.list(matchId).sortedWith(compareBy({ it.startedAt }, { it.id.toString() }))
        val voice = voiceReferences.read(matchId)
        val capabilities = PreparedCapabilitiesV1(engineVersion = engine.authoritativeVersion(),
            engineMode = engine.discoveryMode(matchId), standaloneAnnouncementsWriteEnabled = announcements.startEnabled,
            possessionChangeWriteEnabled = possessionChange.enabled)
        val installationId = auth.installationId()
        val teamRows = teams.findAllByMatchIdOrderByPosition(matchId)
        val participantsByTeam = participants.findAllByMatchId(matchId).groupBy { it.teamId }
        val matchTeams = teamRows.map { team ->
            MatchTeamResponse(team.teamId, team.teamName, team.score,
                participantsByTeam[team.teamId].orEmpty().sortedBy { it.participantId.toString() }.map {
                    MatchParticipantResponse.from(it, photoUrl = null)
                })
        }
        // Basis excludes historical display names/phrases and optional catalog presentation fields.
        val roster = matchTeams.map { team ->
            mapOf("teamId" to team.teamId, "teamScore" to team.teamScore, "participants" to team.participants.map {
                mapOf("participantId" to it.participantId, "kind" to it.kind, "number" to it.number, "unknownSlot" to it.unknownSlot)
            })
        }
        val fingerprint = digest(mapOf(
            "schema" to 1, "installationId" to installationId, "matchId" to matchId,
            "status" to match.status, "startedAt" to match.effectiveStartedAt, "endedAt" to match.effectiveEndedAt,
            "firstPullingTeamId" to match.firstPullingTeamId, "playersPerTeam" to match.playersPerTeam,
            "plannedStartTimestamp" to match.plannedStartTimestamp, "roster" to roster, "journal" to journal,
            "pointLineups" to lineupState, "announcements" to intervals, "slotReservations" to slotReservations,
            "voiceReferences" to voice.copy(mentions = voice.mentions.map { it.copy(rawText = null, utteranceStartedAt = null) }),
            "capabilities" to capabilities,
        ))
        val position = PreparedPositionV1(match.status, journalPosition.logRevision, journalPosition.lastSequenceNumber,
            journalPosition.activeTailId, point?.pointId, point?.lineup?.revision, fingerprint)
        val basis = PreparedMatchBasis(journal, position)
        val snapshot = if (includeSnapshot) {
            val matchResponse = MatchResponse(matchId, matchTeams, rows.size, match.playersPerTeam,
                match.plannedStartTimestamp, match.effectiveStartedAt, match.effectiveEndedAt, match.status, match.firstPullingTeamId)
            val value = PreparedSnapshotV1(installationId = installationId, matchId = matchId, match = matchResponse,
                journal = EventLogResponse(stored.map(EventResponse::from), journalPosition.lastSequenceNumber, journalPosition.logRevision),
                pointLineups = lineupState, announcements = intervals, slotReservations = slotReservations,
                voiceReferences = voice, position = position, capabilities = capabilities)
            val bytes = canonical(value)
            PreparedSnapshotRead(value, bytes, sha256(bytes), basis)
        } else null
        return Projection(basis, snapshot)
    }

    // EventResponse merges actual actor and slot UUIDs for the existing API. The basis also binds their persisted roles.
    private fun journalEntry(row: EventEntity) = mapOf(
        "id" to row.id, "sequenceNumber" to row.sequenceNumber, "type" to row.eventType, "occurredAt" to row.effectiveOccurredAt,
        "fromParticipantId" to row.fromParticipantId, "toParticipantId" to row.toParticipantId,
        "fromSlotId" to row.fromSlotId, "toSlotId" to row.toSlotId, "teamId" to row.teamId,
    )

    private fun canonical(value: Any): ByteArray = PreparedCanonicalJson.encode(json.valueToTree<JsonNode>(value))
    private fun digest(value: Any): String = sha256(canonical(value))
    private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private companion object {
        val slotOrder = compareBy<PointSubstitutionSlot>({ it.teamId.toString() }, { it.number }, { it.slotId.toString() })
        val pointEventTypes = EventType.entries.filter { it.closesPoint || it == EventType.PULL || it == EventType.PLAYER_SUBSTITUTION }
    }
}
