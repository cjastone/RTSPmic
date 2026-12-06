package org.rtspmic.app

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.TextView
import org.rtspmic.core.util.ComponentState
import org.rtspmic.core.util.ServiceState

class MainActivity : BaseActivity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var chip: Ui.StatusChip
    private lateinit var detail: TextView
    private lateinit var banner: Ui.Notice
    private lateinit var processing: TextView
    private lateinit var processingWarning: Ui.RowWarning
    private lateinit var startStop: android.widget.Button
    private lateinit var rtspUrl: TextView
    private lateinit var httpUrl: TextView
    private lateinit var microphone: TextView
    private lateinit var inputDevice: TextView
    private lateinit var channelsText: TextView
    private lateinit var formatText: TextView
    private lateinit var wifi: TextView
    private lateinit var clients: TextView
    private lateinit var serviceUptime: TextView
    private lateinit var streamUptime: TextView
    private lateinit var errors: TextView
    private lateinit var hardwareCard: android.widget.LinearLayout
    private var last: StatusSnapshot? = null
    private val permissions by lazy { PermissionManager(this, AppRuntime.config) }

    private val refresh = object : Runnable {
        override fun run() { render(); handler.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "RTSPmic"
        show(ui.screen(
            title = "RTSPmic",
            actions = listOf(
                HeaderAction(R.drawable.ic_settings, "Settings") { startActivity(Intent(this, SettingsActivity::class.java)) },
                HeaderAction(R.drawable.ic_shield, "Permissions and compatibility") { startActivity(Intent(this, PermissionsActivity::class.java)) },
                HeaderAction(R.drawable.ic_log, "Diagnostics") { startActivity(Intent(this, LogActivity::class.java)) }
            )
        ) {
            with(ui) {
                card {
                    chip = statusChip()
                    detail = body()
                    banner = notice()
                    startStop = button("Start monitoring", Tone.PRIMARY) { onStartStopClicked() }
                }
                section("Stream address")
                card {
                    rtspUrl = addressRow("RTSP") { copy("RTSP URL", last?.rtspUrl) }
                    httpUrl = addressRow("HTTP") { copy("HTTP URL", last?.httpUrl) }
                    buttonRow(ButtonSpec("Share") { share() }, ButtonSpec("Open in browser") { openBrowser() })
                }
                section("Server status")
                card(vPad = 6) {
                    microphone = kv("Microphone")
                    inputDevice = kv("Input device")
                    channelsText = kv("Channels")
                    processing = kv("Processing")
                    processingWarning = rowWarning()
                    formatText = kv("Format")
                    wifi = kv("Wi-Fi address")
                    clients = kv("Clients")
                    serviceUptime = kv("Service uptime")
                    streamUptime = kv("Streaming uptime")
                }
                section("Hardware status")
                hardwareCard = card(vPad = 6) { }
                section("Recent errors and recovery events")
                card(well = true) { errors = logText(12f) }
            }
        })
        handleIntent(intent)
        // Optional convenience, only if the user enabled it and the permission is already granted.
        if (savedInstanceState == null && AppRuntime.config.load().autoStartOnLaunch && AppRuntime.engine == null && permissions.isMicrophoneGranted()) {
            beginStart("app launch")
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        if (i?.getBooleanExtra(EXTRA_RESUME, false) == true) {
            i.removeExtra(EXTRA_RESUME)
            Notices.cancel(this, Notices.ID_ATTENTION)
            if (AppRuntime.engine == null) startFlow("resumed from notification")
        }
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresh)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    // ---------------------------------------------------------------- start / stop flow

    private fun onStartStopClicked() {
        val running = AppRuntime.engine != null
        if (running) {
            MonitoringService.stop(this)
            handler.postDelayed({ render() }, 400)
        } else {
            startFlow("user")
        }
    }

    /** First-run explanation -> microphone permission -> (Android 13+) notification permission -> start. */
    private fun startFlow(reason: String) {
        val cfg = AppRuntime.config
        if (!cfg.firstStartAcknowledged) {
            val c = cfg.load()
            AlertDialog.Builder(this)
                .setTitle("Before you start")
                .setMessage(
                    "RTSPmic will turn this phone into a network microphone.\n\n" +
                        "• It records from the microphone while it runs, and shows a permanent notification.\n" +
                        (if (c.keepAwake) "• \"Keep device awake\" is ON: this stops Android suspending streaming with the screen off and uses a little more power. You can switch it off in Settings > Operation.\n" else "") +
                        "• Anyone on your Wi-Fi network can listen unless you set passwords in Settings > Network.\n" +
                        "• Nothing is sent to the internet.\n\n" +
                        "Android will now ask for microphone permission."
                )
                .setPositiveButton("Continue") { _, _ -> cfg.firstStartAcknowledged = true; startFlow(reason) }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        if (!permissions.isMicrophoneGranted()) {
            if (permissions.microphonePermanentlyDenied(this)) { showPermanentDenial(); return }
            AppRuntime.config.markPermissionAsked(Manifest.permission.RECORD_AUDIO)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        askNotificationOnceThenStart(reason)
    }

    private fun askNotificationOnceThenStart(reason: String) {
        val cfg = AppRuntime.config
        if (Build.VERSION.SDK_INT >= 33 && !permissions.isNotificationAllowed() && cfg.permissionAsked(Manifest.permission.POST_NOTIFICATIONS) == 0) {
            cfg.markPermissionAsked(Manifest.permission.POST_NOTIFICATIONS)
            pendingReason = reason
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            return
        }
        beginStart(reason)
    }

    private var pendingReason = "user"

    override fun onRequestPermissionsResult(requestCode: Int, perms: Array<out String>, results: IntArray) {
        val granted = results.isNotEmpty() && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
        AppRuntime.log.i("Permission", "Result for ${perms.firstOrNull()}: ${if (granted) "granted" else "denied"}")
        when (requestCode) {
            REQ_MIC -> if (granted) askNotificationOnceThenStart("user") else {
                if (permissions.microphonePermanentlyDenied(this)) showPermanentDenial()
                else AlertDialog.Builder(this).setTitle("Microphone access is required")
                    .setMessage("Without microphone access RTSPmic cannot capture audio. Press Start again to be asked once more, or see Permissions for details.")
                    .setPositiveButton("OK", null).show()
            }
            REQ_NOTIF -> {
                if (!granted) toast("Notifications are off: monitoring still runs, but you will not see its status notification.")
                beginStart(pendingReason)
            }
        }
    }

    private fun showPermanentDenial() {
        AlertDialog.Builder(this)
            .setTitle("Microphone access was turned off")
            .setMessage("Android will not ask again. To use RTSPmic: open Settings > Permissions > Microphone and choose \"Allow\" (on Android 11+ prefer \"Allow only while using the app\" or \"Allow\", not \"Ask every time\").")
            .setPositiveButton("Open app settings") { _, _ -> openAppSettings() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun beginStart(reason: String) {
        try {
            MonitoringService.start(this, reason)
        } catch (e: Exception) {
            AppRuntime.log.e("UI", "Could not start the service", e)
            toast("Android refused to start the service: ${e.message}")
        }
        handler.postDelayed({ render() }, 400)
    }

    // ---------------------------------------------------------------- display

    private fun render() {
        val cfg = AppRuntime.config
        val c = cfg.load()
        val s = AppRuntime.engine?.snapshot() ?: StatusSnapshot.stopped(c, permissions.isMicrophoneGranted())
        last = s
        val color = ui.color(when (s.state) {
            ServiceState.STREAMING -> R.color.state_streaming
            ServiceState.STARTING -> R.color.state_starting
            ServiceState.RECOVERING -> R.color.state_recovering
            ServiceState.ERROR -> R.color.state_error
            ServiceState.STOPPED -> R.color.state_stopped
        })
        chip.set(s.state.name.lowercase().replaceFirstChar { it.uppercase() }, color)
        detail.text = s.stateDetail
        detail.visibility = if (s.stateDetail.isBlank()) android.view.View.GONE else android.view.View.VISIBLE
        val running = AppRuntime.engine != null
        startStop.put(if (running) "Stop monitoring" else "Start monitoring")

        banner.show(when {
            !running && cfg.wantRunning -> "Monitoring is not running although it was running before. Android may have stopped it or blocked restarting it after a reboot. Press Start to resume."
            !permissions.isMicrophoneGranted() && running -> "Microphone permission is missing. Open Permissions."
            else -> ""
        })
        // A missing microphone permission is fixed in the app's Android settings, so the banner opens them.
        ui.tappable(banner.box, 12, if (!permissions.isMicrophoneGranted() && running) ({ openAppSettings() }) else null)

        val e = s.effective
        processing.put(e?.effects?.let { CaptureEffects.processingText(it) } ?: "–")
        processingWarning.show(e?.effects?.let { CaptureEffects.concerns(it) }.orEmpty())
        val channelText = when {
            e == null -> when (c.inputChannels) {
                org.rtspmic.core.audio.InputChannels.MONO -> "mono"
                else -> "${c.inputChannels.name.lowercase()} channel(s)"
            } + " → " + (if (c.outputChannels == 1) "mono" else "stereo") + " output"
            else -> "${e.selectedChannels} → ${if (e.outputChannels == 1) "mono" else "stereo"} output"
        }
        rtspUrl.put(s.rtspUrl ?: if (!c.rtspEnabled) "disabled" else "–")
        httpUrl.put(s.httpUrl ?: "–")
        microphone.put(micText(s).cap())
        inputDevice.put((e?.routedDevice ?: deviceLabel(c)).cap() + (if (e?.usingFallbackDevice == true) "  (fallback!)" else ""))
        channelsText.put(channelText.cap())
        formatText.put("${c.format.id.uppercase()} at ${e?.sampleRate ?: c.sampleRate} Hz")
        wifi.put(s.ip ?: (if (s.networkUp) "Unknown" else "Not connected"))
        clients.put("${s.rtspClients.size} RTSP, ${s.httpClients.size} HTTP")
        serviceUptime.put(duration(s.serviceUptimeSec))
        streamUptime.put(duration(s.streamingUptimeSec))
        errors.put(AppRuntime.log.recentIssues(8).joinToString("\n") { it.format().substring(11) }.ifEmpty { "None" })
        refreshHardware()
    }

    // ---------------------------------------------------------------- hardware status

    private val hardwareBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    private var hardwareLabels: List<String> = emptyList()
    private val hardwareValues = ArrayList<TextView>()
    private var hardwareNormalColor = 0

    /** Reads the device stats off the UI thread (CPU/memory probes touch /proc and /sys), then shows them. */
    private fun refreshHardware() {
        if (!hardwareBusy.compareAndSet(false, true)) return
        Thread {
            val rows = try { hardwareRows(AppRuntime.deviceStats.snapshot()) } catch (e: Exception) { hardwareRows(null) }
            runOnUiThread {
                hardwareBusy.set(false)
                if (!isFinishing) showHardware(rows)
            }
        }.start()
    }

    /** [fix], when given, opens the Android setting behind a warning; it only applies while [warn] is true. */
    private class HwRow(val label: String, val value: String, val warn: Boolean = false, val fix: (() -> Unit)? = null)

    private fun showHardware(rows: List<HwRow>) {
        val labels = rows.map { it.label }
        if (labels != hardwareLabels) {   // the set of rows changed (or first run): rebuild so the dividers stay correct
            hardwareCard.removeAllViews()
            hardwareValues.clear()
            with(ui) { for (r in rows) hardwareValues += hardwareCard.kv(r.label) }
            hardwareLabels = labels
            hardwareNormalColor = hardwareValues.firstOrNull()?.currentTextColor ?: 0
        }
        val normal = hardwareNormalColor
        val bad = ui.color(R.color.state_error)
        rows.forEachIndexed { i, r ->
            val v = hardwareValues[i]
            val fix = if (r.warn) r.fix else null
            v.put(if (fix != null) r.value + "  ›" else r.value)
            v.setTextColor(if (r.warn) bad else normal)
            ui.tappable(v.parent as android.view.View, 0, fix)
        }
    }

    /** The same metrics, wording and warning thresholds as the web console's "Hardware status" section. */
    private fun hardwareRows(d: org.json.JSONObject?): List<HwRow> {
        if (d == null) return listOf(HwRow("Hardware status", "Not available"))
        val a = ArrayList<HwRow>()
        fun gb(bytes: Long) = String.format("%.1f", bytes / 1073741824.0)
        d.optJSONObject("battery")?.let { b ->
            val state = b.optString("state", "unknown")
            val plug = when (val p = b.optString("plugged", "none")) {
                "none", "" -> ""
                "ac" -> " · AC"
                "usb" -> " · USB"
                "wireless" -> " · Wireless"
                else -> " · $p"
            }
            val pct = if (b.isNull("percent")) null else b.optInt("percent")
            a += HwRow("Battery", (if (pct == null) "–" else "$pct%") + " · " + state.cap() + plug,
                pct != null && pct <= 15 && state != "charging" && state != "full")
            if (!b.isNull("temperatureC")) { val t = b.optDouble("temperatureC"); a += HwRow("Battery temperature", String.format("%.1f", t) + " °C", t >= 45) }
            val health = b.optString("health", "unknown")
            a += HwRow("Battery health", health.cap(), health != "good" && health != "unknown")
            if (!b.isNull("voltageMv")) a += HwRow("Battery voltage", String.format("%.2f", b.optInt("voltageMv") / 1000.0) + " V")
        }
        d.optJSONObject("cpu")?.let { c ->
            if (!c.isNull("thermalStatus")) {
                val t = c.optString("thermalStatus")
                a += HwRow("Thermal state", t.cap(), t in listOf("moderate", "severe", "critical", "emergency", "shutdown"))
            }
            a += HwRow("App CPU", if (c.isNull("appPercent")) "–" else c.optDouble("appPercent").toString() + "%")
            if (!c.isNull("systemPercent")) a += HwRow("System CPU", c.optDouble("systemPercent").toString() + "%")
            val mhz = if (c.isNull("maxFreqMhz")) 0 else c.optInt("maxFreqMhz")
            a += HwRow("CPU cores", c.optInt("cores").toString() + (if (mhz > 0) " · up to " + String.format("%.2f", mhz / 1000.0) + " GHz" else ""))
        }
        d.optJSONObject("memory")?.let { m ->
            val total = m.optLong("totalBytes"); val used = total - m.optLong("availableBytes")
            if (total > 0) a += HwRow("Memory", "${gb(used)} of ${gb(total)} GB used · ${Math.round(used * 100.0 / total)}%", m.optBoolean("lowMemory"))
            a += HwRow("App memory", "${Math.round(m.optLong("appPssKb") / 1024.0)} MB")
        }
        d.optJSONObject("storage")?.let { st -> a += HwRow("Storage", "${gb(st.optLong("freeBytes"))} GB free of ${gb(st.optLong("totalBytes"))} GB") }
        d.optJSONObject("power")?.let { p ->
            a += HwRow("Screen", if (p.optBoolean("screenOn")) "On" else "Off")
            a += HwRow("Power saver", if (p.optBoolean("powerSave")) "On" else "Off", p.optBoolean("powerSave"), ::openPowerSaver)
            val exempt = p.optBoolean("batteryOptimisationExempt")
            a += HwRow("Battery optimisation", if (exempt) "Exempt" else "Not exempt", !exempt, ::openBatteryOptimisation)
        }
        if (!d.isNull("wifiSignalDbm")) {
            val q = d.optInt("wifiSignalDbm")
            a += HwRow("Wi-Fi signal", "$q dBm (" + (if (q >= -50) "excellent" else if (q >= -60) "good" else if (q >= -70) "ok" else "poor") + ")")
        }
        a += HwRow("Phone uptime", duration(d.optLong("uptimeSeconds")))
        return a
    }

    /** Sets the text only when it changed, so a selection the user is making is not reset by the 1 s refresh. */
    private fun TextView.put(t: String) { if (text.toString() != t) text = t }

    /** Capitalises the first letter only. */
    private fun String.cap() = replaceFirstChar { it.uppercase() }

    private fun micText(s: StatusSnapshot) = when {
        !s.permissionGranted -> "permission missing"
        s.capture == ComponentState.RUNNING && s.captureSilent -> "running but silent"
        s.capture == ComponentState.RUNNING -> "capturing"
        s.capture == ComponentState.OFF -> "off"
        else -> s.capture.name.lowercase()
    }

    private fun deviceLabel(c: AppConfig) = AudioDeviceManager.describe(c)

    private fun duration(sec: Long): String {
        val d = sec / 86400; val h = sec % 86400 / 3600; val m = sec % 3600 / 60; val s = sec % 60
        return (if (d > 0) "${d}d " else "") + (if (h > 0 || d > 0) "${h}h " else "") + "${m}m ${s}s"
    }

    // ---------------------------------------------------------------- actions

    private fun copy(label: String, text: String?) {
        if (text == null) { toast("Not available yet"); return }
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(label, text))
        toast("$label copied")
    }

    private fun share() {
        val s = last ?: return
        val text = listOfNotNull(s.rtspUrl?.let { "RTSP: $it" }, s.httpUrl?.let { "HTTP: $it" }).joinToString("\n")
        if (text.isEmpty()) { toast("No network address yet"); return }
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Share stream address"))
    }

    private fun openBrowser() {
        val url = last?.httpUrl ?: run { toast("No network address yet"); return }
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) { toast("No browser available") }
    }

    private fun openAppSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }

    private fun openBatteryOptimisation() {
        try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (e: Exception) { openAppSettings() }
    }

    private fun openPowerSaver() {
        try { startActivity(Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)) } catch (e: Exception) { openBatteryOptimisation() }
    }

    companion object {
        const val EXTRA_RESUME = "resume"
        private const val REQ_MIC = 1
        private const val REQ_NOTIF = 2
    }
}
