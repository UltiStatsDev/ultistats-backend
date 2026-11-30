package com.github.mihanizzm.ultistats.obs

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.github.mihanizzm.ultistats.exception.InvalidPatchException
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@EnabledIfEnvironmentVariable(named = "TEST_POSTGRES_URL", matches = ".+")
class ObsSharedPalettePostgresTest {
    @Test fun `V29 upgrade preserves legacy records and complete palettes persist across connections`() {
        val schema = "obs305_" + UUID.randomUUID().toString().replace("-", "")
        val url = System.getenv("TEST_POSTGRES_URL")
        val user = System.getenv("TEST_POSTGRES_USERNAME")
        val password = System.getenv("TEST_POSTGRES_PASSWORD")
        fun flyway(target: String) = Flyway.configure().dataSource(url, user, password)
            .schemas(schema).defaultSchema(schema).target(target).load()
        fun database() = JdbcTemplate(DriverManagerDataSource(url, user, password).apply { setSchema(schema) })
        val db = database()
        val match = "00000000-0000-0000-0000-000000000305"
        val team = "00000000-0000-0000-0000-000000000306"
        val config = """{"maxRows":3,"ttlSeconds":7,"backgroundColor":"#17202e","teamColors":{"$team":"#ac3411"}}"""
        val profile = """{"shortNames":{"$team":"Кедр"},"teamColors":{"$team":"#123456"},"swapped":true}"""
        fun snapshot() = listOf(
            db.queryForObject("SELECT payload FROM obs_config WHERE id=1", String::class.java),
            db.queryForObject("SELECT payload FROM obs_scoreboard_profiles WHERE match_id=?",
                String::class.java, UUID.fromString(match)),
            db.queryForObject("SELECT stats_seconds FROM obs_infographics_settings WHERE id=1", Int::class.java),
        )
        try {
            flyway("29").migrate()
            db.update("INSERT INTO matches(id) VALUES (?)", UUID.fromString(match))
            db.update("INSERT INTO obs_scoreboard_profiles(match_id,payload) VALUES (?,?)", UUID.fromString(match), profile)
            db.update("UPDATE obs_config SET payload=? WHERE id=1", config)
            db.update("UPDATE obs_infographics_settings SET stats_seconds=12 WHERE id=1")
            val legacy = snapshot()
            flyway("30").migrate()
            assertEquals(legacy, snapshot())
            val palette = ObsSharedPaletteService(db)
            val initial = palette.get()
            assertEquals(ObsSharedPalette(false, ObsPaletteColors("#1B3028", "#FCF8EA", "#D1DBCB", "#A3CA84", "#E3A97A")), initial)

            val json = jacksonObjectMapper()
            val saved = ObsSharedPalette(true, ObsPaletteColors("#102030", "#EEEEEE", "#DDDDDD", "#AAAA00", "#0000BB"))
            assertEquals(saved, palette.save(json.valueToTree(saved)))
            assertFailsWith<InvalidPatchException> {
                palette.save(json.valueToTree(saved.copy(active = false, colors = saved.colors.copy(caption = "#DD"))))
            }
            flyway("30").validate()
            val restarted = ObsSharedPaletteService(database())
            assertEquals(saved, restarted.get())
            val inactive = saved.copy(active = false)
            assertEquals(inactive, restarted.save(json.valueToTree(inactive)))
            assertEquals(inactive, palette.get())
            assertEquals(saved, palette.save(json.valueToTree(saved)))
            assertEquals(saved, restarted.get())

            val alternative = ObsSharedPalette(false, ObsPaletteColors("#403020", "#111111", "#222222", "#BBBB00", "#0000AA"))
            val starting = CountDownLatch(1)
            Executors.newFixedThreadPool(2).use { workers ->
                val writes = listOf(saved, alternative).map { value ->
                    workers.submit(Callable {
                        check(starting.await(5, TimeUnit.SECONDS))
                        ObsSharedPaletteService(database()).save(json.valueToTree(value))
                    })
                }
                starting.countDown()
                assertEquals(listOf(saved, alternative), writes.map { it.get(10, TimeUnit.SECONDS) })
            }
            assertTrue(palette.get() in listOf(saved, alternative), "Concurrent writes must leave one whole record")
            assertEquals(legacy, snapshot())
        } finally {
            JdbcTemplate(DriverManagerDataSource(url, user, password)).execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        }
    }
}
