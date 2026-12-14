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

import android.content.Context
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

/**
 * Registers the peer's private AP as a Wi-Fi suggestion, so Android joins it
 * automatically (hidden SSID + WPA3 SAE) without typing a password.
 *
 * Both sides derive the same SSID/PSK from the pairing token — see
 * [ApIdentity]. The system shows a one-time notification asking the user to
 * allow the suggestion; after that, joining is automatic.
 */
object ApSuggestion {

    private const val TAG = "AtenaSuggestion"

    /** Credentials last accepted per SSID, so removal matches the exact suggestion. */
    private val suggested = ConcurrentHashMap<String, ApCredentials>()

    data class Result(val ok: Boolean, val message: String)

    fun suggest(
        context: Context,
        credentials: ApCredentials,
        hidden: Boolean = credentials.hidden
    ): Result {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return Result(false, "precisa Android 10 ou superior")
        }
        val wifi = context.applicationContext
            .getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return Result(false, "Wi‑Fi indisponível")

        val suggestion = runCatching {
            WifiNetworkSuggestion.Builder()
                .setSsid(credentials.ssid)
                .setWpa3Passphrase(credentials.psk)
                .setIsHiddenSsid(hidden)
                .build()
        }.getOrElse {
            Log.w(TAG, "could not build suggestion", it)
            return Result(false, "credenciais inválidas (${it.message})")
        }

        val status = runCatching { wifi.addNetworkSuggestions(listOf(suggestion)) }
            .getOrElse { return Result(false, "falha ao registrar: ${it.message}") }

        return when (status) {
            WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS -> {
                suggested[credentials.ssid] = credentials
                Result(true, "rede ${credentials.ssid} registrada — autorize na notificação do sistema")
            }

            WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_EXCEEDS_MAX_PER_APP ->
                Result(false, "limite de redes sugeridas atingido")

            WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_APP_DISALLOWED ->
                Result(false, "o sistema não permite sugestões deste app")

            WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_DUPLICATE -> {
                suggested[credentials.ssid] = credentials
                Result(true, "rede já registrada")
            }

            else -> Result(false, "código $status")
        }
    }

    /** Removes every suggestion this app registered (survives process restart). */
    fun clearAll(context: Context): Result {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return Result(false, "precisa Android 10 ou superior")
        }
        val wifi = context.applicationContext
            .getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return Result(false, "Wi‑Fi indisponível")
        val current = runCatching { wifi.networkSuggestions }.getOrNull().orEmpty()
        if (current.isEmpty()) {
            suggested.clear()
            return Result(true, "nenhuma sugestão registrada")
        }
        val status = runCatching { wifi.removeNetworkSuggestions(current) }
            .getOrElse { return Result(false, "falha ao remover: ${it.message}") }
        if (status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS) suggested.clear()
        return Result(
            status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS,
            if (status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS) "sugestões removidas" else "código $status"
        )
    }

    fun forget(context: Context, ssid: String): Result {
        val credentials = suggested[ssid] ?: ApCredentials(ssid, "00000000")
        return forget(context, credentials)
    }

    fun forget(context: Context, credentials: ApCredentials): Result {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return Result(false, "precisa Android 10 ou superior")
        }
        val wifi = context.applicationContext
            .getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return Result(false, "Wi‑Fi indisponível")
        val suggestion = runCatching {
            WifiNetworkSuggestion.Builder()
                .setSsid(credentials.ssid)
                .setWpa3Passphrase(credentials.psk)
                .setIsHiddenSsid(credentials.hidden)
                .build()
        }.getOrNull() ?: return Result(false, "SSID inválido")
        val status = runCatching { wifi.removeNetworkSuggestions(listOf(suggestion)) }
            .getOrElse { return Result(false, "falha ao remover: ${it.message}") }
        if (status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS) {
            suggested.remove(credentials.ssid)
        }
        return Result(
            status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS,
            if (status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS) "sugestão removida" else "código $status"
        )
    }
}
