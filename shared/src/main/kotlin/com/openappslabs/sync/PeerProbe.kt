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

import com.openappslabs.atena.sdk.discovery.httpBaseUrl
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

/**
 * Answers the reverse half of a peer probe.
 *
 * A one-way ping only proves "I reach you". When a peer announces itself we
 * call it back over the same port, so an asymmetric firewall (common on
 * desktop: outbound allowed, inbound blocked) shows up as a failed inbound
 * direction instead of a silent hole in the audit.
 */
class PeerProbe(
    private val deviceId: () -> String,
    private val deviceName: () -> String
) {
    private val log = LoggerFactory.getLogger(PeerProbe::class.java)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val http = HttpClient(CIO) {
        expectSuccess = false
        install(ContentNegotiation) { json(json) }
        install(HttpTimeout) {
            connectTimeoutMillis = 800
            requestTimeoutMillis = 2_000
            socketTimeoutMillis = 2_000
        }
    }

    /** Calls the requester back; returns (reachable, latencyMs). */
    suspend fun callBack(
        host: String,
        port: Int,
        token: String,
        timeoutMs: Long = 1_500
    ): Pair<Boolean, Long> {
        val started = System.nanoTime()
        val ok = runCatching {
            val response = http.post("${httpBaseUrl(host, port)}/v1/peer/probe") {
                timeout {
                    connectTimeoutMillis = 800
                    requestTimeoutMillis = timeoutMs
                }
                if (token.isNotBlank()) {
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
                contentType(ContentType.Application.Json)
                setBody(
                    ProbeRequest(
                        fromDeviceId = deviceId(),
                        fromDeviceName = deviceName(),
                        reverse = false,
                        at = System.currentTimeMillis()
                    )
                )
            }
            response.status.value in 200..299
        }.getOrElse {
            log.debug("reverse probe to {}:{} failed: {}", host, port, it.message)
            false
        }
        return ok to (System.nanoTime() - started) / 1_000_000L
    }

    fun close() {
        http.close()
    }
}
