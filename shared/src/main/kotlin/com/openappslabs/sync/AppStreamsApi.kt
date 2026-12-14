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

import com.openappslabs.atena.sdk.store.PushOutcome
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.utils.io.toByteArray
import java.nio.file.Files

/**
 * `/v1/apps/…` — the universal streams of Atena Protocol v1 on the daemon.
 *
 * The hub exposes the same contract under `/api/v1/apps/…`; both paths are
 * registered here so one app client works against either method by changing
 * only the base URL.
 *
 * `app_id` and `atena_id` are in the path, and the pairing token is the whole
 * authorization: a daemon belongs to one person, so there is no user column.
 */
fun Route.appStreamsRoutes(
    prefix: String,
    database: Database,
    store: AppStreamStore,
    blobs: BlobStore,
    config: Config,
    clipboard: ClipboardService?,
    activity: SyncActivity? = null,
    /** Called after a local write so the daemon replicates it to peers now. */
    onLocalWrite: (() -> Unit)? = null
) {
    route(prefix) {

        /** What this device replicates, for the GUI and for peer negotiation. */
        get {
            if (!authorize(call, database)) return@get
            call.respond(AppStreamListResponse(streams = store.list(500)))
        }

        get("/{appId}/{atenaId}") {
            if (!authorize(call, database)) return@get
            val appId = call.parameters["appId"].orEmpty()
            val atenaId = call.parameters["atenaId"].orEmpty()
            if (!call.validIdentity(appId, atenaId)) return@get

            val etag = store.etag(appId, atenaId)
            if (etag == null) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("stream not found"))
                return@get
            }
            call.response.header(HttpHeaders.ETag, etag)
            call.response.header(HttpHeaders.CacheControl, "no-store")
            if (call.request.header(HttpHeaders.IfNoneMatch)?.contains(etag.removeSurrounding("\"")) == true) {
                call.respond(HttpStatusCode.NotModified)
                return@get
            }
            call.respond(store.read(appId, atenaId)!!)
        }

        post("/{appId}/{atenaId}") {
            if (!authorize(call, database)) return@post
            val appId = call.parameters["appId"].orEmpty()
            val atenaId = call.parameters["atenaId"].orEmpty()
            if (!call.validIdentity(appId, atenaId)) return@post

            val body = call.receive<AppStreamPushRequest>()
            if (body.data == null) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("data is required"))
                return@post
            }
            when (val result = store.push(appId, atenaId, body)) {
                is PushOutcome.Applied -> {
                    recorded(activity, appId, atenaId, pushed = 1, pulled = 0)
                    onLocalWrite?.invoke()
                    call.respond(result.stream)
                }
                is PushOutcome.Ignored -> {
                    recorded(activity, appId, atenaId, pushed = 0, pulled = 1)
                    call.respond(result.stream)
                }
                is PushOutcome.Conflict -> call.respond(
                    HttpStatusCode.Conflict,
                    AppStreamConflictResponse(error = result.reason, snapshot = result.stream)
                )
                PushOutcome.TooLarge ->
                    call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponse("snapshot too large"))
                PushOutcome.Invalid ->
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid contract"))
                PushOutcome.InvalidSecureEnvelope ->
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid secure envelope"))
            }
        }

        delete("/{appId}/{atenaId}") {
            if (!authorize(call, database)) return@delete
            val appId = call.parameters["appId"].orEmpty()
            val atenaId = call.parameters["atenaId"].orEmpty()
            if (!call.validIdentity(appId, atenaId)) return@delete
            val version = call.request.queryParameters["updatedAt"]?.toLongOrNull()
            val removed = store.delete(appId, atenaId, version)
            if (removed == null) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("stream not found"))
                return@delete
            }
            recorded(activity, appId, atenaId, pushed = 1, pulled = 0)
            onLocalWrite?.invoke()
            call.respond(removed)
        }

        route("/{appId}/{atenaId}/blobs") {

            get {
                if (!authorize(call, database)) return@get
                val appId = call.parameters["appId"].orEmpty()
                val atenaId = call.parameters["atenaId"].orEmpty()
                if (!call.validIdentity(appId, atenaId)) return@get
                val includeDeleted = call.request.queryParameters["includeDeleted"] == "1"
                call.respond(
                    AppBlobListResponse(
                        appId = appId,
                        atenaId = atenaId,
                        blobs = store.listBlobs(appId, atenaId, includeDeleted)
                    )
                )
            }

            put("/{name}") {
                if (!authorize(call, database)) return@put
                val appId = call.parameters["appId"].orEmpty()
                val atenaId = call.parameters["atenaId"].orEmpty()
                val name = call.parameters["name"].orEmpty()
                if (!call.validIdentity(appId, atenaId)) return@put
                if (!Identifiers.blobName(name)) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid file name"))
                    return@put
                }
                if (!store.exists(appId, atenaId)) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("stream not found"))
                    return@put
                }
                val bytes = call.receiveChannel().toByteArray()
                if (bytes.isEmpty()) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("empty body"))
                    return@put
                }
                if (bytes.size > config.maxBlobBytes) {
                    call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponse("file too large"))
                    return@put
                }
                val stored = blobs.put(bytes)
                if (stored.isFailure) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(stored.exceptionOrNull()?.message ?: "blob rejected")
                    )
                    return@put
                }
                val hash = stored.getOrThrow()
                val contentType = call.request.header(HttpHeaders.ContentType)
                    ?.take(128)
                    ?.takeIf { runCatching { ContentType.parse(it) }.isSuccess }
                    ?: "application/octet-stream"
                val previous = store.putBlob(appId, atenaId, name, hash, bytes.size.toLong(), contentType)
                if (previous != null && previous != hash) {
                    dropIfUnused(blobs, store, clipboard, previous)
                }
                blobs.collect(referenced = store.referencedBlobHashes() + clipboard?.referencedBlobIds().orEmpty())
                val now = System.currentTimeMillis()
                call.respond(
                    AppBlobDto(
                        appId = appId,
                        atenaId = atenaId,
                        name = name,
                        hash = hash,
                        size = bytes.size.toLong(),
                        contentType = contentType,
                        createdTime = now,
                        updatedTime = now
                    )
                )
            }

            get("/{name}") {
                if (!authorize(call, database)) return@get
                val appId = call.parameters["appId"].orEmpty()
                val atenaId = call.parameters["atenaId"].orEmpty()
                val name = call.parameters["name"].orEmpty()
                if (!call.validIdentity(appId, atenaId)) return@get
                val blob = store.findBlob(appId, atenaId, name)
                if (blob == null) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("file not found"))
                    return@get
                }
                val file = blobs.path(blob.hash)
                if (file == null || !Files.isRegularFile(file)) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("file content missing"))
                    return@get
                }
                call.response.header(HttpHeaders.ETag, "\"${blob.hash}\"")
                call.response.header(HttpHeaders.CacheControl, "no-store")
                if (call.request.header(HttpHeaders.IfNoneMatch)?.contains(blob.hash) == true) {
                    call.respond(HttpStatusCode.NotModified)
                    return@get
                }
                call.respondFile(file.toFile())
            }

            head("/{name}") {
                if (!authorize(call, database)) return@head
                val appId = call.parameters["appId"].orEmpty()
                val atenaId = call.parameters["atenaId"].orEmpty()
                val name = call.parameters["name"].orEmpty()
                if (!call.validIdentity(appId, atenaId)) return@head
                val blob = store.findBlob(appId, atenaId, name)
                if (blob == null) {
                    call.respond(HttpStatusCode.NotFound)
                    return@head
                }
                call.response.header(HttpHeaders.ETag, "\"${blob.hash}\"")
                call.response.header(HttpHeaders.ContentLength, blob.size.toString())
                call.response.header(HttpHeaders.ContentType, blob.contentType)
                call.respond(HttpStatusCode.OK)
            }

            delete("/{name}") {
                if (!authorize(call, database)) return@delete
                val appId = call.parameters["appId"].orEmpty()
                val atenaId = call.parameters["atenaId"].orEmpty()
                val name = call.parameters["name"].orEmpty()
                if (!call.validIdentity(appId, atenaId)) return@delete
                val hash = store.deleteBlob(appId, atenaId, name)
                if (hash == null) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("file not found"))
                    return@delete
                }
                dropIfUnused(blobs, store, clipboard, hash)
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

/** Frees the bytes only when no name — app or clipboard — still points at [hash]. */
private fun dropIfUnused(
    blobs: BlobStore,
    store: AppStreamStore,
    clipboard: ClipboardService?,
    hash: String
) {
    if (store.blobReferenced(hash)) return
    if (clipboard?.referencedBlobIds()?.contains(hash) == true) return
    blobs.remove(hash)
}

private suspend fun ApplicationCall.validIdentity(appId: String, atenaId: String): Boolean {
    val problem = when {
        !Identifiers.appId(appId) -> "invalid app_id"
        !Identifiers.atenaId(atenaId) -> "invalid atena_id"
        else -> null
    }
    if (problem != null) {
        respond(HttpStatusCode.BadRequest, ErrorResponse(problem))
        return false
    }
    return true
}

/** Local apps show up on the status page under their stream, like the legacy ones. */
private fun recorded(
    activity: SyncActivity?,
    appId: String,
    atenaId: String,
    pushed: Int,
    pulled: Int
) {
    activity?.recordApp(
        stream = "app:$appId/$atenaId",
        deviceId = "local",
        deviceName = "app local",
        pushed = pushed,
        pulled = pulled
    )
}
