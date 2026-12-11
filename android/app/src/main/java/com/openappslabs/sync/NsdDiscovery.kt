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
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.ArrayDeque

/** Android Network Service Discovery for `_atena-sync._tcp`. */
class NsdDiscovery(
    private val context: Context,
    private val deviceId: String,
    private val deviceName: String,
    private val lanPort: Int,
    private val peers: PeerRegistry,
    private val connections: ConnectionManager,
    private val onDiscovered: ((DiscoveredPeer) -> Unit)? = null
) : AutoCloseable {

    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val main = Handler(Looper.getMainLooper())
    private var started = false
    private var registered = false
    private var registrationPending = false
    private var discoveryPending = false
    private var discovering = false
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolveInFlight = false

    /** Re-registers/advertises after a boot without network or a daemon restart. */
    private val retry = object : Runnable {
        override fun run() {
            if (!started) return
            if (!registered && !registrationPending) register()
            if (!discovering && !discoveryPending) discover()
            main.postDelayed(this, RETRY_MS)
        }
    }

    private val registrationListener = object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
            registered = true
            registrationPending = false
            Log.i(TAG, "NSD registered ${serviceInfo.serviceName}")
        }

        override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
            registered = false
            registrationPending = false
            Log.w(TAG, "NSD register failed: $errorCode")
        }

        override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
            registered = false
        }

        override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
    }

    private val discoveryListener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(regType: String) {
            discovering = true
            discoveryPending = false
        }
        override fun onDiscoveryStopped(serviceType: String) {
            discovering = false
        }
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            discovering = false
            discoveryPending = false
            Log.w(TAG, "NSD discover start failed: $errorCode")
        }
        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            if (serviceInfo.serviceType.contains("atena-sync")) {
                enqueueResolve(serviceInfo)
            }
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            val peerId = serviceInfo.attributes["deviceId"]?.toString(Charsets.UTF_8) ?: return
            if (peerId == deviceId) return
            peers.remove(peerId)
            connections.remove(ConnectionManager.lanId(peerId))
        }
    }

    @Synchronized
    private fun enqueueResolve(serviceInfo: NsdServiceInfo) {
        resolveQueue.addLast(serviceInfo)
        pumpResolve()
    }

    @Synchronized
    private fun pumpResolve() {
        if (resolveInFlight) return
        val next = resolveQueue.pollFirst() ?: return
        resolveInFlight = true
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD resolve failed: $errorCode")
                onResolveFinished()
            }

            override fun onServiceResolved(info: NsdServiceInfo) {
                applyResolved(info)
                onResolveFinished()
            }
        }
        try {
            nsd.resolveService(next, listener)
        } catch (error: IllegalArgumentException) {
            Log.w(TAG, "NSD resolve skipped: ${error.message}")
            onResolveFinished()
        }
    }

    @Synchronized
    private fun onResolveFinished() {
        resolveInFlight = false
        pumpResolve()
    }

    private fun applyResolved(serviceInfo: NsdServiceInfo) {
        val attrs = serviceInfo.attributes
        val peerId = attrs["deviceId"]?.toString(Charsets.UTF_8) ?: return
        if (peerId == deviceId) return
        // Prefer the IPv4 the peer put in its TXT record. Android's resolver
        // may otherwise return the IPv6 (a global address the router does not
        // route, or a link-local one without a scope), and the LAN hop fails.
        val advertised = attrs["lanHost"]?.toString(Charsets.UTF_8)?.trim()
        val host = advertised?.takeIf { it.isNotEmpty() && it.isUsableHost() }
            ?: usableHost(serviceInfo.host)
            ?: return
        val name = attrs["deviceName"]?.toString(Charsets.UTF_8) ?: peerId
        val port = if (serviceInfo.port > 0) serviceInfo.port else lanPort
        val peer = DiscoveredPeer(
            deviceId = peerId,
            deviceName = name,
            host = host,
            port = port
        )
        peers.upsert(peer)
        connections.upsert(
            LinkCandidate(
                id = ConnectionManager.lanId(peerId),
                kind = LinkKind.LAN,
                available = true,
                label = name,
                peerHost = host,
                peerPort = port,
                peerDeviceId = peerId,
                batteryImpact = 5
            )
        )
        onDiscovered?.invoke(peer)
        Log.i(TAG, "peer found: $name at $host:$port")
    }

    fun start() {
        if (started) return
        started = true
        register()
        discover()
        main.postDelayed(retry, RETRY_MS)
    }

    private fun register() {
        val info = NsdServiceInfo().apply {
            serviceName = "atena-sync-$deviceId"
            serviceType = SERVICE_TYPE
            port = lanPort
            setAttribute("deviceId", deviceId)
            setAttribute("deviceName", deviceName.take(40))
            setAttribute("version", BuildInfo.VERSION)
            setAttribute("caps", "jotter,agenda,agenda-timers")
            // Same reasoning as the desktop TXT record: make the Wi-Fi IPv4
            // explicit so the other side does not have to choose a family.
            lanIpv4HostAndroid(context)?.takeIf { it.isUsableHost() }?.let {
                setAttribute("lanHost", it)
            }
        }
        registrationPending = true
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registrationListener) }
            .onFailure {
                registrationPending = false
                Log.w(TAG, "NSD register call failed: ${it.message}")
            }
    }

    private fun discover() {
        discoveryPending = true
        runCatching { nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener) }
            .onFailure {
                discoveryPending = false
                Log.w(TAG, "NSD discover call failed: ${it.message}")
            }
    }

    /** True when the string is not a link-local IPv6 (which needs a scope). */
    private fun String.isUsableHost(): Boolean =
        !startsWith("fe80:", ignoreCase = true) && !startsWith("[fe80:", ignoreCase = true)

    private fun usableHost(address: java.net.InetAddress?): String? = when {
        address == null -> null
        address is java.net.Inet6Address && address.isLinkLocalAddress -> null
        else -> address.hostAddress
    }

    override fun close() {
        started = false
        main.removeCallbacks(retry)
        synchronized(this) {
            resolveQueue.clear()
            resolveInFlight = false
        }
        if (discovering) {
            runCatching { nsd.stopServiceDiscovery(discoveryListener) }
            discovering = false
        }
        if (registered) {
            runCatching { nsd.unregisterService(registrationListener) }
            registered = false
        }
    }

    companion object {
        private const val TAG = "AtenaSyncNsd"
        private const val RETRY_MS = 30_000L
        const val SERVICE_TYPE = "_atena-sync._tcp."
    }
}
