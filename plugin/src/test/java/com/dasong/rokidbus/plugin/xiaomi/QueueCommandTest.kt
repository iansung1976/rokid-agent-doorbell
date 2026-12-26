package com.dasong.rokidbus.plugin.xiaomi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.UUID

class QueueCommandTest {
    @Test
    fun buildsTheSection6Contract() {
        val now = Instant.parse("2026-12-20T03:43:30.789Z")
        val id = UUID.fromString("3f2b8c1e-9a4d-4c7e-8f10-2b6a5d9e1c03")
        val json = QueueCommand.build("明天的行程", now, "0.1.0", id)

        assertEquals(setOf("id", "device_id", "text", "created_at", "source", "plugin_version"), json.keys().asSequence().toSet())
        assertEquals(id.toString(), json.getString("id"))
        assertEquals("my-rokid-phone", json.getString("device_id"))
        assertEquals("明天的行程", json.getString("text"))
        assertEquals("2026-12-20T11:43:30+08:00", json.getString("created_at"))
        assertEquals("rokid-xiaomi-plugin", json.getString("source"))
        assertEquals("0.1.0", json.getString("plugin_version"))
    }

    @Test
    fun randomIdsAreUuidV4() {
        val id = UUID.fromString(QueueCommand.build("x", Instant.now(), "0.1.0").getString("id"))
        assertEquals(4, id.version())
        assertEquals(2, id.variant())
    }

    @Test
    fun clockIsTaipeiTime() {
        assertEquals("11:43:30", QueueCommand.clock(Instant.parse("2026-12-20T03:43:30Z")))
        assertEquals("11:43:30", QueueCommand.clockOf("2026-12-20T11:43:30+08:00"))
        assertEquals(null, QueueCommand.clockOf("not a time"))
    }

    @Test
    fun midnightRollsTheDateInPlus8() {
        val createdAt = QueueCommand.createdAt(Instant.parse("2026-12-20T16:30:00Z"))
        assertTrue(createdAt, createdAt.startsWith("2026-12-21T00:30:00"))
    }
}
