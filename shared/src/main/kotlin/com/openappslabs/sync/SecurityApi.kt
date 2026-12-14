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

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable

@Serializable
data class SyncHandshakeOfferRequest(val peerDeviceId: String = "")

@Serializable
data class SyncHandshakeOfferResponse(
    val offer: com.openappslabs.atena.security.HandshakeOffer =
        com.openappslabs.atena.security.HandshakeOffer()
)

@Serializable
data class SyncHandshakeAcceptRequest(
    val offer: com.openappslabs.atena.security.HandshakeOffer =
        com.openappslabs.atena.security.HandshakeOffer()
)

fun Route.syncSecurityRoutes(
    prefix: String,
    database: Database,
    security: SyncSecurity
) {
    route(prefix) {
        get("/status") {
            if (!authorize(call, database)) return@get
            call.respond(security.status())
        }
        get("/records") {
            if (!authorize(call, database)) return@get
            call.respond(SyncSecurityRecordsResponse(records = security.records(call.request.queryParameters["kind"])))
        }
        post("/records") {
            if (!authorize(call, database)) return@post
            val body = call.receive<SyncSecurityRecordDto>()
            if (security.putRecord(body)) {
                call.respond(HttpStatusCode.OK, mapOf("stored" to true))
            } else {
                call.respond(HttpStatusCode.Conflict, ErrorResponse("security record conflict"))
            }
        }
        post("/handshake/offer") {
            if (!authorize(call, database)) return@post
            val body = call.receive<SyncHandshakeOfferRequest>()
            val offer = runCatching { security.createOffer(body.peerDeviceId) }.getOrNull()
            if (offer == null) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("peerDeviceId is required"))
            } else {
                call.respond(SyncHandshakeOfferResponse(offer = offer))
            }
        }
        post("/handshake/accept") {
            if (!authorize(call, database)) return@post
            val body = call.receive<SyncHandshakeAcceptRequest>()
            val result = runCatching { security.acceptOffer(body.offer) }
            result.fold(
                onSuccess = { (accept, channel) ->
                    call.respond(SyncHandshakeAcceptedDto(accept = accept, channel = channel))
                },
                onFailure = { call.respond(HttpStatusCode.Conflict, ErrorResponse(it.message ?: "handshake rejected")) }
            )
        }
        post("/handshake/complete") {
            if (!authorize(call, database)) return@post
            val body = call.receive<SyncHandshakeCompleteRequest>()
            val result = runCatching { security.completeOffer(body.offer, body.accept) }
            result.fold(
                onSuccess = { call.respond(it) },
                onFailure = { call.respond(HttpStatusCode.Conflict, ErrorResponse(it.message ?: "handshake rejected")) }
            )
        }
    }
}
