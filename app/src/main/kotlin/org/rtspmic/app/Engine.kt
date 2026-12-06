package org.rtspmic.app

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import org.rtspmic.core.audio.OutputFormat
import org.rtspmic.core.audio.StreamHub
import org.rtspmic.core.auth.Credentials
import org.rtspmic.core.codec.DefaultEncoderFactory
import org.rtspmic.core.http.AudioStreamHandler
import org.rtspmic.core.http.HttpServer
import org.rtspmic.core.http.HttpSettings
import org.rtspmic.core.rtsp.RtspServer
import org.rtspmic.core.rtsp.RtspSettings
import org.rtspmic.core.util.Backoff
import org.rtspmic.core.util.ClientInfo
import org.rtspmic.core.util.ComponentState
import org.rtspmic.core.util.Health
import org.rtspmic.core.util.ServiceState
import org.rtspmic.core.util.ServiceStateMachine
import org.rtspmic.core.audio.StreamSource
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Everything the UI, notification and HTTP status page show. Immutable. */
data class StatusSnapshot(
    val state: ServiceState,
    val stateDetail: String,
    val wanted: Boolean,
    val paused: Boolean,
    val permissionGranted: Boolean,
    val capture: ComponentState,
    val captureSilent: Boolean,
    val effective: EffectiveCapture?,
    val format: OutputFormat,
    val rtsp: ComponentState,
    val http: ComponentState,
    val rtspClients: List<ClientInfo>,
    val httpClients: List<ClientInfo>,
    val ip: String?,
    val networkUp: Boolean,
    val rtspUrl: String?,
    val httpUrl: String?,
    val serviceUptimeSec: Long,
    val captureUptimeSec: Long,
    val streamingUptimeSec: Long,
    val framesCaptured: Long,
    val suspectedOverruns: Long,
    val recoveries: Long,
    val encoderFailures: Long,
    val lastPeak: Int,
    val wakeLockHeld: Boolean,
    val wifiLockHeld: Boolean,
    val componentErrors: Map<String, String>,
    val activeMicrophones: List<MicInfo> = emptyList()
) {
    companion object {
        fun stopped(cfg: AppConfig, permission: Boolean) = StatusSnapshot(
            ServiceState.STOPPED, "Monitoring is not running", false, false, permission, ComponentState.OFF, false, null, cfg.format,
            ComponentState.OFF, ComponentState.OFF, emptyList(), emptyList(), NetworkMonitor.findLanAddress(), NetworkMonitor.findLanAddress() != null,
            null, null, 0, 0, 0, 0, 0, 0, 0, 0, false, false, emptyMap()
        )
    }
}

/**
 * Owns the whole running pipeline: capture -> hub -> encoders -> RTSP/HTTP servers, plus network
 * monitoring, wake locks and recovery. All lifecycle changes run on one control thread, so
 * components can be restarted independently without racing each other.
 */
class Engine(
    appContext: Context,
    private val cfgMgr: ConfigurationManager,
    private val log: LoggingManager,
    private val devices: AudioDeviceManager,
    private val onChanged: () -> Unit
) : AudioCaptureManager.Listener {

    private val context: Context = appContext.applicationContext // never hold the Service itself
    private val control = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "engine-control").apply { isDaemon = true } }
    private val permissions = PermissionManager(context.applicationContext, cfgMgr)

    @Volatile private var config: AppConfig = cfgMgr.load()
    @Volatile private var hub: StreamHub? = null
    private var rtsp: RtspServer? = null
    private var http: HttpServer? = null
    private val capture = AudioCaptureManager(context, devices, log, this)
    private val network = NetworkMonitor(context, log) { up, ip, ipChanged -> post { onNetworkChanged(up, ip, ipChanged) } }
    private val audioHandler = AudioStreamHandler(log)
    private val pcmSink = PcmSink { hub?.publishPcm(it) }

    @Volatile private var wanted = false
    @Volatile private var paused = false
    @Volatile private var permissionOk = true
    @Volatile private var captureState = ComponentState.OFF
    @Volatile private var rtspState = ComponentState.OFF
    @Volatile private var httpState = ComponentState.OFF
    @Volatile private var encoderState = ComponentState.RUNNING
    @Volatile private var startedAt = 0L
    @Volatile private var streamingSince = 0L
    @Volatile private var recoveries = 0L
    @Volatile private var encoderFailures = 0L
    @Volatile private var lastState = ServiceState.STOPPED
    private val errors = java.util.concurrent.ConcurrentHashMap<String, String>()
    private var tick: ScheduledFuture<*>? = null
    private var tickCount = 0

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    /** Runs [r] on the control thread; silently ignored once the engine has been shut down. */
    private fun post(r: () -> Unit) {
        try { control.execute(r) } catch (_: java.util.concurrent.RejectedExecutionException) { }
    }

    private fun later(delayMs: Long, r: () -> Unit): ScheduledFuture<*>? =
        try { control.schedule(r, delayMs, TimeUnit.MILLISECONDS) } catch (_: java.util.concurrent.RejectedExecutionException) { null }

    // ---------------------------------------------------------------- recovery plumbing

    private inner class Recoverable(
        val name: String,
        val setState: (ComponentState) -> Unit,
        /** Returns null on success or an error message. Runs on the control thread. */
        val attempt: () -> String?
    ) {
        var backoff = newBackoff()
        private var pending: ScheduledFuture<*>? = null
        var stableSince = 0L

        fun newBackoff() = Backoff(
            baseMs = 1_000, maxDelayMs = 60_000,
            maxFastAttempts = config.recoveryMaxFastAttempts,
            slowDelayMs = if (config.recoverySlowRetry) 300_000 else 0
        )

        fun begin() {
            cancel()
            backoff = newBackoff()
            setState(ComponentState.STARTING)
            val err = safeAttempt()
            if (err == null) succeeded() else failed(err)
        }

        fun failed(reason: String) {
            errors[name] = reason
            stableSince = 0
            if (!wanted || paused) return
            log.w(TAG_REC, "$name failed: $reason")
            if (!config.autoRecover) {
                setState(ComponentState.FAILED)
                log.w(TAG_REC, "$name: automatic recovery is disabled; waiting for the user")
                notifyChanged(); return
            }
            val delay = backoff.nextDelayMs()
            if (delay == null) {
                setState(ComponentState.FAILED)
                log.e(TAG_REC, "$name: giving up after ${backoff.attempts} attempts")
                notifyChanged(); return
            }
            setState(if (backoff.exhaustedFast) ComponentState.FAILED else ComponentState.RECOVERING)
            log.i(TAG_REC, "$name: retry #${backoff.attempts} in ${delay / 1000.0} s" + if (backoff.exhaustedFast) " (fast retries exhausted, now slow retry)" else "")
            pending?.cancel(false)
            pending = later(delay) {
                pending = null
                if (!wanted || paused) return@later
                setState(ComponentState.RECOVERING)
                val err = safeAttempt()
                if (err == null) { recoveries++; log.i(TAG_REC, "$name: recovered after ${backoff.attempts} attempt(s)"); succeeded() } else failed(err)
            }
            notifyChanged()
        }

        private fun succeeded() {
            errors.remove(name)
            stableSince = System.currentTimeMillis()
            setState(ComponentState.RUNNING)
            notifyChanged()
        }

        /** After 30 s of stable running the failure history is forgotten. */
        fun maybeResetBackoff() {
            if (stableSince != 0L && backoff.attempts > 0 && System.currentTimeMillis() - stableSince > 30_000) backoff.reset()
        }

        fun cancel() {
            pending?.cancel(false); pending = null
        }

        private fun safeAttempt(): String? = try { attempt() } catch (t: Throwable) { log.e(name, "attempt crashed", t); "${t.javaClass.simpleName}: ${t.message}" }
    }

    private val captureRec = Recoverable("Microphone capture", { captureState = it }) { startCapture() }
    private val rtspRec = Recoverable("RTSP server", { rtspState = it }) { startRtsp() }
    private val httpRec = Recoverable("HTTP server", { httpState = it }) { startHttp() }
    private val encoderRec = Recoverable("Encoder", { encoderState = it }) { probeEncoder() }

    // ---------------------------------------------------------------- public API (thread-safe, async)

    fun start() = post { if (wanted && paused) doResume() else doStart() }

    /** [userInitiated] false = the service is just being destroyed; the "user wants it running" flag stays set. */
    fun stop(userInitiated: Boolean) {
        post { doStop(userInitiated) }
        control.shutdown()
        runCatching { control.awaitTermination(5, TimeUnit.SECONDS) }
    }

    fun applyConfig(newCfg: AppConfig, authChanged: Set<String>) = post { doApply(newCfg, authChanged) }

    /** Stops audio + RTSP but leaves the HTTP API up so streaming can be resumed remotely. */
    fun pauseStreaming() = post { doPause() }
    fun resumeStreaming() = post { doResume() }

    fun restartCaptureNow() = post { captureRec.cancel(); stopCapture(); captureRec.begin() }

    fun streamSource(): StreamSource? = hub

    val currentConfig: AppConfig get() = config

    fun snapshot(): StatusSnapshot {
        val cfg = config
        val now = System.currentTimeMillis()
        val r = rtsp
        val h = http
        val ip = network.ip
        val state = computeState()
        val detail = stateDetail(state)
        val capUp = if (captureState == ComponentState.RUNNING && capture.startedAtMillis > 0) (now - capture.startedAtMillis) / 1000 else 0
        return StatusSnapshot(
            state = state, stateDetail = detail, wanted = wanted, paused = paused, permissionGranted = permissionOk,
            capture = captureState, captureSilent = capture.silent, effective = capture.effective, format = cfg.format,
            rtsp = rtspState, http = httpState,
            rtspClients = r?.clients().orEmpty(), httpClients = h?.clients().orEmpty(),
            ip = ip, networkUp = network.isUp,
            rtspUrl = if (ip != null && cfg.rtspEnabled) "rtsp://$ip:${cfg.rtspPort}/${cfg.rtspPath}" else null,
            httpUrl = if (ip != null) "http://$ip:${cfg.httpPort}/" else null,
            serviceUptimeSec = if (startedAt > 0) (now - startedAt) / 1000 else 0,
            captureUptimeSec = capUp,
            streamingUptimeSec = if (state == ServiceState.STREAMING && streamingSince > 0) (now - streamingSince) / 1000 else 0,
            framesCaptured = capture.framesCaptured, suspectedOverruns = capture.suspectedOverruns,
            recoveries = recoveries, encoderFailures = encoderFailures, lastPeak = capture.lastPeak,
            wakeLockHeld = wakeLock?.isHeld == true, wifiLockHeld = wifiLock?.isHeld == true,
            componentErrors = HashMap(errors),
            activeMicrophones = capture.activeMicrophones
        )
    }

    // ---------------------------------------------------------------- lifecycle (control thread)

    private fun doStart() {
        if (wanted && !paused) return
        log.i(TAG, "Engine starting")
        wanted = true; paused = false
        startedAt = System.currentTimeMillis()
        config = cfgMgr.load()
        permissionOk = permissions.isMicrophoneGranted()
        network.start()
        applyLocks()
        val problems = ConfigValidator.validate(config, cfgMgr.credentials.hasPassword(CredentialStore.RTSP), cfgMgr.credentials.hasPassword(CredentialStore.HTTP))
        if (problems.isNotEmpty()) log.e(TAG, "Stored configuration is invalid: ${problems.joinToString("; ")}")
        startAll()
        tick?.cancel(false)
        tick = control.scheduleWithFixedDelay({ safeTick() }, 5, 5, TimeUnit.SECONDS)
        notifyChanged()
    }

    private fun startAll() {
        hub = newHub()
        encoderState = ComponentState.RUNNING
        if (!permissionOk) {
            log.w(TAG, "Microphone permission is not granted; capture cannot start")
            captureState = ComponentState.FAILED
            errors["Microphone capture"] = "Microphone permission is not granted"
        } else {
            captureRec.begin()
        }
        if (config.rtspEnabled) rtspRec.begin() else rtspState = ComponentState.DISABLED
        httpRec.begin()
    }

    private fun doStop(userInitiated: Boolean) {
        log.i(TAG, "Engine stopping (${if (userInitiated) "user request" else "service shutdown"})")
        wanted = false
        tick?.cancel(false)
        listOf(captureRec, rtspRec, httpRec, encoderRec).forEach { it.cancel() }
        stopCapture()
        stopRtsp(); stopHttp()
        hub?.close(); hub = null
        network.stop()
        releaseLocks()
        captureState = ComponentState.OFF; rtspState = ComponentState.OFF; httpState = ComponentState.OFF; encoderState = ComponentState.RUNNING
        errors.clear()
        notifyChanged()
    }

    private fun doPause() {
        if (!wanted || paused) return
        log.i(TAG, "Streaming paused by request (HTTP API stays available)")
        paused = true
        listOf(captureRec, rtspRec, encoderRec).forEach { it.cancel() }
        stopCapture(); stopRtsp()
        hub?.close(); hub = null
        captureState = ComponentState.OFF
        rtspState = if (config.rtspEnabled) ComponentState.OFF else ComponentState.DISABLED
        errors.remove("Microphone capture"); errors.remove("RTSP server"); errors.remove("Encoder")
        encoderState = ComponentState.RUNNING
        notifyChanged()
    }

    private fun doResume() {
        if (!wanted || !paused) return
        log.i(TAG, "Streaming resumed by request")
        paused = false
        permissionOk = permissions.isMicrophoneGranted()
        hub = newHub()
        if (permissionOk) captureRec.begin() else { captureState = ComponentState.FAILED; errors["Microphone capture"] = "Microphone permission is not granted" }
        if (config.rtspEnabled) rtspRec.begin()
        notifyChanged()
    }

    private fun doApply(new: AppConfig, authChanged: Set<String>) {
        val old = config
        val diff = ConfigDiff.between(old, new, authChanged)
        config = new
        if (!wanted) return
        if (!diff.any) return
        log.i(TAG, "Applying configuration change: ${diff.describe().joinToString(", ")}")
        if (diff.power) applyLocks()
        if (diff.liveGain) capture.setGainDb(new.gainDb)
        if (!paused) {
            if (diff.audio || diff.encoders) {
                val previous = hub
                hub = newHub()
                previous?.close() // connected clients are disconnected and reconnect with the new stream format
                encoderRec.cancel(); encoderState = ComponentState.RUNNING; errors.remove("Encoder")
            }
            if (diff.audio) {
                captureRec.cancel(); stopCapture()
                permissionOk = permissions.isMicrophoneGranted()
                if (permissionOk) captureRec.begin()
            }
            if (diff.rtsp) {
                rtspRec.cancel(); stopRtsp()
                if (new.rtspEnabled) rtspRec.begin() else rtspState = ComponentState.DISABLED
            }
        }
        if (diff.http) {
            // Give the HTTP response that carried the change time to reach the client first.
            httpRec.cancel()
            later(700) { stopHttp(); httpRec.begin(); notifyChanged() }
        }
        notifyChanged()
    }

    // ---------------------------------------------------------------- component start/stop

    private fun newHub(): StreamHub = StreamHub(
        config.streamParams(),
        DefaultEncoderFactory(aac = { AacEncoder(it) }),
        log
    ) { format, t -> post { onEncoderFailure(format, t) } }

    private fun startCapture(): String? {
        if (hub == null) return "audio hub missing"
        if (!permissions.isMicrophoneGranted()) {
            permissionOk = false
            return "Microphone permission is not granted"
        }
        permissionOk = true
        stopCapture()
        return when (val r = capture.start(config, pcmSink)) {
            is AudioCaptureManager.StartResult.Ok -> null
            is AudioCaptureManager.StartResult.Failed -> r.reason
        }
    }

    private fun stopCapture() {
        capture.stop()
    }

    private fun credentialsFor(enabled: Boolean, user: String, which: String): Credentials? {
        if (!enabled) return null
        val pw = cfgMgr.credentials.getPassword(which)
        if (pw == null || user.isBlank()) throw IllegalStateException("Authentication is enabled but the stored password is unavailable; re-enter it in Settings")
        return Credentials(user, pw)
    }

    private fun startRtsp(): String? {
        stopRtsp()
        val c = config
        return try {
            val server = RtspServer(RtspSettings(c.rtspPort, c.rtspPath, credentialsFor(c.rtspAuthEnabled, c.rtspUser, CredentialStore.RTSP)), { hub }, log)
            server.start()
            rtsp = server
            null
        } catch (e: Exception) {
            "Cannot start RTSP server on port ${c.rtspPort}: ${e.message}"
        }
    }

    private fun stopRtsp() {
        rtsp?.let { runCatching { it.stop() } }
        rtsp = null
    }

    private fun startHttp(): String? {
        stopHttp()
        val c = config
        return try {
            val router = ApiRouter(this, cfgMgr, log, devices, audioHandler)
            val server = HttpServer(HttpSettings(c.httpPort, credentialsFor(c.httpAuthEnabled, c.httpUser, CredentialStore.HTTP)), router, log)
            server.start()
            http = server
            null
        } catch (e: Exception) {
            "Cannot start HTTP server on port ${c.httpPort}: ${e.message}"
        }
    }

    private fun stopHttp() {
        http?.let { runCatching { it.stop() } }
        http = null
    }

    /** Verifies the configured encoder can actually start (used while recovering from encoder failures). */
    private fun probeEncoder(): String? {
        val h = hub ?: return "no hub"
        val sub = h.subscribe(config.format) ?: return "${config.format.id} encoder cannot start"
        sub.close()
        return null
    }

    // ---------------------------------------------------------------- events

    private fun onEncoderFailure(format: OutputFormat, t: Throwable) {
        encoderFailures++
        log.e(TAG_REC, "Encoder ${format.id} failed: ${t.message}")
        if (wanted && !paused && format == config.format) encoderRec.failed("${format.id} encoder: ${t.message}")
    }

    override fun onCaptureFailed(reason: String) {
        post {
            if (!wanted || paused) return@post
            stopCapture()
            captureRec.failed(reason)
        }
    }

    override fun onSilenceChanged(silent: Boolean) {
        post {
            if (silent && wanted && !paused && captureState == ComponentState.RUNNING) {
                log.w(TAG_REC, "Restarting capture because the microphone delivers only silence")
                stopCapture()
                captureRec.failed("Microphone delivers only silence (blocked by Android or used by another app)")
            }
        }
    }

    override fun onPreferredDeviceAvailable() {
        post {
            if (wanted && !paused && captureState == ComponentState.RUNNING) {
                log.i(TAG, "A preferred input device is available; restarting capture on it")
                captureRec.cancel(); stopCapture(); captureRec.begin()
            }
        }
    }

    private fun onNetworkChanged(up: Boolean, ip: String?, ipChanged: Boolean) {
        if (!wanted) return
        if (up) {
            // The listening sockets are bound to all interfaces and survive address changes; only restart
            // a server that is demonstrably not answering. Healthy components are left alone.
            later(1500) { probeServers("network change") }
        }
        notifyChanged()
    }

    private fun probeServers(reason: String) {
        if (!wanted) return
        if (rtspState == ComponentState.RUNNING && !paused && config.rtspEnabled) {
            val s = rtsp
            if (s == null || !s.isHealthy() || !reachable(config.rtspPort)) {
                log.w(TAG_REC, "RTSP server not answering ($reason); restarting it")
                stopRtsp(); rtspRec.failed("RTSP server stopped answering")
            }
        }
        if (httpState == ComponentState.RUNNING) {
            val s = http
            if (s == null || !s.isHealthy() || !reachable(config.httpPort)) {
                log.w(TAG_REC, "HTTP server not answering ($reason); restarting it")
                stopHttp(); httpRec.failed("HTTP server stopped answering")
            }
        }
    }

    private fun reachable(port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 1000); true }
    } catch (e: Exception) {
        false
    }

    private fun safeTick() {
        try { healthTick() } catch (t: Throwable) { log.e(TAG, "health check crashed", t) }
    }

    private fun healthTick() {
        if (!wanted) return
        tickCount++
        val now = System.currentTimeMillis()
        network.refresh("periodic check")
        val granted = permissions.isMicrophoneGranted()
        if (granted != permissionOk) {
            log.w(TAG, "Microphone permission changed while running: ${if (granted) "granted" else "REVOKED"}")
            permissionOk = granted
            if (granted && !paused) { captureRec.cancel(); captureRec.begin() }
            if (!granted) { stopCapture(); captureState = ComponentState.FAILED; errors["Microphone capture"] = "Microphone permission was revoked" }
        }
        if (!paused) {
            if (captureState == ComponentState.RUNNING) {
                val stalled = now - capture.lastDataAtMillis > 5_000
                if (!capture.isRunning || stalled) {
                    stopCapture()
                    captureRec.failed(if (stalled) "No audio received for 5 s" else "Capture thread stopped")
                }
            }
            if (rtspState == ComponentState.RUNNING && rtsp?.isHealthy() != true) { stopRtsp(); rtspRec.failed("RTSP server stopped unexpectedly") }
        }
        if (httpState == ComponentState.RUNNING && http?.isHealthy() != true) { stopHttp(); httpRec.failed("HTTP server stopped unexpectedly") }
        if (tickCount % 6 == 0 && network.isUp) probeServers("periodic probe")
        listOf(captureRec, rtspRec, httpRec, encoderRec).forEach { it.maybeResetBackoff() }
        notifyChanged()
    }

    // ---------------------------------------------------------------- state

    private fun computeState(): ServiceState {
        val producing = capture.isRunning && System.currentTimeMillis() - capture.lastDataAtMillis < 3_000 && !capture.silent
        val s = ServiceStateMachine.overall(
            Health(
                wanted = wanted && !paused, permissionGranted = permissionOk,
                capture = captureState, captureProducing = producing,
                rtsp = rtspState, http = httpState, networkUp = network.isUp, encoder = encoderState
            )
        )
        if (s == ServiceState.STREAMING) { if (streamingSince == 0L) streamingSince = System.currentTimeMillis() } else streamingSince = 0L
        return s
    }

    private fun stateDetail(s: ServiceState): String = when {
        !wanted -> "Monitoring is stopped"
        paused -> "Streaming paused remotely; resume from the HTTP interface or the app"
        !permissionOk -> "Microphone permission is missing"
        s == ServiceState.STREAMING -> "Audio is being captured and served"
        errors.isNotEmpty() -> errors.entries.first().let { "${it.key}: ${it.value}" }
        !network.isUp -> "Waiting for Wi-Fi / network"
        capture.silent -> "Microphone is silent"
        else -> s.name.lowercase().replaceFirstChar { it.uppercase() }
    }

    private fun notifyChanged() {
        val s = computeState()
        if (s != lastState) {
            log.i(TAG, "Service state: $lastState -> $s")
            lastState = s
        }
        onChanged()
    }

    // ---------------------------------------------------------------- power

    // The wake lock is deliberately untimed: monitoring is meant to run for days. It is released in doStop(),
    // and Android drops it automatically if the process dies.
    @android.annotation.SuppressLint("WakelockTimeout")
    @Suppress("DEPRECATION")
    private fun applyLocks() {
        if (config.keepAwake) {
            if (wakeLock == null) {
                val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RTSPmic:capture").apply { setReferenceCounted(false) }
            }
            if (wakeLock?.isHeld != true) { wakeLock?.acquire(); log.i(TAG, "CPU wake lock acquired") }
            if (wifiLock == null) {
                val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
                wifiLock = wm.createWifiLock(mode, "RTSPmic:wifi").apply { setReferenceCounted(false) }
            }
            if (wifiLock?.isHeld != true) {
                try { wifiLock?.acquire(); log.i(TAG, "Wi-Fi lock acquired") } catch (e: Exception) { log.w(TAG, "Wi-Fi lock not available: ${e.message}") }
            }
        } else {
            releaseLocks()
        }
    }

    private fun releaseLocks() {
        wakeLock?.let { if (it.isHeld) { it.release(); log.i(TAG, "CPU wake lock released") } }
        wifiLock?.let { if (it.isHeld) { it.release(); log.i(TAG, "Wi-Fi lock released") } }
    }

    companion object {
        private const val TAG = "Engine"
        private const val TAG_REC = "Recovery"
    }
}
