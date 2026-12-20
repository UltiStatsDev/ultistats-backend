package com.github.mihanizzm.ultistats.auth.ingress

import com.github.mihanizzm.ultistats.service.MatchEnginePilot
import org.springframework.test.context.TestPropertySource

@TestPropertySource(properties = [
    "ultistats.match.engine.authoritative.enabled=true",
    "spring.datasource.url=jdbc:h2:mem:offline-metadata-engine-http;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
])
class OfflinePreparationEngineMetadataHttpTest : OfflinePreparationMetadataHttpTest() {
    override val expectedEngineVersion: String = MatchEnginePilot.VERSION
}
