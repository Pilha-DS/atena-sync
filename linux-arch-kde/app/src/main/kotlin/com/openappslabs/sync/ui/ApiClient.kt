/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync.ui

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Thin loopback client for the Atena Sync daemon. */
class ApiClient(
    private val baseUrl: String = DEFAULT_BASE
) {
    @Volatile
    var token: String = ""

    private val http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(3))
        .build()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun setup(): SetupResponse = get("/v1/setup", auth = false)

    fun status(): StatusResponse = get("/v1/status", auth = false)

    fun pairStatus(): PairStatusResponse = get("/v1/pair/status", auth = false)

    fun syncHistory(limit: Int = 200): SyncHistoryResponse =
        get("/v1/sync-history?limit=$limit", auth = false)

    fun transports(): TransportsResponse = get("/v1/transports", auth = true)

    fun plans(): TransportPlansResponse = get("/v1/transports/plan", auth = true)

    fun instances(): InstancesListResponse = get("/v1/instances", auth = true)

    fun hub(): HubConfigResponse = get("/v1/hub", auth = true)

    fun pairRequest(deviceId: String): PairActionResponse =
        post("/v1/pair/request", PairDeviceRequest(deviceId), auth = false)

    fun pairAccept(deviceId: String): PairActionResponse =
        post("/v1/pair/accept", PairDeviceRequest(deviceId), auth = false)

    fun pairReject(deviceId: String): PairActionResponse =
        post("/v1/pair/reject", PairDeviceRequest(deviceId), auth = false)

    fun setToken(token: String): TokenUpdateResponse =
        put("/v1/token", TokenUpdateRequest(token), auth = false)

    fun setTransports(body: TransportsUpdateRequest): TransportsResponse =
        put("/v1/transports", body, auth = true)

    fun setHub(url: String, token: String): HubConfigResponse =
        put("/v1/hub", HubConfigRequest(url = url, token = token), auth = true)

    fun ap(peerId: String = ""): ApInfoResponse =
        get("/v1/ap?peer=$peerId", auth = false)

    fun apSettings(): ApSettingsResponse =
        get("/v1/ap/settings", auth = false)

    fun setApSettings(body: ApSettingsRequest): ApSettingsResponse =
        put("/v1/ap/settings", body, auth = false)

    fun apUp(peerId: String = "", channel: Int? = null): ApStatusResponse =
        post("/v1/ap/up?peer=$peerId" + (channel?.let { "&channel=$it" } ?: ""), Unit, auth = false)

    fun apDown(): ApStatusResponse =
        post("/v1/ap/down", Unit, auth = false)

    fun clipboard(since: Long = 0L, limit: Int = 200): ClipboardItemsResponse =
        get("/v1/clipboard?since=$since&limit=$limit", auth = true)

    fun clipboardState(): ClipboardStateResponse =
        get("/v1/clipboard/state", auth = true)

    fun setClipboardPaused(paused: Boolean): ClipboardStateResponse =
        put("/v1/clipboard/pause", ClipboardPauseRequest(paused), auth = true)

    fun reapplyClipboard(itemId: String): ClipboardApplyResponse =
        post("/v1/clipboard/reapply?itemId=$itemId", Unit, auth = true)

    fun clearClipboard(): PairActionResponse =
        post("/v1/clipboard/clear", Unit, auth = true)

    fun publishClipboard(item: ClipboardItemDto): ClipboardPublishResponse =
        post("/v1/clipboard/publish", item, auth = true)

    fun notifications(since: Long = 0L, limit: Int = 200): NotificationItemsResponse =
        get("/v1/notifications?since=$since&limit=$limit", auth = true)

    fun notificationState(): NotificationStateResponse =
        get("/v1/notifications/state", auth = true)

    fun setNotificationPaused(paused: Boolean): NotificationStateResponse =
        put("/v1/notifications/pause", NotificationPauseRequest(paused), auth = true)

    fun reapplyNotification(itemId: String): NotificationApplyResponse =
        post("/v1/notifications/reapply?itemId=$itemId", Unit, auth = true)

    fun clearNotifications(): PairActionResponse =
        post("/v1/notifications/clear", Unit, auth = true)

    private inline fun <reified T> get(path: String, auth: Boolean): T {
        val builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
            .timeout(Duration.ofSeconds(5))
            .GET()
        if (auth && token.isNotBlank()) {
            builder.header("Authorization", "Bearer $token")
        }
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        require(response.statusCode() in 200..299) {
            "GET $path → ${response.statusCode()}: ${response.body()}"
        }
        return json.decodeFromString(response.body())
    }

    private inline fun <reified B, reified T> post(path: String, body: B, auth: Boolean): T {
        val builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
            .timeout(Duration.ofSeconds(8))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json.encodeToString(body)))
        if (auth && token.isNotBlank()) {
            builder.header("Authorization", "Bearer $token")
        }
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        require(response.statusCode() in 200..299) {
            "POST $path → ${response.statusCode()}: ${response.body()}"
        }
        return json.decodeFromString(response.body())
    }

    private inline fun <reified B, reified T> put(path: String, body: B, auth: Boolean): T {
        val builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
            .timeout(Duration.ofSeconds(8))
            .header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString(json.encodeToString(body)))
        if (auth && token.isNotBlank()) {
            builder.header("Authorization", "Bearer $token")
        }
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        require(response.statusCode() in 200..299) {
            "PUT $path → ${response.statusCode()}: ${response.body()}"
        }
        return json.decodeFromString(response.body())
    }

    companion object {
        const val DEFAULT_BASE = "http://127.0.0.1:18765"
    }
}
