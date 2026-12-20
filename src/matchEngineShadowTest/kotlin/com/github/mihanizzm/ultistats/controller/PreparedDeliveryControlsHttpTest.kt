package com.github.mihanizzm.ultistats.controller

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.github.mihanizzm.ultistats.auth.model.AuthLoginResult
import com.github.mihanizzm.ultistats.auth.service.AuthService
import com.github.mihanizzm.ultistats.model.Match
import com.github.mihanizzm.ultistats.model.Player
import com.github.mihanizzm.ultistats.model.Team
import com.github.mihanizzm.ultistats.offline.PreparedCanonicalJson
import com.github.mihanizzm.ultistats.offline.key.OfflinePermitKeyService
import com.github.mihanizzm.ultistats.service.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestPropertySource
import org.springframework.test.util.ReflectionTestUtils
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "app.auth.ingress.loopback-mode=false", "app.auth.ingress.private-port=0",
    "app.auth.ingress.public-origin=http://guest.example.test", "app.auth.ingress.secure-origin=https://staff.example.test",
    "app.offline-preparation.enabled=true", "app.offline-preparation.app-manifest-id=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    "ultistats.match.engine.authoritative.enabled=true", "ultistats.point-lineups.write-enabled=true", "ultistats.point-substitutions.write-enabled=true",
    "ultistats.point-incoming-reserves.write-enabled=true", "ultistats.point-results.write-enabled=true", "ultistats.announcements.write-enabled=true",
    "ultistats.possession-change.write-enabled=true", "spring.datasource.url=jdbc:h2:mem:offline-controls-http;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
])
@ActiveProfiles("point-lineup-h2")
@Import(PreparedPermitHttpTest.FixtureClockConfiguration::class)
@DirtiesContext
open class PreparedDeliveryControlsHttpTest {
    @LocalServerPort private var publicPort = 0
    @Autowired private lateinit var context: ServletWebServerApplicationContext
    @Autowired private lateinit var mapper: ObjectMapper
    @Autowired private lateinit var keys: OfflinePermitKeyService
    @Autowired private lateinit var auth: AuthService
    @Autowired private lateinit var clock: PreparedPermitHttpTest.FixtureClock
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var matches: MatchService
    @Autowired private lateinit var teams: TeamService
    @Autowired private lateinit var players: PlayerService
    @Autowired private lateinit var memberships: TeamPlayerService
    @Autowired private lateinit var environment: ConfigurableEnvironment
    @Autowired private lateinit var possession: PossessionChangeWrites
    private val securePort get() = (context.webServer as TomcatWebServer).tomcat.service.findConnectors().single { it.localPort != publicPort }.localPort
    private val client = HttpClient.newHttpClient()
    private lateinit var owner: AuthLoginResult
    private lateinit var at: Instant
    private val profile = UUID.randomUUID()

    @Test fun `prepared manual controls preserve canonical typed receipts counters and final seal`() {
        at = clock.instant()
        auth.ownerBootstrap("controls-owner", "Controls owner", "initial-fixture-password")
        val first = auth.login("controls-owner", "initial-fixture-password", null)
        owner = auth.changePassword(auth.principal(first.credential), "initial-fixture-password", "changed-fixture-password")
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        Files.write(keyFile, pair.private.encoded)
        keys.installOrRotate(auth.installationId(), 0, UUID.randomUUID(), pair.public.encoded, at.minusSeconds(1), at.plusSeconds(172800))
        val side = List(2) { Team(UUID.randomUUID(), "Controls side $it") }.also { it.forEach(teams::create) }
        val actors = side.map { team -> List(2) { UUID.randomUUID().also { id -> players.create(Player(id,"Offline","Player")); memberships.add(team.id,id,null) } } }
        val matchId = UUID.randomUUID(); matches.create(Match(matchId, side.map(Team::id), playersPerTeam = 2))
        val path = "/api/v1/matches/$matchId"; val root = "$path/offline-preparations"
        val chain = prepare(root)
        chain.apply(mapOf("kind" to "START", "timestamp" to at.toString(), "firstPullingTeamId" to side[0].id))
        val firstPoint = chain.position["pointId"].asText()
        fun player(id: UUID) = mapOf("kind" to "PLAYER", "participantId" to id)
        fun lineup(withTemporary: Boolean, temporaryId: UUID): List<Map<String, Any>> = listOf(
            mapOf("teamId" to side[0].id, "entries" to if(withTemporary) listOf(player(actors[0][0]),mapOf("kind" to "TEMPORARY","slotId" to temporaryId,"number" to 1)) else actors[0].map(::player)),
            mapOf("teamId" to side[1].id, "entries" to actors[1].map(::player)))
        fun selection(revision: Long?, temporary: Boolean, point: String = chain.position["pointId"].asText(), temporaryId: UUID = slot) = mapper.createObjectNode().apply {
            put("kind","LINEUP_CONFIRM"); put("pointId",point)
            if(revision==null) putNull("expectedLineupRevision") else put("expectedLineupRevision",revision)
            set<JsonNode>("selection",mapper.valueToTree(lineup(temporary, temporaryId)))
        }
        val confirmed = chain.frozen(selection(null,true))
        assertEquals(400, send("POST", "${chain.path}/commands", bytes(confirmed.deepCopy().apply { (get("action") as ObjectNode).remove("expectedLineupRevision") })).statusCode())
        val malformedSlot=confirmed.deepCopy().apply { (get("action")["selection"][0]["entries"][1] as ObjectNode).put("number","1") }
        assertEquals(400,send("POST","${chain.path}/commands",bytes(malformedSlot)).statusCode())
        val unsafeSlot=confirmed.deepCopy().apply { (get("action")["selection"][0]["entries"][1] as ObjectNode).put("number",9007199254740992L) }
        assertEquals(400,send("POST","${chain.path}/commands",bytes(unsafeSlot)).statusCode())
        assertEquals("PREPARED_BASE_CONFLICT", chain.apply(selection(1,true),409)["code"].asText())
        failReceipt(confirmed) { assertEquals(500,send("POST","${chain.path}/commands",bytes(confirmed)).statusCode()); assertEquals(chain.position,chain.state()["position"]) }
        val lineupReceipt = chain.accept(confirmed)
        assertEquals(1,lineupReceipt["canonicalLinks"]["lineupRevision"].asInt())
        assertEquals(1,chain.position["lineupRevision"].asInt()); assertEquals(0,chain.position["logRevision"].asInt())
        assertEquals("PREPARED_BASE_CONFLICT",chain.apply(selection(null,true),409)["code"].asText())
        val noop = chain.apply(selection(1,true)); assertEquals(1,noop["after"]["lineupRevision"].asInt())
        val edit = chain.apply(selection(1,false)); assertEquals(2,edit["after"]["lineupRevision"].asInt())
        assertEquals(2,edit["result"]["lineup"]["revision"].asInt())
        val announcementA=UUID.randomUUID(); val announcementB=UUID.randomUUID()
        fun announceStart(id: UUID, nanos: Long) = mapOf("kind" to "ANNOUNCEMENT_START","body" to mapOf("id" to id,"startedAt" to at.plusNanos(nanos).toString()))
        fun announceEnd(id: UUID,nanos: Long) = mapOf("kind" to "ANNOUNCEMENT_END","announcementId" to id,"body" to mapOf("endedAt" to at.plusNanos(nanos).toString()))
        fun cancel(id: UUID) = mapOf("kind" to "ANNOUNCEMENT_CANCEL","announcementId" to id)
        val interval = chain.apply(announceStart(announcementA,1))
        assertEquals(announcementA.toString(),interval["canonicalLinks"]["announcementId"].asText()); assertEquals(at.plusNanos(1).toString(),interval["result"]["startedAt"].asText())
        assertEquals("PREPARED_COMMAND_CONFLICT",chain.apply(announceStart(announcementA,1),409)["code"].asText())
        fun event(kind: String, from: UUID, to: UUID? = null) = mapOf("eventId" to UUID.randomUUID(),"type" to kind,"occurredAt" to at.plusNanos(123456789).toString()) +
            if(to==null) mapOf("participantId" to from) else mapOf("fromParticipantId" to from,"toParticipantId" to to)
        val pull=event("PULL",actors[0][0]); val pickup=event("PICKUP",actors[1][0]); val pass=event("PASS",actors[1][0],actors[1][1])
        chain.apply(mapOf("kind" to "EVENT_BATCH","body" to mapOf("expectedLogRevision" to 0,"expectedLastSequenceNumber" to 0,"events" to listOf(pull,pickup,pass))))
        fun undo(id: UUID = UUID.randomUUID()) = mapOf("kind" to "UNDO","body" to mapOf("commandId" to id,"expectedLastEventId" to chain.position["activeTailId"].asText(),"expectedLogRevision" to chain.position["logRevision"].asLong()))
        val undoId=UUID.randomUUID(); val undoReceipt=chain.apply(undo(undoId))
        assertEquals(pass["eventId"].toString(),undoReceipt["canonicalLinks"]["removedEventId"].asText())
        assertEquals(pickup["eventId"].toString(),chain.position["activeTailId"].asText()); assertEquals(3,chain.position["lastSequenceNumber"].asInt())
        assertEquals(2,chain.position["logRevision"].asInt()); assertEquals("PREPARED_COMMAND_CONFLICT",chain.apply(undo(undoId),409)["code"].asText())
        val closing=event("GOAL",actors[1][0],actors[1][1])
        chain.apply(mapOf("kind" to "EVENT_BATCH","body" to mapOf("expectedLogRevision" to 2,"expectedLastSequenceNumber" to 3,"events" to listOf(closing))))
        val disappearedPoint=chain.position["pointId"].asText(); val archivedSlot=UUID.randomUUID()
        chain.apply(selection(null,true,temporaryId=archivedSlot))
        val reopened=chain.apply(undo())
        assertEquals(closing["eventId"].toString(),reopened["canonicalLinks"]["removedEventId"].asText())
        assertEquals(firstPoint,chain.position["pointId"].asText()); assertEquals(2,chain.position["lineupRevision"].asInt())
        assertEquals(4,chain.position["lastSequenceNumber"].asInt()); assertEquals(4,chain.position["logRevision"].asInt())
        val restored=chain.state()
        assertTrue(restored["slotReservations"]["usedSlotIds"].any { it.asText()==archivedSlot.toString() })
        assertFalse(restored["pointLineups"]["points"].any { it["pointId"].asText()==disappearedPoint })
        val ended=chain.apply(announceEnd(announcementA,234567890)); assertEquals(at.plusNanos(234567890).toString(),ended["canonicalLinks"]["announcementEndedAt"].asText())
        assertEquals("PREPARED_COMMAND_CONFLICT",chain.apply(announceEnd(announcementA,234567890),409)["code"].asText())
        assertEquals("ANNOUNCEMENT_NOT_OPEN",chain.apply(cancel(announcementA),409)["code"].asText())
        chain.apply(announceStart(announcementB,345678901))
        val marker=UUID.randomUUID(); val pointTime=at.plusNanos(456789012).toString()
        val quick=mapOf("kind" to "POINT_RESULT","pointId" to firstPoint,"body" to mapOf("operationId" to marker,"scoringTeamId" to side[1].id,
            "expectedLogRevision" to chain.position["logRevision"].asLong(),"expectedLastSequenceNumber" to chain.position["lastSequenceNumber"].asInt(),"occurredAt" to pointTime))
        val quickFrozen=chain.frozen(quick)
        val malformedTime=quickFrozen.deepCopy().apply { (get("action")["body"] as ObjectNode).put("occurredAt","2026-12-21T01:00:00.1234567890Z") }
        assertEquals(400,send("POST","${chain.path}/commands",bytes(malformedTime)).statusCode())
        failReceipt(quickFrozen) { assertEquals(500,send("POST","${chain.path}/commands",bytes(quickFrozen)).statusCode()); assertEquals(chain.position,chain.state()["position"]) }
        val pointReceipt=chain.accept(quickFrozen)
        assertEquals(marker.toString(),pointReceipt["result"]["marker"]["id"].asText()); assertEquals(pointTime,pointReceipt["result"]["marker"]["occurredAt"].asText())
        assertEquals(pointReceipt["result"]["nextPointId"],chain.position["pointId"]); assertEquals(5,chain.position["lastSequenceNumber"].asInt())
        assertEquals(5,chain.position["logRevision"].asInt()); assertTrue(chain.position["lineupRevision"].isNull)
        assertEquals("PREPARED_BASE_CONFLICT",chain.apply(selection(2,false,firstPoint),409)["code"].asText())
        clock.now=at.plusSeconds(1)
        val cancelled=chain.apply(cancel(announcementB)); assertEquals(announcementB.toString(),cancelled["result"]["id"].asText())
        assertEquals(clock.instant().toString(),cancelled["result"]["cancelledAt"].asText()); assertEquals("PREPARED_COMMAND_CONFLICT",chain.apply(cancel(announcementB),409)["code"].asText())
        assertEquals(5,chain.position["logRevision"].asInt()); assertEquals(5,chain.position["lastSequenceNumber"].asInt())
        val rejectedUndoId=UUID.randomUUID(); val rejected=chain.frozen(undo(rejectedUndoId)); val head=chain.position
        val rejection=read(send("POST","${chain.path}/commands",bytes(rejected)),409)
        assertEquals("POINT_RESULT_READ_ONLY",rejection["code"].asText()); assertEquals("REJECTED",rejection["commandResult"]["outcome"].asText())
        assertEquals(rejection,read(send("POST","${chain.path}/commands",bytes(rejected)),409))
        val ordinaryUndo=read(send("GET","/api/v2/matches/$matchId/events/undo/$rejectedUndoId"),200)
        assertEquals(rejection["commandResult"],ordinaryUndo)
        assertEquals(404,send("GET","${chain.path}/receipts/${rejected["commandId"].asText()}").statusCode())
        assertEquals(head,chain.state()["position"])
        assertEquals(chain.ordinal-1,jdbc.queryForObject("SELECT head_ordinal FROM offline_preparations WHERE preparation_id=?",Long::class.java,UUID.fromString(chain.id)))
        val finalChain=prepare(root,chain.id)
        finalChain.apply(mapOf("kind" to "END","timestamp" to at.plusSeconds(2).toString()))
        assertEquals("FINISHED",finalChain.position["status"].asText())
        assertEquals("PREPARED_SCOPE_MISMATCH",finalChain.apply(cancel(announcementB),409)["code"].asText())
        assertEquals("PREPARED_SCOPE_MISMATCH",finalChain.apply(mapOf("kind" to "UNDO","body" to mapOf("commandId" to UUID.randomUUID(),"expectedLastEventId" to marker,"expectedLogRevision" to 5)),409)["code"].asText())
        assertEquals(pointReceipt,read(send("POST","${chain.path}/commands",bytes(quickFrozen),engineHeader=null),200))
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM voice_commands WHERE match_id=?",Int::class.java,matchId))
        // Preaccepted ordinary standalone commands cannot become new prepared provenance.
        val other=UUID.randomUUID(); matches.create(Match(other,side.map(Team::id),playersPerTeam=2))
        val otherPath="/api/v1/matches/$other"
        assertEquals(200,send("POST","$otherPath/start",bytes(mapOf("timestamp" to at.toString(),"firstPullingTeamId" to side[0].id))).statusCode())
        val ordinaryA=UUID.randomUUID(); val ordinaryB=UUID.randomUUID()
        assertEquals(201,send("POST","$otherPath/announcements",bytes(mapOf("id" to ordinaryA,"startedAt" to at.plusNanos(1).toString()))).statusCode())
        assertEquals(200,send("POST","$otherPath/announcements/$ordinaryA/end",bytes(mapOf("endedAt" to at.plusNanos(2).toString()))).statusCode())
        assertEquals(201,send("POST","$otherPath/announcements",bytes(mapOf("id" to ordinaryB,"startedAt" to at.plusNanos(3).toString()))).statusCode())
        assertEquals(200,send("POST","$otherPath/announcements/$ordinaryB/cancel",byteArrayOf()).statusCode())
        val ordinaryPrep=prepare("$otherPath/offline-preparations")
        for(action in listOf(announceStart(ordinaryA,1),announceEnd(ordinaryA,2),cancel(ordinaryB))) assertEquals("PREPARED_COMMAND_CONFLICT",ordinaryPrep.apply(action,409)["code"].asText())
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM offline_command_receipts WHERE preparation_id=?",Int::class.java,UUID.fromString(ordinaryPrep.id)))
        verifyVoiceDelivery(side, actors)
        val docs=mapper.readTree(send("GET","/v3/api-docs").body()); val schemas=docs["components"]["schemas"]
        val problem=schemas["PreparedDeliveryProblemDetail"]["properties"]
        assertTrue(listOf("code","currentStatus","currentState","attemptedEventType","logRevision","lastSequenceNumber","eventId","eventIndex","commandResult").all(problem::has))
        assertFalse(problem.has("latestPreparationId")); assertEquals(11,schemas["PreparedDeliveryAction"]["oneOf"].size())
        assertEquals(9, schemas["PreparedReceiptV1"]["properties"]["result"]["oneOf"].size())
        assertTrue(listOf("captureId", "correctionId").all(schemas["PreparedCanonicalLinks"]["properties"]::has))
        assertTrue(schemas["PreparedLineupConfirm"]["required"].any { it.asText()=="expectedLineupRevision" })
        val contract=Path.of("build/contracts/prepared-delivery-final-openapi.json"); Files.createDirectories(contract.parent); Files.writeString(contract,docs.toString())
    }

    private fun verifyVoiceDelivery(side: List<Team>, actors: List<List<UUID>>) {
        fun newMatch(): UUID = UUID.randomUUID().also { matches.create(Match(it, side.map(Team::id), playersPerTeam=2)) }
        fun root(matchId: UUID) = "/api/v1/matches/$matchId/offline-preparations"
        fun voicePath(matchId: UUID) = "/api/v1/matches/$matchId/voice-commands"
        fun correctionPath(matchId: UUID, mentionId: UUID) = "/api/v2/matches/$matchId/voice-mentions/$mentionId/correction"
        fun unknown(matchId: UUID, teamId: UUID) = requireNotNull(jdbc.queryForObject(
            "SELECT participant_id FROM match_participants WHERE match_id=? AND team_id=? AND kind='UNKNOWN' AND unknown_slot=1",
            UUID::class.java, matchId, teamId))
        fun event(type: String, from: UUID, time: Instant, to: UUID? = null) = mapOf("eventId" to UUID.randomUUID(), "type" to type,
            "occurredAt" to time.toString()) + if (to == null) mapOf("participantId" to from) else mapOf("fromParticipantId" to from, "toParticipantId" to to)
        fun batch(position: JsonNode, vararg entries: Map<String, Any>) = mapOf("kind" to "EVENT_BATCH", "body" to mapOf(
            "expectedLogRevision" to position["logRevision"].asLong(), "expectedLastSequenceNumber" to position["lastSequenceNumber"].asInt(), "events" to entries))
        fun envelope(capture: UUID, action: Any, time: Instant, mentions: List<Any> = emptyList()): ObjectNode = mapper.createObjectNode().apply {
            put("captureId", capture.toString()); put("transcript", "Фраза «12» 🥏"); put("utteranceStartedAt", time.toString())
            set<JsonNode>("action", mapper.valueToTree(action)); set<JsonNode>("mentions", mapper.valueToTree(mentions))
        }
        fun mention(id: UUID, event: Map<String,Any>, role: String, candidate: UUID) = mapOf("mentionId" to id, "rawText" to "двенадцать",
            "resolution" to "AMBIGUOUS", "eventId" to event.getValue("eventId"), "role" to role, "candidateParticipantIds" to listOf(candidate))
        fun correction(id: UUID, target: UUID, position: JsonNode, capture: UUID? = null, time: Instant = at): ObjectNode = mapper.createObjectNode().apply {
            put("correctionId", id.toString()); put("targetParticipantId", target.toString()); put("expectedLogRevision", position["logRevision"].asLong())
            set<JsonNode>("expectedLineupRevision", position["lineupRevision"])
            if(capture!=null) set<JsonNode>("voiceCapture", mapper.valueToTree(mapOf("captureId" to capture, "transcript" to "Уточнение игрока", "utteranceStartedAt" to time.toString())))
        }
        fun voice(wire: String) = mapOf("kind" to "VOICE", "wire" to wire)
        fun resolve(id: UUID, wire: String) = mapOf("kind" to "VOICE_CORRECTION", "mentionId" to id, "wire" to wire)
        fun undo(position: JsonNode, id: UUID = UUID.randomUUID()) = mapOf("kind" to "UNDO", "body" to mapOf("commandId" to id,
            "expectedLogRevision" to position["logRevision"].asLong(), "expectedLastEventId" to position["activeTailId"].asText()))
        fun point(position: JsonNode, id: UUID) = mapOf("operationId" to id, "scoringTeamId" to side[1].id,
            "expectedLogRevision" to position["logRevision"].asLong(), "expectedLastSequenceNumber" to position["lastSequenceNumber"].asInt())
        fun count(matchId: UUID, table: String) = jdbc.queryForObject("SELECT COUNT(*) FROM $table WHERE match_id=?", Int::class.java, matchId)
        val matchId = newMatch(); val chain = prepare(root(matchId)); val baseTime = at.plusSeconds(10); clock.now=baseTime.plusSeconds(5)
        val kinds = linkedSetOf<String>()
        fun accept(action: Any, capturedAt: Instant = baseTime): JsonNode = chain.apply(action, capturedAt = capturedAt).also { kinds += it["actionKind"].asText() }
        fun spoken(action: Any, time: Instant, capture: UUID = UUID.randomUUID()): JsonNode = accept(voice(mapper.writeValueAsString(envelope(capture, action, time))), time).also {
            assertEquals(capture.toString(), it["canonicalLinks"]["captureId"].asText())
        }
        accept(mapOf("kind" to "START", "timestamp" to baseTime.toString(), "firstPullingTeamId" to side[0].id))
        val selection = mapper.createObjectNode().put("kind", "LINEUP_CONFIRM").put("pointId", chain.position["pointId"].asText()).putNull("expectedLineupRevision")
        selection.set<JsonNode>("selection", mapper.valueToTree(side.mapIndexed { i, t -> mapOf("teamId" to t.id, "entries" to actors[i].map { mapOf("kind" to "PLAYER", "participantId" to it) }) }))
        accept(selection)
        val point1 = chain.position["pointId"].asText()
        fun begin(id: UUID, time: Instant) = mapOf("kind" to "ANNOUNCEMENT_START", "body" to mapOf("id" to id, "startedAt" to time.toString()))
        fun close(id: UUID, time: Instant) = mapOf("kind" to "ANNOUNCEMENT_END", "announcementId" to id, "body" to mapOf("endedAt" to time.toString()))
        fun cancel(id: UUID) = mapOf("kind" to "ANNOUNCEMENT_CANCEL", "announcementId" to id)
        val manualInterval = UUID.randomUUID(); val manualCancel = UUID.randomUUID()
        accept(begin(manualInterval, baseTime.plusNanos(1))); accept(close(manualInterval, baseTime.plusNanos(2)))
        accept(begin(manualCancel, baseTime.plusNanos(3))); accept(cancel(manualCancel))
        val spokenInterval = UUID.randomUUID(); val spokenCancel=UUID.randomUUID()
        val spokenStart = spoken(begin(spokenInterval,baseTime.plusNanos(4)),baseTime.plusNanos(4))
        assertEquals(baseTime.plusNanos(4).toString(),spokenStart["canonicalLinks"]["startTimestamp"].asText())
        val pull=event("PULL",actors[0][0],baseTime.plusNanos(5)); val pickup=event("PICKUP",actors[1][0],baseTime.plusNanos(6))
        accept(batch(chain.position,pull,pickup))
        val u=unknown(matchId,side[1].id); val anchorTime=baseTime.plusNanos(123456789); val pass=event("PASS",actors[1][0],anchorTime,u)
        val captureId=UUID.randomUUID(); val mentionId=UUID.randomUUID()
        val voiceBody=envelope(captureId,batch(chain.position,pass),anchorTime,listOf(mention(mentionId,pass,"TO",actors[1][1])))
        val rawVoice=" " + mapper.writeValueAsString(voiceBody) + "\n"
        val frozen=chain.frozen(voice(rawVoice),anchorTime)
        for (invalid in listOf(rawVoice+"{}", rawVoice.replaceFirst("{", "{\"captureId\":\"$captureId\","),
            rawVoice.replace("\"expectedLogRevision\" : 1", "\"expectedLogRevision\" : 9007199254740992"),
            rawVoice.replace("\"expectedLogRevision\" : 1", "\"expectedLogRevision\" : \"1\""),
            rawVoice.replace("Фраза «12» 🥏", "\\uD800"), rawVoice.replace("123456789Z", "1234567890Z"))) {
            assertFalse(invalid==rawVoice)
            assertEquals(400, send("POST","${chain.path}/commands",bytes(chain.frozen(voice(invalid),anchorTime))).statusCode())
        }
        assertEquals(409,send("POST","${chain.path}/commands",bytes(chain.frozen(voice(rawVoice),anchorTime.plusNanos(1)))).statusCode())
        failReceipt(frozen) { assertEquals(500,send("POST","${chain.path}/commands",bytes(frozen)).statusCode()); assertEquals(1,count(matchId,"voice_commands")); assertEquals(chain.position,chain.state()["position"]) }
        val accepted=chain.accept(frozen).also { kinds += it["actionKind"].asText() }
        assertEquals(captureId.toString(),accepted["result"]["captureId"].asText());assertEquals("EVENT_BATCH",accepted["result"]["actionKind"].asText())
        assertFalse(accepted["commandId"].asText()==captureId.toString())
        assertEquals(pass["eventId"].toString(),accepted["canonicalLinks"]["eventIds"].single().asText())
        val inner=read(send("GET","${voicePath(matchId)}/$captureId"),200)
        assertEquals(accepted["result"],inner["receipt"]); assertEquals(preparedRequestSha256(rawVoice.toByteArray(Charsets.UTF_8)),inner["requestSha256"].asText())
        assertEquals(accepted,read(send("POST","${chain.path}/commands",bytes(frozen)),200))
        assertEquals("PREPARED_COMMAND_CONFLICT",chain.apply(voice(rawVoice),409,capturedAt=anchorTime)["code"].asText())
        assertEquals("PREPARED_COMMAND_CONFLICT",read(send("POST","${chain.path}/commands",byteArrayOf(32)+bytes(frozen)),409)["code"].asText())
        val changedInner=frozen.deepCopy().apply { (get("action") as ObjectNode).put("wire",rawVoice+" ") }
        assertEquals("PREPARED_COMMAND_CONFLICT",read(send("POST","${chain.path}/commands",bytes(changedInner)),409)["code"].asText())
        val dependent=event("PASS",u,baseTime.plusNanos(200000000),actors[1][0]);accept(batch(chain.position,dependent))
        val correctionId=UUID.randomUUID();val correctionCapture=UUID.randomUUID();val correctionTime=baseTime.plusNanos(250000000)
        val correctionBody=correction(correctionId,actors[1][1],chain.position,correctionCapture,correctionTime)
        val rawCorrection=mapper.writeValueAsString(correctionBody)+"\n"
        val correctionFrozen=chain.frozen(resolve(mentionId,rawCorrection),correctionTime)
        failReceipt(correctionFrozen) { assertEquals(500,send("POST","${chain.path}/commands",bytes(correctionFrozen)).statusCode()); assertEquals(0,count(matchId,"voice_mention_corrections")); assertEquals(2,count(matchId,"voice_commands"));assertEquals(chain.position,chain.state()["position"]) }
        val corrected=chain.accept(correctionFrozen).also { kinds += it["actionKind"].asText() }
        val correctionResult=corrected["result"]; assertEquals(correctionId.toString(),corrected["canonicalLinks"]["correctionId"].asText())
        assertEquals(correctionCapture.toString(),corrected["canonicalLinks"]["captureId"].asText());assertEquals(point1,corrected["canonicalLinks"]["pointId"].asText())
        assertEquals(1,corrected["canonicalLinks"]["lineupRevision"].asInt())
        assertEquals(listOf(pass,dependent).map { it["eventId"].toString() },corrected["canonicalLinks"]["eventIds"].map { it.asText() })
        val correctionVoiceReceipt=read(send("GET","${voicePath(matchId)}/$correctionCapture"),200)
        assertEquals(correctionResult,correctionVoiceReceipt["receipt"]["result"])
        assertEquals(preparedRequestSha256(rawCorrection.toByteArray(Charsets.UTF_8)),correctionVoiceReceipt["requestSha256"].asText())
        assertEquals(correctionResult,read(send("PUT",correctionPath(matchId,mentionId),rawCorrection.toByteArray()),200))
        assertEquals("PREPARED_COMMAND_CONFLICT",chain.apply(resolve(mentionId,rawCorrection),409,capturedAt=correctionTime)["code"].asText())
        assertEquals(accepted["result"],read(send("GET","${voicePath(matchId)}/$captureId"),200)["receipt"])
        assertEquals("RESOLVED",chain.state()["voiceReferences"]["mentions"].single()["currentStatus"].asText())
        accept(undo(chain.position))
        val undone=spoken(undo(chain.position),baseTime.plusNanos(300000000)); assertEquals(pass["eventId"].toString(),undone["canonicalLinks"]["removedEventId"].asText())
        assertEquals("VOID",chain.state()["voiceReferences"]["mentions"].single()["currentStatus"].asText())
        // A manual B2 correction of an earlier completed point uses that point's lineup revision, not the current NEXT point.
        val historicPass=event("PASS",actors[1][0],baseTime.plusNanos(310000000),u);val historicMention=UUID.randomUUID()
        val historicVoice=envelope(UUID.randomUUID(),batch(chain.position,historicPass),baseTime.plusNanos(310000000),
            listOf(mention(historicMention,historicPass,"TO",actors[1][1])))
        accept(voice(mapper.writeValueAsString(historicVoice)),baseTime.plusNanos(310000000))
        val historicGoal=event("GOAL",u,baseTime.plusNanos(320000000),actors[1][0]);accept(batch(chain.position,historicGoal))
        assertTrue(chain.position["lineupRevision"].isNull)
        val manualCorrection=correction(UUID.randomUUID(),actors[1][1],chain.position)
        assertEquals(409,send("POST","${chain.path}/commands",bytes(chain.frozen(resolve(historicMention,mapper.writeValueAsString(manualCorrection))))).statusCode())
        manualCorrection.put("expectedLineupRevision",1)
        val voiceCount=count(matchId,"voice_commands")
        val historical=accept(resolve(historicMention,mapper.writeValueAsString(manualCorrection)))
        assertEquals(point1,historical["canonicalLinks"]["pointId"].asText());assertEquals(1,historical["canonicalLinks"]["lineupRevision"].asInt())
        assertEquals(listOf(historicPass,historicGoal).map { it["eventId"].toString() },historical["canonicalLinks"]["eventIds"].map { it.asText() })
        assertFalse(historical["canonicalLinks"].has("captureId"));assertTrue(historical["result"]["voiceCaptureId"].isNull)
        assertEquals(voiceCount,count(matchId,"voice_commands"))
        val endInterval=spoken(close(spokenInterval,baseTime.plusNanos(350000000)),baseTime.plusNanos(350000000))
        assertEquals(baseTime.plusNanos(350000000).toString(),endInterval["canonicalLinks"]["announcementEndedAt"].asText())
        spoken(begin(spokenCancel,baseTime.plusNanos(360000000)),baseTime.plusNanos(360000000))
        val spokenCancelled=spoken(cancel(spokenCancel),baseTime.plusNanos(370000000))
        assertEquals(clock.instant().toString(),spokenCancelled["result"]["result"]["cancelledAt"].asText())
        val manualMarker=UUID.randomUUID(); accept(mapOf("kind" to "POINT_RESULT","pointId" to chain.position["pointId"].asText(),
            "body" to (point(chain.position,manualMarker)+("occurredAt" to baseTime.plusNanos(400000000).toString()))))
        val spokenMarker=UUID.randomUUID();val pointTime=baseTime.plusNanos(456789012);val quickCapture=UUID.randomUUID()
        val quick=envelope(quickCapture,mapOf("kind" to "POINT_RESULT","pointId" to chain.position["pointId"].asText(),"body" to point(chain.position,spokenMarker)),pointTime)
        quick.set<JsonNode>("confirmation",mapper.valueToTree(mapOf("captureId" to UUID.randomUUID(),"text" to "Подтверждаю","startedAt" to pointTime.plusNanos(9).toString())))
        val quickReceipt=accept(voice(mapper.writeValueAsString(quick)),pointTime)
        assertEquals(spokenMarker.toString(),quickReceipt["canonicalLinks"]["eventIds"].single().asText());assertEquals(pointTime.toString(),quickReceipt["result"]["result"]["marker"]["occurredAt"].asText())
        assertEquals(quickReceipt["result"]["result"]["nextPointId"],quickReceipt["canonicalLinks"]["nextPointId"])
        val quickProvenance=read(send("GET","${voicePath(matchId)}/$quickCapture"),200)
        assertEquals(pointTime.toString(),quickProvenance["utteranceStartedAt"].asText())
        assertEquals(pointTime.plusNanos(9).toString(),quickProvenance["confirmation"]["startedAt"].asText())

        // Ordinary accepted voice and correction cannot be adopted by a new prepared chain.
        val ordinary=newMatch();val ordinaryPath="/api/v1/matches/$ordinary"
        assertEquals(200,send("POST","$ordinaryPath/start",bytes(mapOf("timestamp" to baseTime.toString(),"firstPullingTeamId" to side[0].id))).statusCode())
        val ordinaryPosition=mapper.createObjectNode().put("logRevision",0).put("lastSequenceNumber",0).putNull("lineupRevision")
        val oldMention=UUID.randomUUID();val oldCapture=UUID.randomUUID();val oldPull=event("PULL",unknown(ordinary,side[0].id),baseTime)
        val oldVoice=envelope(oldCapture,batch(ordinaryPosition,oldPull),baseTime,listOf(mention(oldMention,oldPull,"PARTICIPANT",actors[0][0])))
        val oldWire=mapper.writeValueAsString(oldVoice); read(send("POST",voicePath(ordinary),oldWire.toByteArray()),201)
        ordinaryPosition.put("logRevision",1);ordinaryPosition.put("lastSequenceNumber",1)
        val oldCorrection=mapper.writeValueAsString(correction(UUID.randomUUID(),actors[0][0],ordinaryPosition))
        read(send("PUT",correctionPath(ordinary,oldMention),oldCorrection.toByteArray()),200)
        val rejectedChain=prepare(root(ordinary))
        assertEquals("PREPARED_COMMAND_CONFLICT",rejectedChain.apply(voice(oldWire),409,capturedAt=baseTime)["code"].asText())
        assertEquals("PREPARED_COMMAND_CONFLICT",rejectedChain.apply(resolve(oldMention,oldCorrection),409)["code"].asText())
        val marker=UUID.randomUUID(); rejectedChain.apply(mapOf("kind" to "POINT_RESULT", "pointId" to rejectedChain.position["pointId"].asText(),
            "body" to (point(rejectedChain.position,marker)+("occurredAt" to baseTime.plusSeconds(1).toString()))))
        val rejectedId=UUID.randomUUID();val rejectedCapture=UUID.randomUUID();val rejectedAt=baseTime.plusSeconds(2)
        val rejectedWire=mapper.writeValueAsString(envelope(rejectedCapture,undo(rejectedChain.position,rejectedId),rejectedAt))
        val rejectedFrozen=rejectedChain.frozen(voice(rejectedWire),rejectedAt);val rejectedHead=rejectedChain.position
        val rejected=read(send("POST","${rejectedChain.path}/commands",bytes(rejectedFrozen)),409)
        assertEquals("POINT_RESULT_READ_ONLY",rejected["code"].asText());assertEquals("REJECTED",rejected["commandResult"]["outcome"].asText())
        assertEquals(rejected,read(send("POST","${rejectedChain.path}/commands",bytes(rejectedFrozen)),409))
        assertEquals(rejected["commandResult"],read(send("GET","/api/v2/matches/$ordinary/events/undo/$rejectedId"),200))
        assertEquals(404,send("GET","${voicePath(ordinary)}/$rejectedCapture").statusCode())
        assertEquals(404,send("GET","${rejectedChain.path}/receipts/${rejectedFrozen["commandId"].asText()}").statusCode())
        assertEquals(rejectedHead,rejectedChain.state()["position"])

        val end=chain.frozen(mapOf("kind" to "END","timestamp" to baseTime.plusSeconds(3).toString()),baseTime.plusSeconds(3))
        // Actual provider follows ordinary domain flags for fresh delivery and issuance, never historical receipt readback.
        val disabledMatch=newMatch()
        ReflectionTestUtils.setField(possession,"enabled",false)
        try {
            val request=mapOf("requestId" to UUID.randomUUID(),"engineVersion" to "0.6.0","protocolVersion" to 1,
                "browserProfileId" to profile,"appManifestId" to "a".repeat(64),"pointLineupCapability" to 4)
            assertEquals("PREPARED_DELIVERY_UNAVAILABLE",read(send("POST",root(disabledMatch),bytes(request)),503)["code"].asText())
            assertEquals("PREPARED_SCOPE_MISMATCH",read(send("POST","${chain.path}/commands",bytes(end)),409)["code"].asText())
            assertEquals(accepted,read(send("POST","${chain.path}/commands",bytes(frozen),engineHeader=null),200))
        } finally { ReflectionTestUtils.setField(possession,"enabled",true) }
        clock.now=at.plusSeconds(90000);Files.deleteIfExists(keyFile)
        environment.propertySources.addFirst(MapPropertySource("synthetic-issuer-disabled",mapOf("app.offline-preparation.enabled" to "false")))
        owner=auth.login("controls-owner","changed-fixture-password",null)
        assertEquals("PREPARED_SCOPE_MISMATCH",read(send("POST","${chain.path}/commands",bytes(end)),409)["code"].asText())
        chain.resume(); val finished=chain.accept(end).also { kinds += it["actionKind"].asText() }
        assertEquals(PreparedActionKind.entries.map { it.name }.toSet(),kinds)
        assertEquals("FINISHED",finished["after"]["status"].asText())
        assertEquals(accepted,read(send("POST","${chain.path}/commands",bytes(frozen),engineHeader=null),200))
        assertEquals("PREPARED_SCOPE_MISMATCH",chain.apply(voice(rawVoice),409,capturedAt=anchorTime)["code"].asText())
    }

    private val slot=UUID.randomUUID()
    private fun failReceipt(command: JsonNode, block: () -> Unit) {
        jdbc.execute("ALTER TABLE offline_command_receipts ADD CONSTRAINT force_control_rollback CHECK(command_id <> '${command["commandId"].asText()}')")
        try { block() } finally { jdbc.execute("ALTER TABLE offline_command_receipts DROP CONSTRAINT force_control_rollback") }
    }
    private fun prepare(root: String, prior: String?=null): Chain {
        val request=mapOf("requestId" to UUID.randomUUID(),"engineVersion" to "0.6.0","protocolVersion" to 1,"browserProfileId" to profile,
            "appManifestId" to "a".repeat(64),"pointLineupCapability" to 4) + if(prior==null) emptyMap() else mapOf("acknowledgedPreviousPreparationId" to prior)
        val result=read(send("POST",root,bytes(request)),201)
        return Chain(root,result["grant"]["preparationId"].asText(),PreparedCanonicalJson.parse(Base64.getUrlDecoder().decode(result["snapshotBytes"].asText()))["position"])
    }
    private inner class Chain(root: String,val id: String,var position: JsonNode) {
        val path="$root/$id"; var ordinal=1L; private var predecessor: String?=null
        fun frozen(action: Any, capturedAt: Instant = at) = mapper.createObjectNode().apply {
            put("preparationId",id);put("commandId",UUID.randomUUID().toString());put("ordinal",ordinal)
            predecessor?.let { put("predecessor",it) } ?: putNull("predecessor")
            set<JsonNode>("expected",position);put("capturedAt",capturedAt.toString());put("protocolVersion",1);put("engineVersion","0.6.0");put("pointLineupCapability",4);set<JsonNode>("action",mapper.valueToTree(action))
        }
        fun accept(command: JsonNode): JsonNode = read(send("POST","$path/commands",bytes(command)),201).also {
            assertEquals(command["commandId"],it["commandId"]); predecessor=command["commandId"].asText();ordinal++;position=it["after"]
            assertEquals(position,state()["position"])
        }
        fun apply(action: Any,status: Int=201,capturedAt: Instant=at): JsonNode = frozen(action,capturedAt).let { if(status==201) accept(it) else read(send("POST","$path/commands",bytes(it)),status) }
        fun resume() {
            val head=mapper.createObjectNode().put("ordinal",ordinal-1).put("stateFingerprint",position["stateFingerprint"].asText())
            predecessor?.let { head.put("commandId",it) } ?: head.putNull("commandId")
            read(send("POST","$path/resume",bytes(mapOf("requestId" to UUID.randomUUID(),"preparationId" to id,"browserProfileId" to profile,"expectedHead" to head))),200)
        }
        fun state()=read(send("GET","$path/state"),200)
    }
    private fun bytes(value: Any)=mapper.writeValueAsBytes(value)
    private fun read(reply: HttpResponse<String>,status: Int): JsonNode { assertEquals(status,reply.statusCode(),reply.body()); assertEquals("no-store",reply.headers().firstValue("Cache-Control").orElse(null)); return mapper.readTree(reply.body()) }
    private fun send(method: String,path: String,body: ByteArray?=null,engineHeader: String?="0.6.0"): HttpResponse<String> {
        val request=HttpRequest.newBuilder(URI("http://127.0.0.1:$securePort$path")).header("X-UltiStats-Point-Lineups","4").header("Origin","https://staff.example.test").header("Content-Type","application/json")
        engineHeader?.let { request.header("X-UltiStats-Match-Engine-Version",it) }
        val identity=owner.context;val cookie="__Host-ULTISTATS_SESSION=${owner.credential}"
        request.header("X-UltiStats-Installation-Id",identity.installationId.toString()).header("X-UltiStats-Account-Id",identity.account!!.id.toString()).header("X-UltiStats-Session-Id",identity.sessionId.toString())
        if(method!="GET") {
            val token=client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$securePort/api/v1/auth/csrf")).header("Cookie",cookie).GET().build(),HttpResponse.BodyHandlers.ofString())
            request.header("X-CSRF-TOKEN",mapper.readTree(token.body())["token"].asText()).header("Cookie","$cookie; ${token.headers().firstValue("Set-Cookie").orElseThrow().substringBefore(';')}")
        } else request.header("Cookie",cookie)
        return client.send(request.method(method,if(body==null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(body)).build(),HttpResponse.BodyHandlers.ofString())
    }
    @AfterEach fun cleanup(){Files.deleteIfExists(keyFile)}
    companion object {
        private val keyFile=Files.createTempDirectory("prepared-controls-http").resolve("synthetic.pkcs8")
        @JvmStatic @DynamicPropertySource fun keys(registry: DynamicPropertyRegistry){registry.add("app.offline-permit.key-file"){keyFile.toString()}}
    }
}
@ActiveProfiles("postgres-list",inheritProfiles=false)
@TestPropertySource(properties=["spring.datasource.url=\${TEST_POSTGRES_URL}","spring.datasource.driver-class-name=org.postgresql.Driver"])
@EnabledIfEnvironmentVariable(named="TEST_POSTGRES_URL",matches=".+")
class PreparedDeliveryControlsPostgresTest: PreparedDeliveryControlsHttpTest() {
    @Autowired private lateinit var actualJdbc: JdbcTemplate
    @BeforeEach fun verifyMigration() {
        assertEquals("PostgreSQL", actualJdbc.dataSource!!.connection.use { it.metaData.databaseProductName })
        assertEquals("39", actualJdbc.queryForObject("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank DESC LIMIT 1", String::class.java))
    }
}
