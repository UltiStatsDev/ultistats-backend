package com.github.mihanizzm.ultistats.controller

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.mihanizzm.ultistats.auth.model.AuthLoginResult
import com.github.mihanizzm.ultistats.auth.model.AuthRole
import com.github.mihanizzm.ultistats.auth.model.CreateAccountRequest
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
import kotlin.test.assertTrue

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "app.auth.ingress.loopback-mode=false", "app.auth.ingress.private-port=0",
    "app.auth.ingress.public-origin=http://guest.example.test", "app.auth.ingress.secure-origin=https://staff.example.test",
    "app.offline-preparation.enabled=true", "app.offline-preparation.app-manifest-id=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    "ultistats.match.engine.authoritative.enabled=true", "ultistats.point-lineups.write-enabled=true",
    "ultistats.point-substitutions.write-enabled=true", "ultistats.point-incoming-reserves.write-enabled=true",
    "ultistats.point-results.write-enabled=true", "ultistats.announcements.write-enabled=true", "ultistats.possession-change.write-enabled=true",
    "spring.datasource.url=jdbc:h2:mem:offline-delivery-http;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
])
@ActiveProfiles("point-lineup-h2")
@Import(PreparedPermitHttpTest.FixtureClockConfiguration::class)
@DirtiesContext
open class PreparedDeliveryHttpTest {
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
    @Autowired private lateinit var pilot: MatchEnginePilot
    private val securePort get() = (context.webServer as TomcatWebServer).tomcat.service.findConnectors().single { it.localPort != publicPort }.localPort
    private val client = HttpClient.newHttpClient()

    @Test fun `frozen FIFO lifecycle batch and resume are atomic and owner private`() {
        val matchId = UUID.randomUUID(); val profileId = UUID.randomUUID()
        val side = List(2) { Team(UUID.randomUUID(), "Delivery side $it") }.also { it.forEach(teams::create) }
        val actors = side.map { team -> List(2) { UUID.randomUUID().also { id -> players.create(Player(id,"Offline","Player")); memberships.add(team.id,id,null) } } }
        matches.create(Match(matchId, side.map(Team::id), playersPerTeam = 2))
        val root = "/api/v1/matches/$matchId/offline-preparations"
        auth.ownerBootstrap("delivery-owner", "Delivery owner", "initial-fixture-password")
        val first = auth.login("delivery-owner", "initial-fixture-password", null)
        val password = "changed-fixture-password"
        val owner = auth.changePassword(auth.principal(first.credential), "initial-fixture-password", password)
        val account = auth.createAccount(auth.principal(owner.credential), CreateAccountRequest("delivery-other", "Delivery other", AuthRole.ORGANIZER))
        val temporary = auth.login("delivery-other", account.temporaryPassword, null)
        val other = auth.changePassword(auth.principal(temporary.credential), account.temporaryPassword, "changed-other-password")
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        Files.write(keyFile, pair.private.encoded)
        val now = clock.instant()
        keys.installOrRotate(auth.installationId(), 0, UUID.randomUUID(), pair.public.encoded, now.minusSeconds(1), now.plusSeconds(172800))
        fun prepare(session: AuthLoginResult, prior: String? = null, route: String = root): JsonNode {
            val body = mapOf("requestId" to UUID.randomUUID(), "engineVersion" to "0.6.1", "protocolVersion" to 1,
                "browserProfileId" to profileId, "appManifestId" to "a".repeat(64), "pointLineupCapability" to 4) +
                if (prior == null) emptyMap() else mapOf("acknowledgedPreviousPreparationId" to prior)
            return read(send("POST", route, session, bytes(body)),201)
        }
        val grant = prepare(owner); val id = grant["grant"]["preparationId"].asText(); val path = "$root/$id"
        val initial = PreparedCanonicalJson.parse(Base64.getUrlDecoder().decode(grant["snapshotBytes"].asText()))["position"]
        fun body(expected: JsonNode, ordinal: Int, predecessor: String?, action: Map<String,Any>, prep: String = id, command: UUID = UUID.randomUUID()) =
            mapper.createObjectNode().apply {
                put("preparationId", prep); put("commandId", command.toString()); put("ordinal", ordinal)
                if (predecessor == null) putNull("predecessor") else put("predecessor", predecessor)
                set<JsonNode>("expected", expected); put("capturedAt", now.toString()); put("protocolVersion", 1)
                put("engineVersion", "0.6.1"); put("pointLineupCapability",4); set<JsonNode>("action", mapper.valueToTree(action))
            }
        fun submit(command: JsonNode, session: AuthLoginResult, status: Int = 201, prep: String = id) =
            read(send("POST", "$root/$prep/commands", session, bytes(command)), status)
        fun state(session: AuthLoginResult) = read(send("GET", "$path/state", session),200)
        val start = body(initial, 1, null, mapOf("kind" to "START", "timestamp" to now.toString(), "firstPullingTeamId" to side[0].id))
        val startId = start["commandId"].asText(); val frozen = bytes(start)
        assertEquals(403, send("POST", "$path/commands", owner, frozen, port=publicPort).statusCode())
        assertEquals(401, send("POST", "$path/commands", null, frozen).statusCode())
        assertEquals(403, send("POST", "$path/commands", owner, frozen, csrf=false).statusCode())
        assertEquals(400, send("POST", "$path/commands", owner, bytes(start.deepCopy().put("extra",true))).statusCode())
        assertEquals(400, send("POST", "$path/commands", owner, bytes(start.deepCopy().put("ordinal",9007199254740992L))).statusCode())
        assertEquals("PREPARED_PREDECESSOR_CONFLICT", submit(start.deepCopy().put("ordinal",2), owner,409)["code"].asText())
        jdbc.execute("ALTER TABLE offline_command_receipts ADD CONSTRAINT force_delivery_rollback CHECK(command_id <> '$startId')")
        try {
            assertEquals(500, send("POST", "$path/commands", owner, frozen).statusCode())
            assertEquals(initial, state(owner)["position"])
            assertEquals(404, send("GET", "$path/receipts/$startId", owner).statusCode())
        } finally { jdbc.execute("ALTER TABLE offline_command_receipts DROP CONSTRAINT force_delivery_rollback") }
        val accepted = submit(start,owner)
        assertEquals("IN_PROGRESS", accepted["after"]["status"].asText())
        assertEquals(initial["logRevision"], accepted["after"]["logRevision"])
        assertEquals(accepted["after"]["pointId"], accepted["canonicalLinks"]["pointId"])
        assertEquals(preparedRequestSha256(frozen), accepted["requestFingerprint"].asText())
        assertEquals(accepted, read(send("GET", "$path/receipts/$startId", owner),200))
        assertEquals(403, send("GET", "$path/receipts/$startId", other).statusCode())
        assertEquals(403, send("GET", "$path/state", other).statusCode())
        assertEquals("PREPARED_COMMAND_CONFLICT", read(send("POST", "$path/commands", owner, byteArrayOf(32)+frozen),409)["code"].asText())
        ReflectionTestUtils.setField(pilot,"authoritative",false)
        try { assertEquals(accepted, read(send("POST", "$path/commands", owner, frozen, engineHeader=null),200)) }
        finally { ReflectionTestUtils.setField(pilot,"authoritative",true) }
        val changedKind = start.deepCopy().apply { set<JsonNode>("action", mapper.createObjectNode().put("kind", "UNDO").set<JsonNode>("body", mapper.valueToTree(mapOf("commandId" to UUID.randomUUID(), "expectedLastEventId" to UUID.randomUUID(), "expectedLogRevision" to 0)))) }
        assertEquals("PREPARED_COMMAND_CONFLICT", submit(changedKind,owner,409)["code"].asText())
        val competing = prepare(owner,id)["grant"]["preparationId"].asText()
        val ordinaryMatch = UUID.randomUUID()
        matches.create(Match(ordinaryMatch,side.map(Team::id),playersPerTeam=2))
        val ordinaryRoot = "/api/v1/matches/$ordinaryMatch/offline-preparations"
        assertEquals(200,send("POST","/api/v1/matches/$ordinaryMatch/start",owner,bytes(mapOf("timestamp" to now.toString(),"firstPullingTeamId" to side[0].id))).statusCode())
        val ordinaryPrep = prepare(owner,route=ordinaryRoot)
        val ordinaryId=ordinaryPrep["grant"]["preparationId"].asText()
        val ordinaryPosition=PreparedCanonicalJson.parse(Base64.getUrlDecoder().decode(ordinaryPrep["snapshotBytes"].asText()))["position"]
        val ordinaryBatch = mapOf("expectedLogRevision" to 0,"expectedLastSequenceNumber" to 0,"events" to listOf(
            mapOf("eventId" to UUID.randomUUID(),"type" to "PULL","participantId" to actors[0][0],"occurredAt" to now.toString())))
        assertEquals(201,send("POST","/api/v2/matches/$ordinaryMatch/events/batch",owner,bytes(ordinaryBatch)).statusCode())
        val ordinaryFrozen=body(ordinaryPosition,1,null,mapOf("kind" to "EVENT_BATCH","body" to ordinaryBatch),ordinaryId)
        val ordinaryRejected=read(send("POST","$ordinaryRoot/$ordinaryId/commands",owner,bytes(ordinaryFrozen)),409)
        assertEquals("PREPARED_BASE_CONFLICT",ordinaryRejected["code"].asText()); assertEquals(1,ordinaryRejected["lastSequenceNumber"].asInt())
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM offline_command_receipts WHERE preparation_id=?",Int::class.java,UUID.fromString(ordinaryId)))
        val ordinaryTail = mapOf("expectedLogRevision" to 1,"expectedLastSequenceNumber" to 1,"events" to listOf(
            mapOf("eventId" to UUID.randomUUID(),"type" to "PICKUP","participantId" to actors[1][0],"occurredAt" to now.toString()),
            mapOf("eventId" to UUID.randomUUID(),"type" to "GOAL","fromParticipantId" to actors[1][0],"toParticipantId" to actors[1][1],"occurredAt" to now.toString())))
        assertEquals(201,send("POST","/api/v2/matches/$ordinaryMatch/events/batch",owner,bytes(ordinaryTail)).statusCode())
        val announcementId=UUID.randomUUID()
        assertEquals(201,send("POST","/api/v1/matches/$ordinaryMatch/announcements",owner,bytes(mapOf("id" to announcementId,"startedAt" to now.toString()))).statusCode())
        val endingPrep=prepare(owner,prior=ordinaryId,route=ordinaryRoot)
        val endingId=endingPrep["grant"]["preparationId"].asText()
        val endingPosition=PreparedCanonicalJson.parse(Base64.getUrlDecoder().decode(endingPrep["snapshotBytes"].asText()))["position"]
        val endingTime=now.plusNanos(987654321).toString()
        val endingCommand=body(endingPosition,1,null,mapOf("kind" to "END","timestamp" to endingTime),endingId)
        val endingReceipt=read(send("POST","$ordinaryRoot/$endingId/commands",owner,bytes(endingCommand)),201)
        assertEquals(announcementId.toString(),endingReceipt["canonicalLinks"]["announcementId"].asText())
        assertEquals(endingTime,endingReceipt["canonicalLinks"]["announcementEndedAt"].asText())
        clock.now = now.plusSeconds(90000)
        Files.deleteIfExists(keyFile)
        val second = auth.login("delivery-owner",password,null)
        val head = mapper.createObjectNode().put("ordinal",1).put("commandId",startId).set<JsonNode>("stateFingerprint",accepted["after"]["stateFingerprint"])
        val resume = mapOf("requestId" to UUID.randomUUID(), "preparationId" to id, "browserProfileId" to profileId, "expectedHead" to head)
        val resumeBytes = bytes(resume)
        val resumed = read(send("POST", "$path/resume", second,resumeBytes),200)
        assertEquals(accepted["after"],resumed["position"])
        val third = auth.login("delivery-owner",password,null)
        read(send("POST", "$path/resume", third,bytes(resume + ("requestId" to UUID.randomUUID()))),200)
        assertEquals(resumed,read(send("POST", "$path/resume",second,resumeBytes),200))
        assertEquals(third.context.sessionId,jdbc.queryForObject("SELECT delivery_session_id FROM offline_preparations WHERE preparation_id=?",UUID::class.java,UUID.fromString(id)))
        fun event(kind: String, from: UUID, to: UUID? = null) = mapOf("eventId" to UUID.randomUUID(),"type" to kind,"occurredAt" to now.plusNanos(123456789).toString()) +
            if(to==null) mapOf("participantId" to from) else mapOf("fromParticipantId" to from,"toParticipantId" to to)
        val batch = mapOf("kind" to "EVENT_BATCH", "body" to mapOf("expectedLogRevision" to 0, "expectedLastSequenceNumber" to 0,
            "events" to listOf(event("PULL",actors[0][0]),event("PICKUP",actors[1][0]),event("GOAL",actors[1][0],actors[1][1]))))
        val next = body(accepted["after"],2,startId,batch)
        assertEquals("PREPARED_SCOPE_MISMATCH",submit(next,second,409)["code"].asText())
        jdbc.execute("ALTER TABLE offline_command_receipts ADD CONSTRAINT force_batch_rollback CHECK(command_id <> '${next["commandId"].asText()}')")
        try {
            assertEquals(500,send("POST","$path/commands",third,bytes(next)).statusCode())
            assertEquals(accepted["after"], state(third)["position"])
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM event_batch_receipts WHERE match_id=?",Int::class.java,matchId))
        } finally { jdbc.execute("ALTER TABLE offline_command_receipts DROP CONSTRAINT force_batch_rollback") }
        val appended = submit(next,third)
        assertEquals(3,appended["after"]["lastSequenceNumber"].asInt()); assertEquals(1,appended["after"]["logRevision"].asInt())
        assertEquals(appended["result"]["events"].map { it["id"] },appended["canonicalLinks"]["eventIds"].toList())
        assertEquals(appended["after"],state(third)["position"])
        // Independent prep cannot rebase or adopt historical ordinary/other-preparation action.
        val resumeCompeting = mapOf("requestId" to UUID.randomUUID(),"preparationId" to competing,"browserProfileId" to profileId,
            "expectedHead" to mapper.createObjectNode().put("ordinal",0).putNull("commandId").set<JsonNode>("stateFingerprint",accepted["after"]["stateFingerprint"]))
        assertEquals("PREPARED_BASE_CONFLICT",read(send("POST","$root/$competing/resume",third,bytes(resumeCompeting)),409)["code"].asText())
        val end = body(appended["after"],3,next["commandId"].asText(),mapOf("kind" to "END","timestamp" to now.plusSeconds(1).toString()))
        jdbc.execute("ALTER TABLE offline_command_receipts ADD CONSTRAINT force_end_rollback CHECK(command_id <> '${end["commandId"].asText()}')")
        try {
            assertEquals(500,send("POST","$path/commands",third,bytes(end)).statusCode())
            assertEquals(appended["after"],state(third)["position"])
        } finally { jdbc.execute("ALTER TABLE offline_command_receipts DROP CONSTRAINT force_end_rollback") }
        val finished = submit(end,third)
        assertEquals("FINISHED",finished["after"]["status"].asText()); assertTrue(finished["after"]["pointId"].isNull)
        assertEquals(appended["after"]["logRevision"],finished["after"]["logRevision"])
        assertEquals(finished,read(send("POST","$path/commands",third,bytes(end),engineHeader=null),200))
        assertEquals(finished["after"], state(third)["position"])
        assertEquals(resumed,read(send("POST","$path/resume",third,resumeBytes),200))
        val stored=jdbc.queryForMap("SELECT head_ordinal,head_command_id,head_basis_json,delivery_session_id FROM offline_preparations WHERE preparation_id=?",UUID.fromString(id))
        assertEquals(3L,(stored["head_ordinal"] as Number).toLong())
        assertEquals(UUID.fromString(end["commandId"].asText()),stored["head_command_id"])
        assertEquals(finished["after"],mapper.readTree(stored["head_basis_json"] as String)["position"])
        assertEquals(third.context.sessionId,stored["delivery_session_id"])
        assertEquals(3,jdbc.queryForObject("SELECT COUNT(*) FROM offline_command_receipts WHERE preparation_id=?",Int::class.java,UUID.fromString(id)))
        val docs = read(send("GET","/v3/api-docs",third),200,cache=false)
        val route = "/api/v1/matches/{matchId}/offline-preparations/{preparationId}"
        for (suffix in listOf("commands","receipts/{commandId}","resume","state")) assertTrue(docs["paths"].has("$route/$suffix"))
        val contract = Path.of("build/contracts/prepared-delivery-openapi.json"); Files.createDirectories(contract.parent); Files.writeString(contract,docs.toString())
    }

    private fun bytes(value: Any) = mapper.writeValueAsBytes(value)
    private fun read(reply: HttpResponse<String>, status: Int, cache: Boolean = true): JsonNode {
        assertEquals(status,reply.statusCode(),reply.body()); if(cache) assertEquals("no-store",reply.headers().firstValue("Cache-Control").orElse(null))
        return mapper.readTree(reply.body())
    }
    private fun send(method: String,path: String,login: AuthLoginResult?,body: ByteArray?=null,csrf: Boolean=true,
                     engineHeader: String?="0.6.1",port: Int=securePort): HttpResponse<String> {
        val request=HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).header("Content-Type","application/json")
            .header("X-UltiStats-Point-Lineups","4").header("Origin","https://staff.example.test")
        engineHeader?.let { request.header("X-UltiStats-Match-Engine-Version",it) }
        if(login!=null){
            val identity=login.context; val cookie="__Host-ULTISTATS_SESSION=${login.credential}"
            request.header("X-UltiStats-Installation-Id",identity.installationId.toString()).header("X-UltiStats-Account-Id",identity.account!!.id.toString())
                .header("X-UltiStats-Session-Id",identity.sessionId.toString())
            if(method!="GET" && csrf && port!=publicPort){
                val token=client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/v1/auth/csrf")).header("Cookie",cookie).GET().build(),HttpResponse.BodyHandlers.ofString())
                request.header("X-CSRF-TOKEN",mapper.readTree(token.body())["token"].asText()).header("Cookie","$cookie; ${token.headers().firstValue("Set-Cookie").orElseThrow().substringBefore(';')}")
            } else request.header("Cookie",cookie)
        }
        return client.send(request.method(method,if(body==null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(body)).build(),HttpResponse.BodyHandlers.ofString())
    }
    @AfterEach fun cleanup(){ Files.deleteIfExists(keyFile) }
    companion object {
        private val keyFile=Files.createTempDirectory("prepared-delivery-http").resolve("synthetic.pkcs8")
        @JvmStatic @DynamicPropertySource fun keys(registry: DynamicPropertyRegistry){registry.add("app.offline-permit.key-file"){keyFile.toString()}}
    }
}
@ActiveProfiles("postgres-list",inheritProfiles=false)
@TestPropertySource(properties=["spring.datasource.url=\${TEST_POSTGRES_URL}","spring.datasource.driver-class-name=org.postgresql.Driver"])
@EnabledIfEnvironmentVariable(named="TEST_POSTGRES_URL",matches=".+")
class PreparedDeliveryPostgresTest: PreparedDeliveryHttpTest()
