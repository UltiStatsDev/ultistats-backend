package com.github.mihanizzm.ultistats.controller

import com.fasterxml.jackson.databind.JsonNode
import com.github.mihanizzm.ultistats.service.MatchEnginePilot
import com.github.mihanizzm.ultistats.service.PreparedSlotReservationsReader
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestPropertySource
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@TestPropertySource(properties = [
    "ultistats.match.engine.authoritative.enabled=true",
    "ultistats.match.engine.pilot.match-id=",
    "ultistats.match.engine.pilot.pulling-team-id=",
    "ultistats.point-substitutions.write-enabled=true",
    "ultistats.point-incoming-reserves.write-enabled=true",
])
open class MatchEngineNextLineupEditHttpTest : MatchEnginePilotFixture() {
    @Autowired private lateinit var reservations: PreparedSlotReservationsReader

    @Test
    fun `canonical NEXT edits release unused numbers and protect used and archived reservations`() {
        val location = Class.forName("org.ultistats.engine.MatchEngineKt").protectionDomain.codeSource.location.toURI()
        val sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(Path.of(location))))
        assertEquals(System.getProperty("matchEngine.expectedSha256"), sha256)

        verifyTimeoutAndSameNumberReplacement()
        verifyReleasedNumber(retainedNumber = 1, removedNumber = 3, expectedNumber = 2)
        verifyReleasedNumber(retainedNumber = 2, removedNumber = 5, expectedNumber = 3)
        verifyArchivedNumberAndHistoricalReference()
        verifyIdentifiedUnreferencedSlot()
    }

    private fun verifyTimeoutAndSameNumberReplacement() {
        val sample = startedMatch()
        val oldSlot = UUID.randomUUID()
        val freshSlot = UUID.randomUUID()
        val receivingEntries = listOf(player(receiver), player(scorer))
        val oldPulling = listOf(temporary(oldSlot, 1))
        val newPulling = listOf(temporary(freshSlot, 1))
        assertEquals(1, select(sample, receivingEntries, oldPulling)["lineup"]["revision"].asInt())
        append(sample, timeout("TIMEOUT_START"), timeout("TIMEOUT_END"))
        assertEquals("NEXT", point(sample)["status"].asText())
        val changed = edit(sample, receivingEntries, newPulling, 1)
        assertEquals(2, changed["lineup"]["revision"].asInt())
        assertEquals(changed, point(sample))
        assertEquals(changed, edit(sample, receivingEntries, newPulling, 1))

        val base = read(sample)
        assertEquals("INVALID_REQUEST", response(call("POST", "${sample.journal}/batch",
            batch(base, event("PULL", oldSlot))), 400)["code"].asText())
        assertEquals(base, read(sample))

        // An older exact tuple can be selected again while its number is free and the slot has no history.
        val restored = edit(sample, receivingEntries, oldPulling, 2)
        assertEquals(3, restored["lineup"]["revision"].asInt())
        assertEquals(restored, point(sample))
        val replacedAgain = edit(sample, receivingEntries, newPulling, 3)
        assertEquals(4, replacedAgain["lineup"]["revision"].asInt())
        assertEquals(replacedAgain, point(sample))
        val pull = event("PULL", freshSlot)
        append(sample, pull, event("PICKUP", receiver))
        assertEquals(pull["eventId"].toString(), point(sample)["pullEventId"].asText())
        assertEquals(freshSlot.toString(), read(sample)["events"].single { it["type"].asText() == "PULL" }["participantId"].asText())
    }

    private fun verifyReleasedNumber(retainedNumber: Int, removedNumber: Int, expectedNumber: Int) {
        val sample = startedMatch()
        val retained = UUID.randomUUID()
        val removed = UUID.randomUUID()
        val initial = listOf(temporary(retained, retainedNumber), temporary(removed, removedNumber), player(scorer))
        val pullingEntries = listOf(player(puller))
        select(sample, initial, pullingEntries)
        val edited = edit(sample, listOf(temporary(retained, retainedNumber), player(scorer)), pullingEntries, 1)
        assertEquals(2, edited["lineup"]["revision"].asInt())
        assertEquals(edited, point(sample))
        val slot = UUID.randomUUID()
        val introduction = introduce(retained, slot)
        append(sample, event("PULL", puller), event("PICKUP", retained), introduction, event("PASS", slot, scorer))
        val saved = point(sample)["substitutionSlots"].single()
        assertEquals(slot.toString(), saved["slotId"].asText())
        assertEquals(receiving.toString(), saved["teamId"].asText())
        assertEquals(introduction["eventId"].toString(), saved["introducedByEventId"].asText())
        assertEquals(expectedNumber, saved["number"].asInt())
        assertTrue(point(sample)["archivedSubstitutionSlots"].isEmpty)
    }

    private fun verifyArchivedNumberAndHistoricalReference() {
        val sample = startedMatch()
        val retained = UUID.randomUUID()
        val removed = UUID.randomUUID()
        val archived = UUID.randomUUID()
        val pullingEntries = listOf(player(puller))
        val initial = listOf(temporary(retained, 1), temporary(removed, 3), player(scorer))
        select(sample, initial, pullingEntries)
        val pull = event("PULL", puller)
        val pickup = event("PICKUP", retained)
        val oldIntroduction = introduce(retained, archived)
        append(sample, pull, pickup, oldIntroduction)
        val active = point(sample)
        val archiveMetadata = active["substitutionSlots"].single()
        assertEquals(4, archiveMetadata["number"].asInt())
        assertEquals("ACTIVE", active["status"].asText())
        assertEquals("POINT_LINEUP_CONFLICT", response(editRequest(sample,
            listOf(temporary(UUID.randomUUID(), 1), player(scorer)), pullingEntries, 1), 409)["code"].asText())
        assertEquals(active, point(sample))

        for (event in listOf(oldIntroduction, pickup, pull)) undo(sample, event)
        val next = point(sample)
        assertEquals("NEXT", next["status"].asText())
        assertTrue(next["substitutionSlots"].isEmpty)
        assertEquals(archiveMetadata, next["archivedSubstitutionSlots"].single())

        val protected = requireNotNull(reservations.read(sample.id))
        assertTrue(retained in protected.protectedSlotIds)
        assertTrue(archived in protected.protectedSlotIds)
        assertTrue(archived in protected.usedSlotIds)
        assertTrue(oldIntroduction["eventId"] in protected.usedIntroductionEventIds)
        assertTrue(pickup["eventId"] in protected.usedEventIds)

        assertEquals("POINT_LINEUP_CONFLICT", response(editRequest(sample,
            listOf(temporary(UUID.randomUUID(), 1), player(scorer)), pullingEntries, 1), 409)["code"].asText())
        assertEquals("INVALID_REQUEST", response(editRequest(sample,
            listOf(temporary(retained, 1), temporary(archived, 4), player(scorer)), pullingEntries, 1), 400)["code"].asText())
        assertEquals("POINT_LINEUP_CONFLICT", response(editRequest(sample,
            listOf(temporary(retained, 1), temporary(UUID.randomUUID(), 4), player(scorer)), pullingEntries, 1), 409)["code"].asText())
        assertEquals(next, point(sample))
        val edited = edit(sample, listOf(temporary(retained, 1), player(scorer)), pullingEntries, 1)
        assertEquals(archiveMetadata, edited["archivedSubstitutionSlots"].single())
        assertEquals(edited, point(sample))
        val afterEdit = requireNotNull(reservations.read(sample.id))
        assertFalse(removed in afterEdit.usedSlotIds)
        assertEquals(listOf(1, 4), afterEdit.reservedNumbers.single { it.pointId == sample.pointId && it.teamId == receiving }.numbers)

        append(sample, event("PULL", puller), event("PICKUP", retained))
        val before = read(sample)
        assertEquals("POINT_SUBSTITUTION_CONFLICT", response(call("POST", "${sample.journal}/batch",
            batch(before, introduce(retained, archived))), 409)["code"].asText())
        assertEquals(before, read(sample))
        val newSlot = UUID.randomUUID()
        append(sample, introduce(retained, newSlot), event("PASS", newSlot, scorer))
        val saved = point(sample)
        assertEquals(5, saved["substitutionSlots"].single()["number"].asInt())
        assertEquals(newSlot.toString(), saved["substitutionSlots"].single()["slotId"].asText())
        assertEquals(archiveMetadata, saved["archivedSubstitutionSlots"].single())
    }

    private fun verifyIdentifiedUnreferencedSlot() {
        val sample = startedMatch()
        val identified = UUID.randomUUID()
        val pullingEntries = listOf(player(puller))
        val players = listOf(temporary(identified, 1), player(receiver), player(scorer))
        select(sample, players, pullingEntries)
        val pull = event("PULL", puller)
        val pickup = event("PICKUP", receiver)
        val goal = event("GOAL", receiver, scorer)
        append(sample, pull, pickup, goal)
        val assigned = response(call("PATCH", "${sample.pointPath}/slots/$identified", mapOf(
            "participantId" to reserve, "expectedLineupRevision" to 1, "expectedClosingEventId" to goal["eventId"],
        )), 200)
        assertEquals(reserve.toString(), assigned["lineup"]["teams"][0]["entries"][0]["resolvedParticipantId"].asText())
        for (event in listOf(goal, pickup, pull)) undo(sample, event)
        val before = point(sample)
        assertEquals("NEXT", before["status"].asText())
        assertTrue(identified in requireNotNull(reservations.read(sample.id)).protectedSlotIds)
        assertEquals("POINT_LINEUP_CONFLICT", response(editRequest(sample,
            listOf(temporary(UUID.randomUUID(), 1), player(receiver), player(scorer)), pullingEntries, 2), 409)["code"].asText())
        assertEquals(before, point(sample))
        val reordered = edit(sample, listOf(player(receiver), temporary(identified, 1), player(scorer)), pullingEntries, 2)
        assertEquals(reserve.toString(), reordered["lineup"]["teams"][0]["entries"][1]["resolvedParticipantId"].asText())
        assertEquals(reordered, point(sample))
    }

    private data class Sample(val id: UUID, val path: String, val journal: String, val pointId: UUID) {
        val pointPath: String = "$path/point-lineups/$pointId"
    }

    private fun startedMatch(): Sample {
        val created = response(call("POST", "/api/v1/matches", mapOf(
            "teamIds" to listOf(receiving, pulling), "playersPerTeam" to 5,
        )), 201)
        val id = UUID.fromString(created["id"].asText())
        val path = "/api/v1/matches/$id"
        val eventsPath = "/api/v2/matches/$id/events"
        val discovery = send("GET", eventsPath)
        assertEquals(MatchEnginePilot.VERSION, discovery.headers().firstValue(MATCH_ENGINE_VERSION_HEADER).orElse(null))
        response(call("POST", "$path/start", mapOf("timestamp" to at.toString(), "firstPullingTeamId" to pulling)), 200)
        val pointId = UUID.fromString(response(send("GET", "$path/point-lineups"), 200)["points"].single()["pointId"].asText())
        return Sample(id, path, eventsPath, pointId)
    }

    private fun select(sample: Sample, receivingEntries: List<Map<String, Any>>, pullingEntries: List<Map<String, Any>>): JsonNode =
        response(call("PUT", sample.pointPath, selection(sample, receivingEntries, pullingEntries)), 200)

    private fun edit(sample: Sample, receivingEntries: List<Map<String, Any>>, pullingEntries: List<Map<String, Any>>, revision: Long): JsonNode =
        response(editRequest(sample, receivingEntries, pullingEntries, revision), 200)

    private fun editRequest(sample: Sample, receivingEntries: List<Map<String, Any>>, pullingEntries: List<Map<String, Any>>, revision: Long) =
        call("PUT", sample.pointPath, selection(sample, receivingEntries, pullingEntries) + ("expectedLineupRevision" to revision))

    private fun selection(sample: Sample, receivingEntries: List<Map<String, Any>>, pullingEntries: List<Map<String, Any>>) =
        mapOf("expectedLogRevision" to read(sample)["logRevision"].asLong(),
            "teams" to listOf(mapOf("teamId" to receiving, "entries" to receivingEntries),
                mapOf("teamId" to pulling, "entries" to pullingEntries)))

    private fun point(sample: Sample): JsonNode =
        response(send("GET", "${sample.path}/point-lineups"), 200)["points"].single { it["pointId"].asText() == sample.pointId.toString() }

    private fun read(sample: Sample): JsonNode = response(send("GET", sample.journal), 200)

    private fun append(sample: Sample, vararg events: Map<String, Any>) =
        response(call("POST", "${sample.journal}/batch", batch(read(sample), *events)), 201)

    private fun undo(sample: Sample, event: Map<String, Any>) {
        val applied = response(call("POST", "${sample.journal}/undo", mapOf("commandId" to UUID.randomUUID(),
            "expectedLastEventId" to event["eventId"], "expectedLogRevision" to read(sample)["logRevision"].asLong())), 200)
        assertEquals("APPLIED", applied["outcome"].asText())
    }

    private fun introduce(outgoing: UUID, incoming: UUID) =
        event("PLAYER_SUBSTITUTION", outgoing, incoming) + ("createIncomingReserve" to true)

    private fun timeout(type: String) = mapOf("type" to type, "eventId" to UUID.randomUUID(),
        "teamId" to pulling, "occurredAt" to at.toString())

    private fun player(id: UUID): Map<String, Any> = mapOf("kind" to "PLAYER", "participantId" to id)
    private fun temporary(id: UUID, number: Int): Map<String, Any> = mapOf("kind" to "TEMPORARY", "slotId" to id, "number" to number)

    private fun call(method: String, path: String, body: Any? = null) =
        send(method, path, body, login, engineVersion = MatchEnginePilot.VERSION)

}

@ActiveProfiles("postgres-list", inheritProfiles = false)
@TestPropertySource(properties = ["spring.datasource.url=\${TEST_POSTGRES_URL}"])
@EnabledIfEnvironmentVariable(named = "TEST_POSTGRES_URL", matches = ".+")
class MatchEngineNextLineupEditPostgresTest : MatchEngineNextLineupEditHttpTest()
