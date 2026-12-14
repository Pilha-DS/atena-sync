/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 *
 * Atena Sync is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * Atena Sync is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with Atena Sync.
 * If not, see <https://www.gnu.org/licenses/>.
 */

package com.openappslabs.sync

import kotlinx.serialization.Serializable

/**
 * Automatic private-AP connection and its role override.
 *
 * The override exists so the user can keep the default role choice out of the
 * way: "join only" makes a phone enter the PC's AP without ever creating its
 * own hotspot, and "host only" does the reverse (the phone hosts, the PC
 * joins). The PC-hosted AP keeps its station link and NAT, so a phone using
 * "join only" reaches the internet through the PC as a bridge.
 */
object ApAuto {
    const val ROLE_AUTO = "auto"
    const val ROLE_HOST = "host"
    const val ROLE_JOIN = "join"

    val ROLES = listOf(ROLE_AUTO, ROLE_HOST, ROLE_JOIN)

    fun normalizeRole(raw: String?): String {
        val value = raw?.trim()?.lowercase().orEmpty()
        return ROLES.firstOrNull { it == value } ?: ROLE_AUTO
    }

    fun label(role: String?): String = when (normalizeRole(role)) {
        ROLE_HOST -> "Só hospedar"
        ROLE_JOIN -> "Só conectar"
        else -> "Automático"
    }

    fun description(role: String?): String = when (normalizeRole(role)) {
        ROLE_HOST -> "Este aparelho hospeda o AP e não entra no AP do outro."
        ROLE_JOIN -> "Entra no AP do outro e não cria AP próprio."
        else -> "PC hospeda e celular entra; os toggles de hospedar/conectar podem sobrescrever."
    }

    /**
     * Effective role for one tick.
     *
     * Explicit overrides (`host`/`join`) always win. `auto` follows the
     * existing host/join toggles, and when both are on (or the defaults are
     * unchanged) falls back to the platform default: PC hosts, phone joins.
     */
    fun effectiveRole(
        mode: String?,
        hostEnabled: Boolean,
        joinEnabled: Boolean,
        platformDefaultHost: Boolean
    ): String? = when (normalizeRole(mode)) {
        ROLE_HOST -> ROLE_HOST
        ROLE_JOIN -> ROLE_JOIN
        else -> when {
            hostEnabled && !joinEnabled -> ROLE_HOST
            joinEnabled && !hostEnabled -> ROLE_JOIN
            hostEnabled && joinEnabled -> if (platformDefaultHost) ROLE_HOST else ROLE_JOIN
            else -> null
        }
    }
}

@Serializable
data class ApSettingsRequest(
    val auto_connect: Boolean? = null,
    val role: String? = null
)

@Serializable
data class ApSettingsResponse(
    val ok: Boolean = true,
    val autoConnect: Boolean = false,
    val role: String = ApAuto.ROLE_AUTO,
    val effectiveRole: String = "",
    val message: String = ""
)

/** Minimal view of a peer's `/v1/ap` used while joining its AP. */
@Serializable
data class ApPeerInfo(
    val implemented: Boolean = false,
    val active: Boolean = false,
    val role: String = "none",
    val ssid: String = "",
    val psk: String = "",
    val hidden: Boolean = true,
    val host: String = "",
    val reason: String = ""
)
