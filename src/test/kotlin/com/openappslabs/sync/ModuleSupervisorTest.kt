/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync

import com.openappslabs.sync.runtime.ActivationPolicy
import com.openappslabs.sync.runtime.CallbackModule
import com.openappslabs.sync.runtime.DemandSource
import com.openappslabs.sync.runtime.ModuleState
import com.openappslabs.sync.runtime.ModuleSupervisor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModuleSupervisorTest {

    private suspend fun awaitState(
        supervisor: ModuleSupervisor,
        id: String,
        expected: ModuleState,
        timeoutMs: Long = 2_000L
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (supervisor.currentState(id) == expected) return
            delay(10)
        }
        assertEquals(expected, supervisor.currentState(id), "state of $id")
    }

    @Test
    fun onDemandStartsOnTouchAndStopsAfterIdle() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val starts = AtomicInteger()
            val stops = AtomicInteger()
            val module = CallbackModule(
                id = "volatile",
                policy = ActivationPolicy.OnDemand(warmIdleMs = 30, idleStopMs = 150),
                startAction = { starts.incrementAndGet() },
                stopAction = { stops.incrementAndGet() }
            )
            val supervisor = ModuleSupervisor(scope, listOf(module), monitorIntervalMs = 10)
            supervisor.start()
            delay(30)
            assertEquals(ModuleState.STOPPED, supervisor.currentState("volatile"))

            assertTrue(supervisor.touch("volatile", DemandSource.REQUEST) != null)
            assertEquals(ModuleState.ACTIVE, supervisor.currentState("volatile"))
            assertEquals(1, starts.get())

            // Two touches while warm do not cold-start again.
            supervisor.touch("volatile", DemandSource.REQUEST)
            assertEquals(1, starts.get())
            awaitState(supervisor, "volatile", ModuleState.STANDBY)
            awaitState(supervisor, "volatile", ModuleState.STOPPED)
            assertEquals(1, stops.get())
            assertEquals(1, starts.get())
            supervisor.shutdown()
            scope.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun doesNotStopWhileRequestIsInFlight() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val stops = AtomicInteger()
            val gate = CompletableDeferred<Unit>()
            val module = CallbackModule(
                id = "busy",
                policy = ActivationPolicy.OnDemand(warmIdleMs = 30, idleStopMs = 120),
                startAction = {},
                stopAction = { stops.incrementAndGet() }
            )
            val supervisor = ModuleSupervisor(scope, listOf(module), monitorIntervalMs = 10)
            supervisor.start()
            val entered = CompletableDeferred<Unit>()
            val job = scope.launch {
                supervisor.withModule("busy") {
                    entered.complete(Unit)
                    gate.await()
                }
            }
            entered.await()
            delay(80)
            assertEquals(ModuleState.ACTIVE, supervisor.currentState("busy"))
            assertEquals(0, stops.get())
            gate.complete(Unit)
            job.join()
            awaitState(supervisor, "busy", ModuleState.STOPPED)
            assertEquals(1, stops.get())
            supervisor.shutdown()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun failureIsIsolatedAndReported() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val healthy = AtomicInteger()
            val broken = CallbackModule(
                id = "broken",
                policy = ActivationPolicy.OnConfig { true },
                startAction = { error("boom") },
                stopAction = {}
            )
            val ok = CallbackModule(
                id = "ok",
                policy = ActivationPolicy.OnConfig { true },
                startAction = { healthy.incrementAndGet() },
                stopAction = {}
            )
            val supervisor = ModuleSupervisor(scope, listOf(broken, ok), monitorIntervalMs = 10)
            supervisor.start()
            awaitState(supervisor, "broken", ModuleState.FAILED)
            awaitState(supervisor, "ok", ModuleState.ACTIVE)
            assertEquals(1, healthy.get())
            assertEquals("boom", supervisor.status("broken")?.lastError)
            assertEquals(ModuleState.ACTIVE, supervisor.currentState("ok"))
            supervisor.shutdown()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun holdKeepsModuleActiveUntilReleased() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val stops = AtomicInteger()
            val module = CallbackModule(
                id = "held",
                policy = ActivationPolicy.OnDemand(warmIdleMs = 20, idleStopMs = 80),
                startAction = {},
                stopAction = { stops.incrementAndGet() }
            )
            val supervisor = ModuleSupervisor(scope, listOf(module), monitorIntervalMs = 10)
            supervisor.start()
            supervisor.hold("held", "hub", DemandSource.HUB_CONFIG_CHANGED)
            awaitState(supervisor, "held", ModuleState.ACTIVE)
            delay(70)
            assertEquals(ModuleState.ACTIVE, supervisor.currentState("held"))
            assertEquals(0, stops.get())
            supervisor.release("held", "hub")
            awaitState(supervisor, "held", ModuleState.STOPPED)
            assertEquals(1, stops.get())
            supervisor.shutdown()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun signalOnlyWakesMatchingOnDemandSources() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val starts = AtomicInteger()
            val module = CallbackModule(
                id = "evented",
                policy = ActivationPolicy.OnDemand(
                    sources = setOf(DemandSource.PEER_AVAILABLE),
                    warmIdleMs = 30,
                    idleStopMs = 100
                ),
                startAction = { starts.incrementAndGet() },
                stopAction = {}
            )
            val supervisor = ModuleSupervisor(scope, listOf(module), monitorIntervalMs = 10)
            supervisor.start()
            supervisor.signal(DemandSource.CONFIG_CHANGED)
            delay(40)
            assertEquals(ModuleState.STOPPED, supervisor.currentState("evented"))
            assertEquals(0, starts.get())
            supervisor.signal(DemandSource.PEER_AVAILABLE)
            awaitState(supervisor, "evented", ModuleState.ACTIVE)
            assertEquals(1, starts.get())
            supervisor.shutdown()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun oneShotRunsOnceAndDoesNotRestart() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val calls = AtomicInteger()
            val order = Collections.synchronizedList(mutableListOf<String>())
            val dependency = CallbackModule(
                id = "base",
                policy = ActivationPolicy.OnConfig { true },
                startAction = { order += "base" },
                stopAction = {}
            )
            val oneShot = CallbackModule(
                id = "import",
                requires = setOf("base"),
                policy = ActivationPolicy.OneShot { true },
                startAction = {
                    calls.incrementAndGet()
                    order += "import"
                },
                stopAction = {}
            )
            val supervisor = ModuleSupervisor(scope, listOf(oneShot, dependency), monitorIntervalMs = 10)
            supervisor.start()
            awaitState(supervisor, "base", ModuleState.ACTIVE)
            val deadline = System.currentTimeMillis() + 2_000L
            while (calls.get() == 0 && System.currentTimeMillis() < deadline) delay(10)
            assertEquals(1, calls.get())
            assertEquals(ModuleState.STOPPED, supervisor.currentState("import"))
            assertEquals("completed", supervisor.status("import")?.reason)
            assertTrue(order.indexOf("base") < order.indexOf("import"))
            supervisor.refresh()
            delay(40)
            assertEquals(1, calls.get())
            assertFalse(supervisor.status("import") == null)
            supervisor.shutdown()
        } finally {
            scope.cancel()
        }
    }
}
