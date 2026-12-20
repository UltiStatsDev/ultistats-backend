package com.github.mihanizzm.ultistats.controller

import org.junit.jupiter.api.Test
import org.springframework.test.context.TestPropertySource
import java.util.UUID
import kotlin.test.assertEquals

@TestPropertySource(properties = ["app.offline-preparation.enabled=true"])
class PreparedPermitUnavailableHttpTest : MatchEnginePilotFixture() {
    @Test
    fun `production without authoritative engine and complete domain gates cannot issue a grant even with flag enabled`() {
        val body = mapOf("requestId" to UUID.randomUUID(), "engineVersion" to "0.6.0", "protocolVersion" to 1,
            "browserProfileId" to UUID.randomUUID(), "appManifestId" to "a".repeat(64), "pointLineupCapability" to 4)
        val reply = send("POST", "$v1/offline-preparations", body, login, "0.6.0")
        assertEquals("PREPARED_DELIVERY_UNAVAILABLE", response(reply, 503)["code"].asText())
        assertEquals("no-store", reply.headers().firstValue("Cache-Control").orElse(null))
        assertEquals(0, count("offline_preparations"))
    }
}
