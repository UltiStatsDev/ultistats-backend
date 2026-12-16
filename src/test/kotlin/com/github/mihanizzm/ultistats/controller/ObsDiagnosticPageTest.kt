package com.github.mihanizzm.ultistats.controller

import com.github.mihanizzm.ultistats.fixture.LegacyDomainHttpSecurity
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

@Import(LegacyDomainHttpSecurity::class)
@SpringBootTest
@AutoConfigureMockMvc
@Suppress("NonAsciiCharacters")
class ObsDiagnosticPageTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Test
    fun `старая ссылка OBS возвращает HTML с инструкцией по замене`() {
        val legacyMatchId = "b0391ced-8a5c-4261-829c-a526872df286"
        val response = mockMvc.perform(get("/obs-diagnostic.html").queryParam("matchId", legacyMatchId))
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
            .andReturn().response

        assertThat(response.contentAsByteArray.toString(Charsets.UTF_8))
            .contains(
                "<meta charset=\"utf-8\">",
                "Эта ссылка OBS больше не поддерживается",
                "Browser Source",
                "href=\"/obs-admin.html\"",
            )
            .doesNotContain(legacyMatchId)
    }

    @Test
    fun `broadcast and admin pages share renderer assets`() {
        listOf("/obs-battle-log.html", "/obs-admin.html", "/obs/renderer.mjs", "/obs/overlay.mjs").forEach { path ->
            mockMvc.perform(get(path)).andExpect(status().isOk)
        }
    }
}
