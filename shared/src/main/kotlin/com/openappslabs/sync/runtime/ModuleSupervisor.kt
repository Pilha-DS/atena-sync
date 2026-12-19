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

package com.openappslabs.sync.runtime

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coordinates lifecycle of [RuntimeModule]s:
 *  - activates dependencies in order, once (concurrent callers share the start);
 *  - never stops a module with in-flight usage;
 *  - keeps a warm STANDBY window before stopping an idle on-demand module;
 *  - isolates failures with backoff, without taking the core down.
 *
 * Configuration gates are re-evaluated only when [refresh] is called or when a
 * demand wake happens, so the idle monitor does not poll the database.
 */
class ModuleSupervisor(
    private val scope: CoroutineScope,
    modules: List<RuntimeModule>,
    private val monitorIntervalMs: Long = 1_000L,
    private val stopTimeoutMs: Long = 5_000L
) {
    private val log = LoggerFactory.getLogger(ModuleSupervisor::class.java)
    private val entries = LinkedHashMap<String, Entry>()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var started = false

    @Volatile
    private var shuttingDown = false

    private var monitorJob: Job? = null

    init {
        for (module in modules) {
            require(module.id.isNotBlank()) { "module id must not be blank" }
            check(entries.put(module.id, Entry(module)) == null) {
                "duplicate module id: ${module.id}"
            }
        }
    }

    private inner class Entry(val module: RuntimeModule) {
        val lock = Mutex()
        val holds: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val inFlight = AtomicInteger(0)

        @Volatile
        var state: ModuleState = ModuleState.STOPPED

        @Volatile
        var reason: String = ""

        @Volatile
        var knownEnabled: Boolean = true

        @Volatile
        var lastActivatedAt: Long = 0L

        @Volatile
        var lastUsedAt: Long = 0L

        @Volatile
        var activations: Int = 0

        @Volatile
        var lastError: String = ""

        @Volatile
        var failures: Int = 0

        @Volatile
        var retryAt: Long = 0L

        @Volatile
        var oneShotDone: Boolean = false

        fun touch(now: Long = System.currentTimeMillis()) {
            lastUsedAt = now
        }
    }

    /** Starts the monitor loop and activates configured modules. */
    fun start() {
        if (started) return
        started = true
        monitorJob = scope.launch {
            var forceConfig = true
            while (isActive && !shuttingDown) {
                runCatching { evaluate(forceConfig) }
                    .onFailure { log.debug("module supervisor evaluation failed: {}", it.message) }
                forceConfig = false
                val woken = if (needsTimedEvaluation()) {
                    withTimeoutOrNull(monitorIntervalMs) { wake.receive() }
                } else {
                    // Nothing active or waiting on a timer: sleep until a demand,
                    // config change or transition wakes us instead of polling idle.
                    wake.receive()
                }
                if (woken != null) forceConfig = true
            }
        }
    }

    /**
     * Re-evaluates configuration gates. Call after DB/config/transport changes.
     * Non-blocking: transitions run on the supervisor scope.
     */
    fun refresh() {
        wake.trySend(Unit)
    }

    /** Broadcasts a demand event to on-demand modules whose policy listens to it. */
    fun signal(source: DemandSource) {
        for (entry in entries.values) {
            val policy = entry.module.policy as? ActivationPolicy.OnDemand ?: continue
            if (source !in policy.sources) continue
            wake(entry.module.id, source)
        }
    }

    /**
     * Wakes one module for a demand event. Returns false when the module is
     * unknown or disabled by configuration.
     */
    fun wake(id: String, source: DemandSource = DemandSource.MANUAL): Boolean {
        val entry = entries[id] ?: return false
        val enabled = isEnabled(entry.module)
        entry.knownEnabled = enabled
        if (!enabled) return false
        entry.touch()
        scope.launch {
            try {
                runCatching { startWithDeps(id, source.name, HashSet()) }
                    .onFailure { log.debug("module {} wake failed: {}", id, it.message) }
            } finally {
                wake.trySend(Unit)
            }
        }
        return true
    }

    /**
     * Keeps a module active while a long-lived condition holds (peer available,
     * hub configured, capture enabled). Multiple holds may coexist.
     */
    fun hold(id: String, token: String, source: DemandSource = DemandSource.MANUAL) {
        val entry = entries[id] ?: return
        val enabled = isEnabled(entry.module)
        entry.knownEnabled = enabled
        if (!enabled) return
        entry.holds.add(token)
        entry.touch()
        scope.launch {
            try {
                runCatching { startWithDeps(id, source.name, HashSet()) }
                    .onFailure { log.debug("module {} hold start failed: {}", id, it.message) }
            } finally {
                wake.trySend(Unit)
            }
        }
    }

    /** Releases one hold; the module stops after the idle hysteresis window. */
    fun release(id: String, token: String) {
        val entry = entries[id] ?: return
        entry.holds.remove(token)
        entry.touch()
        wake.trySend(Unit)
    }

    /**
     * Activates the module (and its dependencies) and marks it used.
     * Returns null when the module is unknown, disabled, or failed to start.
     */
    suspend fun touch(id: String, source: DemandSource = DemandSource.REQUEST): RuntimeModule? {
        val entry = entries[id] ?: return null
        val enabled = isEnabled(entry.module)
        entry.knownEnabled = enabled
        if (!enabled) return null
        val ok = startWithDeps(id, source.name, HashSet())
        if (!ok) return null
        val now = System.currentTimeMillis()
        entry.lastUsedAt = now
        wake.trySend(Unit)
        return entry.module
    }

    /** Alias used by callers that need the module handle and fail loudly. */
    suspend fun require(id: String, source: DemandSource = DemandSource.MANUAL): RuntimeModule? =
        touch(id, source)

    /**
     * Activates the module, runs [block] while accounting it as in-flight, and
     * releases the accounting afterwards. Returns null when the module is
     * unavailable.
     */
    suspend fun <T> withModule(
        id: String,
        source: DemandSource = DemandSource.REQUEST,
        block: suspend (RuntimeModule) -> T
    ): T? {
        val module = touch(id, source) ?: return null
        val entry = entries[id] ?: return null
        entry.inFlight.incrementAndGet()
        return try {
            entry.touch()
            block(module)
        } finally {
            entry.inFlight.decrementAndGet()
            wake.trySend(Unit)
        }
    }

    fun isEnabled(id: String): Boolean {
        val entry = entries[id] ?: return false
        val enabled = isEnabled(entry.module)
        entry.knownEnabled = enabled
        return enabled
    }

    fun status(id: String): ModuleStatusDto? {
        val entry = entries[id] ?: return null
        return statusOf(entry)
    }

    fun statuses(): List<ModuleStatusDto> = entries.values.map(::statusOf)

    fun currentState(id: String): ModuleState? = entries[id]?.state

    /**
     * Restarts an active module (used when its configuration changed while
     * staying enabled, e.g. a new hub URL). No-op when the module is stopped.
     */
    fun restart(id: String, source: DemandSource = DemandSource.CONFIG_CHANGED) {
        val entry = entries[id] ?: return
        scope.launch {
            try {
                val wasRunning = entry.state == ModuleState.ACTIVE ||
                    entry.state == ModuleState.STANDBY ||
                    entry.state == ModuleState.WAITING
                if (!wasRunning) {
                    refresh()
                    return@launch
                }
                runCatching { stopEntry(entry, "restart") }
                    .onFailure { log.debug("module {} restart stop failed: {}", id, it.message) }
                val enabled = isEnabled(entry.module)
                entry.knownEnabled = enabled
                if (enabled) {
                    runCatching { startWithDeps(id, source.name, HashSet()) }
                        .onFailure { log.debug("module {} restart start failed: {}", id, it.message) }
                }
            } finally {
                wake.trySend(Unit)
            }
        }
    }

    /** Stops every module in reverse registration order. Call on shutdown. */
    suspend fun shutdown() {
        shuttingDown = true
        monitorJob?.cancel()
        monitorJob = null
        started = false
        for (entry in entries.values.toList().asReversed()) {
            runCatching {
                withTimeoutOrNull(stopTimeoutMs) { stopEntry(entry, "shutdown") }
            }.onFailure { log.debug("module {} shutdown failed: {}", entry.module.id, it.message) }
        }
    }

    private fun statusOf(entry: Entry): ModuleStatusDto {
        val enabled = runCatching { isEnabled(entry.module) }.getOrDefault(entry.knownEnabled)
        return ModuleStatusDto(
            id = entry.module.id,
            state = entry.state.name,
            policy = policyName(entry.module.policy),
            enabled = enabled,
            reason = entry.reason,
            lastActivatedAt = entry.lastActivatedAt,
            lastUsedAt = entry.lastUsedAt,
            activations = entry.activations,
            inFlight = entry.inFlight.get(),
            holds = entry.holds.size,
            lastError = entry.lastError
        )
    }

    private suspend fun evaluate(forceConfig: Boolean) {
        val now = System.currentTimeMillis()
        for (entry in entries.values) {
            if (shuttingDown) return
            val module = entry.module
            if (forceConfig) {
                entry.knownEnabled = isEnabled(module)
            }
            val enabled = entry.knownEnabled
            when (val policy = module.policy) {
                ActivationPolicy.Always -> evaluateConfig(entry, enabled, now, reason = "always")
                is ActivationPolicy.OneShot -> {
                    if (!enabled) {
                        if (isRunning(entry.state)) requestStop(entry, "disabled")
                    } else if (!entry.oneShotDone) {
                        evaluateStart(entry, now, reason = "one_shot")
                    }
                }
                is ActivationPolicy.OnConfig -> evaluateConfig(entry, enabled, now, reason = "config")
                is ActivationPolicy.OnDemand -> evaluateOnDemand(entry, policy, enabled, now)
            }
        }
    }

    private fun evaluateConfig(entry: Entry, enabled: Boolean, now: Long, reason: String) {
        if (!enabled) {
            if (isRunning(entry.state)) requestStop(entry, "disabled")
            return
        }
        evaluateStart(entry, now, reason)
    }

    private fun evaluateStart(entry: Entry, now: Long, reason: String) {
        val state = entry.state
        if (state == ModuleState.STOPPED) {
            launchStart(entry, reason)
        } else if (state == ModuleState.FAILED && now >= entry.retryAt) {
            launchStart(entry, reason)
        }
    }

    private fun evaluateOnDemand(
        entry: Entry,
        policy: ActivationPolicy.OnDemand,
        enabled: Boolean,
        now: Long
    ) {
        val state = entry.state
        if (!enabled) {
            if (isRunning(state)) requestStop(entry, "disabled")
            return
        }
        if (entry.holds.isNotEmpty()) {
            if (state == ModuleState.STANDBY || state == ModuleState.WAITING) {
                entry.state = ModuleState.ACTIVE
                entry.reason = "held"
            }
            if (state == ModuleState.STOPPED || (state == ModuleState.FAILED && now >= entry.retryAt)) {
                launchStart(entry, "held")
            }
            return
        }
        when (state) {
            ModuleState.ACTIVE, ModuleState.STANDBY -> {
                val idle = now - maxOf(entry.lastUsedAt, entry.lastActivatedAt)
                if (entry.inFlight.get() == 0 && idle >= policy.idleStopMs) {
                    requestStop(entry, "idle")
                } else if (state == ModuleState.ACTIVE &&
                    entry.inFlight.get() == 0 &&
                    idle >= policy.warmIdleMs
                ) {
                    entry.state = ModuleState.STANDBY
                    entry.reason = "warm_idle"
                }
            }
            ModuleState.FAILED -> {
                val recent = now - entry.lastUsedAt <= policy.idleStopMs
                if (recent && now >= entry.retryAt) launchStart(entry, "retry")
            }
            else -> Unit
        }
    }

    private fun requestStop(entry: Entry, reason: String) {
        scope.launch {
            try {
                runCatching { stopEntry(entry, reason) }
                    .onFailure { log.debug("module {} stop failed: {}", entry.module.id, it.message) }
            } finally {
                wake.trySend(Unit)
            }
        }
    }

    private fun launchStart(entry: Entry, reason: String) {
        scope.launch {
            try {
                runCatching { startWithDeps(entry.module.id, reason, HashSet()) }
                    .onFailure { log.debug("module {} start failed: {}", entry.module.id, it.message) }
            } finally {
                wake.trySend(Unit)
            }
        }
    }

    private fun needsTimedEvaluation(): Boolean = entries.values.any { entry ->
        when (entry.state) {
            // A held module stays active until release() wakes us; no timer needed.
            ModuleState.ACTIVE, ModuleState.STANDBY -> entry.holds.isEmpty()
            ModuleState.STARTING,
            ModuleState.STOPPING,
            ModuleState.WAITING,
            ModuleState.FAILED -> true
            ModuleState.STOPPED -> entry.holds.isNotEmpty()
        }
    }

    private suspend fun startWithDeps(
        id: String,
        reason: String,
        visiting: MutableSet<String>
    ): Boolean {
        val entry = entries[id] ?: return false
        if (!visiting.add(id)) return false
        try {
            for (dependency in entry.module.requires) {
                if (!startWithDeps(dependency, reason, visiting)) return false
            }
            return startEntry(entry, reason, forceRetry = true)
        } finally {
            visiting.remove(id)
        }
    }

    private suspend fun startEntry(entry: Entry, reason: String, forceRetry: Boolean): Boolean {
        entry.lock.withLock {
            if (shuttingDown) return false
            val module = entry.module
            val enabled = isEnabled(module)
            entry.knownEnabled = enabled
            if (!enabled && module.policy !is ActivationPolicy.Always) return false
            if (module.policy is ActivationPolicy.OneShot && entry.oneShotDone) return true
            val now = System.currentTimeMillis()
            val state = entry.state
            if (state == ModuleState.ACTIVE || state == ModuleState.STANDBY || state == ModuleState.WAITING) {
                entry.touch(now)
                if (state == ModuleState.STANDBY) {
                    entry.state = ModuleState.ACTIVE
                    entry.reason = reason
                }
                return true
            }
            if (state == ModuleState.FAILED && !forceRetry && now < entry.retryAt) return false
            entry.state = ModuleState.STARTING
            entry.reason = reason
            entry.touch(now)
            return try {
                module.start()
                entry.activations += 1
                entry.failures = 0
                entry.retryAt = 0L
                entry.lastError = ""
                entry.lastActivatedAt = now
                entry.lastUsedAt = now
                if (module.policy is ActivationPolicy.OneShot) {
                    entry.oneShotDone = true
                    entry.state = ModuleState.STOPPED
                    entry.reason = "completed"
                } else {
                    entry.state = ModuleState.ACTIVE
                }
                true
            } catch (failure: Throwable) {
                entry.failures += 1
                val backoff = (1_000L shl (entry.failures - 1).coerceAtMost(5)).coerceAtMost(30_000L)
                entry.retryAt = System.currentTimeMillis() + backoff
                entry.state = ModuleState.FAILED
                entry.lastError = failure.message?.takeIf { it.isNotBlank() }
                    ?: failure::class.java.simpleName
                log.warn("module {} failed to start: {}", module.id, entry.lastError)
                false
            }
        }
    }

    private suspend fun stopEntry(entry: Entry, reason: String) {
        entry.lock.withLock {
            val state = entry.state
            if (!isRunning(state)) {
                if (state == ModuleState.FAILED) {
                    entry.state = ModuleState.STOPPED
                    entry.reason = if (reason == "restart") "" else reason
                }
                return
            }
            if (entry.inFlight.get() > 0) {
                // Used right now: the monitor retries after the in-flight work drains.
                entry.touch()
                return
            }
            entry.state = ModuleState.STOPPING
            entry.reason = reason
            try {
                entry.module.stop()
                entry.state = ModuleState.STOPPED
                entry.reason = if (reason == "restart") "" else reason
            } catch (failure: Throwable) {
                entry.state = ModuleState.FAILED
                entry.lastError = failure.message?.takeIf { it.isNotBlank() }
                    ?: failure::class.java.simpleName
                log.warn("module {} failed to stop: {}", entry.module.id, entry.lastError)
            }
        }
    }

    private fun isEnabled(module: RuntimeModule): Boolean = runCatching {
        when (val policy = module.policy) {
            ActivationPolicy.Always -> true
            is ActivationPolicy.OneShot -> policy.enabled()
            is ActivationPolicy.OnConfig -> policy.enabled()
            is ActivationPolicy.OnDemand -> policy.enabled()
        }
    }.getOrDefault(false)

    private fun isRunning(state: ModuleState): Boolean =
        state == ModuleState.ACTIVE || state == ModuleState.STANDBY ||
            state == ModuleState.WAITING || state == ModuleState.STARTING

    private fun policyName(policy: ActivationPolicy): String = when (policy) {
        ActivationPolicy.Always -> "always"
        is ActivationPolicy.OneShot -> "one_shot"
        is ActivationPolicy.OnConfig -> "on_config"
        is ActivationPolicy.OnDemand -> "on_demand"
    }
}
