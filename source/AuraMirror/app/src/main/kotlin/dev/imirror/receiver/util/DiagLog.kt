package dev.imirror.receiver.util

import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * AURA Mirror (iQ 5 build): in-memory ring buffer of recent log lines, mirrored to a
 * file so the tail of a previous run survives a crash / restart and can be shown on
 * the built-in diagnostics page (http://<unit-ip>:8080/).
 *
 * Logger funnels every message here before handing it to Timber.
 */
object DiagLog {
    private const val MAX_LINES = 500
    private const val PREV_TAIL_LINES = 160

    private val lock = Any()
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private var writer: BufferedWriter? = null

    /**
     * Called once from MirrorApp.onCreate(). Rotates any log from the previous process
     * (`diag_ring.log` -> `diag_prev.log`), preloads its tail into the in-memory ring (so
     * after a crash the diagnostics page shows where the previous run stopped), and opens
     * a fresh log file for this run.
     */
    fun initPersistence(filesDir: File) {
        synchronized(lock) {
            try {
                val prev = File(filesDir, "diag_prev.log")
                val cur = File(filesDir, "diag_ring.log")
                if (prev.exists()) prev.delete()
                if (cur.exists() && cur.length() > 0) {
                    if (!cur.renameTo(prev)) {
                        // Rename failed for some reason - keep a copy of the tail instead.
                        runCatching { prev.writeText(cur.readLines().takeLast(PREV_TAIL_LINES).joinToString("\n")) }
                        cur.delete()
                    }
                }
                if (prev.exists()) {
                    val tail = runCatching { prev.readLines().takeLast(PREV_TAIL_LINES) }.getOrDefault(emptyList())
                    if (tail.isNotEmpty()) {
                        lines.addLast("=== previous run tail (${tail.size} lines, before this launch) ===")
                        for (line in tail) lines.addLast(line)
                        lines.addLast("=== current run ===")
                    }
                }
                writer = cur.bufferedWriter(Charsets.UTF_8)
            } catch (_: Exception) {
                writer = null
            }
        }
    }

    fun add(level: String, message: String, throwable: Throwable? = null) {
        val stamp = synchronized(fmt) { fmt.format(Date()) }
        val sb = StringBuilder(48 + message.length)
        sb.append(stamp).append(' ').append(level).append(' ').append(message)
        if (throwable != null) {
            sb.append(" [").append(throwable.javaClass.simpleName)
            if (throwable.message != null) sb.append(": ").append(throwable.message)
            sb.append(']')
        }
        val line = sb.toString()
        synchronized(lock) {
            lines.addLast(line)
            while (lines.size > MAX_LINES) lines.removeFirst()
            try {
                writer?.let { w ->
                    w.write(line)
                    w.newLine()
                    w.flush()          // flushed per line: survives an immediate native crash
                }
            } catch (_: Exception) {
            }
        }
    }

    fun snapshot(): List<String> = synchronized(lock) { lines.toList() }

    fun tail(n: Int): List<String> = synchronized(lock) {
        val all = lines.toList()
        if (all.size <= n) all else all.subList(all.size - n, all.size)
    }
}
