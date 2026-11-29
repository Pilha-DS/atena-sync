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
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

@Serializable
data class ApStateFile(
    val ssid: String = "",
    val channel: Int = 0,
    val iface: String = "",
    val sta: String = "",
    val subnet: String = "10.42.0",
    val hidden: Boolean = true
)

@Serializable
data class ApStatus(
    val implemented: Boolean = true,
    val active: Boolean = false,
    /** `host` when we created the AP; `client` when we joined a peer's AP. */
    val role: String = "none",
    val ssid: String = "",
    val channel: Int = 0,
    val interfaceName: String = "",
    val host: String = "",
    val reason: String = ""
)

/**
 * Brings up a concurrent AP on the same radio as the current station, so the
 * host keeps its own internet while serving a private network to paired
 * devices (relay / NAT). Linux only; needs root.
 *
 * The MT7921 and most modern chips accept `AP + STA` only on the same channel.
 * DFS channels cannot run an AP on this driver, so [up] refuses with a clear
 * reason instead of bringing up a silent, beacon-less interface.
 */
class ApManager(private val dataDir: Path) {

    private val log = LoggerFactory.getLogger(ApManager::class.java)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }

    /** True when this process wrote the NM drop-in, so only it removes it. */
    @Volatile
    private var createdNmDropIn = false

    private val stateFile: Path get() = dataDir.resolve("ap.json")
    private val confFile: Path get() = dataDir.resolve("hostapd.conf")
    private val hostapdPid: Path get() = dataDir.resolve("hostapd.pid")
    private val dnsmasqPid: Path get() = dataDir.resolve("dnsmasq.pid")
    private val hostapdLog: Path get() = dataDir.resolve("hostapd.log")
    private val dnsmasqLog: Path get() = dataDir.resolve("dnsmasq.log")
    /** Read by [ApPeerProbe] to find clients on the private AP. */
    val leaseFile: Path get() = dataDir.resolve("dhcp.leases")

    fun status(): ApStatus {
        if (!isLinux()) {
            return ApStatus(implemented = false, reason = "AP local só no Linux")
        }
        val state = readState()
        val alive = isHostapdAlive()
        return ApStatus(
            implemented = true,
            active = alive,
            role = if (alive) ROLE_HOST else ROLE_NONE,
            ssid = state?.ssid.orEmpty(),
            channel = state?.channel ?: 0,
            interfaceName = state?.iface.orEmpty(),
            host = if (alive) "$DEFAULT_SUBNET.1" else "",
            reason = if (alive) "" else "AP parado"
        )
    }

    /**
     * Joins the access point the **peer** hosts (PC → phone hotspot, or the
     * reverse on Android). Desktop keeps the station interface as it is, so
     * this only uses NetworkManager; it never touches hostapd.
     */
    fun join(ssid: String, psk: String): ApStatus {
        if (!isLinux()) {
            return ApStatus(implemented = false, role = ROLE_NONE, reason = "AP local só no Linux")
        }
        if (ssid.isBlank() || psk.isBlank()) {
            return ApStatus(implemented = true, role = ROLE_NONE, reason = "ssid/psk vazios")
        }
        if (!commandExists("nmcli")) {
            return ApStatus(
                implemented = true,
                role = ROLE_NONE,
                reason = "nmcli não encontrado — instale NetworkManager"
            )
        }
        val result = run(
            listOf("nmcli", "--wait", "20", "device", "wifi", "connect", ssid, "password", psk),
            timeoutSec = 30
        )
        if (!result.ok) {
            return ApStatus(
                implemented = true,
                role = ROLE_NONE,
                reason = "nmcli falhou: ${result.out.take(300)}"
            )
        }
        val gateway = run(listOf("nmcli", "-g", "IP4.GATEWAY", "device", "show", "--active"))
            .out.lines().map { it.trim() }.firstOrNull { it.matches(Regex("""\d+\.\d+\.\d+\.\d+""")) }
        log.info("joined AP {} gateway={}", ssid, gateway)
        return ApStatus(
            implemented = true,
            active = true,
            role = ROLE_CLIENT,
            ssid = ssid,
            interfaceName = findStationInterface().orEmpty(),
            host = gateway.orEmpty(),
            reason = ""
        )
    }

    fun up(creds: ApCredentials, channelOverride: Int? = null): ApStatus {
        if (!isLinux()) return ApStatus(implemented = false, reason = "AP local só no Linux")
        // Fail fast with a package name instead of a generic "hostapd falhou"
        // when the distro tool is absent. Nothing is installed automatically.
        val missing = missingApTools()
        if (missing.isNotEmpty()) {
            val packages = missing.mapNotNull { TOOL_PACKAGES[it] }.distinct()
            return ApStatus(
                implemented = true,
                reason = "faltam ferramentas do sistema: ${missing.joinToString(", ")} — " +
                    "instale com: sudo pacman -S --needed ${packages.joinToString(" ")}"
            )
        }
        if (!isRoot()) {
            return ApStatus(
                implemented = true,
                reason = "precisa root: rode 'atena-sync ap up' com sudo/pkexec"
            )
        }
        val sta = findStationInterface()
            ?: return ApStatus(implemented = true, reason = "nenhuma interface Wi‑Fi em modo cliente")
        val phy = phyOf(sta)
            ?: return ApStatus(implemented = true, reason = "não encontrei o phy de $sta")

        if (status().active) down()

        val staChannel = currentChannel(sta)
        val channel = channelOverride ?: staChannel
            ?: return ApStatus(implemented = true, reason = "não consegui ler o canal de $sta")
        if (channelOverride == null && isDfs(channel)) {
            return ApStatus(
                implemented = true,
                reason = "canal $channel é DFS e este driver não sobe AP em DFS; " +
                    "conecte a $sta em 2.4 GHz (ou canal não-DFS) e tente de novo"
            )
        }
        val hwMode = if (channel > 14) "a" else "g"

        markInterfaceUnmanaged()

        run(listOf("iw", "dev", AP_IFACE, "del"))
        val created = run(listOf("iw", "phy", phy, "interface", "add", AP_IFACE, "type", "__ap"))
        if (!created.ok && !created.out.contains("File exists")) {
            return ApStatus(implemented = true, reason = "iw interface add falhou: ${created.out.take(200)}")
        }
        run(listOf("ip", "link", "set", AP_IFACE, "up"))

        writeHostapdConf(creds, channel, hwMode)
        Files.deleteIfExists(hostapdLog)
        val started = run(
            listOf("hostapd", "-B", "-P", hostapdPid.toString(), confFile.toString()),
            timeoutSec = 20
        )
        if (!started.ok || !isHostapdAlive()) {
            val why = runCatching { Files.readString(hostapdLog) }.getOrDefault(started.out)
                .lines().lastOrNull { it.isNotBlank() }.orEmpty()
            cleanupInterface()
            return ApStatus(implemented = true, reason = "hostapd falhou: ${why.take(300)}")
        }

        val host = "$DEFAULT_SUBNET.1"
        run(listOf("ip", "addr", "replace", "$host/24", "dev", AP_IFACE))
        startDnsmasq(host)
        run(listOf("sysctl", "-q", "-w", "net.ipv4.ip_forward=1"))
        applyFirewall(sta, host)

        val state = ApStateFile(
            ssid = creds.ssid,
            channel = channel,
            iface = AP_IFACE,
            sta = sta,
            hidden = creds.hidden
        )
        runCatching { Files.writeString(stateFile, json.encodeToString(ApStateFile.serializer(), state)) }
        log.info("AP up: ssid={} channel={} iface={} -> {}", creds.ssid, channel, AP_IFACE, host)
        return ApStatus(
            implemented = true,
            active = true,
            role = ROLE_HOST,
            ssid = creds.ssid,
            channel = channel,
            interfaceName = AP_IFACE,
            host = host
        )
    }

    fun down(): ApStatus {
        if (!isLinux()) return ApStatus(implemented = false, reason = "AP local só no Linux")
        if (!isRoot()) {
            return ApStatus(implemented = true, reason = "precisa root para derrubar o AP")
        }
        val state = readState()
        killPidFile(hostapdPid)
        killPidFile(dnsmasqPid)
        if (state != null) removeFirewall(state.sta, "$DEFAULT_SUBNET.1")
        cleanupInterface()
        clearInterfaceUnmanaged()
        runCatching { Files.deleteIfExists(stateFile) }
        log.info("AP down")
        return ApStatus(implemented = true, active = false, role = ROLE_NONE, reason = "AP parado")
    }

    /** True when joining/creating the AP would drop the current Wi‑Fi. */
    fun dropsStation(): Boolean = false

    // --- hostapd / dnsmasq -------------------------------------------------

    private fun writeHostapdConf(creds: ApCredentials, channel: Int, hwMode: String) {
        val country = System.getenv("ATENA_AP_COUNTRY")?.trim()?.takeIf { it.length == 2 } ?: "BR"
        val conf = buildString {
            appendLine("# generated by atena-sync ap up — do not edit")
            appendLine("interface=$AP_IFACE")
            appendLine("driver=nl80211")
            appendLine("ssid=${creds.ssid}")
            appendLine("hw_mode=$hwMode")
            appendLine("channel=$channel")
            appendLine("country_code=$country")
            appendLine("ieee80211d=1")
            appendLine("ieee80211n=1")
            if (hwMode == "a") {
                appendLine("ieee80211ac=1")
                appendLine("ieee80211h=1")
            }
            if (creds.hidden) {
                appendLine("ignore_broadcast_ssid=1")
            }
            appendLine("wpa=2")
            appendLine("wpa_key_mgmt=SAE WPA-PSK")
            appendLine("wpa_pairwise=CCMP")
            appendLine("rsn_pairwise=CCMP")
            appendLine("ieee80211w=1")
            appendLine("sae_password=${creds.psk}")
            appendLine("wpa_passphrase=${creds.psk}")
            appendLine("auth_algs=1")
            appendLine("wmm_enabled=1")
            appendLine("logger_syslog=-1")
            appendLine("logger_stdout=-1")
            appendLine("logger_stdout_level=1")
        }
        Files.writeString(confFile, conf)
    }

    private fun startDnsmasq(host: String) {
        killPidFile(dnsmasqPid)
        val pid = run(
            listOf(
                "dnsmasq",
                "--conf-file=",
                "--interface=$AP_IFACE",
                "--bind-interfaces",
                "--dhcp-range=$DEFAULT_SUBNET.10,$DEFAULT_SUBNET.250,1h",
                "--dhcp-option=3,$host",
                "--dhcp-option=6,1.1.1.1,8.8.8.8",
                "--dhcp-leasefile=$leaseFile",
                "--listen-address=$host",
                "--pid-file=$dnsmasqPid",
                "--log-facility=$dnsmasqLog"
            ),
            timeoutSec = 10
        )
        if (!pid.ok) {
            log.warn("dnsmasq falhou: {}", pid.out.take(200))
        }
    }

    // --- firewall / NAT ----------------------------------------------------

    private fun applyFirewall(sta: String, host: String) {
        val hasUfwInput = run(listOf("iptables", "-S", "ufw-user-input")).ok
        val hasUfwForward = run(listOf("iptables", "-S", "ufw-user-forward")).ok
        val inputChain = if (hasUfwInput) "ufw-user-input" else "INPUT"
        val forwardChain = if (hasUfwForward) "ufw-user-forward" else "FORWARD"

        removeFirewall(sta, host)
        run(listOf("iptables", "-I", inputChain, "-i", AP_IFACE, "-j", "ACCEPT"))
        run(listOf("iptables", "-I", forwardChain, "-i", AP_IFACE, "-o", sta, "-j", "ACCEPT"))
        run(
            listOf(
                "iptables", "-I", forwardChain, "-i", sta, "-o", AP_IFACE,
                "-m", "conntrack", "--ctstate", "ESTABLISHED,RELATED", "-j", "ACCEPT"
            )
        )
        run(listOf("iptables", "-t", "nat", "-I", "POSTROUTING", "-s", "$DEFAULT_SUBNET.0/24", "-o", sta, "-j", "MASQUERADE"))
    }

    private fun removeFirewall(sta: String, host: String) {
        val chains = listOf("ufw-user-input", "INPUT", "ufw-user-forward", "FORWARD")
        for (chain in chains) {
            run(listOf("iptables", "-D", chain, "-i", AP_IFACE, "-j", "ACCEPT"))
            run(listOf("iptables", "-D", chain, "-i", AP_IFACE, "-o", sta, "-j", "ACCEPT"))
            run(
                listOf(
                    "iptables", "-D", chain, "-i", sta, "-o", AP_IFACE,
                    "-m", "conntrack", "--ctstate", "ESTABLISHED,RELATED", "-j", "ACCEPT"
                )
            )
        }
        run(listOf("iptables", "-t", "nat", "-D", "POSTROUTING", "-s", "$DEFAULT_SUBNET.0/24", "-o", sta, "-j", "MASQUERADE"))
    }

    // --- helpers -----------------------------------------------------------

    private fun cleanupInterface() {
        run(listOf("iw", "dev", AP_IFACE, "del"))
    }

    /**
     * NetworkManager grabs any new interface and takes it down mid-hostapd.
     * A tiny drop-in keeps `atena-*` out of NM. When the distribution ships
     * that file (package-owned), leave it alone: rewriting or deleting it
     * would fight pacman.
     */
    private fun markInterfaceUnmanaged() {
        val conf = java.nio.file.Paths.get("/etc/NetworkManager/conf.d/99-atena-ap.conf")
        if (!Files.isDirectory(conf.parent)) return
        if (Files.exists(conf)) {
            run(listOf("nmcli", "general", "reload", "conf"))
            return
        }
        runCatching {
            Files.writeString(
                conf,
                "[keyfile]\nunmanaged-devices=interface-name:atena-*;interface-name:p2p-dev-atena-*\n"
            )
            createdNmDropIn = true
        }
        run(listOf("nmcli", "general", "reload", "conf"))
    }

    /** Removes the drop-in only when this process created it. */
    private fun clearInterfaceUnmanaged() {
        val conf = java.nio.file.Paths.get("/etc/NetworkManager/conf.d/99-atena-ap.conf")
        if (createdNmDropIn) {
            runCatching { Files.deleteIfExists(conf) }
            createdNmDropIn = false
            run(listOf("nmcli", "general", "reload", "conf"))
        }
    }

    private fun isHostapdAlive(): Boolean {
        if (!Files.exists(hostapdPid)) return false
        val pid = runCatching { Files.readString(hostapdPid).trim().toLong() }.getOrNull() ?: return false
        return runCatching { ProcessHandle.of(pid).map { it.isAlive }.orElse(false) }.getOrDefault(false)
    }

    private fun killPidFile(file: Path) {
        if (!Files.exists(file)) return
        val pid = runCatching { Files.readString(file).trim().toLong() }.getOrNull()
        if (pid != null) {
            runCatching { ProcessHandle.of(pid).ifPresent { it.destroy() } }
            Thread.sleep(300)
            runCatching { ProcessHandle.of(pid).ifPresent { if (it.isAlive) it.destroyForcibly() } }
        }
        runCatching { Files.deleteIfExists(file) }
    }

    private fun readState(): ApStateFile? =
        runCatching {
            if (!Files.exists(stateFile)) null
            else json.decodeFromString(ApStateFile.serializer(), Files.readString(stateFile))
        }.getOrNull()

    private fun isRoot(): Boolean =
        runCatching { run(listOf("id", "-u")).out.trim() == "0" }.getOrDefault(false)

    private fun isLinux(): Boolean =
        System.getProperty("os.name").lowercase().contains("linux")

    private fun findStationInterface(): String? {
        val out = run(listOf("iw", "dev")).out
        var pending: String? = null
        for (line in out.lines()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("Interface ")) {
                pending = trimmed.removePrefix("Interface ").trim()
            } else if (trimmed.startsWith("type ") && pending != null) {
                val type = trimmed.removePrefix("type ").trim()
                if (type == "managed" && pending != AP_IFACE) return pending
                pending = null
            }
        }
        return null
    }

    private fun phyOf(iface: String): String? =
        Regex("""wiphy (\d+)""")
            .find(run(listOf("iw", "dev", iface, "info")).out)
            ?.groupValues?.getOrNull(1)
            ?.let { "phy$it" }

    private fun currentChannel(iface: String): Int? =
        Regex("""channel (\d+)""")
            .find(run(listOf("iw", "dev", iface, "info")).out)
            ?.groupValues?.getOrNull(1)
            ?.toIntOrNull()

    private fun isDfs(channel: Int): Boolean =
        channel in 52..64 || channel in 100..144

    private data class CmdResult(val ok: Boolean, val out: String)

    /** Required distro tools for the private AP, in the order they are used. */
    private fun missingApTools(): List<String> =
        REQUIRED_AP_TOOLS.filterNot { tool -> commandExists(tool) }

    /** `command -v` so PATH lookup matches what the shell (and sudo) would use. */
    private fun commandExists(tool: String): Boolean = runCatching {
        val process = ProcessBuilder("sh", "-c", "command -v $tool").redirectErrorStream(true).start()
        val finished = process.waitFor(3, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        finished && process.exitValue() == 0
    }.getOrDefault(false)

    private fun run(command: List<String>, timeoutSec: Long = 8): CmdResult {
        return runCatching {
            val process = ProcessBuilder(command)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText()
            val finished = process.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) process.destroyForcibly()
            CmdResult(finished && process.exitValue() == 0, output.trim())
        }.getOrElse { CmdResult(false, it.message.orEmpty()) }
    }

    companion object {
        const val AP_IFACE = "atena-ap"
        const val DEFAULT_SUBNET = "10.42.0"

        /** Role values in [ApStatus.role]. */
        const val ROLE_NONE = "none"
        const val ROLE_HOST = "host"
        const val ROLE_CLIENT = "client"

        /** Gateway the paired device gets once it joins the private AP. */
        fun hostAddress(): String = "$DEFAULT_SUBNET.1"

        /** Binaries `ap up` shells out to; never bundled in the build. */
        private val REQUIRED_AP_TOOLS = listOf("ip", "iw", "hostapd", "dnsmasq", "iptables", "sysctl")

        /** tool → Arch package, used only to build the install hint. */
        private val TOOL_PACKAGES = mapOf(
            "ip" to "iproute2",
            "iw" to "iw",
            "hostapd" to "hostapd",
            "dnsmasq" to "dnsmasq",
            "iptables" to "iptables",
            "sysctl" to "procps-ng"
        )
    }
}
