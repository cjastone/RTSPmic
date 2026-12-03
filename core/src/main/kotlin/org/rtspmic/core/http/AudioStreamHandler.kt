package org.rtspmic.core.http

import org.rtspmic.core.audio.OutputFormat
import org.rtspmic.core.audio.StreamSource
import org.rtspmic.core.container.Aac
import org.rtspmic.core.container.OggOpusWriter
import org.rtspmic.core.container.WavHeader
import org.rtspmic.core.util.Logger
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Serves live audio over HTTP.
 *
 *  - `/stream`        configured default format
 *  - `/stream.wav`    16-bit PCM WAV (header sizes 0xFFFFFFFF = live), or a finite exact-length file with `?seconds=N`
 *  - `/stream.opus`   Ogg Opus
 *  - `/stream.aac`    AAC-LC in ADTS framing
 *
 * `?download=1` adds a Content-Disposition attachment header.
 * Nothing is buffered beyond the per-client bounded queue of the hub.
 */
class AudioStreamHandler(private val logger: Logger = Logger.NONE) {

    /** Returns true if the path belonged to this handler. */
    fun handle(req: HttpRequest, res: HttpResponse, source: StreamSource?): Boolean {
        val format = when (req.path) {
            "/stream" -> source?.params?.defaultFormat ?: OutputFormat.PCM
            "/stream.wav" -> OutputFormat.PCM
            "/stream.opus" -> OutputFormat.OPUS
            "/stream.aac" -> OutputFormat.AAC
            else -> return false
        }
        if (req.method != "GET" && req.method != "HEAD") {
            res.sendText(405, "Use GET\n", headers = mapOf("Allow" to "GET, HEAD"))
            return true
        }
        if (source == null) {
            res.sendText(503, "Audio capture is not running\n")
            return true
        }
        if (!source.supports(format)) {
            res.sendText(409, "${format.id} is not available at ${source.params.sampleRate} Hz\n")
            return true
        }
        val seconds = req.query["seconds"]?.let {
            val v = it.toIntOrNull()
            if (v == null || v !in 1..3600) {
                res.sendText(400, "seconds must be 1..3600\n")
                return true
            }
            v
        }
        stream(format, req, res, source, seconds)
        return true
    }

    private fun stream(format: OutputFormat, req: HttpRequest, res: HttpResponse, source: StreamSource, seconds: Int?) {
        val p = source.params
        val sub = source.subscribe(format)
        if (sub == null) {
            res.sendText(503, "${format.id} encoder unavailable\n")
            return
        }
        try {
            val ext = when (format) { OutputFormat.PCM -> "wav"; OutputFormat.OPUS -> "opus"; OutputFormat.AAC -> "aac" }
            val type = when (format) {
                OutputFormat.PCM -> "audio/wav"
                OutputFormat.OPUS -> "audio/ogg; codecs=opus"
                OutputFormat.AAC -> "audio/aac"
            }
            val headers = LinkedHashMap<String, String>()
            headers["X-Content-Type-Options"] = "nosniff"
            if (req.query["download"] == "1" || seconds != null && req.query["download"] != "0" && format == OutputFormat.PCM) {
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                headers["Content-Disposition"] = "attachment; filename=\"rtspmic-$stamp.$ext\""
            }
            val bytesPerSecond = p.sampleRate.toLong() * p.channels * 2
            val finiteBytes = if (format == OutputFormat.PCM && seconds != null) bytesPerSecond * seconds else null
            val out = res.beginStream(
                200, type, "${format.id} /stream.$ext", headers,
                contentLength = finiteBytes?.let { 44 + it }
            ) ?: return // HEAD

            val limitSamples = seconds?.let { it.toLong() * p.sampleRate }
            var emittedSamples = 0L
            val ogg = if (format == OutputFormat.OPUS) OggOpusWriter(p.channels, p.sampleRate, PRE_SKIP_48K) else null
            if (format == OutputFormat.PCM) out.write(WavHeader.build(p.sampleRate, p.channels, finiteBytes))
            if (ogg != null) out.write(ogg.headerPages())
            out.flush()

            try {
                while (!sub.isClosed) {
                    val frame = sub.poll(500)
                    if (frame == null) {
                        // Source stalled: do not hold back a partially filled Ogg page.
                        ogg?.flush()?.let { out.write(it); out.flush() }
                        continue
                    }
                    when (format) {
                        OutputFormat.PCM -> {
                            if (limitSamples != null) {
                                val take = minOf(frame.durationSamples.toLong(), limitSamples - emittedSamples).toInt()
                                out.write(frame.data, 0, take * p.channels * 2)
                            } else {
                                out.write(frame.data)
                            }
                        }
                        OutputFormat.OPUS -> {
                            val samples48 = (frame.durationSamples.toLong() * 48000 / p.sampleRate).toInt()
                            ogg!!.add(frame.data, samples48)?.let { out.write(it) }
                        }
                        OutputFormat.AAC -> {
                            out.write(Aac.adtsHeader(frame.data.size, p.sampleRate, p.channels))
                            out.write(frame.data)
                        }
                    }
                    out.flush()
                    emittedSamples += frame.durationSamples
                    if (limitSamples != null && emittedSamples >= limitSamples) {
                        ogg?.flush(eos = true)?.let { out.write(it); out.flush() }
                        break
                    }
                }
            } catch (e: IOException) {
                // client closed the connection
            }
        } finally {
            sub.close()
        }
    }

    companion object {
        /** Typical Opus encoder delay at 48 kHz (6.5 ms); signalled so players trim the priming samples. */
        const val PRE_SKIP_48K = 312
    }
}
