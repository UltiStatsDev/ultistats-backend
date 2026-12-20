package com.github.mihanizzm.ultistats.offline.key

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.util.UUID

/** Explicit opt-in for a disposable PostgreSQL container on a loopback dynamic port. */
@EnabledIfEnvironmentVariable(named = "TEST_OFFLINE_KEY_POSTGRES_URL", matches = "jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/offline_key_test")
class OfflinePermitKeyPostgresTest : OfflinePermitKeyServiceTest() {
    override fun dataSource(): DriverManagerDataSource {
        val url = checkNotNull(System.getenv("TEST_OFFLINE_KEY_POSTGRES_URL"))
        val user = checkNotNull(System.getenv("TEST_OFFLINE_KEY_POSTGRES_USERNAME"))
        val password = checkNotNull(System.getenv("TEST_OFFLINE_KEY_POSTGRES_PASSWORD"))
        val schema = "offline_key_" + UUID.randomUUID().toString().replace("-", "")
        JdbcTemplate(DriverManagerDataSource(url, user, password)).execute("CREATE SCHEMA $schema")
        return DriverManagerDataSource("$url?currentSchema=$schema", user, password)
    }
}
