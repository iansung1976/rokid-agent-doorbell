package com.dasong.rokidbus.plugin.xiaomi

import org.json.JSONObject
import java.io.File
import java.time.Instant

/**
 * A fake queue: one JSON object per line, appended to an app-private file
 * (`files/mock-queue/commands.jsonl`). Never sent anywhere. The settings screen can show,
 * share or clear it so the wearer can compare it with the test sheet.
 *
 * Keeps the newest entries in memory so pages can be answered without blocking I/O.
 */
internal class MockQueue(val file: File, private val pluginVersion: String) {
    data class Entry(val id: String, val text: String, val createdAt: String)

    private val lock = Any()
    private var recent: List<Entry>? = null

    /** Appends one confirmed command; returns the entry written, or null when the write failed. */
    fun append(text: String, now: Instant = Instant.now()): Entry? = synchronized(lock) {
        val json = QueueCommand.build(text, now, pluginVersion)
        val line = json.toString()
        val written = runCatching {
            file.parentFile?.mkdirs()
            file.appendText(line + "\n", Charsets.UTF_8)
        }.isSuccess
        if (!written) return null
        val entry = Entry(json.getString("id"), text, json.getString("created_at"))
        recent = (loadedLocked() + entry).takeLast(RECENT_LIMIT)
        entry
    }

    /** The newest entries, oldest first (at most [RECENT_LIMIT]). */
    fun recent(): List<Entry> = synchronized(lock) { loadedLocked() }

    /** Loads the in-memory tail now (call once off the request path). */
    fun warm() {
        recent()
    }

    /** The whole file as written, or an empty string. */
    fun readAll(): String = synchronized(lock) {
        runCatching { if (file.isFile) file.readText(Charsets.UTF_8) else "" }.getOrDefault("")
    }

    fun count(): Int = synchronized(lock) {
        runCatching { if (file.isFile) file.useLines { lines -> lines.count { it.isNotBlank() } } else 0 }.getOrDefault(0)
    }

    fun clear(): Boolean = synchronized(lock) {
        recent = emptyList()
        runCatching { !file.exists() || file.delete() }.getOrDefault(false)
    }

    private fun loadedLocked(): List<Entry> {
        recent?.let { return it }
        val loaded = runCatching {
            if (!file.isFile) emptyList() else file.readLines(Charsets.UTF_8)
                .filter(String::isNotBlank)
                .takeLast(RECENT_LIMIT)
                .mapNotNull { line ->
                    runCatching {
                        val json = JSONObject(line)
                        Entry(json.getString("id"), json.getString("text"), json.getString("created_at"))
                    }.getOrNull()
                }
        }.getOrDefault(emptyList())
        recent = loaded
        return loaded
    }

    companion object {
        const val RECENT_LIMIT = 20
        const val DIRECTORY = "mock-queue"
        const val FILE_NAME = "commands.jsonl"
    }
}
