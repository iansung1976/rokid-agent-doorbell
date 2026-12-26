package com.dasong.rokidbus.plugin.xiaomi

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant

class MockQueueTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun queue(): MockQueue = MockQueue(File(File(temp.root, "mock-queue"), "commands.jsonl"), "0.1.0")

    @Test
    fun appendsOneJsonObjectPerLine() {
        val queue = queue()
        assertNotNull(queue.append("提醒我下午三點開會", Instant.parse("2026-12-20T03:00:00Z")))
        assertNotNull(queue.append("第一行\n第二行", Instant.parse("2026-12-20T03:00:05Z")))

        val lines = queue.readAll().trimEnd('\n').split("\n")
        assertEquals(2, lines.size)
        assertEquals("提醒我下午三點開會", JSONObject(lines[0]).getString("text"))
        assertEquals("第一行\n第二行", JSONObject(lines[1]).getString("text"))
        assertEquals("2026-12-20T11:00:05+08:00", JSONObject(lines[1]).getString("created_at"))
        assertEquals(2, queue.count())
    }

    @Test
    fun aFreshInstanceReadsTheTailBack() {
        queue().apply { repeat(25) { append("第 $it 句") } }
        val recent = queue().recent()
        assertEquals(MockQueue.RECENT_LIMIT, recent.size)
        assertEquals("第 24 句", recent.last().text)
    }

    @Test
    fun clearEmptiesTheFile() {
        val queue = queue()
        queue.append("晨報")
        assertTrue(queue.clear())
        assertEquals("", queue.readAll())
        assertEquals(0, queue.count())
        assertTrue(queue.recent().isEmpty())
    }
}
