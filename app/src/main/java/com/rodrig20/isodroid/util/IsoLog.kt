package com.rodrig20.isodroid.util

import android.util.Log
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Single logging entry point for the whole app.
 *
 * Logs go to logcat (tag ISOdroid) AND to an in-memory ring buffer so users can
 * export diagnostics from inside the app when ADB/debugging is broken.
 */
object IsoLog {

    /** Logcat tag. Kept short so `adb logcat -s ISOdroid` is all a user needs. */
    const val TAG = "ISOdroid"

    /** Cap on lines emitted per [block] call, so a runaway script cannot flood logcat. */
    private const val MAX_BLOCK_LINES = 200

    /** Maximum in-memory log entries kept for export (ring buffer). */
    private const val MAX_BUFFER_ENTRIES = 4000

    private val lock = Any()
    private val buffer = ArrayDeque<String>(MAX_BUFFER_ENTRIES)
    @Volatile
    private var droppedEntries: Int = 0

    private fun timestamp(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    private fun record(level: String, message: String) {
        val line = "${timestamp()} $level/$TAG: $message"
        synchronized(lock) {
            if (buffer.size >= MAX_BUFFER_ENTRIES) {
                buffer.removeFirst()
                droppedEntries += 1
            }
            buffer.addLast(line)
        }
    }

    fun d(message: String) {
        record("D", message)
        Log.d(TAG, message)
    }

    fun i(message: String) {
        record("I", message)
        Log.i(TAG, message)
    }

    fun w(message: String, error: Throwable? = null) {
        val full = if (error != null) "$message\n${Log.getStackTraceString(error).trimEnd()}" else message
        record("W", full)
        Log.w(TAG, message, error)
    }

    fun e(message: String, error: Throwable? = null) {
        val full = if (error != null) "$message\n${Log.getStackTraceString(error).trimEnd()}" else message
        record("E", full)
        Log.e(TAG, message, error)
    }

    /**
     * Logs a block of text (typically merged stdout+stderr from a root script)
     * one line per entry.
     */
    fun block(prefix: String, text: String) {
        val lines = text.lines()
        if (lines.size > MAX_BLOCK_LINES) {
            lines.take(MAX_BLOCK_LINES).forEach { line ->
                val msg = "$prefix | $line"
                record("D", msg)
                Log.d(TAG, msg)
            }
            val trunc = "$prefix | ... truncated, ${lines.size - MAX_BLOCK_LINES} more line(s)"
            record("W", trunc)
            Log.w(TAG, trunc)
        } else {
            lines.forEach { line ->
                val msg = "$prefix | $line"
                record("D", msg)
                Log.d(TAG, msg)
            }
        }
    }

    /** Returns a snapshot of the in-app execution log. */
    fun dump(): String = synchronized(lock) {
        buildString {
            if (droppedEntries > 0) {
                appendLine("... $droppedEntries older log entries dropped (ring buffer limit $MAX_BUFFER_ENTRIES) ...")
            }
            buffer.forEach { appendLine(it) }
        }.trimEnd()
    }

    /** Current number of buffered entries. */
    fun bufferedCount(): Int = synchronized(lock) { buffer.size }

    /** Clears the in-app execution log buffer. */
    fun clear() {
        synchronized(lock) {
            buffer.clear()
            droppedEntries = 0
        }
    }
}
