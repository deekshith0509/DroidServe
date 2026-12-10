package com.deekshith.droidserve

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.IOException

/**
 * In-memory ring buffer of recently served HTTP requests, plus a persistent rotating access log
 * on disk (/data/data/<pkg>/files/access.log). Surfaced live in the app and retained across
 * restarts so operators can diagnose pool saturation without logcat.
 */
object ServerLog {

    data class Entry(
        val wallTime: Long,     // System.currentTimeMillis at completion
        val client: String,     // remote IP
        val method: String,
        val path: String,
        val status: Int,
        val ms: Long
    )

    private const val MAX = 300
    private val buffer = ArrayDeque<Entry>(MAX)

    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    /** Newest-first snapshot of recent requests. */
    val entries = _entries.asStateFlow()

    // Persistent log rotation: max 1 MB per file, keep 5 files.
    private const val MAX_FILE_BYTES = 1_048_576L
    private const val MAX_FILES = 5
    @Volatile private var logFile: File? = null
    private var logWriter: BufferedWriter? = null  // held open; flush() after each write

    /** Point the log at a backing file and rotate if needed. Call once on server start. */
    @Synchronized fun attach(file: File) {
        logWriter?.close()
        logFile = file
        rotateIfNeeded()
        logWriter = BufferedWriter(FileWriter(file, true))
    }

    /** Close the persistent writer (call on server stop). */
    @Synchronized fun detach() {
        logWriter?.close(); logWriter = null
    }

    @Synchronized
    fun record(client: String, method: String, path: String, status: Int, ms: Long) {
        val now = System.currentTimeMillis()
        buffer.addLast(Entry(now, client, method, path, status, ms))
        while (buffer.size > MAX) buffer.removeFirst()
        _entries.value = buffer.toList().asReversed()
        appendToFile(now, client, method, path, status, ms)
    }

    @Synchronized
    fun clear() {
        buffer.clear()
        _entries.value = emptyList()
    }

    private fun appendToFile(now: Long, client: String, method: String, path: String, status: Int, ms: Long) {
        val f = logFile ?: return
        try {
            if (rotateIfNeeded()) {
                logWriter?.close()
                logWriter = BufferedWriter(FileWriter(f, true))
            }
            logWriter?.run { write("$now\t$client\t$method\t$path\t$status\t$ms\n"); flush() }
        } catch (_: IOException) {}
    }

    // Returns true if a rotation happened (caller must reopen the writer).
    private fun rotateIfNeeded(): Boolean {
        val f = logFile ?: return false
        if (!f.exists() || f.length() < MAX_FILE_BYTES) return false
        val dir = f.parentFile ?: return false
        for (i in (MAX_FILES - 1) downTo 1) {
            val src = File(dir, "${f.name}.$i")
            val dst = File(dir, "${f.name}.${i + 1}")
            if (src.exists()) {
                if (i == MAX_FILES - 1) src.delete() else src.renameTo(dst)
            }
        }
        f.renameTo(File(dir, "${f.name}.1"))
        return true
    }
}
