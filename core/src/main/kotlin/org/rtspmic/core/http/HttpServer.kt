package org.rtspmic.core.http

import org.rtspmic.core.auth.Credentials
import org.rtspmic.core.auth.DigestAuthenticator
import org.rtspmic.core.util.ClientInfo
import org.rtspmic.core.util.Logger
import org.rtspmic.core.util.StallWatchdog
import org.rtspmic.core.util.daemonThreadFactory
import java.io.BufferedInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

data class HttpSettings(val port: Int, val auth: Credentials? = null)

class HttpRequest(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    /** Header names are lower-case. */
    val headers: Map<String, String>,
    val body: ByteArray,
    val remote: String
)

fun interface HttpHandler {
    fun handle(request: HttpRequest, response: HttpResponse)
}

/** One response per request. Exactly one of the send* / [beginStream] calls should be made. */
class HttpResponse internal constructor(
    private val out: OutputStream,
    private val isHead: Boolean,
    private val onStreamStart: (kind: String) -> (() -> Unit)
) {
    @Volatile
    var committed = false
        private set
    private var streamHandle: (() -> Unit)? = null

    fun send(status: Int, contentType: String, body: ByteArray, headers: Map<String, String> = emptyMap()) {
        check(!committed) { "response already committed" }
        committed = true
        val sb = head(status, contentType, headers)
        sb.append("Content-Length: ${body.size}\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (!isHead) out.write(body)
        out.flush()
    }

    fun sendText(status: Int, text: String, contentType: String = "text/plain; charset=utf-8", headers: Map<String, String> = emptyMap()) =
        send(status, contentType, text.toByteArray(Charsets.UTF_8), headers)

    fun sendJson(status: Int, json: String, headers: Map<String, String> = emptyMap()) =
        send(status, "application/json; charset=utf-8", json.toByteArray(Charsets.UTF_8), headers)

    /**
     * Starts a response of unknown (or [contentLength]) size and returns the body stream. The
     * connection is closed afterwards. [kind] labels the client in status output.
     */
    fun beginStream(status: Int, contentType: String, kind: String, headers: Map<String, String> = emptyMap(), contentLength: Long? = null): OutputStream? {
        check(!committed) { "response already committed" }
        committed = true
        val sb = head(status, contentType, headers + mapOf("Cache-Control" to "no-store"))
        if (contentLength != null) sb.append("Content-Length: $contentLength\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        out.flush()
        if (isHead) return null
        streamHandle = onStreamStart(kind)
        return out
    }

    internal fun endStream() {
        streamHandle?.invoke()
        streamHandle = null
    }

    private fun head(status: Int, contentType: String, headers: Map<String, String>): StringBuilder {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $status ${reason(status)}\r\n")
        sb.append("Server: RTSPmic/1.0\r\n")
        sb.append("Date: ").append(httpDate()).append("\r\n")
        sb.append("Content-Type: $contentType\r\n")
        sb.append("Connection: close\r\n")
        for ((k, v) in headers) sb.append(k).append(": ").append(v).append("\r\n")
        return sb
    }

    companion object {
        fun reason(code: Int) = when (code) {
            100 -> "Continue"; 200 -> "OK"; 202 -> "Accepted"; 204 -> "No Content"; 400 -> "Bad Request"; 401 -> "Unauthorized"
            403 -> "Forbidden"; 404 -> "Not Found"; 405 -> "Method Not Allowed"; 408 -> "Request Timeout"
            409 -> "Conflict"; 411 -> "Length Required"; 413 -> "Payload Too Large"; 415 -> "Unsupported Media Type"
            422 -> "Unprocessable Entity"; 500 -> "Internal Server Error"; 501 -> "Not Implemented"; 503 -> "Service Unavailable"
            else -> "Status"
        }

        internal fun httpDate(): String {
            val f = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            f.timeZone = TimeZone.getTimeZone("GMT")
            return f.format(Date())
        }
    }
}

/**
 * Small HTTP/1.1 server: one thread per connection, bounded connection count, request size limits,
 * optional Digest authentication for every request, `Connection: close` always (no keep-alive state).
 */
class HttpServer(
    private val settings: HttpSettings,
    private val handler: HttpHandler,
    private val logger: Logger = Logger.NONE
) {
    private val ids = AtomicLong()
    private val connections = ConcurrentHashMap<Long, Socket>()
    private val streams = ConcurrentHashMap<Long, ClientInfo>()
    private val executor = Executors.newCachedThreadPool(daemonThreadFactory("http-conn"))
    private val watchdog = StallWatchdog(10_000)
    private val authenticator = settings.auth?.let { DigestAuthenticator(REALM, it) }
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    @Volatile
    var isRunning = false
        private set

    @Volatile
    var failure: Throwable? = null
        private set

    val port: Int get() = serverSocket?.localPort ?: settings.port

    /** Clients currently receiving a streaming (audio) response. */
    val streamingClients: Int get() = streams.size

    fun clients(): List<ClientInfo> = streams.values.toList()

    fun isHealthy(): Boolean {
        val ss = serverSocket
        return isRunning && failure == null && ss != null && ss.isBound && !ss.isClosed && acceptThread?.isAlive == true
    }

    @Synchronized
    fun start() {
        check(!isRunning) { "already running" }
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(settings.port), 32)
        serverSocket = ss
        failure = null
        isRunning = true
        acceptThread = Thread({ acceptLoop(ss) }, "http-accept").apply { isDaemon = true; start() }
        logger.i(TAG, "HTTP server listening on port ${ss.localPort}, auth ${if (authenticator != null) "on" else "off"}")
    }

    @Synchronized
    fun stop() {
        if (!isRunning && serverSocket == null) return
        isRunning = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        for (s in connections.values) runCatching { s.close() }
        executor.shutdownNow()
        watchdog.close()
        logger.i(TAG, "HTTP server stopped")
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (isRunning) {
            val s = try {
                ss.accept()
            } catch (e: IOException) {
                if (isRunning) { failure = e; logger.e(TAG, "HTTP accept loop failed", e) }
                return
            } catch (e: Throwable) {
                failure = e
                logger.e(TAG, "HTTP accept loop crashed", e)
                return
            }
            if (connections.size >= MAX_CONNECTIONS) {
                runCatching {
                    s.getOutputStream().write("HTTP/1.1 503 Service Unavailable\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    s.close()
                }
                continue
            }
            val id = ids.incrementAndGet()
            connections[id] = s
            try {
                executor.execute { serve(id, s) }
            } catch (e: Exception) {
                connections.remove(id)
                runCatching { s.close() }
            }
        }
    }

    private class Bad(val status: Int, message: String) : Exception(message)

    private fun serve(id: Long, socket: Socket) {
        val remoteAddr = (socket.remoteSocketAddress as? InetSocketAddress)?.address?.hostAddress ?: "?"
        var writeStart = 0L
        val rawOut = socket.getOutputStream()
        val out = object : OutputStream() {
            override fun write(b: Int) { writeStart = System.nanoTime(); try { rawOut.write(b) } finally { writeStart = 0 } }
            override fun write(b: ByteArray, off: Int, len: Int) { writeStart = System.nanoTime(); try { rawOut.write(b, off, len) } finally { writeStart = 0 } }
            override fun flush() { writeStart = System.nanoTime(); try { rawOut.flush() } finally { writeStart = 0 } }
            override fun close() { rawOut.close() }
        }
        val watch = watchdog.watch(socket) { writeStart }
        var response: HttpResponse? = null
        try {
            socket.soTimeout = 10_000
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream(), 4096)
            // A browser that opened https:// (typed, autocompleted, or auto-upgraded by "HTTPS-first" modes in
            // newer browsers) starts with a TLS ClientHello (0x16, or 0x80 for SSLv2-style). This server is
            // plain HTTP only. Replying with an HTTP error would be parsed by the client's TLS stack as a
            // garbage record header ("SSL received a record that exceeded the maximum permissible length"),
            // so just close; HTTPS-first browsers then fall back to http://.
            input.mark(1)
            val first = input.read()
            input.reset()
            if (first == 0x16 || first == 0x80) {
                logger.w(TAG, "HTTP: $remoteAddr attempted TLS (https://); this server is plain HTTP, use http://")
                return
            }
            val request = try {
                readRequest(input, out, remoteAddr)
            } catch (e: Bad) {
                val noop: () -> Unit = {}
                val r = HttpResponse(out, false) { noop }
                r.sendText(e.status, "${e.status} ${HttpResponse.reason(e.status)}: ${e.message}\n")
                return
            }
            response = HttpResponse(out, request.method == "HEAD") { kind ->
                val info = ClientInfo(id, remoteAddr, "HTTP", kind, System.currentTimeMillis())
                streams[id] = info
                logger.i(TAG, "HTTP stream client $remoteAddr connected ($kind)")
                val release: () -> Unit = { streams.remove(id) }
                release
            }
            if (authenticator != null) {
                val result = authenticator.verify(if (request.method == "HEAD") "HEAD" else request.method, request.headers["authorization"])
                if (result != DigestAuthenticator.Result.OK) {
                    if (result == DigestAuthenticator.Result.UNAUTHORIZED && request.headers.containsKey("authorization")) {
                        logger.w(TAG, "HTTP authentication failed from $remoteAddr")
                        try { Thread.sleep(300) } catch (_: InterruptedException) { }
                    }
                    response.sendText(401, "401 Unauthorized\n", headers = mapOf("WWW-Authenticate" to authenticator.challenge(result == DigestAuthenticator.Result.STALE)))
                    return
                }
            }
            try {
                handler.handle(request, response)
                if (!response.committed) response.sendText(500, "Handler produced no response\n")
            } catch (e: IOException) {
                // Client went away mid-response; routine.
            } catch (e: Throwable) {
                logger.e(TAG, "HTTP handler error for ${request.method} ${request.path}", e)
                if (!response.committed) runCatching { response.sendText(500, "Internal server error\n") }
            }
        } catch (e: IOException) {
            // timeout / reset
        } catch (e: Throwable) {
            logger.e(TAG, "HTTP connection error", e)
        } finally {
            if (response != null && streams.containsKey(id)) {
                logger.i(TAG, "HTTP stream client $remoteAddr disconnected")
            }
            response?.endStream()
            runCatching { watch.close() }
            runCatching { socket.close() }
            connections.remove(id)
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else throw Bad(400, "truncated request")
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
            if (sb.length > MAX_LINE) throw Bad(400, "line too long")
        }
    }

    private fun readRequest(input: BufferedInputStream, out: OutputStream, remote: String): HttpRequest {
        val line = readLine(input) ?: throw Bad(400, "empty request")
        val parts = line.split(' ').filter { it.isNotEmpty() }
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) throw Bad(400, "bad request line")
        val method = parts[0].uppercase(Locale.ROOT)
        if (method !in setOf("GET", "HEAD", "POST", "PUT", "DELETE")) throw Bad(405, "method not allowed")
        val headers = HashMap<String, String>()
        while (true) {
            val h = readLine(input) ?: throw Bad(400, "truncated headers")
            if (h.isEmpty()) break
            if (headers.size >= MAX_HEADERS) throw Bad(400, "too many headers")
            val i = h.indexOf(':')
            if (i <= 0) throw Bad(400, "bad header")
            headers[h.substring(0, i).trim().lowercase(Locale.ROOT)] = h.substring(i + 1).trim()
        }
        if (headers.containsKey("transfer-encoding")) throw Bad(501, "chunked request bodies are not supported")
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        if (len < 0) throw Bad(400, "bad content-length")
        if (len > MAX_BODY) throw Bad(413, "body too large")
        if (len > 0 && headers["expect"]?.contains("100-continue", ignoreCase = true) == true) {
            out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()); out.flush()
        }
        val body = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(body, off, len - off)
            if (n < 0) throw Bad(400, "truncated body")
            off += n
        }
        val target = parts[1]
        val q = target.indexOf('?')
        val rawPath = if (q >= 0) target.substring(0, q) else target
        val path = try { URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8") } catch (e: Exception) { throw Bad(400, "bad path") }
        val query = LinkedHashMap<String, String>()
        if (q >= 0) {
            for (kv in target.substring(q + 1).split('&')) {
                if (kv.isEmpty()) continue
                val eq = kv.indexOf('=')
                try {
                    val k = URLDecoder.decode(if (eq < 0) kv else kv.substring(0, eq), "UTF-8")
                    val v = if (eq < 0) "" else URLDecoder.decode(kv.substring(eq + 1), "UTF-8")
                    query[k] = v
                } catch (e: Exception) { throw Bad(400, "bad query") }
            }
        }
        return HttpRequest(method, path, query, headers, body, remote)
    }

    companion object {
        private const val TAG = "HTTP"
        private const val REALM = "RTSPmic"
        private const val MAX_CONNECTIONS = 32
        private const val MAX_LINE = 8192
        private const val MAX_HEADERS = 64
        private const val MAX_BODY = 64 * 1024
    }
}
