/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * In-memory event ring for loopback long-poll consumers.
 * Sequence is process-local (restarts at 1 after daemon restart).
 */
class EventBus(
    private val capacity: Int = 2_000,
    private val json: Json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
) {
    private val seq = AtomicLong(0)
    private val ring = CopyOnWriteArrayList<BusEventDto>()
    private val signal = MutableSharedFlow<Long>(extraBufferCapacity = 64)

    fun emit(type: String, payloadJson: String = ""): BusEventDto {
        val event = BusEventDto(
            id = seq.incrementAndGet(),
            type = type,
            at = System.currentTimeMillis(),
            payload = payloadJson
        )
        ring.add(event)
        while (ring.size > capacity) {
            ring.removeAt(0)
        }
        signal.tryEmit(event.id)
        return event
    }

    fun emitInstance(type: String, instance: InstanceDto) =
        emit(type, json.encodeToString(instance))

    fun emitDevice(type: String, device: DeviceDto) =
        emit(type, json.encodeToString(device))

    fun emitGrant(type: String, grant: GrantDto) =
        emit(type, json.encodeToString(grant))

    fun emitMessage(type: String, message: MessageDto) =
        emit(type, json.encodeToString(message))

    fun since(afterId: Long): List<BusEventDto> =
        ring.filter { it.id > afterId }

    fun nextSince(): Long = seq.get()

    /** Long-poll: return events after [afterId], waiting up to [timeoutMs] if none yet. */
    suspend fun poll(afterId: Long, timeoutMs: Long = 20_000L): EventsResponse {
        val immediate = since(afterId)
        if (immediate.isNotEmpty()) {
            return EventsResponse(events = immediate, nextSince = nextSince())
        }
        withTimeoutOrNull(timeoutMs) {
            signal.first { it > afterId }
        }
        val events = since(afterId)
        return EventsResponse(events = events, nextSince = nextSince())
    }
}
