package com.github.mihanizzm.ultistats.obs

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.github.mihanizzm.ultistats.fixture.LegacyDomainHttpSecurity
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.transaction.annotation.Transactional
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

@SpringBootTest
@AutoConfigureMockMvc
@Import(LegacyDomainHttpSecurity::class)
@Transactional
class ObsSharedPaletteHttpTest {
    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var json: ObjectMapper
    private val path = "/api/v1/obs/palette"
    private val defaults = """{"active":false,"colors":{"background":"#1B3028","text":"#FCF8EA","caption":"#D1DBCB","firstTeamAccent":"#A3CA84","secondTeamAccent":"#E3A97A"}}"""
    private val custom = """{"active":true,"colors":{"background":"#010203","text":"#FFFFFF","caption":"#CCDDEE","firstTeamAccent":"#123ABC","secondTeamAccent":"#54DCFE"}}"""

    private fun read() = json.readTree(mvc.perform(get(path)).andExpect(status().isOk)
        .andExpect(header().string("Cache-Control", "no-store")).andReturn().response.contentAsString)

    private fun write(body: String) = mvc.perform(put(path).contentType(MediaType.APPLICATION_JSON).content(body))

    @Test fun `shared palette starts inactive and the same five saved colors can be reactivated`() {
        assertEquals(json.readTree(defaults), read())
        write(custom.lowercase()).andExpect(status().isBadRequest) // Field names are exact.
        val previousKeys = json.readTree(custom) as ObjectNode
        val colors = previousKeys.get("colors") as ObjectNode
        colors.put("caption", "#ccddee")
        write(previousKeys.toString()).andExpect(status().isOk).andExpect(header().string("Cache-Control", "no-store"))
        assertEquals(json.readTree(custom), read())
        val inactive = custom.replace("true", "false")
        write(inactive).andExpect(status().isOk)
        assertEquals(json.readTree(inactive), read())
        write(custom).andExpect(status().isOk)
        assertEquals(json.readTree(custom), read())
    }

    @Test fun `canonical order assigns accents by UUID before the scoreboard swaps sides`() {
        val first = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff")
        val second = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val colors = ObsPaletteColors("#1B3028", "#FCF8EA", "#D1DBCB", "#A3CA84", "#E3A97A")
        assertNull(ObsSharedPalette(false, colors).forTeams(listOf(first, second)))
        val accents = ObsSharedPalette(true, colors).forTeams(listOf(first, second))!!.teamAccents
        assertEquals(listOf("#E3A97A", "#A3CA84"), listOf(second, first).map(accents::getValue))
    }

    @Test fun `invalid scalar types missing roles and invalid color syntax cannot change the saved record`() {
        write(custom).andExpect(status().isOk)
        for (bad in listOf("\"#ABC\"", "\" #010203\"", "\"#010203FF\"", "\"#01020Z\"", "null", "123", "true", "{}")) {
            write(custom.replace("\"#010203\"", bad)).andExpect(status().isBadRequest)
        }
        write(custom.replace("\"background\":\"#010203\",", "")).andExpect(status().isBadRequest)
        write(custom.replace("true", "\"false\"")).andExpect(status().isBadRequest)
        write(custom.replace("\"active\":true,", "")).andExpect(status().isBadRequest)
        assertEquals(json.readTree(custom), read())
    }
}
