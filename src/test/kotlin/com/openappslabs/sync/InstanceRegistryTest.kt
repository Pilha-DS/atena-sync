package com.openappslabs.sync

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class InstanceRegistryTest {

    @Test
    fun registerDiscoverAndMarkers() {
        val dir = Files.createTempDirectory("atena-sync-instances")
        val db = Database(dir.resolve("test.db"))
        db.init(tokenOverride = "test-token-aaaaaaaa", deviceIdOverride = "device-local")
        val events = EventBus()
        val registry = InstanceRegistry(db, events)

        val registered = registry.register(
            RegisterInstanceRequest(
                instanceId = "jotter-1",
                name = "Jotter",
                markers = listOf(AtenaMarkers.NOTES, " Atena.Notes ")
            )
        )
        assertEquals("jotter-1", registered.instanceId)
        assertEquals(listOf(AtenaMarkers.NOTES), registered.markers)

        val found = registry.discover(marker = AtenaMarkers.NOTES)
        assertEquals(1, found.size)
        assertEquals("jotter-1", found.first().instanceId)

        val updated = registry.setMarkers("jotter-1", listOf(AtenaMarkers.NOTES, AtenaMarkers.AGENDA))
        assertNotNull(updated)
        assertEquals(2, updated!!.markers.size)

        registry.putRemote(
            "device-remote",
            listOf(
                InstanceDto(
                    instanceId = "jotter-remote",
                    name = "Jotter Remote",
                    markers = listOf(AtenaMarkers.NOTES),
                    deviceId = "device-remote"
                )
            )
        )
        val all = registry.discover(marker = AtenaMarkers.NOTES, includeRemote = true)
        assertEquals(2, all.size)

        assertTrue(registry.remove("jotter-1"))
        assertEquals(1, registry.discover(marker = AtenaMarkers.NOTES).size)

        val polled = kotlinx.coroutines.runBlocking { events.poll(0, 100) }
        assertTrue(polled.events.any { it.type == BusEventTypes.INSTANCE_REGISTERED })
    }

    @Test
    fun grantsGateMessagingLocally() {
        val dir = Files.createTempDirectory("atena-sync-msg")
        val db = Database(dir.resolve("test.db"))
        db.init(tokenOverride = "test-token-bbbbbbbb", deviceIdOverride = "device-a")
        val events = EventBus()
        val registry = InstanceRegistry(db, events)
        val peers = PeerRegistry()
        val connections = ConnectionManager(TransportPolicy())
        val messaging = MessagingService(db, registry, events, connections, peers)

        registry.register(RegisterInstanceRequest(instanceId = "local-a", name = "A", markers = listOf("m1")))
        registry.register(RegisterInstanceRequest(instanceId = "local-b", name = "B", markers = listOf("m1")))

        val payload = java.util.Base64.getEncoder().encodeToString("hello".toByteArray())
        val blocked = kotlinx.coroutines.runBlocking {
            messaging.send(
                SendMessageRequest(
                    fromInstanceId = "local-a",
                    toInstanceId = "local-b",
                    marker = "m1",
                    payloadBase64 = payload
                )
            )
        }
        // Local delivery does not require grant (same device).
        assertTrue(blocked.deliveredLocal)

        messaging.addGrant(
            GrantRequest(
                localInstanceId = "local-b",
                remoteDeviceId = "device-remote",
                remoteInstanceId = "remote-x",
                marker = "m1"
            )
        )
        assertTrue(messaging.isGranted("local-b", "device-remote", "remote-x", "m1"))
        assertEquals(1, messaging.listGrants("local-b").size)
    }
}
