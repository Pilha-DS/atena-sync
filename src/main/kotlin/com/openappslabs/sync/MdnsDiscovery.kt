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

import org.slf4j.LoggerFactory
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener

/**
 * Advertises this daemon on the LAN and watches for other `_atena-sync._tcp` peers.
 * Pairing is the shared token; discovery alone does not grant access.
 */
class MdnsDiscovery(
    private val deviceId: String,
    private val deviceName: String,
    private val lanPort: Int,
    private val peers: PeerRegistry,
    private val connections: ConnectionManager,
    private val onDiscovered: ((DiscoveredPeer) -> Unit)? = null
) : AutoCloseable {

    private val log = LoggerFactory.getLogger(MdnsDiscovery::class.java)
    private val running = AtomicBoolean(false)
    private var jmdns: JmDNS? = null
    private var retry: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        if (attempt()) return
        // At login the daemon can start before the network (or before the
        // system responder owns 5353). Without this retry a lost mDNS leaves
        // the peer invisible on the LAN for the whole session.
        retry = Thread {
            for (delay in RETRY_DELAYS_MS) {
                try {
                    Thread.sleep(delay)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                if (!running.get()) return@Thread
                if (attempt()) return@Thread
            }
        }.apply {
            isDaemon = true
            name = "atena-mdns-retry"
            start()
        }
    }

    private fun attempt(): Boolean = try {
        val address = lanIpv4() ?: InetAddress.getLocalHost()
        val dns = JmDNS.create(address, deviceName)
        jmdns = dns
        // Publish the LAN IPv4 in the TXT record: a resolver that gets both A
        // and AAAA may pick the IPv6 (often a link-local one without a scope),
        // and that route is not usable between the desktop and the phone.
        val advertisedHost = (address as? java.net.Inet4Address)
            ?.takeIf { !it.isLoopbackAddress }
            ?.hostAddress
        val props = buildMap {
            put("deviceId", deviceId)
            put("deviceName", deviceName)
            put("version", BuildInfo.VERSION)
            put("caps", "jotter,agenda,agenda-timers")
            if (!advertisedHost.isNullOrBlank()) put("lanHost", advertisedHost)
        }
        val info = ServiceInfo.create(
            SERVICE_TYPE,
            "atena-sync-$deviceId",
            lanPort,
            0,
            0,
            props
        )
        dns.registerService(info)
        dns.addServiceListener(SERVICE_TYPE, listener)
        log.info(
            "mDNS advertising {} on {}:{}",
            deviceName,
            advertisedHost ?: address.hostAddress,
            lanPort
        )
        true
    } catch (error: Exception) {
        log.warn("mDNS unavailable: {}", error.message)
        false
    }

    /** Prefer real Wi‑Fi/Ethernet IPv4; skip docker/libvirt bridges and loopback. */
    private fun lanIpv4(): InetAddress? =
        runCatching {
            java.net.NetworkInterface.getNetworkInterfaces()?.toList()
                ?.asSequence()
                ?.filter { ni ->
                    ni.isUp && !ni.isLoopback && !VIRTUAL_IFACE.matches(ni.name)
                }
                ?.flatMap { it.inetAddresses.toList().asSequence() }
                ?.filterIsInstance<java.net.Inet4Address>()
                ?.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
        }.getOrNull()

    /**
     * IPv4 first: Android's NSD publishes `Android_x.local` with both families,
     * and JmDNS may resolve the link-local AAAA first, which has no usable
     * route from the desktop.
     */
    private fun preferredHost(info: ServiceInfo): String? {
        val addresses = info.inetAddresses?.toList().orEmpty()
        val ipv4 = addresses.filterIsInstance<java.net.Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            ?: addresses.filterIsInstance<java.net.Inet4Address>().firstOrNull()
        val ipv6 = addresses.filterIsInstance<java.net.Inet6Address>()
            .firstOrNull { !it.isLinkLocalAddress && !it.isLoopbackAddress }
        return (ipv4 ?: ipv6)?.hostAddress
            ?: info.hostAddresses.firstOrNull { it.isNotBlank() && !it.contains(':') }
            ?: info.hostAddresses.firstOrNull { it.isNotBlank() }
    }

    private val listener = object : ServiceListener {
        override fun serviceAdded(event: ServiceEvent) {
            jmdns?.requestServiceInfo(event.type, event.name, 1500)
        }

        override fun serviceRemoved(event: ServiceEvent) {
            val info = event.info ?: return
            val peerId = info.getPropertyString("deviceId") ?: return
            if (peerId == deviceId) return
            peers.remove(peerId)
            connections.remove(ConnectionManager.lanId(peerId))
            log.info("peer left: {}", peerId)
        }

        override fun serviceResolved(event: ServiceEvent) {
            val info = event.info ?: return
            val peerId = info.getPropertyString("deviceId") ?: return
            if (peerId == deviceId) return
            val host = info.getPropertyString("lanHost")?.trim()?.takeIf { it.isNotEmpty() }
                ?: preferredHost(info)
                ?: return
            val port = if (info.port > 0) info.port else lanPort
            val name = info.getPropertyString("deviceName") ?: peerId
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
            log.info("peer found: {} at {}:{}", name, host, port)
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        retry?.interrupt()
        retry = null
        runCatching {
            jmdns?.unregisterAllServices()
            jmdns?.close()
        }
        jmdns = null
    }

    companion object {
        const val SERVICE_TYPE = "_atena-sync._tcp.local."
        private val RETRY_DELAYS_MS = longArrayOf(5_000, 15_000, 30_000, 60_000, 120_000)
        private val VIRTUAL_IFACE =
            Regex("""^(docker\d*|br-.+|veth.+|virbr\d*|tun\d*|tap\d*|wg\d*|zt.+)$""", RegexOption.IGNORE_CASE)
    }
}
