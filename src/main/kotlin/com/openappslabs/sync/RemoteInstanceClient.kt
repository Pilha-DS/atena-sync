/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

@Serializable
data class InstancesListResponse(
    val instances: List<InstanceDto> = emptyList()
)

/**
 * Pulls a peer's local instance catalog so discover_instances can include remotes.
 */
class RemoteInstanceClient(
    private val database: Database,
    private val instances: InstanceRegistry,
    private val scope: CoroutineScope,
    private val http: HttpClient = defaultHttp()
) {
    private val log = LoggerFactory.getLogger(RemoteInstanceClient::class.java)

    fun refreshAsync(peer: DiscoveredPeer) {
        scope.launch(Dispatchers.IO) {
            runCatching { refresh(peer) }
                .onFailure { log.debug("instance refresh {}: {}", peer.deviceId, it.message) }
        }
    }

    suspend fun refresh(peer: DiscoveredPeer) {
        if (peer.host.isBlank() || peer.port <= 0) return
        val response = http.get("${peer.baseUrl()}/v1/instances") {
            timeout { requestTimeoutMillis = 5_000 }
            header(HttpHeaders.Authorization, "Bearer ${database.authToken()}")
        }
        if (response.status != HttpStatusCode.OK) return
        val body = response.body<InstancesListResponse>()
        val stamped = body.instances.map {
            it.copy(deviceId = peer.deviceId.ifBlank { it.deviceId })
        }
        instances.putRemote(peer.deviceId, stamped)
    }

    companion object {
        private fun defaultHttp(): HttpClient {
            val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
            return HttpClient(CIO) {
                expectSuccess = false
                install(ContentNegotiation) { json(json) }
                install(HttpTimeout) {
                    connectTimeoutMillis = 3_000
                    requestTimeoutMillis = 5_000
                }
            }
        }
    }
}
