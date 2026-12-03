package org.rtspmic.core.rtsp

import org.rtspmic.core.audio.EncodedFrame
import org.rtspmic.core.audio.StreamSource
import org.rtspmic.core.audio.Subscription
import org.rtspmic.core.auth.Credentials
import org.rtspmic.core.auth.DigestAuthenticator
import org.rtspmic.core.rtp.Rtcp
import org.rtspmic.core.rtp.RtpPacketizer
import org.rtspmic.core.rtp.Sdp
import org.rtspmic.core.util.ClientInfo
import org.rtspmic.core.util.Logger
import org.rtspmic.core.util.StallWatchdog
import org.rtspmic.core.util.daemonThreadFactory
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

data class RtspSettings(
    val port: Int,
    /** Stream path without leading or trailing slash, e.g. "audio". */
    val path: String,
    val auth: Credentials? = null
)

/**
 * Audio-only RTSP 1.0 server (RFC 2326): OPTIONS, DESCRIBE, SETUP, PLAY, PAUSE, TEARDOWN,
 * GET/SET_PARAMETER. Media goes out as RTP over UDP or interleaved over the RTSP TCP connection.
 *
 * Every session has its own sender thread reading from its own bounded [Subscription], so
 * a slow or dead client can only ever stall itself.
 */
class RtspServer(
    private val settings: RtspSettings,
    private val sourceProvider: () -> StreamSource?,
    private val logger: Logger = Logger.NONE
) {
    private val ids = AtomicLong()
    private val connections = ConcurrentHashMap<Long, Connection>()
    private val authenticator = settings.auth?.let { DigestAuthenticator(REALM, it) }
    private val executor = Executors.newCachedThreadPool(daemonThreadFactory("rtsp-conn"))
    private val watchdog = StallWatchdog(10_000)
    private val normalizedPath = settings.path.trim('/')

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    @Volatile
    var isRunning = false
        private set

    /** Set when the accept loop died unexpectedly; the supervisor should restart the server. */
    @Volatile
    var failure: Throwable? = null
        private set

    val port: Int get() = serverSocket?.localPort ?: settings.port

    val playingClients: Int get() = connections.values.count { it.session?.playing == true }

    fun clients(): List<ClientInfo> = connections.values.mapNotNull { c ->
        val s = c.session
        if (s != null && s.playing) ClientInfo(c.id, c.remoteText, "RTSP", s.transportText, c.sinceMillis) else null
    }

    fun isHealthy(): Boolean {
        val ss = serverSocket
        return isRunning && failure == null && ss != null && ss.isBound && !ss.isClosed && acceptThread?.isAlive == true
    }

    @Synchronized
    fun start() {
        check(!isRunning) { "already running" }
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(settings.port), 16)
        serverSocket = ss
        failure = null
        isRunning = true
        acceptThread = Thread({ acceptLoop(ss) }, "rtsp-accept").apply { isDaemon = true; start() }
        logger.i(TAG, "RTSP server listening on port ${ss.localPort}, path /$normalizedPath, auth ${if (authenticator != null) "on" else "off"}")
    }

    @Synchronized
    fun stop() {
        if (!isRunning && serverSocket == null) return
        isRunning = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        for (c in connections.values) c.close("server stopping")
        executor.shutdownNow()
        watchdog.close()
        logger.i(TAG, "RTSP server stopped")
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (isRunning) {
            val s = try {
                ss.accept()
            } catch (e: IOException) {
                if (isRunning) {
                    failure = e
                    logger.e(TAG, "RTSP accept loop failed", e)
                }
                return
            } catch (e: Throwable) {
                failure = e
                logger.e(TAG, "RTSP accept loop crashed", e)
                return
            }
            if (connections.size >= MAX_CONNECTIONS) {
                logger.w(TAG, "Too many RTSP connections, rejecting ${s.remoteSocketAddress}")
                runCatching { s.close() }
                continue
            }
            val c = Connection(ids.incrementAndGet(), s)
            connections[c.id] = c
            try {
                executor.execute(c)
            } catch (e: Exception) {
                connections.remove(c.id)
                runCatching { s.close() }
            }
        }
    }

    private enum class Target { NONE, STREAM, TRACK, WILDCARD }

    private class Transport(
        val tcp: Boolean, val rtpChannel: Int, val rtcpChannel: Int,
        val clientRtpPort: Int, val clientRtcpPort: Int
    )

    private class Request(val method: String, val uri: String, val headers: Map<String, String>) {
        val cseq: String? get() = headers["cseq"]
    }

    private inner class Connection(val id: Long, val socket: Socket) : Runnable {
        val sinceMillis = System.currentTimeMillis()
        val remoteText: String = (socket.remoteSocketAddress as? InetSocketAddress)?.let { "${it.address.hostAddress}:${it.port}" } ?: "?"
        private val input = BufferedInputStream(socket.getInputStream(), 4096)
        private val out = BufferedOutputStream(socket.getOutputStream(), 4096)
        private val writeLock = Any()

        @Volatile
        private var writeStartNanos = 0L

        @Volatile
        var lastActivity = System.currentTimeMillis()

        @Volatile
        var session: Session? = null

        @Volatile
        private var closed = false

        /** Connections that never send a byte (health probes, port scanners) are not logged. */
        private var announced = false
        private val watchHandle = watchdog.watch(socket) { writeStartNanos }

        override fun run() {
            var reason = "client closed connection"
            try {
                socket.tcpNoDelay = true
                socket.soTimeout = 5_000
                loop@ while (!closed) {
                    val first = try {
                        input.read()
                    } catch (e: SocketTimeoutException) {
                        val limit = if (session != null) SESSION_TIMEOUT_SECONDS * 1500L else 60_000L
                        if (System.currentTimeMillis() - lastActivity > limit) { reason = "idle timeout"; break@loop }
                        continue@loop
                    }
                    if (first < 0) break
                    lastActivity = System.currentTimeMillis()
                    if (!announced) { announced = true; logger.i(TAG, "RTSP connection from $remoteText") }
                    if (first == '$'.code) {
                        skipInterleaved()
                        continue
                    }
                    val req = try {
                        readRequest(first)
                    } catch (e: ProtocolViolation) {
                        logger.w(TAG, "Malformed RTSP request from $remoteText: ${e.message}")
                        respond(400, "Bad Request", null)
                        reason = "malformed request"
                        break@loop
                    }
                    handle(req)
                }
            } catch (e: IOException) {
                if (!closed) reason = "I/O error: ${e.message}"
            } catch (e: Throwable) {
                logger.e(TAG, "Unexpected RTSP connection error from $remoteText", e)
                reason = "internal error"
            } finally {
                close(reason)
            }
        }

        fun close(reason: String) {
            if (closed) return
            closed = true
            val s = session
            session = null
            val wasPlaying = s?.playing == true
            s?.close()
            runCatching { watchHandle.close() }
            runCatching { socket.close() }
            connections.remove(id)
            if (announced) logger.i(TAG, "RTSP connection from $remoteText closed ($reason)${if (wasPlaying) ", playback ended" else ""}")
        }

        private fun skipInterleaved() {
            val ch = input.read()
            val hi = input.read()
            val lo = input.read()
            if (lo < 0) throw IOException("eof")
            var n = (hi shl 8) or lo
            while (n > 0) {
                val k = input.skip(n.toLong()).toInt()
                if (k <= 0) { if (input.read() < 0) throw IOException("eof"); n-- } else n -= k
            }
            lastActivity = System.currentTimeMillis()
            if (ch < 0) throw IOException("eof")
        }

        private fun readLine(first: Int?): String {
            val sb = StringBuilder()
            var c = first ?: input.read()
            while (true) {
                if (c < 0) throw IOException("eof")
                if (c == '\n'.code) break
                if (c != '\r'.code) {
                    sb.append(c.toChar())
                    if (sb.length > MAX_LINE) throw ProtocolViolation("line too long")
                }
                c = input.read()
            }
            return sb.toString()
        }

        private fun readRequest(first: Int): Request {
            var line = readLine(first)
            // Tolerate stray blank lines between requests.
            var guard = 0
            while (line.isEmpty() && guard++ < 4) line = readLine(null)
            val parts = line.split(' ').filter { it.isNotEmpty() }
            if (parts.size != 3 || !parts[2].startsWith("RTSP/")) throw ProtocolViolation("bad request line")
            val headers = LinkedHashMap<String, String>()
            while (true) {
                val h = readLine(null)
                if (h.isEmpty()) break
                if (headers.size >= MAX_HEADERS) throw ProtocolViolation("too many headers")
                val i = h.indexOf(':')
                if (i <= 0) throw ProtocolViolation("bad header")
                headers[h.substring(0, i).trim().lowercase(Locale.ROOT)] = h.substring(i + 1).trim()
            }
            val len = headers["content-length"]?.toIntOrNull() ?: 0
            if (len < 0 || len > MAX_BODY) throw ProtocolViolation("bad content length")
            var left = len
            while (left > 0) {
                if (input.read() < 0) throw IOException("eof")
                left--
            }
            return Request(parts[0].uppercase(Locale.ROOT), parts[1], headers)
        }

        private fun targetOf(uri: String): Target {
            if (uri == "*") return Target.WILDCARD
            var path = uri
            if (path.regionMatches(0, "rtsp://", 0, 7, ignoreCase = true)) {
                val slash = path.indexOf('/', 7)
                path = if (slash < 0) "" else path.substring(slash)
            }
            val q = path.indexOf('?')
            if (q >= 0) path = path.substring(0, q)
            path = path.trim('/')
            return when {
                path == normalizedPath -> Target.STREAM
                path == "$normalizedPath/trackID=0" || path == "$normalizedPath/streamid=0" -> Target.TRACK
                else -> Target.NONE
            }
        }

        private fun authority(uri: String): String {
            if (uri.regionMatches(0, "rtsp://", 0, 7, ignoreCase = true)) {
                val slash = uri.indexOf('/', 7)
                val a = if (slash < 0) uri.substring(7) else uri.substring(7, slash)
                return a.substringAfterLast('@')
            }
            return "${socket.localAddress.hostAddress}:${settings.port}"
        }

        private fun handle(req: Request) {
            val cseq = req.cseq
            if (cseq == null) {
                respond(400, "Bad Request", null)
                return
            }
            if (authenticator != null && req.method != "OPTIONS") {
                val result = authenticator.verify(req.method, req.headers["authorization"])
                if (result != DigestAuthenticator.Result.OK) {
                    if (result == DigestAuthenticator.Result.UNAUTHORIZED && req.headers.containsKey("authorization")) {
                        logger.w(TAG, "RTSP authentication failed from $remoteText")
                        try { Thread.sleep(300) } catch (_: InterruptedException) { }
                    }
                    respond(401, "Unauthorized", cseq, listOf("WWW-Authenticate" to authenticator.challenge(result == DigestAuthenticator.Result.STALE)))
                    return
                }
            }
            when (req.method) {
                "OPTIONS" -> respond(200, "OK", cseq, listOf("Public" to "OPTIONS, DESCRIBE, SETUP, PLAY, PAUSE, TEARDOWN, GET_PARAMETER, SET_PARAMETER"))
                "DESCRIBE" -> describe(req, cseq)
                "SETUP" -> setup(req, cseq)
                "PLAY" -> play(req, cseq)
                "PAUSE" -> pause(req, cseq)
                "TEARDOWN" -> teardown(req, cseq)
                "GET_PARAMETER", "SET_PARAMETER" -> {
                    // Keep-alive pings are accepted with or without a session; a wrong session id is an error.
                    if (req.headers.containsKey("session") && !sessionMatches(req)) respond(454, "Session Not Found", cseq)
                    else respond(200, "OK", cseq, sessionHeader())
                }
                else -> respond(501, "Not Implemented", cseq)
            }
        }

        private fun sessionHeader(): List<Pair<String, String>> =
            session?.let { listOf("Session" to "${it.id};timeout=$SESSION_TIMEOUT_SECONDS") } ?: emptyList()

        private fun sessionMatches(req: Request): Boolean {
            val s = session ?: return false
            val id = req.headers["session"]?.substringBefore(';')?.trim()
            return id == s.id
        }

        private fun describe(req: Request, cseq: String) {
            if (targetOf(req.uri) == Target.NONE) { respond(404, "Not Found", cseq); return }
            val source = sourceProvider()
            val format = source?.params?.defaultFormat
            if (source == null || format == null || !source.supports(format)) {
                respond(503, "Service Unavailable", cseq)
                return
            }
            val pk = RtpPacketizer.create(format, source.params)
            val sdp = Sdp.build(pk, socket.localAddress.hostAddress ?: "0.0.0.0")
            val base = "rtsp://${authority(req.uri)}/$normalizedPath/"
            respond(200, "OK", cseq, listOf("Content-Base" to base, "Content-Type" to "application/sdp"), sdp)
        }

        private fun parseTransport(header: String): Transport? {
            for (alt in header.split(',')) {
                val tokens = alt.split(';').map { it.trim() }
                if (tokens.isEmpty()) continue
                val proto = tokens[0].uppercase(Locale.ROOT)
                if (!proto.startsWith("RTP/AVP")) continue
                if (tokens.any { it.equals("multicast", ignoreCase = true) }) continue
                val tcp = proto.endsWith("/TCP")
                fun range(key: String): Pair<Int, Int>? {
                    val t = tokens.firstOrNull { it.startsWith("$key=", ignoreCase = true) } ?: return null
                    val v = t.substringAfter('=').split('-')
                    val a = v[0].toIntOrNull() ?: return null
                    val b = v.getOrNull(1)?.toIntOrNull() ?: (a + 1)
                    return a to b
                }
                if (tcp) {
                    val (a, b) = range("interleaved") ?: (0 to 1)
                    if (a !in 0..255 || b !in 0..255) continue
                    return Transport(true, a, b, 0, 0)
                } else {
                    val (a, b) = range("client_port") ?: continue
                    if (a !in 1024..65535 || b !in 1024..65535) continue
                    return Transport(false, 0, 0, a, b)
                }
            }
            return null
        }

        private fun setup(req: Request, cseq: String) {
            val target = targetOf(req.uri)
            if (target != Target.TRACK && target != Target.STREAM) { respond(404, "Not Found", cseq); return }
            val source = sourceProvider()
            if (source == null || !source.supports(source.params.defaultFormat)) { respond(503, "Service Unavailable", cseq); return }
            val transport = parseTransport(req.headers["transport"] ?: "")
            if (transport == null) { respond(461, "Unsupported Transport", cseq); return }
            if (connections.size > MAX_CONNECTIONS) { respond(453, "Not Enough Bandwidth", cseq); return }
            session?.close()
            val s = try {
                Session(newSessionId(), transport, source.params.defaultFormat)
            } catch (e: IOException) {
                logger.e(TAG, "Cannot allocate UDP ports for RTSP session", e)
                respond(500, "Internal Server Error", cseq)
                return
            }
            session = s
            val reply = if (transport.tcp) {
                "RTP/AVP/TCP;unicast;interleaved=${transport.rtpChannel}-${transport.rtcpChannel}"
            } else {
                "RTP/AVP;unicast;client_port=${transport.clientRtpPort}-${transport.clientRtcpPort};server_port=${s.serverRtpPort}-${s.serverRtcpPort}"
            }
            respond(200, "OK", cseq, listOf("Transport" to reply, "Session" to "${s.id};timeout=$SESSION_TIMEOUT_SECONDS"))
        }

        private fun play(req: Request, cseq: String) {
            if (targetOf(req.uri) == Target.NONE) { respond(404, "Not Found", cseq); return }
            val s = session
            if (s == null || !sessionMatches(req)) { respond(454, "Session Not Found", cseq); return }
            val source = sourceProvider()
            if (source == null) { respond(503, "Service Unavailable", cseq); return }
            if (s.playing) { respond(200, "OK", cseq, sessionHeader() + ("Range" to "npt=0.000-")); return }
            val sub = source.subscribe(s.format)
            if (sub == null) { respond(503, "Service Unavailable", cseq); return }
            // Reply first so the response always precedes the first interleaved RTP frame.
            respond(200, "OK", cseq, sessionHeader() + ("Range" to "npt=0.000-"))
            s.startPlaying(sub, source)
            logger.i(TAG, "RTSP client $remoteText playing ${s.format.id} via ${s.transportText}")
        }

        private fun pause(req: Request, cseq: String) {
            val s = session
            if (s == null || !sessionMatches(req)) { respond(454, "Session Not Found", cseq); return }
            s.stopPlaying()
            respond(200, "OK", cseq, sessionHeader())
        }

        private fun teardown(req: Request, cseq: String) {
            val s = session
            if (s == null || !sessionMatches(req)) { respond(454, "Session Not Found", cseq); return }
            respond(200, "OK", cseq, sessionHeader())
            logger.i(TAG, "RTSP client $remoteText sent TEARDOWN")
            close("teardown")
        }

        fun respond(code: Int, reason: String, cseq: String?, headers: List<Pair<String, String>> = emptyList(), body: String? = null) {
            val sb = StringBuilder()
            sb.append("RTSP/1.0 $code $reason\r\n")
            if (cseq != null) sb.append("CSeq: $cseq\r\n")
            sb.append("Server: RTSPmic/1.0\r\n")
            sb.append("Date: ").append(httpDate()).append("\r\n")
            for ((k, v) in headers) sb.append(k).append(": ").append(v).append("\r\n")
            val bodyBytes = body?.toByteArray(Charsets.UTF_8)
            if (bodyBytes != null) sb.append("Content-Length: ${bodyBytes.size}\r\n")
            sb.append("\r\n")
            synchronized(writeLock) {
                writeStartNanos = System.nanoTime()
                try {
                    out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
                    if (bodyBytes != null) out.write(bodyBytes)
                    out.flush()
                } finally {
                    writeStartNanos = 0
                }
            }
        }

        fun writeInterleaved(channel: Int, data: ByteArray) {
            synchronized(writeLock) {
                writeStartNanos = System.nanoTime()
                try {
                    out.write('$'.code)
                    out.write(channel)
                    out.write(data.size shr 8)
                    out.write(data.size and 0xFF)
                    out.write(data)
                    out.flush()
                } finally {
                    writeStartNanos = 0
                }
            }
        }

        private fun newSessionId(): String {
            val r = java.security.SecureRandom()
            return "%08X".format(r.nextInt())
        }

        inner class Session(val id: String, val transport: Transport, val format: org.rtspmic.core.audio.OutputFormat) {
            @Volatile
            var playing = false
                private set
            private var rtpSocket: DatagramSocket? = null
            private var rtcpSocket: DatagramSocket? = null
            private var sender: Thread? = null
            private var rtcpReader: Thread? = null
            private var subscription: Subscription<EncodedFrame>? = null
            private val clientAddress: InetAddress = (socket.remoteSocketAddress as InetSocketAddress).address
            val serverRtpPort: Int
            val serverRtcpPort: Int
            val transportText: String get() = if (transport.tcp) "TCP" else "UDP"

            init {
                if (!transport.tcp) {
                    var bound = false
                    var attempts = 0
                    var rtp: DatagramSocket? = null
                    var rtcp: DatagramSocket? = null
                    while (!bound && attempts++ < 30) {
                        rtp = DatagramSocket(null).apply { bind(InetSocketAddress(0)) }
                        if (rtp.localPort % 2 != 0 || rtp.localPort >= 65535) { rtp.close(); continue }
                        try {
                            rtcp = DatagramSocket(null).apply { bind(InetSocketAddress(rtp.localPort + 1)) }
                            bound = true
                        } catch (e: IOException) {
                            rtp.close()
                        }
                    }
                    if (!bound || rtp == null || rtcp == null) throw IOException("no free UDP port pair")
                    rtpSocket = rtp
                    rtcpSocket = rtcp
                    serverRtpPort = rtp.localPort
                    serverRtcpPort = rtcp.localPort
                } else {
                    serverRtpPort = 0
                    serverRtcpPort = 0
                }
            }

            @Synchronized
            fun startPlaying(sub: Subscription<EncodedFrame>, source: StreamSource) {
                if (playing) { sub.close(); return }
                playing = true
                subscription = sub
                val pk = RtpPacketizer.create(format, source.params)
                sender = Thread({ sendLoop(sub, pk) }, "rtsp-send-$id").apply { isDaemon = true; start() }
                rtcpSocket?.let { sock ->
                    rtcpReader = Thread({ rtcpLoop(sock) }, "rtsp-rtcp-$id").apply { isDaemon = true; start() }
                }
            }

            @Synchronized
            fun stopPlaying() {
                playing = false
                subscription?.close()
                subscription = null
                sender?.interrupt()
                sender = null
            }

            private fun sendLoop(sub: Subscription<EncodedFrame>, pk: RtpPacketizer) {
                val packets = ArrayList<ByteArray>(8)
                var nextSr = System.currentTimeMillis() + 1000
                var reason = "stopped"
                try {
                    while (playing && !closed) {
                        val frame = sub.poll(500)
                        if (frame == null) {
                            if (sub.isClosed && playing) { reason = "stream ended"; break }
                        } else {
                            packets.clear()
                            pk.packetize(frame, packets)
                            for (p in packets) sendRtp(p)
                        }
                        val now = System.currentTimeMillis()
                        if (now >= nextSr && pk.packetCount > 0) {
                            sendRtcp(Rtcp.senderReport(pk, now))
                            nextSr = now + 5000
                        }
                    }
                } catch (e: IOException) {
                    reason = "send failed: ${e.message}"
                } catch (e: Throwable) {
                    reason = "sender error"
                    logger.e(TAG, "RTSP sender crashed", e)
                } finally {
                    sub.close()
                }
                if (playing && !closed) {
                    // The stream ended underneath a live session (format change, shutdown, failure).
                    this@Connection.close(reason)
                }
            }

            private fun sendRtp(p: ByteArray) {
                if (transport.tcp) writeInterleaved(transport.rtpChannel, p)
                else rtpSocket?.send(DatagramPacket(p, p.size, clientAddress, transport.clientRtpPort))
            }

            private fun sendRtcp(p: ByteArray) {
                if (transport.tcp) writeInterleaved(transport.rtcpChannel, p)
                else rtcpSocket?.send(DatagramPacket(p, p.size, clientAddress, transport.clientRtcpPort))
            }

            private fun rtcpLoop(sock: DatagramSocket) {
                val buf = ByteArray(1500)
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    while (!sock.isClosed) {
                        sock.receive(pkt)
                        if (pkt.address == clientAddress) lastActivity = System.currentTimeMillis()
                    }
                } catch (_: IOException) {
                }
            }

            fun close() {
                stopPlaying()
                runCatching { rtpSocket?.close() }
                runCatching { rtcpSocket?.close() }
            }
        }
    }

    private class ProtocolViolation(message: String) : Exception(message)

    companion object {
        private const val TAG = "RTSP"
        private const val REALM = "RTSPmic"
        private const val SESSION_TIMEOUT_SECONDS = 60
        private const val MAX_CONNECTIONS = 24
        private const val MAX_LINE = 4096
        private const val MAX_HEADERS = 64
        private const val MAX_BODY = 65536

        private fun httpDate(): String {
            val f = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            f.timeZone = TimeZone.getTimeZone("GMT")
            return f.format(Date())
        }
    }
}
