package org.rtspmic.core.audio

import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One-to-many fan-out. [publish] never blocks: every subscriber owns a bounded queue and
 * the OLDEST frame is discarded when it is full, so a slow consumer only hurts itself.
 * Frames are shared by reference (no per-client copies).
 */
class FrameBroadcaster<T : Any> {
    private val subscribers = CopyOnWriteArrayList<Subscription<T>>()

    val subscriberCount: Int get() = subscribers.size

    fun publish(item: T) {
        for (s in subscribers) s.offer(item)
    }

    fun subscribe(capacity: Int, onClose: (() -> Unit)? = null): Subscription<T> {
        val sub = Subscription<T>(capacity) {
            // Remove first, then notify.
            onClose?.invoke()
        }
        sub.owner = this
        subscribers.add(sub)
        return sub
    }

    internal fun remove(s: Subscription<T>) {
        subscribers.remove(s)
    }

    /** Ends every subscription (consumers see [Subscription.isClosed]). */
    fun closeAll() {
        for (s in subscribers) s.close()
    }
}

class Subscription<T : Any> internal constructor(
    private val capacity: Int,
    private val onClose: () -> Unit
) : AutoCloseable {
    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val queue = ArrayDeque<T>(capacity)
    internal var owner: FrameBroadcaster<T>? = null

    @Volatile
    var isClosed = false
        private set

    /** Number of frames discarded because this consumer was too slow. */
    @Volatile
    var dropped = 0L
        private set

    internal fun offer(item: T) {
        lock.withLock {
            if (isClosed) return
            if (queue.size >= capacity) {
                queue.pollFirst()
                dropped++
            }
            queue.addLast(item)
            notEmpty.signal()
        }
    }

    /** Waits up to [timeoutMs] for the next frame; null on timeout or when closed and drained. */
    fun poll(timeoutMs: Long): T? {
        var nanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        lock.withLock {
            while (queue.isEmpty()) {
                if (isClosed || nanos <= 0L) return null
                nanos = try {
                    notEmpty.awaitNanos(nanos)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
            return queue.pollFirst()
        }
    }

    override fun close() {
        var wasOpen = false
        lock.withLock {
            if (!isClosed) {
                isClosed = true
                wasOpen = true
                queue.clear()
                notEmpty.signalAll()
            }
        }
        if (wasOpen) {
            owner?.remove(this)
            onClose()
        }
    }
}
