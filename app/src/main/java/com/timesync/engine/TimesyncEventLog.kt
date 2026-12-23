package com.timesync.engine

import android.os.SystemClock
import java.util.ArrayDeque

class TimesyncEventLog(private val capacity: Int = 120) {
    private val entries = ArrayDeque<String>(capacity)

    @Synchronized
    fun record(tag: String, message: String) {
        if (entries.size >= capacity) {
            entries.removeFirst()
        }
        entries.addLast("${SystemClock.elapsedRealtime()} [$tag] $message")
    }

    @Synchronized
    fun snapshot(): List<String> = entries.toList()

    @Synchronized
    fun formatReport(header: String = "Timesync Flight Recorder"): String {
        val sb = StringBuilder()
        sb.appendLine(header)
        sb.appendLine("Entries: ${entries.size}")
        entries.forEach { sb.appendLine(it) }
        return sb.toString().trimEnd()
    }
}
