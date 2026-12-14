/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TransportCatalogTest {

    @Test
    fun `groups are ordered by medium and rows by role`() {
        assertEquals(
            listOf("LAN", "AP", "Internet", "Wi-Fi Direct", "Bluetooth"),
            TransportCatalog.groups.map { it.title }
        )
        assertEquals(
            listOf("P2P", "Cliente/Servidor"),
            TransportCatalog.groups.first().entries.map { it.title }
        )
        assertEquals(
            listOf("P2P", "Cliente/Servidor · hospedar", "Cliente/Servidor · conectar"),
            TransportCatalog.groups[1].entries.map { it.title }
        )
        assertEquals(
            listOf("P2P", "Cliente/Servidor", "HUB · Wi-Fi", "HUB · dados móveis"),
            TransportCatalog.groups[2].entries.map { it.title }
        )
    }

    @Test
    fun `labels combine medium and role`() {
        assertEquals("LAN · P2P", TransportCatalog.labelForToggle("sync_p2p_lan"))
        assertEquals("LAN · Cliente/Servidor", TransportCatalog.labelForToggle("lan"))
        assertEquals("AP · P2P", TransportCatalog.labelForToggle("sync_p2p_ap"))
        assertEquals("AP · Cliente/Servidor · hospedar", TransportCatalog.labelForToggle("ap_host"))
        assertEquals("Internet · P2P", TransportCatalog.labelForToggle("p2p_remote"))
        assertEquals("Internet · HUB · Wi-Fi", TransportCatalog.labelForToggle("hub_wifi"))
        assertEquals("Wi-Fi Direct · P2P", TransportCatalog.labelForToggle("wifi_direct"))
        assertNull(TransportCatalog.labelForToggle("unknown"))
    }

    @Test
    fun `embedded sdk p2p rows are not exposed by sync`() {
        assertNull(TransportCatalog.entryForId("lan_p2p"))
        assertNull(TransportCatalog.entryForId("ap_p2p"))
        val lanClient = TransportCatalog.entryForId("lan")!!
        val apHost = TransportCatalog.entryForId("ap_host")!!
        val apJoin = TransportCatalog.entryForId("ap_join")!!
        assertFalse(lanClient.matchesLink("lan", "p2p_lan"))
        assertFalse(apHost.matchesLink("ap", "p2p_ap_pc_host"))
        assertFalse(apJoin.matchesLink("ap", "p2p_ap_phone_host"))
        val internetClient = TransportCatalog.entryForId("internet_client")
        assertNotNull(internetClient)
        assertFalse(internetClient.implemented)
        assertEquals("Internet · Cliente/Servidor", internetClient.label)
    }

    @Test
    fun `sync p2p rows have their own lanes and toggles`() {
        val lanP2p = TransportCatalog.entryForId("sync_p2p_lan")!!
        val apP2p = TransportCatalog.entryForId("sync_p2p_ap")!!
        val lanClient = TransportCatalog.entryForId("lan")!!
        val apHost = TransportCatalog.entryForId("ap_host")!!
        val apJoin = TransportCatalog.entryForId("ap_join")!!
        assertTrue(lanP2p.matchesLink("lan", "sync_p2p_lan"))
        assertFalse(lanClient.matchesLink("lan", "sync_p2p_lan"))
        assertFalse(lanP2p.matchesLink("lan", "client_lan"))
        assertTrue(apP2p.matchesLink("ap", "sync_p2p_ap_pc_host"))
        assertTrue(apP2p.matchesLink("ap", "sync_p2p_ap_phone_host"))
        assertFalse(apHost.matchesLink("ap", "sync_p2p_ap_pc_host"))
        assertFalse(apJoin.matchesLink("ap", "sync_p2p_ap_phone_host"))
        assertFalse(apP2p.matchesLink("ap", "client_ap_pc_host"))
    }

    @Test
    fun `lan link belongs to client row and not to hub`() {
        val lan = TransportCatalog.entryForId("lan")!!
        val hubWifi = TransportCatalog.entryForId("hub_wifi")!!
        val p2pRemote = TransportCatalog.entryForId("p2p_remote")!!
        assertTrue(lan.matchesLink("lan", "client_lan"))
        assertFalse(hubWifi.matchesLink("lan", "client_lan"))
        assertFalse(p2pRemote.matchesLink("lan", "client_lan"))
    }

    @Test
    fun `remote link is p2p over internet, not hub`() {
        val p2pRemote = TransportCatalog.entryForId("p2p_remote")!!
        val hubWifi = TransportCatalog.entryForId("hub_wifi")!!
        assertTrue(p2pRemote.matchesLink("hub_wifi", "p2p_remote"))
        assertFalse(hubWifi.matchesLink("hub_wifi", "p2p_remote"))
        assertTrue(hubWifi.matchesLink("hub_wifi", "hub"))
        assertFalse(p2pRemote.matchesLink("hub_wifi", "hub"))
        assertTrue(hubWifi.matchesLink("hub_wifi", ""))
    }

    @Test
    fun `ap rows split host from join`() {
        val host = TransportCatalog.entryForId("ap_host")!!
        val join = TransportCatalog.entryForId("ap_join")!!
        assertTrue(host.matchesLink("ap", "client_ap_pc_host"))
        assertFalse(join.matchesLink("ap", "client_ap_pc_host"))
        assertTrue(join.matchesLink("ap", "client_ap_phone_host"))
        assertFalse(host.matchesLink("ap", "client_ap_phone_host"))
    }

    @Test
    fun `status prioritizes in use, connected and disabled`() {
        val lan = TransportCatalog.entryForId("lan")!!
        assertEquals(
            TransportStatus.NOT_AVAILABLE,
            transportEntryStatus(TransportCatalog.entryForId("internet_client")!!)
        )
        assertEquals(
            TransportStatus.NOT_IMPLEMENTED,
            transportEntryStatus(TransportCatalog.entryForId("wifi_direct")!!)
        )
        assertEquals(
            TransportStatus.DISABLED,
            transportEntryStatus(lan, enabled = false, available = false, reason = "disabled")
        )
        assertEquals(
            TransportStatus.IN_USE,
            transportEntryStatus(lan, enabled = true, available = true, reason = "ok", linkInUse = true)
        )
        assertEquals(
            TransportStatus.CONNECTED,
            transportEntryStatus(lan, enabled = true, available = true, reason = "ok", hasAvailableLink = true)
        )
        assertEquals(
            TransportStatus.AVAILABLE,
            transportEntryStatus(lan, enabled = true, available = true, reason = "ok")
        )
        assertEquals(
            TransportStatus.AP_DOWN,
            transportEntryStatus(
                TransportCatalog.entryForId("ap_host")!!,
                enabled = true,
                available = false,
                reason = "ap_down"
            )
        )
    }
}
