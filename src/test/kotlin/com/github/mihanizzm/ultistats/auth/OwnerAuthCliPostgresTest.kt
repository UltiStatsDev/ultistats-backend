package com.github.mihanizzm.ultistats.auth

import com.github.mihanizzm.ultistats.UltistatsApplication
import com.github.mihanizzm.ultistats.auth.cli.OwnerAuthCli
import com.github.mihanizzm.ultistats.auth.security.AuthRequestAccess
import com.github.mihanizzm.ultistats.controller.PreparedDeliveryController
import com.github.mihanizzm.ultistats.offline.cli.OfflinePermitKeyCli
import com.github.mihanizzm.ultistats.service.PreparedDeliveryService
import com.github.mihanizzm.ultistats.service.PreparedDeliverySupport
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.context.WebServerApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.context.ConfigurableApplicationContext
import java.util.UUID
import kotlin.test.*

@EnabledIfEnvironmentVariable(named="TEST_POSTGRES_URL",matches=".+")
class OwnerAuthCliPostgresTest {
    @Test fun `full nonweb application can bootstrap from input and restart without reset or listener`() {
        val schema="auth152_cli_"+UUID.randomUUID().toString().replace("-","")
        fun application()=SpringApplicationBuilder(UltistatsApplication::class.java).web(WebApplicationType.NONE)
            .profiles("postgres-list").properties(mapOf(
                "spring.datasource.hikari.connection-init-sql" to "SET search_path TO $schema",
                "spring.flyway.schemas" to schema,"spring.flyway.default-schema" to schema,
                "spring.jpa.properties.hibernate.default_schema" to schema)).run()
        var id:UUID?=null
        application().use { context ->
            assertNonWeb(context)
            val output=mutableListOf<String>()
            val secret="CLI-synthetic-152".toCharArray()
            context.getBean(OwnerAuthCli::class.java).execute(OwnerAuthCli.parse(listOf("owner","bootstrap","--login=cli152","--display-name=CLI owner","--stdin")),{secret},output::add)
            assertTrue(secret.all { it=='\u0000' })
            assertFalse(output.joinToString().contains("CLI-synthetic-152"))
            id=context.getBean(JdbcTemplate::class.java).queryForObject("SELECT id FROM auth_accounts WHERE login='cli152'",UUID::class.java)
        }
        application().use { context ->
            assertNonWeb(context)
            val jdbc=context.getBean(JdbcTemplate::class.java)
            assertEquals(id,jdbc.queryForObject("SELECT id FROM auth_accounts WHERE login='cli152'",UUID::class.java))
            assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM auth_accounts",Int::class.java))
        }
    }

    private fun assertNonWeb(context: ConfigurableApplicationContext) {
        assertFalse(context is WebServerApplicationContext)
        assertTrue(context.getBeansOfType(AuthRequestAccess::class.java).isEmpty())
        assertTrue(context.getBeansOfType(PreparedDeliveryService::class.java).isEmpty())
        assertTrue(context.getBeansOfType(PreparedDeliveryController::class.java).isEmpty())
        assertTrue(context.getBeansOfType(PreparedDeliverySupport::class.java).isEmpty())
        assertNotNull(context.getBean(OwnerAuthCli::class.java))
        assertNotNull(context.getBean(OfflinePermitKeyCli::class.java))
    }
}
