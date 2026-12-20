package com.github.mihanizzm.ultistats.service

import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.time.Instant
import java.util.UUID

internal data class PreparedVoiceReferenceV1(
    val captureId: UUID,
    val acceptedOrder: Long,
    val mentionId: UUID,
    val eventId: UUID,
    val pointId: UUID,
    val role: VoiceMentionRole,
    val resolution: VoiceMentionResolution,
    val currentStatus: VoiceMentionStatus,
    val actorId: UUID,
    val currentActorId: UUID?,
    val teamId: UUID,
    val candidateParticipantIds: List<UUID>,
    val introducedSlotId: UUID?,
    val correctionId: UUID?,
    val correctedParticipantId: UUID?,
    val rawText: String?,
    val utteranceStartedAt: Instant?,
)

internal data class PreparedVoiceEventV1(
    val captureId: UUID, val eventId: UUID, val pointId: UUID, val derivedRoles: List<VoiceMentionRole>,
)

internal data class PreparedVoiceReferencesV1(
    val mentions: List<PreparedVoiceReferenceV1>, val events: List<PreparedVoiceEventV1>,
)

/** A bounded-to-match projection, with no transcripts, account identities or command receipts. */
@Repository
internal class PreparedVoiceReferencesReader(private val jdbc: JdbcTemplate, private val mapper: ObjectMapper) {
    // The calling prepared projection holds the match row lock.
    fun read(matchId: UUID): PreparedVoiceReferencesV1 {
        val mentions = jdbc.query("""SELECT m.capture_id, c.accepted_order, m.mention_id, m.event_id, m.point_id,
            m.role, m.resolution, m.actor_id, m.team_id, m.candidates_json, m.introduced_slot_id,
            m.raw_text, c.utterance_started_at, e.id AS active_id, r.correction_id, r.target_participant_id,
            CASE WHEN m.role='TO' THEN COALESCE(e.to_slot_id,e.to_participant_id)
                ELSE COALESCE(e.from_slot_id,e.from_participant_id) END AS current_actor_id
            FROM voice_command_mentions m
            JOIN voice_commands c ON c.match_id=m.match_id AND c.capture_id=m.capture_id
            LEFT JOIN events e ON e.match_id=m.match_id AND e.id=m.event_id AND e.deleted_at IS NULL
            LEFT JOIN voice_mention_corrections r ON r.match_id=m.match_id AND r.mention_id=m.mention_id
            WHERE m.match_id=? ORDER BY c.accepted_order,m.ordinal""", { row, _ ->
            val correctionId = row.getObject("correction_id", UUID::class.java)
            val currentActor = row.getObject("current_actor_id", UUID::class.java)
            val originalActor = row.getObject("actor_id", UUID::class.java)
            val target = row.getObject("target_participant_id", UUID::class.java)
            val resolution = VoiceMentionResolution.valueOf(row.getString("resolution"))
            val status = currentVoiceMentionStatus(row.getObject("active_id") != null, resolution,
                originalActor, currentActor, correctionId, target)
            PreparedVoiceReferenceV1(
                row.getObject("capture_id", UUID::class.java), row.getLong("accepted_order"),
                row.getObject("mention_id", UUID::class.java), row.getObject("event_id", UUID::class.java),
                row.getObject("point_id", UUID::class.java), VoiceMentionRole.valueOf(row.getString("role")),
                resolution, status, originalActor, currentActor, row.getObject("team_id", UUID::class.java),
                mapper.readTree(row.getString("candidates_json")).map { UUID.fromString(it.asText()) },
                row.getObject("introduced_slot_id", UUID::class.java), correctionId, target,
                row.getString("raw_text").takeIf { status == VoiceMentionStatus.UNRESOLVED },
                row.getString("utterance_started_at")?.let(Instant::parse).takeIf { status == VoiceMentionStatus.UNRESOLVED },
            )
        }, matchId)
        val links = jdbc.query("""SELECT v.capture_id,v.event_id,v.point_id,v.derived_roles
            FROM voice_command_events v JOIN voice_commands c ON c.match_id=v.match_id AND c.capture_id=v.capture_id
            JOIN events e ON e.match_id=v.match_id AND e.id=v.event_id AND e.deleted_at IS NULL
            WHERE v.match_id=? ORDER BY c.accepted_order,v.ordinal""", { row, _ ->
            PreparedVoiceEventV1(row.getObject("capture_id", UUID::class.java), row.getObject("event_id", UUID::class.java),
                row.getObject("point_id", UUID::class.java), mapper.readTree(row.getString("derived_roles"))
                    .map { VoiceMentionRole.valueOf(it.asText()) }.sortedBy { it.name })
        }, matchId)
        return PreparedVoiceReferencesV1(mentions, links)
    }
}
