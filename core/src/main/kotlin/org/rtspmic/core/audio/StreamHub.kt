package org.rtspmic.core.audio

import org.rtspmic.core.codec.AudioEncoder
import org.rtspmic.core.codec.EncoderFactory
import org.rtspmic.core.util.Logger
import java.util.EnumMap
import java.util.concurrent.atomic.AtomicLong

/** What the network servers need from the audio side. */
interface StreamSource {
    val params: StreamParams

    /** True when [format] can be produced with the current [params]. */
    fun supports(format: OutputFormat): Boolean

    /**
     * Starts receiving [format] frames from "now". Returns null if unsupported or the encoder
     * cannot start. Closing the subscription releases the encoder when nobody else uses it.
     */
    fun subscribe(format: OutputFormat): Subscription<EncodedFrame>?
}

/**
 * Receives each captured PCM frame exactly once ([publishPcm], called from the capture thread)
 * and feeds one independent encoder stage per requested format. A stage exists only while it
 * has at least one client, so unused codecs cost nothing.
 *
 * The capture thread never blocks here: every queue is bounded and drops its oldest frame.
 */
class StreamHub(
    override val params: StreamParams,
    private val factory: EncoderFactory,
    private val logger: Logger,
    private val onEncoderFailure: (OutputFormat, Throwable) -> Unit = { _, _ -> }
) : StreamSource {

    private val pcmBus = FrameBroadcaster<PcmFrame>()
    private val stages = EnumMap<OutputFormat, Stage>(OutputFormat::class.java)
    private val lock = Any()

    @Volatile
    private var closed = false

    /** Total PCM frames published (diagnostics). */
    val framesPublished = AtomicLong()

    fun publishPcm(frame: PcmFrame) {
        framesPublished.incrementAndGet()
        pcmBus.publish(frame)
    }

    override fun supports(format: OutputFormat) = StreamParams.formatSupportsRate(format, params.sampleRate)

    /** Number of clients currently attached per format. */
    fun clientCounts(): Map<OutputFormat, Int> = synchronized(lock) {
        stages.entries.associate { it.key to it.value.clients }
    }

    override fun subscribe(format: OutputFormat): Subscription<EncodedFrame>? {
        if (closed || !supports(format)) return null
        synchronized(lock) {
            var stage = stages[format]
            if (stage == null || stage.dead) {
                stage = try {
                    Stage(format).also { it.start() }
                } catch (t: Throwable) {
                    logger.e(TAG, "Cannot start ${format.id} encoder", t)
                    onEncoderFailure(format, t)
                    return null
                }
                stages[format] = stage
            }
            return stage.subscribe()
        }
    }

    fun close() {
        closed = true
        val toStop: List<Stage>
        synchronized(lock) {
            toStop = stages.values.toList()
            stages.clear()
        }
        toStop.forEach { it.shutdown() }
    }

    private fun release(stage: Stage) {
        synchronized(lock) {
            if (stage.clients > 0) return
            if (stages[stage.format] === stage) stages.remove(stage.format)
        }
        stage.shutdown()
    }

    private inner class Stage(val format: OutputFormat) {
        private val out = FrameBroadcaster<EncodedFrame>()
        private val input = pcmBus.subscribe(INPUT_QUEUE)
        private var encoder: AudioEncoder = factory.create(format, params)
        private lateinit var thread: Thread

        @Volatile
        var dead = false
            private set

        @Volatile
        var clients = 0
            private set

        fun start() {
            logger.i(TAG, "${format.id} encoder started (${params.sampleRate} Hz, ${params.channels} ch)")
            thread = Thread({ run() }, "encode-${format.id}").apply { isDaemon = true; start() }
        }

        fun subscribe(): Subscription<EncodedFrame> {
            clients++
            return out.subscribe(CLIENT_QUEUE) {
                synchronized(lock) { clients-- }
                release(this)
            }
        }

        private fun run() {
            var consecutiveFailures = 0
            while (!dead) {
                val frame = input.poll(200) ?: if (input.isClosed) break else continue
                try {
                    encoder.encode(frame) { out.publish(it) }
                    consecutiveFailures = 0
                } catch (t: Throwable) {
                    consecutiveFailures++
                    logger.e(TAG, "${format.id} encoder error ($consecutiveFailures)", t)
                    if (consecutiveFailures > MAX_ENCODER_RESTARTS) {
                        fail(t)
                        return
                    }
                    try {
                        runCatching { encoder.close() }
                        encoder = factory.create(format, params)
                        logger.i(TAG, "${format.id} encoder re-created")
                    } catch (t2: Throwable) {
                        fail(t2)
                        return
                    }
                }
            }
            runCatching { encoder.close() }
        }

        private fun fail(t: Throwable) {
            dead = true
            synchronized(lock) { if (stages[format] === this) stages.remove(format) }
            input.close()
            out.closeAll()
            runCatching { encoder.close() }
            onEncoderFailure(format, t)
        }

        private val shutdownOnce = java.util.concurrent.atomic.AtomicBoolean(false)

        fun shutdown() {
            if (!shutdownOnce.compareAndSet(false, true)) return
            dead = true
            input.close()
            out.closeAll()
            if (::thread.isInitialized && Thread.currentThread() !== thread) {
                runCatching { thread.join(1000) }
            }
            logger.i(TAG, "${format.id} encoder stopped")
        }
    }

    companion object {
        private const val TAG = "Hub"
        private const val INPUT_QUEUE = 50      // 1 s of 20 ms frames
        private const val CLIENT_QUEUE = 100    // 2 s per client before oldest frames are dropped
        private const val MAX_ENCODER_RESTARTS = 3
    }
}
