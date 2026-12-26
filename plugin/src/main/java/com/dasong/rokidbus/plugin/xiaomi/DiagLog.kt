package com.dasong.rokidbus.plugin.xiaomi

import android.content.Context
import android.util.Log
import java.io.File
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * A small on-phone diagnostic trail (states, keys, SDK results only; never transcript text or
 * secrets), viewable and shareable from the settings screen so a field bug can be traced
 * without adb. Capped at [MAX_LINES].
 */
internal object DiagLog {
    private const val TAG = "XiaomiPlugin"
    private const val MAX_LINES = 300
    private val FORMAT = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    private val lines = ArrayDeque<String>()
    private var file: File? = null
    private var loaded = false

    @Synchronized
    fun add(context: Context, event: String) {
        Log.i(TAG, event)
        load(context)
        lines.addLast("${LocalTime.now().format(FORMAT)} $event")
        while (lines.size > MAX_LINES) lines.removeFirst()
        runCatching { file?.writeText(lines.joinToString("\n", postfix = "\n")) }
    }

    @Synchronized
    fun readAll(context: Context): String {
        load(context)
        return lines.joinToString("\n")
    }

    @Synchronized
    fun clear(context: Context) {
        load(context)
        lines.clear()
        runCatching { file?.delete() }
    }

    private fun load(context: Context) {
        if (loaded) return
        loaded = true
        val f = File(context.applicationContext.filesDir, "diag.log").also { file = it }
        runCatching { if (f.isFile) f.readLines().takeLast(MAX_LINES).forEach(lines::addLast) }
    }
}
