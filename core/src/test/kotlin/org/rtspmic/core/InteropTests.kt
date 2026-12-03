package org.rtspmic.core

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.rtspmic.core.audio.OutputFormat
import org.rtspmic.core.audio.StreamHub
import org.rtspmic.core.audio.StreamParams
import org.rtspmic.core.auth.Credentials
import org.rtspmic.core.http.AudioStreamHandler
import org.rtspmic.core.http.HttpServer
import org.rtspmic.core.http.HttpSettings
import org.rtspmic.core.rtsp.RtspServer
import org.rtspmic.core.rtsp.RtspSettings
import org.rtspmic.core.util.Logger
import java.io.File
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * End-to-end tests against the real servers, with ffmpeg as an independent third-party client.
 * Skipped automatically when ffmpeg is not installed.
 */
class InteropTests {
    private lateinit var tmp: File
    private var hub: StreamHub? = null
    private var tone: ToneSource? = null
    private var rtsp: RtspServer? = null
    private var http: HttpServer? = null
    private val log = Logger.NONE

    @BeforeTest fun setUp() {
        assumeTrue(Tools.ffmpeg != null, "ffmpeg not installed")
        tmp = Files.createTempDirectory("rtspmic-test").toFile()
    }

    @AfterTest fun tearDown() {
        tone?.stop(); rtsp?.stop(); http?.stop(); hub?.close()
        if (::tmp.isInitialized) tmp.deleteRecursively()
    }

    private fun aacTestUnits(rate: Int, ch: Int): List<ByteArray> {
        val f = File(tmp, "tone.aac")
        // lavfi sine defaults to 1/8 full scale; x4 matches the 0.5 amplitude of the other test tones.
        val src = if (ch == 1) "sine=frequency=1000:sample_rate=$rate,volume=4" else "sine=frequency=1000:sample_rate=$rate,volume=4,aformat=channel_layouts=stereo"
        val (code, out) = Tools.run(Tools.ffmpeg!!, "-nostdin", "-loglevel", "error", "-f", "lavfi", "-i", src, "-t", "8", "-c:a", "aac", "-b:a", "96k", "-f", "adts", "-y", f.path)
        assertEquals(0, code, out)
        return AdtsParser.accessUnits(f.readBytes())
    }

    private fun start(
        format: OutputFormat, channels: Int = 1, rate: Int = 48000,
        rtspAuth: Credentials? = null, httpAuth: Credentials? = null
    ) {
        val params = StreamParams(rate, channels, format)
        val units = aacTestUnits(rate, channels)
        val h = newHub(params, units)
        hub = h
        tone = ToneSource(h, params).also { it.start() }
        rtsp = RtspServer(RtspSettings(0, "audio", rtspAuth), { h }, log).also { it.start() }
        val audio = AudioStreamHandler(log)
        http = HttpServer(HttpSettings(0, httpAuth), { req, res ->
            if (!audio.handle(req, res, h)) res.sendText(404, "no\n")
        }, log).also { it.start() }
    }

    /** Runs ffmpeg against [url] for [seconds] and returns the decoded WAV. */
    private fun capture(vararg inputArgs: String, url: String, seconds: Int = 3, channels: Int? = null): WavData {
        val out = File(tmp, "out-${System.nanoTime()}.wav")
        val cmd = mutableListOf(Tools.ffmpeg!!, "-nostdin", "-loglevel", "error")
        cmd += inputArgs
        cmd += listOf("-i", url, "-t", seconds.toString())
        if (channels != null) cmd += listOf("-ac", channels.toString())
        cmd += listOf("-c:a", "pcm_s16le", "-f", "wav", "-y", out.path)
        val (code, log) = Tools.run(*cmd.toTypedArray(), timeoutSec = 40)
        assertEquals(0, code, "ffmpeg failed: $log")
        return WavData.read(out)
    }

    private fun rtspUrl(path: String = "audio", cred: String = "") = "rtsp://$cred" + "127.0.0.1:${rtsp!!.port}/$path"
    private fun httpUrl(path: String, cred: String = "") = "http://$cred" + "127.0.0.1:${http!!.port}$path"

    private fun assertTone(w: WavData, freq: Double = 1000.0, channel: Int = 0, minSeconds: Double = 2.0, expectedAmp: Double = 16384.0) {
        assertTrue(w.seconds >= minSeconds, "only ${w.seconds}s decoded")
        val amp = w.toneAmplitude(freq, channel)
        assertTrue(nearly(amp, expectedAmp, expectedAmp * 0.2), "tone amplitude $amp at $freq Hz, expected about $expectedAmp")
    }

    // ---- RTSP ----

    @Test fun rtspPcmOverUdp() { start(OutputFormat.PCM); assertTone(capture("-rtsp_transport", "udp", url = rtspUrl())) }
    @Test fun rtspPcmOverTcp() { start(OutputFormat.PCM); assertTone(capture("-rtsp_transport", "tcp", url = rtspUrl())) }
    @Test fun rtspOpusOverUdp() { start(OutputFormat.OPUS); assertTone(capture("-rtsp_transport", "udp", url = rtspUrl(), channels = 1)) }
    @Test fun rtspOpusOverTcp() { start(OutputFormat.OPUS); assertTone(capture("-rtsp_transport", "tcp", url = rtspUrl(), channels = 1)) }
    @Test fun rtspAacOverUdp() { start(OutputFormat.AAC); assertTone(capture("-rtsp_transport", "udp", url = rtspUrl())) }
    @Test fun rtspAacOverTcp() { start(OutputFormat.AAC); assertTone(capture("-rtsp_transport", "tcp", url = rtspUrl())) }

    @Test fun rtspStereoPcmKeepsChannelsSeparate() {
        start(OutputFormat.PCM, channels = 2)
        val w = capture("-rtsp_transport", "tcp", url = rtspUrl())
        assertEquals(2, w.channels)
        assertTone(w, 1000.0, 0); assertTone(w, 2000.0, 1)
        assertTrue(w.toneAmplitude(2000.0, 0) < 1500, "right tone leaked into left")
    }

    /** An unmodified ffmpeg/BirdNET-style client must see the real channel count of an Opus stream. */
    @Test fun rtspOpusChannelCountSeenByFfprobe() {
        for (channels in 1..2) {
            tearDown(); setUp()
            start(OutputFormat.OPUS, channels = channels)
            val (code, out) = Tools.run("ffprobe", "-v", "error", "-rtsp_transport", "tcp", "-show_entries", "stream=codec_name,sample_rate,channels", "-of", "csv=p=0", rtspUrl())
            assertEquals(0, code, out)
            assertEquals("opus,48000,$channels", out.trim(), "channels=$channels")
        }
    }

    @Test fun rtspOpus24kHz() {
        start(OutputFormat.OPUS, rate = 24000)
        assertTone(capture("-rtsp_transport", "tcp", url = rtspUrl(), channels = 1))
    }

    @Test fun rtspMultipleSimultaneousClientsAndIndependentDisconnect() {
        start(OutputFormat.OPUS)
        val pool = Executors.newFixedThreadPool(3)
        val results = (1..3).map { i ->
            pool.submit<WavData> { capture("-rtsp_transport", if (i == 1) "udp" else "tcp", url = rtspUrl(), seconds = if (i == 2) 2 else 4, channels = 1) }
        }
        Thread.sleep(1500)
        assertTrue(rtsp!!.playingClients >= 2, "expected concurrent clients, got ${rtsp!!.playingClients}")
        val w = results.map { it.get(60, TimeUnit.SECONDS) }
        pool.shutdown()
        w.forEach { assertTone(it, minSeconds = 1.2) }
        // Client 2 left early; the others must have run their full length and capture kept going.
        assertTrue(w[0].seconds > 3.0 && w[2].seconds > 3.0, "long clients cut short: ${w.map { it.seconds }}")
        Thread.sleep(1200)
        assertEquals(0, rtsp!!.playingClients, "sessions leaked after clients left")
        assertEquals(0, hub!!.clientCounts().values.sum(), "encoder subscriptions leaked")
        // New client after all disconnected still works.
        assertTone(capture("-rtsp_transport", "tcp", url = rtspUrl(), channels = 1))
    }

    @Test fun rtspUnknownPathIs404AndServerSurvivesMalformedInput() {
        start(OutputFormat.PCM)
        val (code, _) = Tools.run(Tools.ffmpeg!!, "-nostdin", "-loglevel", "error", "-i", rtspUrl("nope"), "-t", "1", "-f", "null", "-")
        assertTrue(code != 0)
        for (junk in listOf("GARBAGE\r\n\r\n", "PLAY\r\n\r\n", "\u0000\u0001\u0002\r\n", "OPTIONS * RTSP/1.0\r\n" + "X: " + "a".repeat(10000) + "\r\n\r\n")) {
            Socket("127.0.0.1", rtsp!!.port).use { s ->
                s.soTimeout = 3000
                s.getOutputStream().write(junk.toByteArray(Charsets.ISO_8859_1)); s.getOutputStream().flush()
                val reply = runCatching { s.getInputStream().readBytes().toString(Charsets.ISO_8859_1) }.getOrDefault("")
                assertTrue(reply.isEmpty() || reply.startsWith("RTSP/1.0 400"), "unexpected reply: $reply")
            }
        }
        assertTone(capture("-rtsp_transport", "tcp", url = rtspUrl()))
        assertTrue(rtsp!!.isHealthy())
    }

    @Test fun rtspSdpAdvertisesRealCodecParameters() {
        for ((fmt, needle) in listOf(
            OutputFormat.PCM to "L16/48000/1", OutputFormat.OPUS to "opus/48000/1", OutputFormat.AAC to "mpeg4-generic/48000/1"
        )) {
            tearDown(); setUp()
            start(fmt)
            val sdp = Socket("127.0.0.1", rtsp!!.port).use { s ->
                s.getOutputStream().write("DESCRIBE rtsp://127.0.0.1/audio RTSP/1.0\r\nCSeq: 1\r\nAccept: application/sdp\r\n\r\n".toByteArray())
                s.soTimeout = 3000
                val buf = ByteArray(4096); val n = s.getInputStream().read(buf)
                String(buf, 0, n)
            }
            assertTrue(sdp.startsWith("RTSP/1.0 200"), sdp)
            assertTrue(needle in sdp, "SDP lacks $needle:\n$sdp")
            if (fmt == OutputFormat.AAC) assertTrue("config=1188" in sdp)
        }
    }

    @Test fun rtspStalledTcpClientDoesNotAffectOthersOrCapture() {
        start(OutputFormat.PCM)
        // A client that requests interleaved PCM and then never reads a byte.
        val stalled = Socket("127.0.0.1", rtsp!!.port)
        stalled.receiveBufferSize = 2048
        val o = stalled.getOutputStream()
        fun send(s: String) { o.write(s.toByteArray()); o.flush() }
        val base = "rtsp://127.0.0.1:${rtsp!!.port}/audio"
        send("SETUP $base/trackID=0 RTSP/1.0\r\nCSeq: 1\r\nTransport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n\r\n")
        val buf = ByteArray(2048); val n = stalled.getInputStream().read(buf)
        val session = Regex("Session: ([0-9A-F]+)").find(String(buf, 0, n))!!.groupValues[1]
        send("PLAY $base RTSP/1.0\r\nCSeq: 2\r\nSession: $session\r\n\r\n")
        Thread.sleep(300)
        // From here on the stalled client never reads again.
        val w = capture("-rtsp_transport", "tcp", url = rtspUrl(), seconds = 4)
        assertTone(w, minSeconds = 3.0)
        assertTrue(tone!!.maxPublishNanos < 100_000_000L, "capture publish blocked for ${tone!!.maxPublishNanos / 1e6} ms")
        stalled.close()
    }

    @Test fun rtspDigestAuthentication() {
        start(OutputFormat.PCM, rtspAuth = Credentials("bird", "s3cret!"))
        val (code, _) = Tools.run(Tools.ffmpeg!!, "-nostdin", "-loglevel", "error", "-rtsp_transport", "tcp", "-i", rtspUrl(), "-t", "1", "-f", "null", "-")
        assertTrue(code != 0, "unauthenticated access must fail")
        val (code2, _) = Tools.run(Tools.ffmpeg!!, "-nostdin", "-loglevel", "error", "-rtsp_transport", "tcp", "-i", rtspUrl(cred = "bird:wrong@"), "-t", "1", "-f", "null", "-")
        assertTrue(code2 != 0, "wrong password must fail")
        assertTone(capture("-rtsp_transport", "tcp", url = rtspUrl(cred = "bird:s3cret!@")))
        assertTone(capture("-rtsp_transport", "udp", url = rtspUrl(cred = "bird:s3cret!@")))
    }

    // ---- HTTP ----

    @Test fun httpLiveWav() {
        start(OutputFormat.PCM)
        assertTone(capture(url = httpUrl("/stream.wav")))
    }

    @Test fun httpFiniteWavHasExactLengthAndCorrectHeaders() {
        start(OutputFormat.PCM)
        val c = URL(httpUrl("/stream.wav?seconds=2&download=1")).openConnection() as HttpURLConnection
        assertEquals(200, c.responseCode)
        assertEquals("audio/wav", c.contentType)
        assertTrue(c.getHeaderField("Content-Disposition")!!.startsWith("attachment; filename=\"rtspmic-"))
        val bytes = c.inputStream.readBytes()
        assertEquals(44 + 2 * 48000 * 2, bytes.size)
        assertEquals(bytes.size.toLong(), c.getHeaderField("Content-Length").toLong())
        assertTone(WavData.parse(bytes), minSeconds = 1.9)
    }

    @Test fun httpOpusIsRealOggOpus() {
        start(OutputFormat.PCM)
        val c = URL(httpUrl("/stream.opus?seconds=3")).openConnection() as HttpURLConnection
        assertEquals("audio/ogg; codecs=opus", c.contentType)
        val ogg = File(tmp, "x.opus"); ogg.writeBytes(c.inputStream.readBytes())
        assertEquals("OggS", String(ogg.readBytes(), 0, 4))
        val (code, probe) = Tools.run(Tools.ffmpeg!!.replace("ffmpeg", "ffprobe"), "-v", "error", "-show_entries", "stream=codec_name,sample_rate,channels", "-of", "csv=p=0", ogg.path)
        assertEquals(0, code, probe)
        assertTrue(probe.trim().startsWith("opus,48000,1") || probe.contains("opus"), probe)
        assertTone(capture(url = httpUrl("/stream.opus"), channels = 1))
    }

    @Test fun httpAacAdts() {
        start(OutputFormat.PCM)
        val c = URL(httpUrl("/stream.aac?seconds=3")).openConnection() as HttpURLConnection
        assertEquals("audio/aac", c.contentType)
        val f = File(tmp, "x.aac"); f.writeBytes(c.inputStream.readBytes())
        assertTone(capture(url = httpUrl("/stream.aac")))
    }

    @Test fun httpDefaultStreamFollowsConfiguredFormat() {
        start(OutputFormat.OPUS)
        val c = URL(httpUrl("/stream?seconds=1")).openConnection() as HttpURLConnection
        assertEquals("audio/ogg; codecs=opus", c.contentType)
        c.inputStream.readBytes()
    }

    @Test fun httpRejectsBadParametersAndMethods() {
        start(OutputFormat.PCM)
        assertEquals(400, (URL(httpUrl("/stream.wav?seconds=0")).openConnection() as HttpURLConnection).responseCode)
        assertEquals(400, (URL(httpUrl("/stream.wav?seconds=abc")).openConnection() as HttpURLConnection).responseCode)
        val post = URL(httpUrl("/stream.wav")).openConnection() as HttpURLConnection
        post.requestMethod = "POST"; post.doOutput = true; post.outputStream.write(1)
        assertEquals(405, post.responseCode)
        Socket("127.0.0.1", http!!.port).use { s ->
            s.getOutputStream().write("NOT HTTP\r\n\r\n".toByteArray())
            assertTrue(String(s.getInputStream().readBytes()).startsWith("HTTP/1.1 400"))
        }
        assertTrue(http!!.isHealthy())
    }

    @Test fun httpTlsClientHelloIsClosedWithoutHttpReply() {
        start(OutputFormat.PCM)
        Socket("127.0.0.1", http!!.port).use { s ->
            // Start of a TLS 1.2 ClientHello record, including a 0x0A byte that used to be taken for a line end.
            s.getOutputStream().write(byteArrayOf(0x16, 0x03, 0x01, 0x00, 0x20, 0x01, 0x00, 0x00, 0x1c, 0x03, 0x03, 0x0a, 0x0a, 0x0a))
            s.getOutputStream().flush()
            assertEquals(0, s.getInputStream().readBytes().size, "server must not answer TLS with HTTP text")
        }
        assertTrue(http!!.isHealthy())
    }

    @Test fun httpSlowClientDoesNotBlockOthersAndConnectionsAreCounted() {
        start(OutputFormat.PCM)
        val slow = Socket("127.0.0.1", http!!.port)
        slow.receiveBufferSize = 1024
        slow.getOutputStream().write("GET /stream.wav HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
        slow.getOutputStream().flush()
        Thread.sleep(500)
        val w = capture(url = httpUrl("/stream.wav"), seconds = 4)
        assertTone(w, minSeconds = 3.0)
        assertTrue(tone!!.maxPublishNanos < 100_000_000L, "capture publish blocked")
        assertTrue(http!!.streamingClients >= 1)
        slow.close()
    }

    @Test fun httpDigestAuthentication() {
        start(OutputFormat.PCM, httpAuth = Credentials("bird", "s3cret!"))
        assertEquals(401, (URL(httpUrl("/stream.wav?seconds=1")).openConnection() as HttpURLConnection).responseCode)
        val (code, _) = Tools.run(Tools.ffmpeg!!, "-nostdin", "-loglevel", "error", "-i", httpUrl("/stream.wav", "bird:nope@"), "-t", "1", "-f", "null", "-")
        assertTrue(code != 0)
        assertTone(capture(url = httpUrl("/stream.wav", "bird:s3cret!@")))
    }
}
