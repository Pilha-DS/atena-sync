/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NotificationServiceTest {
    private fun newService(): Pair<NotificationService, Database> {
        val dir = Files.createTempDirectory("atena-notif-test")
        val database = Database(dir.resolve("test.db"))
        database.init(null, null)
        return NotificationService(database, history = 50) to database
    }

    @Test
    fun publishAndList() {
        val (service, _) = newService()
        val first = service.publish(
            NotificationItemDto(appId = "org.whatsapp", appName = "WhatsApp", title = "Oi", body = "tudo bem?")
        )
        assertTrue(first.stored)
        val listed = service.listSince(0)
        assertEquals(1, listed.items.size)
        assertEquals("Oi", listed.items[0].title)
        assertEquals("tudo bem?", listed.items[0].body)
    }

    @Test
    fun duplicateContentIsSkipped() {
        val (service, _) = newService()
        val item = NotificationItemDto(appId = "mail", title = "Assunto", body = "corpo")
        assertTrue(service.publish(item).stored)
        assertFalse(service.publish(item.copy(itemId = "")).stored)
        assertEquals(1, service.listSince(0).items.size)
    }

    @Test
    fun emptyIsRejected() {
        val (service, _) = newService()
        val response = service.publish(NotificationItemDto())
        assertFalse(response.stored)
        assertEquals("empty", response.reason)
    }
}
