package com.github.mihanizzm.ultistats.auth.security

import com.github.mihanizzm.ultistats.auth.model.AuthPermission
import jakarta.servlet.http.HttpServletRequest

sealed interface AuthRequirement {
    data object PublicRead : AuthRequirement
    /** Public metadata available only on a server-classified trusted entry; no session required. */
    data object TrustedRead : AuthRequirement
    data object ObsSourceBearer : AuthRequirement
    data object Core : AuthRequirement
    data object Deny : AuthRequirement
    data class Permission(val permission: AuthPermission, val secureOnly: Boolean = false) : AuthRequirement
}
interface AuthSurfacePolicy { fun requirement(request: HttpServletRequest): AuthRequirement }
