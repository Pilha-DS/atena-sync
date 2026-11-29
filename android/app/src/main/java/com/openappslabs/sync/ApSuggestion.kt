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
            WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS ->
                Result(true, "rede ${credentials.ssid} registrada — autorize na notificação do sistema")

            WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_EXCEEDS_MAX_PER_APP ->
                Result(false, "limite de redes sugeridas atingido")

            WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_APP_DISALLOWED ->
                Result(false, "o sistema não permite sugestões deste app")

            WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_DUPLICATE ->
                Result(true, "rede já registrada")

            else -> Result(false, "código $status")
        }
    }

    fun forget(context: Context, ssid: String): Result {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return Result(false, "precisa Android 10 ou superior")
        }
        val wifi = context.applicationContext
            .getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return Result(false, "Wi‑Fi indisponível")
        val suggestion = runCatching {
            WifiNetworkSuggestion.Builder()
                .setSsid(ssid)
                .setWpa3Passphrase("00000000")
                .build()
        }.getOrNull() ?: return Result(false, "SSID inválido")
        val status = runCatching { wifi.removeNetworkSuggestions(listOf(suggestion)) }
            .getOrElse { return Result(false, "falha ao remover: ${it.message}") }
        return Result(
            status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS,
            if (status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS) "sugestão removida" else "código $status"
        )
    }
}
