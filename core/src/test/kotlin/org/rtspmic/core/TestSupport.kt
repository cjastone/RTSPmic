package org.rtspmic.core

import org.rtspmic.core.audio.EncodedFrame
import org.rtspmic.core.audio.OutputFormat
import org.rtspmic.core.audio.PcmFrame
import org.rtspmic.core.audio.StreamHub
import org.rtspmic.core.audio.StreamParams
import org.rtspmic.core.codec.AudioEncoder
import org.rtspmic.core.codec.DefaultEncoderFactory
import org.rtspmic.core.util.Logger
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

object Tools {
    /** ffmpeg binary or null when not installed (integration tests are then skipped). */
    val ffmpeg: String? by lazy {
        val candidates = listOfNotNull(System.getenv("FFMPEG"), "ffmpeg")
        candidates.firstOrNull {
            try {
                val p = ProcessBuilder(it, "-version").redirectErrorStream(true).start()
                p.inputStream.readBytes()
                p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0
            } catch (e: Exception) {
                false
            }
        }
    }

    fun run(vararg cmd: String, timeoutSec: Long = 60): Pair<Int, String> {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) { p.destroyForcibly(); return -1 to out + "\n[timeout]" }
        return p.exitValue() to out
    }
}

/** Real-time 20 ms frame generator: left = 1 kHz, right = 2 kHz (mono: 1 kHz). */
class ToneSource(private val hub: StreamHub, private val params: StreamParams) {
    @Volatile var running = true
    @Volatile var maxPublishNanos = 0L
    private val thread = Thread({
        val n = params.frameSamples
        var pts = 0L
        var t = 0L
        val next0 = System.nanoTime()
        var k = 0L
        while (running) {
            val buf = ShortArray(n * params.channels)
            for (i in 0 until n) {
                val l = (sin(2 * PI * 1000.0 * (t + i) / params.sampleRate) * 16384).toInt().toShort()
                if (params.channels == 1) buf[i] = l
                else {
                    buf[2 * i] = l
                    buf[2 * i + 1] = (sin(2 * PI * 2000.0 * (t + i) / params.sampleRate) * 16384).toInt().toShort()
                }
            }
            val s = System.nanoTime()
            hub.publishPcm(PcmFrame(buf, pts))
            maxPublishNanos = maxOf(maxPublishNanos, System.nanoTime() - s)
            pts += n; t += n; k++
            val wait = next0 + k * 20_000_000L - System.nanoTime()
            if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
        }
    }, "tone").apply { isDaemon = true }

    fun start() = thread.start()
    fun stop() { running = false; thread.join(1000) }
}

/**
 * Stand-in for the Android MediaCodec AAC encoder in JVM tests: replays raw access units that
 * were produced by a real AAC encoder (ffmpeg), pacing them to the incoming PCM clock.
 */
class ReplayAacEncoder(private val units: List<ByteArray>) : AudioEncoder {
    private var acc = 0
    private var idx = 0
    private var pts = 0L
    override fun encode(frame: PcmFrame, sink: (EncodedFrame) -> Unit) {
        acc += frame.samples.size
        while (acc >= 1024) {
            acc -= 1024
            sink(EncodedFrame(units[idx % units.size], pts, 1024))
            idx++; pts += 1024
        }
    }
    override fun close() {}
}

object AdtsParser {
    fun accessUnits(bytes: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var i = 0
        while (i + 7 <= bytes.size) {
            require((bytes[i].toInt() and 0xFF) == 0xFF && (bytes[i + 1].toInt() and 0xF0) == 0xF0) { "bad ADTS sync at $i" }
            val len = ((bytes[i + 3].toInt() and 3) shl 11) or ((bytes[i + 4].toInt() and 0xFF) shl 3) or ((bytes[i + 5].toInt() and 0xFF) shr 5)
            val hdr = if ((bytes[i + 1].toInt() and 1) == 0) 9 else 7
            out.add(bytes.copyOfRange(i + hdr, i + len))
            i += len
        }
        return out
    }
}

fun newHub(params: StreamParams, aacUnits: List<ByteArray>? = null, logger: Logger = Logger.NONE): StreamHub {
    val factory = DefaultEncoderFactory(aac = aacUnits?.let { u -> { _: StreamParams -> ReplayAacEncoder(u) } })
    return StreamHub(params, factory, logger)
}

/** Minimal PCM16 WAV reader for analysing ffmpeg output. */
class WavData(val sampleRate: Int, val channels: Int, val samples: ShortArray) {
    val frames: Int get() = samples.size / channels
    val seconds: Double get() = frames.toDouble() / sampleRate

    /** Amplitude (0..32768 scale) of the [freq] component in [channel], skipping the first [skipSec] seconds. */
    fun toneAmplitude(freq: Double, channel: Int = 0, skipSec: Double = 0.3): Double {
        val start = (skipSec * sampleRate).toInt()
        val n = frames - start
        if (n <= 0) return 0.0
        var re = 0.0; var im = 0.0
        for (i in 0 until n) {
            val x = samples[(start + i) * channels + channel].toDouble()
            val w = 0.5 - 0.5 * cos(2 * PI * i / (n - 1)) // Hann window
            val a = 2 * PI * freq * i / sampleRate
            re += x * w * cos(a); im -= x * w * sin(a)
        }
        return 2 * sqrt(re * re + im * im) / (n * 0.5)
    }

    fun rms(channel: Int = 0): Double {
        var s = 0.0
        for (i in 0 until frames) { val x = samples[i * channels + channel].toDouble(); s += x * x }
        return sqrt(s / frames)
    }

    companion object {
        fun parse(bytes: ByteArray): WavData {
            fun le32(o: Int) = (bytes[o].toInt() and 0xFF) or ((bytes[o + 1].toInt() and 0xFF) shl 8) or ((bytes[o + 2].toInt() and 0xFF) shl 16) or ((bytes[o + 3].toInt() and 0xFF) shl 24)
            fun le16(o: Int) = (bytes[o].toInt() and 0xFF) or ((bytes[o + 1].toInt() and 0xFF) shl 8)
            require(String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE") { "not a WAV" }
            var o = 12
            var rate = 0; var ch = 0
            while (o + 8 <= bytes.size) {
                val id = String(bytes, o, 4)
                var size = le32(o + 4)
                if (id == "fmt ") { ch = le16(o + 10); rate = le32(o + 12) }
                if (id == "data") {
                    if (size < 0 || o + 8 + size > bytes.size) size = bytes.size - o - 8
                    val n = size / 2
                    val s = ShortArray(n) { le16(o + 8 + 2 * it).toShort() }
                    return WavData(rate, ch, s)
                }
                o += 8 + size
            }
            error("no data chunk")
        }

        fun read(f: File) = parse(f.readBytes())
    }
}

fun nearly(a: Double, b: Double, tol: Double) = abs(a - b) <= tol
