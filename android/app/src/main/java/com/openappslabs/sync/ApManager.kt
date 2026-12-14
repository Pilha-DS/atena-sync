/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.serialization.Serializable
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@Serializable
data class ApStatus(
    val implemented: Boolean = false,
    val active: Boolean = false,
    /** `host` when this device created the hotspot; `client` when it joined one. */
    val role: String = "none",
    val ssid: String = "",
    /** Passphrase the host generated; only meaningful to the paired peer. */
    val passphrase: String = "",
    val channel: Int = 0,
    val interfaceName: String = "wlan0",
    val host: String = "",
    val reason: String = ""
)

/**
 * The phone's AP lane.
 *
 * Hosting uses `LocalOnlyHotspot`: the system owns SSID/passphrase (an app
 * cannot pick them without a privileged permission), so the credentials are
 * read back from the reservation and handed to the paired peer through the
 * normal pairing channel. The hotspot is local-only — it never reroutes the
 * phone's own internet, which is why the lane does not lose Wi-Fi.
 *
 * Joining a PC-hosted AP uses [WifiNetworkSpecifier], which keeps the request
 * scoped to this app and drops it when the app lets go. AP+STA concurrency
 * depends on the chip; the status reports the real role instead of assuming.
 */
class ApManager(
    private val context: Context,
    @Suppress("UNUSED_PARAMETER") dataDir: Path
) {

    private val appContext = context.applicationContext
    private val wifi = appContext.getSystemService(WifiManager::class.java)
    private val connectivity = appContext.getSystemService(ConnectivityManager::class.java)

    @Volatile
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null

    @Volatile
    private var joinedNetwork: Network? = null

    @Volatile
    private var joinedSsid: String = ""

    fun status(): ApStatus {
        val active = reservation
        if (active != null) {
            val credentials = credentialsOf(active)
            return ApStatus(
                implemented = true,
                active = true,
                role = ROLE_HOST,
                ssid = credentials.first,
                passphrase = credentials.second,
                channel = channelOf(active),
                host = hostAddress()
            )
        }
        if (joinedNetwork != null) {
            return ApStatus(
                implemented = true,
                active = true,
                role = ROLE_CLIENT,
                ssid = joinedSsid,
                host = hostAddress()
            )
        }
        return ApStatus(
            implemented = true,
            active = false,
            role = ROLE_NONE,
            reason = "AP parado"
        )
    }

    /** Starts the local-only hotspot. Blocks only until the system answers. */
    fun up(creds: ApCredentials, channelOverride: Int? = null): ApStatus {
        if (reservation != null) return status()
        val manager = wifi ?: return failure("Wi-Fi indisponível neste aparelho")
        val latch = CountDownLatch(1)
        var error: String? = null
        val callback = object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
                reservation = res
                latch.countDown()
            }

            override fun onStopped() {
                reservation = null
                latch.countDown()
            }

            override fun onFailed(reason: Int) {
                error = "hotspot recusado (código $reason)"
                latch.countDown()
            }
        }

        runCatching {
            @Suppress("DEPRECATION")
            manager.startLocalOnlyHotspot(callback, Handler(Looper.getMainLooper()))
        }.onFailure {
            return failure(it.message ?: "hotspot indisponível")
        }

        latch.await(HOTSPOT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        error?.let { return failure(it) }
        return status().takeIf { it.active } ?: failure("hotspot não confirmou em $HOTSPOT_TIMEOUT_SECONDS s")
    }

    /**
     * Joins a peer's AP with [WifiNetworkSpecifier]. The request is scoped to
     * this app: when the daemon stops, Android drops the connection.
     */
    fun join(ssid: String, psk: String): ApStatus {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return failure("Android anterior ao 10 não permite entrar em hotspot pelo app")
        }
        if (ssid.isBlank()) return failure("ssid vazio")
        val manager = connectivity ?: return failure("ConnectivityManager indisponível")
        leaveJoined()

        val builder = WifiNetworkSpecifier.Builder().setSsid(ssid)
        // The private AP advertises WPA3 SAE (with WPA-PSK fallback); the
        // derived passphrase is accepted by both.
        if (psk.isNotBlank()) builder.setWpa3Passphrase(psk)
        val specifier = builder.build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .setNetworkSpecifier(specifier)
            .build()

        val latch = CountDownLatch(1)
        var error: String? = null
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                joinedNetwork = network
                joinedSsid = ssid
                // Route this app's traffic over the peer's AP; when the PC
                // hosts it, its NAT makes that the internet path too.
                runCatching { manager.bindProcessToNetwork(network) }
                latch.countDown()
            }

            override fun onUnavailable() {
                error = "hotspot não encontrado"
                latch.countDown()
            }

            override fun onLost(network: Network) {
                if (joinedNetwork == network) {
                    joinedNetwork = null
                    joinedSsid = ""
                }
            }
        }

        runCatching { manager.requestNetwork(request, callback) }
            .onFailure { return failure(it.message ?: "pedido de rede falhou") }
        joinedCallback = callback

        latch.await(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        error?.let { return failure(it) }
        return status().takeIf { it.role == ROLE_CLIENT }
            ?: failure("hotspot não confirmou em $JOIN_TIMEOUT_SECONDS s")
    }

    fun down(): ApStatus {
        runCatching { reservation?.close() }
        reservation = null
        leaveJoined()
        return status()
    }

    private fun leaveJoined() {
        joinedNetwork = null
        joinedSsid = ""
        joinedCallback?.let { callback ->
            runCatching { connectivity?.unregisterNetworkCallback(callback) }
        }
        joinedCallback = null
        runCatching { connectivity?.bindProcessToNetwork(null) }
    }

    @Volatile
    private var joinedCallback: ConnectivityManager.NetworkCallback? = null

    private fun credentialsOf(reservation: WifiManager.LocalOnlyHotspotReservation): Pair<String, String> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val config = reservation.softApConfiguration
            return config.ssid.orEmpty() to config.passphrase.orEmpty()
        }
        @Suppress("DEPRECATION")
        val config = reservation.wifiConfiguration
        @Suppress("DEPRECATION")
        return config?.SSID.orEmpty() to config?.preSharedKey.orEmpty()
    }

    /** The system picks the channel; it is not part of the public contract. */
    private fun channelOf(@Suppress("UNUSED_PARAMETER") reservation: WifiManager.LocalOnlyHotspotReservation): Int = 0

    private fun failure(reason: String): ApStatus = ApStatus(
        implemented = true,
        active = reservation != null || joinedNetwork != null,
        role = when {
            reservation != null -> ROLE_HOST
            joinedNetwork != null -> ROLE_CLIENT
            else -> ROLE_NONE
        },
        host = hostAddress(),
        reason = reason
    )

    companion object {
        const val ROLE_NONE = "none"
        const val ROLE_HOST = "host"
        const val ROLE_CLIENT = "client"

        const val AP_IFACE = "wlan0"
        const val DEFAULT_SUBNET = "10.42.0"
        private const val HOTSPOT_TIMEOUT_SECONDS = 20L
        private const val JOIN_TIMEOUT_SECONDS = 20L

        /** Gateway the paired device gets once it joins the private AP. */
        fun hostAddress(): String = "$DEFAULT_SUBNET.1"
    }
}
