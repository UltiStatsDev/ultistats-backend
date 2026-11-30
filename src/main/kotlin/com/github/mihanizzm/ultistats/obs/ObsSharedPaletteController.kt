package com.github.mihanizzm.ultistats.obs

import com.fasterxml.jackson.databind.JsonNode
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/v1/obs/palette")
@SecurityRequirement(name = "staffSession")
class ObsSharedPaletteController(private val service: ObsSharedPaletteService) {
    @GetMapping
    @Operation(summary = "Прочитать сохранённую палитру трансляции и её режим")
    fun get() = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.get())

    @PutMapping
    @Operation(summary = "Сохранить пять цветов и режим общей палитры", description = "OBS_ADMIN, HTTPS, captured session и CSRF.")
    fun put(
        @io.swagger.v3.oas.annotations.parameters.RequestBody(
            required = true, content = [Content(schema = Schema(implementation = ObsSharedPalette::class))],
        )
        @RequestBody body: JsonNode,
    ) = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.save(body))
}
