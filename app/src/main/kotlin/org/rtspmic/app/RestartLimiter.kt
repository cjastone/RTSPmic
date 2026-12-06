package org.rtspmic.app

/**
 * Allows an action at most once per [minIntervalMs]. Used to cap capture restarts triggered by audio device changes, so that a phone
 * with an unusual input list can never turn a device notification into a tight restart loop.
 */
class RestartLimiter(private val minIntervalMs: Long, private val clock: () -> Long) {
    private var last: Long? = null

    /** Returns 0 and records the action when it may run now, otherwise the milliseconds to wait before it may. */
    @Synchronized
    fun tryAcquire(): Long {
        val now = clock()
        val l = last
        if (l != null && now - l < minIntervalMs) return minIntervalMs - (now - l)
        last = now
        return 0
    }
}
