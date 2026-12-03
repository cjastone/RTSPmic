package org.rtspmic.app

import android.content.Context
import android.util.Log
import org.rtspmic.core.util.Logger
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * Diagnostics log kept in private app storage (files/logs). An in-memory ring serves the UI and the
 * HTTP API; a background thread appends to a size-capped rotating file. Callers never block on disk
 * I/O (important: the audio capture thread logs). Nothing leaves the device unless the user exports it.
 */
class LoggingManager(context: Context) : Logger {
    data class Entry(val timeMillis: Long, val level: Logger.Level, val tag: String, val text: String) {
        fun format(): String = "${stamp(timeMillis)} ${level.name.padEnd(5)} $tag: $text"
    }

    private val dir = File(context.applicationContext.filesDir, "logs").apply { mkdirs() }
    private val file = File(dir, "rtspmic.log")
    private val ring = ArrayDeque<Entry>(RING_SIZE)
    private val queue = LinkedBlockingQueue<Entry>(2000)
    private val droppedWrites = AtomicLong()

    init {
        Thread({ writerLoop() }, "log-writer").apply { isDaemon = true; start() }
    }

    override fun log(level: Logger.Level, tag: String, message: String, error: Throwable?) {
        var text = redact(message)
        if (error != null) {
            text += " [${error.javaClass.simpleName}: ${redact(error.message ?: "")}]"
            if (level == Logger.Level.ERROR) {
                val top = error.stackTrace.take(6).joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                text += " at $top"
            }
        }
        val e = Entry(System.currentTimeMillis(), level, tag, text)
        synchronized(ring) {
            if (ring.size >= RING_SIZE) ring.pollFirst()
            ring.addLast(e)
        }
        val prio = when (level) {
            Logger.Level.DEBUG -> Log.DEBUG; Logger.Level.INFO -> Log.INFO
            Logger.Level.WARN -> Log.WARN; Logger.Level.ERROR -> Log.ERROR
        }
        Log.println(prio, "RTSPmic/$tag", text)
        if (!queue.offer(e)) droppedWrites.incrementAndGet()
    }

    /** Most recent [n] entries, oldest first. */
    fun recent(n: Int): List<Entry> = synchronized(ring) { ring.toList().takeLast(n) }

    /** Warnings, errors and recovery-related events, newest last. */
    fun recentIssues(n: Int): List<Entry> = synchronized(ring) {
        ring.filter { it.level >= Logger.Level.WARN || it.tag == "Recovery" }.takeLast(n)
    }

    /** Whole persisted log (current + previous file), oldest first. */
    fun readAll(maxBytes: Int = 512 * 1024): String {
        val old = File(dir, "rtspmic.log.1")
        val sb = StringBuilder()
        for (f in listOf(old, file)) if (f.exists()) runCatching { sb.append(f.readText()) }
        // Entries still waiting for the writer thread:
        val s = sb.toString()
        return if (s.length > maxBytes) s.substring(s.length - maxBytes) else s
    }

    fun clear() {
        synchronized(ring) { ring.clear() }
        runCatching { file.writeText("") }
        runCatching { File(dir, "rtspmic.log.1").delete() }
    }

    private fun writerLoop() {
        var writer: FileWriter? = null
        try {
            while (true) {
                val e = queue.take()
                try {
                    if (file.length() > MAX_FILE_BYTES) {
                        writer?.close(); writer = null
                        val old = File(dir, "rtspmic.log.1")
                        old.delete(); file.renameTo(old)
                    }
                    if (writer == null) writer = FileWriter(file, true)
                    writer.write(e.format()); writer.write("\n")
                    if (queue.isEmpty()) writer.flush()
                } catch (io: Exception) {
                    runCatching { writer?.close() }; writer = null
                }
            }
        } catch (_: InterruptedException) {
        }
    }

    companion object {
        private const val RING_SIZE = 600
        private const val MAX_FILE_BYTES = 256L * 1024
        private val REDACT = Regex("(?i)(password|passwd|pwd|secret|authorization|response)\\s*[=:]\\s*\\S+")

        fun redact(s: String): String = REDACT.replace(s) { "${it.groupValues[1]}=***" }

        private fun stamp(t: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(t))
    }
}
