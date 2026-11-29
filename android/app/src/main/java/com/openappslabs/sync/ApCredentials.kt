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

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class ApCredentials(
    val ssid: String,
    val psk: String,
    val hidden: Boolean = true
)

/**
 * Derives a private AP identity from the pairing token and the two device ids.
 *
 * Both sides compute the same SSID + WPA3 passphrase, so the peer joins
 * without anyone typing a password. Nothing is broadcast in cleartext: the
 * passphrase only exists on paired devices, and the SSID is unique per pair
 * (a neighbour cannot guess it from the product name).
 *
 * WPA passphrases must be 8..63 characters, so the derived secret is 32 hex
 * characters (128 bits) rather than the full 64-char hex PSK.
 */
object ApIdentity {

    fun derive(pairingToken: String, deviceA: String, deviceB: String): ApCredentials {
        val pair = pairKey(deviceA, deviceB)
        val ssidSuffix = hex(hmac(pairingToken, "atena-ap-ssid|$pair")).take(6)
        val psk = hex(hmac(pairingToken, "atena-ap-psk|$pair")).take(32)
        return ApCredentials(ssid = "atena-$ssidSuffix", psk = psk)
    }

    /** Stable public identifier of the pair, safe to show in logs. */
    fun pairId(pairingToken: String, deviceA: String, deviceB: String): String =
        hex(hmac(pairingToken, "atena-ap-pair|${pairKey(deviceA, deviceB)}")).take(8)

    private fun pairKey(deviceA: String, deviceB: String): String =
        listOf(deviceA.trim(), deviceB.trim())
            .filter { it.isNotBlank() }
            .sorted()
            .joinToString(":")

    private fun hmac(secret: String, message: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(message.toByteArray(Charsets.UTF_8))
    }

    private fun hex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return out.toString()
    }

    private const val HEX = "0123456789abcdef"
}

/**
 * Shareable join link, e.g.
 *
 * `atena-sync://join?ssid=atena-1a2b3c&psk=…&token=…&host=10.42.0.1&port=18766`
 *
 * Opening it on Android adopts the pairing token and registers the hidden AP
 * as a Wi‑Fi suggestion — no typing. **Treat the link like a password:** it
 * carries the pairing token, so anyone with it can join the pair.
 */
data class ApLinkData(
    val ssid: String,
    val psk: String,
    val token: String,
    val host: String,
    val port: Int,
    val peerId: String = ""
)

object ApLink {
    const val SCHEME = "atena-sync"
    const val HOST = "join"

    fun build(creds: ApCredentials, token: String, host: String, port: Int, peerId: String = ""): String {
        val params = buildList {
            add("ssid=" + enc(creds.ssid))
            add("psk=" + enc(creds.psk))
            add("token=" + enc(token))
            if (host.isNotBlank()) add("host=" + enc(host))
            add("port=$port")
            if (peerId.isNotBlank()) add("peer=" + enc(peerId))
        }
        return "$SCHEME://$HOST?" + params.joinToString("&")
    }

    /** Parses a join URI; returns null when required fields are missing. */
    fun parse(raw: String?): ApLinkData? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        val query = value.substringAfter('?', missingDelimiterValue = "")
        if (query.isEmpty()) return null
        val params = query.split('&')
            .mapNotNull { part ->
                val key = part.substringBefore('=', "").trim()
                if (key.isEmpty()) null else key to dec(part.substringAfter('=', ""))
            }
            .toMap()
        val ssid = params["ssid"].orEmpty()
        val psk = params["psk"].orEmpty()
        if (ssid.isBlank() || psk.length < 8) return null
        return ApLinkData(
            ssid = ssid,
            psk = psk,
            token = params["token"].orEmpty(),
            host = params["host"].orEmpty(),
            port = params["port"]?.toIntOrNull() ?: DEFAULT_LAN_PORT,
            peerId = params["peer"].orEmpty()
        )
    }

    private fun enc(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8")

    private fun dec(value: String): String =
        runCatching { java.net.URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
}
