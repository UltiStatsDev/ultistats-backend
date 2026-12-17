package com.github.mihanizzm.ultistats.controller

import jakarta.servlet.http.HttpServletRequest

const val MATCH_ENGINE_MODE_HEADER = "X-UltiStats-Match-Engine-Mode"
const val MATCH_ENGINE_VERSION_HEADER = "X-UltiStats-Match-Engine-Version"

internal fun HttpServletRequest.matchEngineVersion(): String? =
    getHeaders(MATCH_ENGINE_VERSION_HEADER).toList().singleOrNull()
