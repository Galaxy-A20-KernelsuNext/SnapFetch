package com.snapfetch.app

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object DebugLog {
    private val lines = ArrayDeque<String>(80)
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun log(tag: String, msg: String) {
        val entry = "[${fmt.format(Date())}] $tag: $msg"
        if (lines.size >= 80) lines.removeFirst()
        lines.addLast(entry)
    }

    @Synchronized
    fun dump(): String = if (lines.isEmpty()) "No logs yet." else lines.joinToString("\n")

    @Synchronized
    fun clear() {
        lines.clear()
    }
}
