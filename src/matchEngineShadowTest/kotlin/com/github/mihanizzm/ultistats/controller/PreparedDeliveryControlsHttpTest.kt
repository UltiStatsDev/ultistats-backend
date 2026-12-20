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
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestPropertySource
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
@Import(PreparedPermitHttpTest.SyntheticDelivery::class)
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
        val docs=mapper.readTree(send("GET","/v3/api-docs").body()); val schemas=docs["components"]["schemas"]
        val problem=schemas["PreparedDeliveryProblemDetail"]["properties"]
        assertTrue(listOf("code","currentStatus","currentState","attemptedEventType","logRevision","lastSequenceNumber","eventId","eventIndex","commandResult").all(problem::has))
        assertFalse(problem.has("latestPreparationId")); assertEquals(9,schemas["PreparedDeliveryAction"]["oneOf"].size())
        assertTrue(schemas["PreparedLineupConfirm"]["required"].any { it.asText()=="expectedLineupRevision" })
        val contract=Path.of("build/contracts/prepared-delivery-controls-openapi.json"); Files.createDirectories(contract.parent); Files.writeString(contract,docs.toString())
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
        fun frozen(action: Any) = mapper.createObjectNode().apply {
            put("preparationId",id);put("commandId",UUID.randomUUID().toString());put("ordinal",ordinal)
            predecessor?.let { put("predecessor",it) } ?: putNull("predecessor")
            set<JsonNode>("expected",position);put("capturedAt",at.toString());put("protocolVersion",1);put("engineVersion","0.6.0");put("pointLineupCapability",4);set<JsonNode>("action",mapper.valueToTree(action))
        }
        fun accept(command: JsonNode): JsonNode = read(send("POST","$path/commands",bytes(command)),201).also {
            assertEquals(command["commandId"],it["commandId"]); predecessor=command["commandId"].asText();ordinal++;position=it["after"]
            assertEquals(position,state()["position"])
        }
        fun apply(action: Any,status: Int=201): JsonNode = frozen(action).let { if(status==201) accept(it) else read(send("POST","$path/commands",bytes(it)),status) }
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
class PreparedDeliveryControlsPostgresTest: PreparedDeliveryControlsHttpTest()
