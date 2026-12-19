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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory

/**
 * Android side of the automatic private AP connection.
 *
 * `join` registers the PC's hidden AP as a Wi-Fi suggestion (system-managed
 * auto-join, WPA3 SAE, no password typing) and never starts the phone's
 * hotspot. `host` starts the local-only hotspot instead. When the phone
 * joins the PC's AP, the PC's NAT/DNS makes it the phone's internet path.
 */
class ApAutoConnect(
    private val context: Context,
    private val database: Database,
    private val policy: TransportPolicy,
    private val apManager: ApManager,
    private val scope: CoroutineScope,
    private val ownDeviceId: () -> String
) {
    private val log = LoggerFactory.getLogger(ApAutoConnect::class.java)
    private val prefs = context.applicationContext
        .getSharedPreferences("atena_ap_auto", Context.MODE_PRIVATE)
    private var job: Job? = null

    @Volatile
    private var hostedByAuto = false
    private var lastHostAttemptAt = 0L
    private var lastSuggestAt = 0L
    private val suggested = LinkedHashMap<String, ApCredentials>()
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { tick() }
                    .onFailure { log.debug("AP auto-connect tick failed: {}", it.message) }
                withTimeoutOrNull(RECONCILE_MS) { wakeSignal.receive() }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    fun wake() {
        wakeSignal.trySend(Unit)
    }

    private fun tick() {
        if (!database.apAutoConnect()) {
            stopAutoSideEffects()
            return
        }
        when (policy.apEffectiveRole()) {
            ApAuto.ROLE_HOST -> tickHost()
            ApAuto.ROLE_JOIN -> tickJoin()
            else -> Unit
        }
    }

    private fun tickHost() {
        clearSuggestions()
        val status = apManager.status()
        if (status.active && status.role == ApManager.ROLE_HOST) {
            hostedByAuto = true
            return
        }
        if (status.active && status.role == ApManager.ROLE_CLIENT) {
            apManager.down()
        }
        val now = System.currentTimeMillis()
        if (now - lastHostAttemptAt < HOST_RETRY_MS) return
        lastHostAttemptAt = now
        val peerId = database.pairedDeviceIds()
            .filter { it.isNotBlank() && it != ownDeviceId() }
            .sorted()
            .firstOrNull() ?: return
        val creds = ApIdentity.derive(database.authToken(), ownDeviceId(), peerId)
        val result = apManager.up(creds)
        hostedByAuto = result.active && result.role == ApManager.ROLE_HOST
        if (!hostedByAuto && result.reason.isNotBlank()) {
            log.debug("AP auto-host não subiu: {}", result.reason)
        }
    }

    private fun tickJoin() {
        if (hostedByAuto && apManager.status().role == ApManager.ROLE_HOST) {
            apManager.down()
            hostedByAuto = false
        }
        val own = ownDeviceId()
        val paired = database.pairedDeviceIds().filter { it.isNotBlank() && it != own }.sorted()
        if (paired.isEmpty()) return
        val wanted = paired.associate { peerId ->
            val creds = ApIdentity.derive(database.authToken(), own, peerId)
            creds.ssid to creds
        }
        // Forget suggestions for peers that are no longer paired / changed.
        val stale = suggested.filterKeys { it !in wanted.keys }.toList()
        for ((ssid, creds) in stale) {
            ApSuggestion.forget(context, creds)
            suggested.remove(ssid)
        }
        val missing = wanted.filter { (ssid, creds) ->
            suggested[ssid]?.psk != creds.psk
        }
        if (missing.isEmpty()) return
        val now = System.currentTimeMillis()
        if (now - lastSuggestAt < SUGGEST_RETRY_MS) return
        lastSuggestAt = now
        for ((ssid, creds) in missing) {
            val result = ApSuggestion.suggest(context, creds)
            if (result.ok) {
                suggested[ssid] = creds
                prefs.edit().putBoolean(KEY_SUGGESTED, true).apply()
            }
            log.debug("AP auto-join sugestão {}: {}", ssid, result.message)
        }
    }

    private fun stopAutoSideEffects() {
        if (hostedByAuto && apManager.status().role == ApManager.ROLE_HOST) {
            apManager.down()
        }
        hostedByAuto = false
        clearSuggestions()
    }

    private fun clearSuggestions() {
        if (suggested.isEmpty() && !prefs.getBoolean(KEY_SUGGESTED, false)) return
        runCatching { ApSuggestion.clearAll(context) }
        suggested.clear()
        prefs.edit().putBoolean(KEY_SUGGESTED, false).apply()
    }

    private companion object {
        const val KEY_SUGGESTED = "suggested"
        const val RECONCILE_MS = 15_000L
        const val HOST_RETRY_MS = 15_000L
        const val SUGGEST_RETRY_MS = 15_000L
    }
}
