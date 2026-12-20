package com.github.mihanizzm.ultistats.service

import com.github.mihanizzm.ultistats.model.events.EventType
import com.github.mihanizzm.ultistats.model.events.OnePlayerEvent
import com.github.mihanizzm.ultistats.model.events.StoredEvent
import com.github.mihanizzm.ultistats.model.events.TwoPlayerEvent
import com.github.mihanizzm.ultistats.repository.jpa.IntroducedPointSlot
import com.github.mihanizzm.ultistats.validation.match.MatchProblem
import com.github.mihanizzm.ultistats.validation.match.MatchProblemCode
import java.util.UUID

enum class VoiceMentionRole { PARTICIPANT, FROM, TO }
enum class VoiceMentionResolution { RESOLVED, AMBIGUOUS, EXPLICIT_UNKNOWN, TEMPORARY_INCOMING }

data class VoiceMention(
    val mentionId: UUID,
    val rawText: String,
    val resolution: VoiceMentionResolution,
    val eventId: UUID,
    val role: VoiceMentionRole,
    val candidateParticipantIds: List<UUID>,
)

internal data class VoiceRoleEligibility(
    val candidates: Map<VoiceMentionRole, Set<UUID>>,
    val derivedRoles: Set<VoiceMentionRole>,
)

internal data class VoiceEventLink(val eventId: UUID, val pointId: UUID, val derivedRoles: Set<VoiceMentionRole>)
internal data class VoiceMentionLink(
    val mention: VoiceMention, val pointId: UUID, val actorId: UUID, val teamId: UUID,
    val introducedSlotId: UUID? = null,
)

/** Per-request staging data. Only accepted domain actions may persist these links. */
class VoiceBatchValidation internal constructor(mentions: List<VoiceMention>) {
    private val byEvent = mentions.groupBy { it.eventId }
    internal val eventLinks = mutableListOf<VoiceEventLink>()
    internal val mentionLinks = mutableListOf<VoiceMentionLink>()

    internal fun validate(
        event: StoredEvent, pointId: UUID, teams: Map<UUID, UUID>, unknown: Map<UUID, UUID>,
        introduction: IntroducedPointSlot?, eligibility: VoiceRoleEligibility,
    ): MatchProblem? {
        fun invalid() = MatchProblem(MatchProblemCode.VOICE_CAPTURE_INVALID, "Invalid voice mention",
            "The mention does not identify an eligible actor or candidate at the accepted event prefix")
        val actual = when (val play = event.event) {
            is OnePlayerEvent -> mapOf(VoiceMentionRole.PARTICIPANT to play.participant)
            is TwoPlayerEvent -> mapOf(VoiceMentionRole.FROM to play.fromParticipant, VoiceMentionRole.TO to play.toParticipant)
            else -> emptyMap()
        }
        for (mention in byEvent[event.id].orEmpty()) {
            val actor = actual[mention.role] ?: return invalid()
            val actorTeam = teams[actor] ?: return invalid()
            val eligible = eligibility.candidates[mention.role].orEmpty()
            val candidates = mention.candidateParticipantIds
            if (actor !in eligible || candidates.any { it !in eligible || teams[it] != actorTeam || it in unknown }) return invalid()
            val derived = mention.role in eligibility.derivedRoles
            val introduced = introduction?.takeIf {
                event.event.type == EventType.PLAYER_SUBSTITUTION && mention.role == VoiceMentionRole.TO &&
                    it.pointId == pointId && it.slot.slotId == actor && it.slot.introducedByEventId == event.id
            }
            val valid = when (mention.resolution) {
                VoiceMentionResolution.RESOLVED -> actor !in unknown && introduced == null && (candidates.isEmpty() || candidates == listOf(actor))
                VoiceMentionResolution.AMBIGUOUS -> !derived && actor in unknown && candidates.isNotEmpty()
                VoiceMentionResolution.EXPLICIT_UNKNOWN -> !derived && actor in unknown && candidates.isEmpty()
                VoiceMentionResolution.TEMPORARY_INCOMING -> introduced != null && actor !in candidates
            }
            if (!valid) return invalid()
            mentionLinks.add(VoiceMentionLink(mention, pointId, actor, actorTeam, introduced?.slot?.slotId))
        }
        eventLinks.add(VoiceEventLink(event.id, pointId, eligibility.derivedRoles))
        return null
    }
}
