package org.rtspmic.core.util

/**
 * Bounded exponential backoff.
 *
 * Attempts 1..[maxFastAttempts] use delays of base, 2*base, 4*base ... capped at [maxDelayMs].
 * After that the policy is [slowDelayMs] between attempts (or no more attempts if [slowDelayMs] <= 0),
 * so a permanently broken component cannot spin the CPU or the log.
 */
class Backoff(
    private val baseMs: Long = 1_000,
    private val maxDelayMs: Long = 60_000,
    private val maxFastAttempts: Int = 10,
    private val slowDelayMs: Long = 300_000
) {
    var attempts = 0
        private set

    val exhaustedFast: Boolean get() = attempts >= maxFastAttempts

    /** Delay before the next attempt, or null if retrying has been given up. */
    fun nextDelayMs(): Long? {
        val n = attempts
        attempts++
        if (n < maxFastAttempts) {
            val shift = n.coerceAtMost(20)
            return (baseMs shl shift).coerceAtMost(maxDelayMs)
        }
        return if (slowDelayMs > 0) slowDelayMs else null
    }

    fun reset() {
        attempts = 0
    }
}

enum class ServiceState { STOPPED, STARTING, STREAMING, RECOVERING, ERROR }

enum class ComponentState { OFF, STARTING, RUNNING, RECOVERING, FAILED, DISABLED }

/**
 * Inputs to the overall service state. The service is only reported as STREAMING when audio is
 * genuinely being captured and every enabled server is up and the network is available.
 */
data class Health(
    val wanted: Boolean,
    val permissionGranted: Boolean,
    val capture: ComponentState,
    val captureProducing: Boolean,
    val rtsp: ComponentState,
    val http: ComponentState,
    val networkUp: Boolean,
    val encoder: ComponentState = ComponentState.RUNNING,
    val configError: Boolean = false
)

object ServiceStateMachine {
    fun overall(h: Health): ServiceState {
        if (!h.wanted) return ServiceState.STOPPED
        if (!h.permissionGranted || h.configError) return ServiceState.ERROR
        val parts = listOf(h.capture, h.rtsp, h.http, h.encoder)
        // FAILED = bounded fast retries exhausted: user attention needed, though slow retries continue.
        if (parts.any { it == ComponentState.FAILED }) return ServiceState.ERROR
        if (parts.any { it == ComponentState.RECOVERING }) return ServiceState.RECOVERING
        if (parts.any { it == ComponentState.STARTING || it == ComponentState.OFF }) return ServiceState.STARTING
        if (!h.networkUp) return ServiceState.RECOVERING
        if (h.capture == ComponentState.RUNNING && !h.captureProducing) return ServiceState.RECOVERING
        return ServiceState.STREAMING
    }
}
