package org.rtspmic.core.util

import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Connected client as shown in status output. */
data class ClientInfo(
    val id: Long,
    val remote: String,
    val protocol: String,
    val detail: String,
    val sinceMillis: Long
)

fun daemonThreadFactory(prefix: String): ThreadFactory {
    val n = AtomicInteger()
    return ThreadFactory { r -> Thread(r, "$prefix-${n.incrementAndGet()}").apply { isDaemon = true } }
}

/**
 * Closes a resource whose blocking write has been stuck for too long. java.net sockets have no
 * write timeout, so a stalled TCP client would otherwise pin its sender thread forever.
 */
class StallWatchdog(private val maxStallMillis: Long = 10_000) : Closeable {
    private class Entry(val resource: Closeable, val writeStartNanos: () -> Long)

    private val entries = java.util.concurrent.CopyOnWriteArrayList<Entry>()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(daemonThreadFactory("stall-watchdog"))

    init {
        scheduler.scheduleWithFixedDelay({
            val now = System.nanoTime()
            for (e in entries) {
                val start = e.writeStartNanos()
                if (start != 0L && now - start > TimeUnit.MILLISECONDS.toNanos(maxStallMillis)) {
                    runCatching { e.resource.close() }
                }
            }
        }, 1, 1, TimeUnit.SECONDS)
    }

    fun watch(resource: Closeable, writeStartNanos: () -> Long): Closeable {
        val e = Entry(resource, writeStartNanos)
        entries.add(e)
        return Closeable { entries.remove(e) }
    }

    override fun close() {
        scheduler.shutdownNow()
    }
}
