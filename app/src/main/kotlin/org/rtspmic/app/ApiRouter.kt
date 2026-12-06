package org.rtspmic.app

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.rtspmic.core.http.AudioStreamHandler
import org.rtspmic.core.http.HttpHandler
import org.rtspmic.core.http.HttpRequest
import org.rtspmic.core.http.HttpResponse
import org.rtspmic.core.util.ClientInfo

/**
 * Routes of the embedded web server. Authentication (if enabled) has already been enforced by the
 * server for every request before it gets here.
 *
 * State-changing requests additionally refuse cross-site browser requests: the Origin header, when
 * present, must match the Host header, and a JSON body must be sent as application/json (which a
 * hostile web page cannot do without a CORS pre-flight that this server never grants).
 */
class ApiRouter(
    private val engine: Engine,
    private val cfgMgr: ConfigurationManager,
    private val log: LoggingManager,
    private val devices: AudioDeviceManager,
    private val audio: AudioStreamHandler
) : HttpHandler {

    override fun handle(request: HttpRequest, response: HttpResponse) {
        if (audio.handle(request, response, engine.streamSource())) return
        val path = request.path.trimEnd('/').ifEmpty { "/" }
        when (path) {
            "/", "/index.html" -> asset(request, response, "index.html")
            "/settings", "/settings.html" -> asset(request, response, "settings.html")
            "/api" -> if (get(request, response)) json(response, 200, index())
            "/api/status" -> if (get(request, response)) json(response, 200, status())
            "/api/config" -> config(request, response)
            "/api/config/reset" -> if (post(request, response)) {
                AppRuntime.resetToDefaults()
                json(response, 200, JSONObject().put("result", "Settings restored to defaults").put("config", ConfigJson.toJson(cfgMgr.load(), cfgMgr.credentials)))
            }
            "/api/ui" -> ui(request, response)
            "/api/devices" -> if (get(request, response)) json(response, 200, devicesJson())
            "/api/streaming/stop" -> if (post(request, response)) {
                engine.pauseStreaming()
                json(response, 202, JSONObject().put("result", "Streaming is being paused. The HTTP API stays available; POST /api/streaming/start resumes."))
            }
            "/api/streaming/start" -> if (post(request, response)) {
                engine.resumeStreaming()
                json(response, 202, JSONObject().put("result", "Streaming is being resumed."))
            }
            "/api/log" -> if (get(request, response)) {
                val n = request.query["lines"]?.toIntOrNull()?.coerceIn(1, 600) ?: 200
                response.sendText(200, log.recent(n).joinToString("\n") { it.format() } + "\n")
            }
            else -> json(response, 404, error("No such endpoint: ${request.path}"))
        }
    }

    // ------------------------------------------------------------ helpers

    private fun get(req: HttpRequest, res: HttpResponse): Boolean {
        if (req.method == "GET" || req.method == "HEAD") return true
        json(res, 405, error("Use GET"), mapOf("Allow" to "GET, HEAD"))
        return false
    }

    private fun post(req: HttpRequest, res: HttpResponse): Boolean {
        if (req.method != "POST") { json(res, 405, error("Use POST"), mapOf("Allow" to "POST")); return false }
        return guardWrite(req, res)
    }

    private fun guardWrite(req: HttpRequest, res: HttpResponse): Boolean {
        val origin = req.headers["origin"]
        if (origin != null) {
            val host = req.headers["host"]
            val originHost = origin.substringAfter("://", "")
            if (host == null || !originHost.equals(host, ignoreCase = true)) {
                log.w("HTTP", "Rejected cross-origin write request from ${req.remote} (Origin $origin)")
                json(res, 403, error("Cross-origin requests are not allowed."))
                return false
            }
        }
        if (req.body.isNotEmpty() && req.headers["content-type"]?.startsWith("application/json", ignoreCase = true) != true) {
            json(res, 415, error("Send the body as Content-Type: application/json."))
            return false
        }
        return true
    }

    private fun json(res: HttpResponse, status: Int, body: JSONObject, headers: Map<String, String> = emptyMap()) =
        res.sendJson(status, body.toString(2), headers + mapOf("Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff"))

    private fun error(msg: String, details: List<String> = emptyList()) = JSONObject().put("error", msg).apply {
        if (details.isNotEmpty()) put("details", JSONArray(details))
    }

    private fun asset(req: HttpRequest, res: HttpResponse, name: String) {
        if (!get(req, res)) return
        val bytes = try {
            AppRuntime.app.assets.open(name).use { it.readBytes() }
        } catch (e: Exception) {
            json(res, 500, error("Asset missing")); return
        }
        res.send(
            200, "text/html; charset=utf-8", bytes,
            mapOf(
                "Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff", "X-Frame-Options" to "DENY",
                "Content-Security-Policy" to "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; img-src 'self' data:; frame-ancestors 'none'; base-uri 'none'; form-action 'none'"
            )
        )
    }

    private fun index() = JSONObject().put(
        "endpoints", JSONArray(
            listOf(
                "GET /api/status", "GET /api/config", "PUT /api/config", "POST /api/config/reset", "GET /api/devices",
                "GET /api/ui", "PUT /api/ui",
                "POST /api/streaming/stop", "POST /api/streaming/start", "GET /api/log?lines=N",
                "GET /stream (configured format)", "GET /stream.wav[?seconds=N&download=1]", "GET /stream.opus", "GET /stream.aac"
            )
        )
    )

    // ------------------------------------------------------------ JSON views

    private fun clients(list: List<ClientInfo>) = JSONArray().apply {
        list.forEach { put(JSONObject().put("remote", it.remote).put("protocol", it.protocol).put("detail", it.detail).put("connectedSeconds", (System.currentTimeMillis() - it.sinceMillis) / 1000)) }
    }

    fun status(): JSONObject {
        val s = engine.snapshot()
        val cfg = engine.currentConfig
        val e = s.effective
        return JSONObject().apply {
            put("service", JSONObject().apply {
                put("state", s.state.name.lowercase())
                put("detail", s.stateDetail)
                put("paused", s.paused)
                put("uptimeSeconds", s.serviceUptimeSec)
                put("streamingUptimeSeconds", s.streamingUptimeSec)
                put("recoveries", s.recoveries)
                put("encoderFailures", s.encoderFailures)
                put("wakeLockHeld", s.wakeLockHeld)
                put("wifiLockHeld", s.wifiLockHeld)
                put("buildHash", BuildConfig.BUILD_HASH)
                put("android", android.os.Build.VERSION.SDK_INT)
            })
            put("microphone", JSONObject().apply {
                put("state", s.capture.name.lowercase())
                put("permissionGranted", s.permissionGranted)
                put("silent", s.captureSilent)
                put("captureUptimeSeconds", s.captureUptimeSec)
                put("framesCaptured", s.framesCaptured)
                put("suspectedOverruns", s.suspectedOverruns)
                put("lastPeak", s.lastPeak)
                put("selectedInput", e?.requestedDevice ?: JSONObject.NULL)
                put("activeInput", e?.routedDevice ?: JSONObject.NULL)
                put("usingFallbackInput", e?.usingFallbackDevice ?: false)
                put("sampleRate", e?.sampleRate ?: JSONObject.NULL)
                put("captureChannels", e?.captureChannels ?: JSONObject.NULL)
                put("channelSelection", e?.selectedChannels ?: JSONObject.NULL)
                put("outputChannels", e?.outputChannels ?: cfg.outputChannels)
                put("audioSource", e?.audioSource ?: cfg.audioSource.id)
                put("effectWarning", e?.effects?.let { CaptureEffects.concerns(it, brief = true) } ?: JSONObject.NULL)
                put("processing", JSONArray().apply { e?.effects?.let { CaptureEffects.forced(it) }?.forEach { put(it) } })
                put("effects", JSONArray().apply {
                    e?.effects?.forEach {
                        put(JSONObject().put("effect", it.kind.label).put("available", it.available).put("requested", it.requested.id).put("active", it.active ?: JSONObject.NULL).put("confirmation", it.confirmation.id).put("source", it.source ?: JSONObject.NULL).put("result", it.result))
                    }
                })
                put("activeMicrophones", JSONArray().apply { s.activeMicrophones.forEach { put(it.toJson()) } })
            })
            put("output", JSONObject().apply {
                put("format", cfg.format.id)
                put("sampleRate", cfg.sampleRate)
                put("channels", cfg.outputChannels)
                put("gainDb", cfg.gainDb)
            })
            put("rtsp", JSONObject().apply {
                put("enabled", cfg.rtspEnabled)
                put("state", s.rtsp.name.lowercase())
                put("url", s.rtspUrl ?: JSONObject.NULL)
                put("authEnabled", cfg.rtspAuthEnabled)
                put("clients", clients(s.rtspClients)); put("clientCount", s.rtspClients.size)
            })
            put("http", JSONObject().apply {
                put("state", s.http.name.lowercase())
                put("url", s.httpUrl ?: JSONObject.NULL)
                put("authEnabled", cfg.httpAuthEnabled)
                put("streamClients", clients(s.httpClients)); put("streamClientCount", s.httpClients.size)
            })
            put("network", JSONObject().apply { put("up", s.networkUp); put("ip", s.ip ?: JSONObject.NULL) })
            put("device", AppRuntime.deviceStats.snapshot())
            put("errors", JSONObject(s.componentErrors as Map<*, *>))
            put("recentEvents", JSONArray().apply {
                log.recentIssues(15).forEach { put(it.format()) }
            })
        }
    }

    private fun devicesJson(): JSONObject {
        val cfg = engine.currentConfig
        val arr = JSONArray()
        for (d in devices.listInputs()) {
            val caps = devices.cachedCapabilities(d.key, cfg.audioSource)
            arr.put(JSONObject().apply {
                put("type", d.type); put("typeName", d.typeName); put("name", d.name); put("address", d.address)
                put("label", d.label)
                put("description", d.description)
                put("selected", cfg.inputDeviceType == d.type && cfg.inputDeviceName == d.name && cfg.inputDeviceAddress == d.address)
                put("reportedSampleRates", JSONArray(d.reportedRates))
                put("reportedChannelCounts", JSONArray(d.reportedChannelCounts))
                if (caps == null) put("verified", false) else {
                    put("verified", true); put("verifiedAt", caps.probedAtMillis)
                    put("rates", JSONArray().apply {
                        caps.rates.forEach { put(JSONObject().put("rate", it.rate).put("mono", it.mono).put("stereo", it.stereo).put("stereoQuality", it.stereoQuality.name.lowercase())) }
                    })
                }
            })
        }
        return JSONObject().put("devices", arr)
            .put("audioSources", JSONArray(AudioSourceMode.values().filter { it != AudioSourceMode.UNPROCESSED || AppRuntime.unprocessedSourceSupported() }.map { it.id }))
            .put("capabilitiesSource", cfg.audioSource.id)
            .put("effects", JSONObject().apply { CaptureEffects.availability().forEach { (k, v) -> put(k.name.lowercase(), v) } })
            .put("effectStatusCheck", CaptureEffects.statusCheckSupported())
            .put("effectAdvice", CaptureEffects.advice())
            .put("effectWarning", CaptureEffects.warning(brief = true) ?: JSONObject.NULL)
            .put("microphones", JSONArray().apply { devices.microphones().forEach { put(it.toJson()) } })
            .put("unprocessed", JSONObject().apply {
                put("property", devices.unprocessedProperty() ?: JSONObject.NULL)
                put("declared", devices.unprocessedDeclared())
                put("opens", devices.unprocessedOpens() ?: JSONObject.NULL)
            })
            .put("note", "Capabilities are verified by opening the microphone from the app's Settings > Audio > Test inputs (needs monitoring stopped). Results are kept per capture source: 'verified' refers to the configured source.")
    }

    /** Web-interface preferences shared by every browser (see [UiPrefs]). PUT takes a partial document. */
    private fun ui(req: HttpRequest, res: HttpResponse) {
        when (req.method) {
            "GET", "HEAD" -> json(res, 200, AppRuntime.uiPrefs.load())
            "PUT", "POST" -> {
                if (!guardWrite(req, res)) return
                if (req.body.isEmpty()) { json(res, 400, error("Send a JSON object with the preferences to change.")); return }
                if (req.body.size > UiPrefs.MAX_BODY_BYTES) { json(res, 413, error("Too large.")); return }
                val patch = try {
                    JSONObject(String(req.body, Charsets.UTF_8))
                } catch (e: JSONException) {
                    json(res, 400, error("Body is not valid JSON: ${e.message}")); return
                }
                val errors = AppRuntime.uiPrefs.merge(patch)
                if (errors.isNotEmpty()) { json(res, 400, error("Invalid request", errors)); return }
                json(res, 200, AppRuntime.uiPrefs.load())
            }
            else -> json(res, 405, error("Use GET or PUT"), mapOf("Allow" to "GET, PUT, POST"))
        }
    }

    private fun config(req: HttpRequest, res: HttpResponse) {
        when (req.method) {
            "GET", "HEAD" -> json(res, 200, ConfigJson.toJson(cfgMgr.load(), cfgMgr.credentials))
            "PUT", "POST" -> {
                if (!guardWrite(req, res)) return
                if (req.body.isEmpty()) { json(res, 400, error("Send a JSON object with the settings to change.")); return }
                val body = try {
                    JSONObject(String(req.body, Charsets.UTF_8))
                } catch (e: JSONException) {
                    json(res, 400, error("Body is not valid JSON: ${e.message}")); return
                }
                val parsed = ConfigJson.apply(cfgMgr.load(), body)
                if (parsed.errors.isNotEmpty()) { json(res, 400, error("Invalid request", parsed.errors)); return }
                val result = AppRuntime.updateConfig(parsed.config, parsed.rtspPassword, parsed.httpPassword)
                if (result.errors.isNotEmpty()) { json(res, 422, error("Settings rejected; nothing was changed", result.errors)); return }
                json(res, 200, JSONObject().put("result", "Settings saved").put("applied", JSONArray(result.notes)).put("config", ConfigJson.toJson(cfgMgr.load(), cfgMgr.credentials)))
            }
            else -> json(res, 405, error("Use GET or PUT"), mapOf("Allow" to "GET, PUT, POST"))
        }
    }
}
