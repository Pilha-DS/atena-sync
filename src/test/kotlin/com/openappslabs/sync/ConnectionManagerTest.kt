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

import com.openappslabs.atena.sdk.selection.TransportMethod
import com.openappslabs.atena.sdk.selection.TransportSelector
import com.openappslabs.atena.sdk.selection.TransportWeights
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConnectionManagerTest {

    private var now = 1_000_000L

    private fun manager(policy: TransportPolicy = TransportPolicy()): ConnectionManager {
        // Same provider for the policy and the selector: a runtime weight
        // update must be visible to both.
        val selector = TransportSelector(weights = { policy.weights() }, clock = { now })
        return ConnectionManager(policy, { policy.weights() }, selector)
    }

    private fun lan(peer: String, rate: Double = 0.0, measuredAt: Long = 0L) = LinkCandidate(
        id = ConnectionManager.lanId(peer),
        kind = LinkKind.LAN,
        available = true,
        latencyMs = 8,
        peerHost = "192.168.0.20",
        peerPort = 8787,
        peerDeviceId = peer,
        transport = TransportMethod.CLIENT_LAN,
        outbound = DirectionStats(bytesPerSec = rate, sampledAt = measuredAt),
        inbound = DirectionStats(bytesPerSec = rate, sampledAt = measuredAt)
    )

    private fun ap(peer: String, method: TransportMethod, rate: Double, measuredAt: Long) = LinkCandidate(
        id = ConnectionManager.apId(peer),
        kind = LinkKind.AP,
        available = true,
        latencyMs = 4,
        peerHost = "10.42.0.7",
        peerPort = 8787,
        peerDeviceId = peer,
        transport = method,
        outbound = DirectionStats(bytesPerSec = rate, sampledAt = measuredAt),
        inbound = DirectionStats(bytesPerSec = rate, sampledAt = measuredAt)
    )

    private fun hub(kind: LinkKind, id: String) = LinkCandidate(
        id = id,
        kind = kind,
        available = true,
        latencyMs = 60,
        label = "hub"
    )

    @Test
    fun `lan wins over hub and the decision is per peer`() {
        val manager = manager()
        manager.upsert(lan("phone"))
        manager.upsert(hub(LinkKind.HUB_WIFI, "hub_wifi"))

        val ranked = manager.ranked(SyncOperation.JOTTER_TEXT, now)
        assertEquals(2, ranked.size)
        assertEquals(TransportMethod.CLIENT_LAN.id, ranked.first().method.id)

        val phone = manager.planFor("phone", SyncOperation.JOTTER_TEXT, now)
        assertEquals(TransportMethod.CLIENT_LAN.id, phone.selected)
        val hubPlan = manager.planFor(ConnectionManager.HUB_GROUP, SyncOperation.JOTTER_TEXT, now)
        assertEquals(TransportMethod.HUB.id, hubPlan.selected)
        // Each destination keeps its own table entry: the hub row scores by
        // its own weights, not relative to the LAN row of another peer.
        assertEquals(1.0, hubPlan.choice(TransportMethod.HUB)!!.score!!, 1e-9)
        assertEquals(0.7, phone.choice(TransportMethod.CLIENT_LAN)!!.score!!, 1e-9)
    }

    @Test
    fun `measured ap lane takes over after the dwell window`() {
        val policy = TransportPolicy().apply { apply(mapOf(TransportPolicy.ID_AP_HOST to true)) }
        val manager = manager(policy)
        manager.upsert(lan("phone"))
        now += 20_000L
        val first = manager.planFor("phone", SyncOperation.JOTTER_TEXT, now)
        assertEquals(TransportMethod.CLIENT_LAN.id, first.selected)

        // A much faster AP lane appears: it must respect the dwell first.
        manager.upsert(ap("phone", TransportMethod.CLIENT_AP_PC_HOST, 80.0 * 1024 * 1024, now))
        val early = manager.planFor("phone", SyncOperation.JOTTER_TEXT, now + 1_000L)
        assertEquals(TransportMethod.CLIENT_LAN.id, early.selected)
        assertEquals("min_dwell", early.holdReason)

        now += 20_000L
        val later = manager.planFor("phone", SyncOperation.JOTTER_TEXT, now)
        assertEquals(TransportMethod.CLIENT_AP_PC_HOST.id, later.selected)
        assertTrue(later.switchedNow)
    }

    @Test
    fun `disable lane switches immediately ignoring dwell`() {
        // Start with only the LAN allowed; the AP lane exists but is vetoed.
        val policy = TransportPolicy()
        val manager = manager(policy)
        manager.upsert(lan("phone"))
        manager.upsert(ap("phone", TransportMethod.CLIENT_AP_PC_HOST, 0.0, 0L))
        now += 20_000L
        assertEquals(TransportMethod.CLIENT_LAN.id, manager.planFor("phone", SyncOperation.JOTTER_TEXT, now).selected)

        // Swap the toggles: the current lane is now vetoed, so the switch
        // cannot wait for dwell or cooldown.
        policy.apply(
            mapOf(
                TransportPolicy.ID_LAN to false,
                TransportPolicy.ID_AP_HOST to true
            )
        )
        val after = manager.planFor("phone", SyncOperation.JOTTER_TEXT, now + 500L)
        assertEquals(TransportMethod.CLIENT_AP_PC_HOST.id, after.selected)
        assertTrue(after.switchedNow)
    }

    @Test
    fun `cellular hub never carries heavy traffic`() {
        val manager = manager()
        manager.upsert(hub(LinkKind.HUB_CELLULAR, "hub_cellular"))
        assertTrue(manager.ranked(SyncOperation.HEAVY, now).isEmpty())
        assertEquals(1, manager.ranked(SyncOperation.JOTTER_TEXT, now).size)
    }

    @Test
    fun `p2p remote is blocked on cellular`() {
        val manager = manager()
        manager.upsert(
            LinkCandidate(
                id = "remote:phone",
                kind = LinkKind.HUB_CELLULAR,
                available = true,
                peerDeviceId = "phone",
                transport = TransportMethod.P2P_REMOTE,
                interfaceName = "wwan0"
            )
        )
        val plan = manager.planFor("phone", SyncOperation.JOTTER_TEXT, now)
        assertEquals(null, plan.selected)
        assertEquals(
            listOf("remote_p2p_blocked_on_cellular"),
            plan.choice(TransportMethod.P2P_REMOTE)?.blockers
        )
    }

    @Test
    fun `weights are read on every round`() {
        val policy = TransportPolicy().apply { apply(mapOf(TransportPolicy.ID_AP_HOST to true)) }
        val manager = manager(policy)
        manager.upsert(lan("phone"))
        manager.upsert(ap("phone", TransportMethod.CLIENT_AP_PC_HOST, 0.0, 0L))
        now += 20_000L
        // Defaults: client_ap_pc_host 0.6+0.2 beats client_lan 0.5+0.2.
        assertEquals(TransportMethod.CLIENT_AP_PC_HOST.id, manager.planFor("phone", SyncOperation.JOTTER_TEXT, now).selected)

        policy.updateWeights(
            methods = mapOf(TransportMethod.CLIENT_AP_PC_HOST.id to com.openappslabs.atena.sdk.selection.MethodWeights(base = 0.0)),
            stability = null,
            metricTtlMs = null,
            fastThresholdBytesPerSec = null
        )
        now += 30_000L
        assertEquals(TransportMethod.CLIENT_LAN.id, manager.planFor("phone", SyncOperation.JOTTER_TEXT, now).selected)
    }

    @Test
    fun `lan discovery exposes the sync p2p lane with its own toggle`() {
        val manager = manager()
        manager.upsertLanPeer("phone", "192.168.0.20", 8787, "Phone")

        assertEquals(2, manager.all().size)
        val p2p = manager.all().first { it.method == TransportMethod.SYNC_P2P_LAN }
        assertEquals(LinkKind.LAN, p2p.kind)
        assertEquals(TransportMethod.SYNC_P2P_LAN.id, manager.planFor("phone", SyncOperation.JOTTER_TEXT, now).selected)

        manager.policy().apply(mapOf(TransportPolicy.ID_SYNC_P2P_LAN to false))
        val fallback = manager.planFor("phone", SyncOperation.JOTTER_TEXT, now + 1_000L)
        assertEquals(TransportMethod.CLIENT_LAN.id, fallback.selected)
    }
}
