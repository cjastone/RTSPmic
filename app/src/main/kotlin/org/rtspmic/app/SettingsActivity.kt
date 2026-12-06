package org.rtspmic.app

import android.annotation.TargetApi
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.StyleSpan
import android.view.View
import android.window.OnBackInvokedDispatcher
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import org.rtspmic.core.audio.InputChannels
import org.rtspmic.core.audio.OutputFormat
import org.rtspmic.core.audio.StreamParams

class SettingsActivity : BaseActivity() {
    private val permissions by lazy { PermissionManager(this, AppRuntime.config) }
    private lateinit var cfg: AppConfig
    private var inputs: List<InputDevice> = emptyList()

    private lateinit var device: ValueSpinner<String>
    private lateinit var source: ValueSpinner<AudioSourceMode>
    private lateinit var noiseSuppression: ValueSpinner<EffectMode>
    private lateinit var autoGain: ValueSpinner<EffectMode>
    private lateinit var echoCancel: ValueSpinner<EffectMode>
    private lateinit var channels: ValueSpinner<InputChannels>
    private lateinit var outChannels: ValueSpinner<Int>
    private lateinit var rate: ValueSpinner<Int>
    private lateinit var format: ValueSpinner<OutputFormat>
    private lateinit var deviceNote: TextView
    private lateinit var sourceNote: TextView
    private lateinit var gain: Ui.SliderRow
    private lateinit var opusBitrate: EditText
    private lateinit var opusComplexity: Ui.SliderRow
    private lateinit var opusRfc: Switch
    private lateinit var aacBitrate: EditText
    private lateinit var opusGroup: LinearLayout
    private lateinit var aacGroup: LinearLayout
    private lateinit var rtspEnabled: Switch
    private lateinit var rtspPort: EditText
    private lateinit var rtspPath: EditText
    private lateinit var rtspAuth: Switch
    private lateinit var rtspAuthGroup: LinearLayout
    private lateinit var rtspUser: EditText
    private lateinit var rtspPassword: EditText
    private lateinit var httpPort: EditText
    private lateinit var httpAuth: Switch
    private lateinit var httpAuthGroup: LinearLayout
    private lateinit var httpUser: EditText
    private lateinit var httpPassword: EditText
    private lateinit var keepAwake: Switch
    private lateinit var startAfterReboot: Switch
    private lateinit var autoStartOnLaunch: Switch
    private lateinit var autoRecover: Switch
    private lateinit var fastAttempts: EditText
    private lateinit var slowRetry: Switch
    private lateinit var batteryStatus: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = getString(R.string.title_settings)
        cfg = AppRuntime.config.load()
        inputs = AppRuntime.devices.listInputs()
        device = ValueSpinner(this); source = ValueSpinner(this); channels = ValueSpinner(this)
        noiseSuppression = ValueSpinner(this); autoGain = ValueSpinner(this); echoCancel = ValueSpinner(this)
        outChannels = ValueSpinner(this); rate = ValueSpinner(this); format = ValueSpinner(this)
        val store = AppRuntime.config.credentials

        show(ui.screen(
            title = getString(R.string.title_settings),
            onBack = { requestExit() },
            footer = { with(ui) { button("Save settings", Tone.PRIMARY) { save() } } }
        ) {
            with(ui) {
                // ------------------------------------------------ Audio
                section("Audio")
                card {
                    cardTitle("Input")
                    label("Input device"); place(device.view, 6)
                    deviceNote = help("")
                    button("Detect inputs") { detectInputs() }
                    button("Test inputs") { testInputs() }
                    help("Opens each microphone to find out which sample rates and channel layouts really work, and whether the Unprocessed source opens. Results are kept separately for each capture source. Needs microphone permission and monitoring stopped.")
                    label("Capture source"); place(source.view, 6)
                    sourceNote = help("Warning: this phone does not declare the Unprocessed source as raw. It opens, but Android may still process the audio.")
                        .apply { setTextColor(color(R.color.state_recovering)); visibility = View.GONE }
                    help("\"Unprocessed\" and \"Voice recognition\" usually bypass the phone's automatic volume control and noise suppression, which are designed for speech.")
                    val fxAvailable = CaptureEffects.availability()
                    if (fxAvailable[EffectKind.NOISE_SUPPRESSION] == true) { label("Noise suppression"); place(noiseSuppression.view, 6) }
                    if (fxAvailable[EffectKind.AUTO_GAIN] == true) { label("Automatic gain control"); place(autoGain.view, 6) }
                    if (fxAvailable[EffectKind.ECHO_CANCELLATION] == true) { label("Echo cancellation"); place(echoCancel.view, 6) }
                    help(
                        "\"Device default\" leaves the phone's own choice alone. Forcing an effect on or off asks Android to change it for this recording; " +
                            "the result is shown in the log and status. Phones may ignore the request, and the Unprocessed source normally has no effects to change. " +
                            CaptureEffects.advice()
                    )
                    CaptureEffects.warning()?.let { w ->
                        help("").apply {
                            text = SpannableStringBuilder().append("Warning:", StyleSpan(Typeface.BOLD), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE).append(" $w")
                            setTextColor(color(R.color.state_recovering))
                        }
                    }
                    label("Input channel"); place(channels.view, 6)
                    help("Which microphone channel to use. Most phones have one microphone (mono). Left / right / both appear only for inputs verified to deliver stereo.")
                }
                card {
                    cardTitle("Output")
                    label("Output channels"); place(outChannels.view, 6)
                    help("Stereo output is only available when both input channels are used. Converting two channels to mono averages them rather than dropping one.")
                    label("Sample rate"); place(rate.view, 6)
                    help("Only rates this device opened successfully (once tested) and the chosen format can produce are listed. 48 kHz is the default.")
                    label("Output format"); place(format.view, 6)
                    help("PCM is uncompressed and uses no CPU (about 770 kbit/s mono). Opus and AAC use far less bandwidth. All three are really encoded, not relabelled.")
                    opusGroup = group {
                        label("Opus bitrate (kbit/s)"); opusBitrate = field(cfg.opusBitrateKbps.toString(), numeric = true)
                        opusComplexity = slider("Opus complexity", 0, 10, cfg.opusComplexity) { it.toString() }
                        help("Higher is better quality but uses more CPU. Opus runs in software on this device.")
                        opusRfc = switchRow("Strict RFC 7587 channel count for Opus", cfg.opusRfcChannelCount,
                            "Always advertise 2 channels over RTSP to comply with RFC. Turn this on to maintain compatibility if a client rejects the stream.")
                    }
                    aacGroup = group {
                        label("AAC bitrate (kbit/s)"); aacBitrate = field(cfg.aacBitrateKbps.toString(), numeric = true)
                    }
                    gain = slider("Gain", -20, 30, cfg.gainDb) { String.format(java.util.Locale.US, "%+d dB", it) }
                    help("Software gain, applied immediately. Peaks are clipped, not wrapped. Phones have no adjustable hardware gain that apps can use.")
                }

                // ------------------------------------------------ Network
                section("Network")
                card {
                    cardTitle("RTSP")
                    rtspEnabled = switchRow("RTSP server", cfg.rtspEnabled)
                    label("RTSP port"); rtspPort = field(cfg.rtspPort.toString(), numeric = true)
                    label("RTSP path"); rtspPath = field(cfg.rtspPath)
                    help("Stream address: rtsp://<phone address>:<port>/<path>")
                    rtspAuth = switchRow("Require a password for RTSP", cfg.rtspAuthEnabled) { updateDependents() }
                    rtspAuthGroup = group {
                        label("RTSP user"); rtspUser = field(cfg.rtspUser)
                        label("RTSP password"); rtspPassword = field("", password = true, hint = if (store.hasPassword(CredentialStore.RTSP)) "stored - leave blank to keep" else "not set")
                    }
                }
                card {
                    cardTitle("HTTP and web interface")
                    label("HTTP port"); httpPort = field(cfg.httpPort.toString(), numeric = true)
                    httpAuth = switchRow("Require a password for the web interface and HTTP audio", cfg.httpAuthEnabled) { updateDependents() }
                    httpAuthGroup = group {
                        label("HTTP user"); httpUser = field(cfg.httpUser)
                        label("HTTP password"); httpPassword = field("", password = true, hint = if (store.hasPassword(CredentialStore.HTTP)) "stored - leave blank to keep" else "not set")
                    }
                    divider()
                    help(
                        "With passwords OFF, anyone on your Wi-Fi network can listen to this microphone and change these settings. " +
                            "With passwords ON, the password itself is not sent over the network (Digest authentication), but audio is not encrypted. " +
                            "Use only on a trusted private network; do not expose these ports to the internet. Passwords are stored encrypted with a key held in the Android Keystore."
                    )
                }

                // ------------------------------------------------ Operation
                section("Operation")
                card {
                    keepAwake = switchRow("Keep device awake", cfg.keepAwake,
                        "Helps prevent Android from suspending audio streaming while the screen is off. Uses slightly more power; fine for a phone that stays plugged in.")
                    divider(8)
                    startAfterReboot = switchRow("Start after reboot", cfg.startAfterReboot,
                        "Allows the app to attempt to resume monitoring after your phone restarts. Android may still require the app to be opened or a notification to be tapped (Android 14 and newer block microphone services from starting by themselves).")
                    divider(8)
                    autoStartOnLaunch = switchRow("Start monitoring when the app is opened", cfg.autoStartOnLaunch,
                        "Convenience only: starts monitoring as soon as you open the app (if microphone permission is already granted).")
                    divider(8)
                    autoRecover = switchRow("Recover automatically from failures", cfg.autoRecover,
                        "Restarts a failed microphone, encoder or server by itself, waiting longer after each failure (1 s up to 60 s). Healthy parts are not touched.")
                    label("Fast recovery attempts"); fastAttempts = field(cfg.recoveryMaxFastAttempts.toString(), numeric = true)
                    slowRetry = switchRow("Keep trying every 5 minutes after that", cfg.recoverySlowRetry,
                        "If fast attempts fail the service shows an error but, with this on, still retries slowly in case the problem (e.g. Wi-Fi) fixes itself.")
                }
                card {
                    cardTitle("Battery optimisation")
                    batteryStatus = body()
                    help("Android may restrict background activity to save battery. Excluding this app from battery optimisation can improve reliability during continuous operation. It is optional and never requested automatically.")
                    button("Open battery settings") { openBatterySettings() }
                    button("Permissions and compatibility") { startActivity(Intent(this@SettingsActivity, PermissionsActivity::class.java)) }
                }
                button("Restore defaults", Tone.DANGER) { confirmReset() }
            }
        })
        populate()
        updateDependents()
        updateBatteryStatus()
        baseline = buildConfig()
        if (Build.VERSION.SDK_INT >= 33) registerBackCallback()
    }

    /** What the screen held when it was opened (or last saved); anything different is an unsaved change. */
    private var baseline: AppConfig? = null

    private fun hasUnsavedChanges(): Boolean {
        val b = baseline ?: return false
        return buildConfig() != b || rtspPassword.text.isNotEmpty() || httpPassword.text.isNotEmpty()
    }

    /** Leaves the settings screen, asking first when there are changes that have not been saved. */
    private fun requestExit() {
        if (!hasUnsavedChanges()) { finish(); return }
        AlertDialog.Builder(this).setTitle("Leave without saving?")
            .setMessage("You have changed settings that have not been saved. If you leave now they will be discarded.")
            .setPositiveButton("Discard and leave") { _, _ -> finish() }
            .setNegativeButton("Keep editing", null).show()
    }

    // Apps targeting Android 16 and newer no longer get onBackPressed(); the back gesture reaches an OnBackInvokedCallback instead.
    @TargetApi(33)
    private fun registerBackCallback() {
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { requestExit() }
    }

    // Only reached on Android 12 and older (API 33+ uses the callback above), where lint's gesture warning does not apply.
    @SuppressLint("GestureBackNavigation")
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (Build.VERSION.SDK_INT >= 33) super.onBackPressed() else requestExit()
    }

    /** Shows only the fields that matter for the current format and password switches. Hidden fields keep their values. */
    private fun updateDependents() {
        val f = format.selected ?: cfg.format
        opusGroup.visibility = if (f == OutputFormat.OPUS) View.VISIBLE else View.GONE
        aacGroup.visibility = if (f == OutputFormat.AAC) View.VISIBLE else View.GONE
        rtspAuthGroup.visibility = if (rtspAuth.isChecked) View.VISIBLE else View.GONE
        httpAuthGroup.visibility = if (httpAuth.isChecked) View.VISIBLE else View.GONE
    }

    override fun onResume() {
        super.onResume()
        if (::batteryStatus.isInitialized) updateBatteryStatus()
    }

    override fun onStart() {
        super.onStart()
        // Microphones can be plugged in or removed while this screen is open; keep the input list current.
        AppRuntime.devices.watch(this) { refreshInputs() }
    }

    override fun onStop() {
        AppRuntime.devices.unwatch(this)
        super.onStop()
    }

    /** The "Detect inputs" button: asks Android again which inputs are connected and says what it found. */
    private fun detectInputs() {
        refreshInputs()
        val external = inputs.filter { !it.isBuiltIn }
        toast(if (external.isEmpty()) "No external microphone detected." else "Detected: ${external.joinToString { it.label }}")
    }

    /** Re-reads the connected inputs without discarding unsaved choices on screen. */
    private fun refreshInputs() {
        if (!::deviceNote.isInitialized || !::rate.isInitialized) return
        inputs = AppRuntime.devices.listInputs()
        device.set(deviceItems(currentSource()), device.selected ?: deviceKeyOf(cfg))
        rebuildRates(rate.selected); rebuildChannels(channels.selected); rebuildOutput(outChannels.selected)
        updateDeviceNote()
    }

    private fun updateBatteryStatus() {
        batteryStatus.text = if (permissions.isIgnoringBatteryOptimisation()) "Status: excluded from battery optimisation (recommended)" else "Status: subject to battery optimisation"
    }

    // ---------------------------------------------------------------- populating and dependencies

    private fun deviceKeyOf(c: AppConfig) = "${c.inputDeviceType}|${c.inputDeviceName}|${c.inputDeviceAddress}"

    /** The capture source whose test results apply: what is chosen on screen, else what is saved. */
    private fun currentSource(): AudioSourceMode = source.selected ?: cfg.audioSource

    /** Short menu names; the explanation for an undeclared Unprocessed source is the warning under the menu. */
    private fun sourceLabel(m: AudioSourceMode): String =
        if (m == AudioSourceMode.UNPROCESSED) (if (AppRuntime.devices.unprocessedDeclared()) "Unprocessed (raw)" else "Unprocessed") else m.label

    /** Warns under the capture source menu when Unprocessed is chosen but the phone does not declare it raw. */
    private fun updateSourceNote() {
        sourceNote.visibility = if (currentSource() == AudioSourceMode.UNPROCESSED && !AppRuntime.devices.unprocessedDeclared()) View.VISIBLE else View.GONE
    }

    /**
     * Test results that apply to a menu entry for capture source [src] (results are kept per source).
     * "Automatic" stands for the built-in mic(s), or for the automatic probe on phones that list no inputs.
     */
    private fun testedCaps(key: String, src: AudioSourceMode): List<DeviceCapabilities> {
        val dm = AppRuntime.devices
        val own = listOfNotNull(dm.cachedCapabilities(key, src))
        return if (key == AudioDeviceManager.AUTO_BUILTIN_KEY) own + inputs.filter { it.isBuiltIn }.mapNotNull { dm.cachedCapabilities(it.key, src) } else own
    }

    private fun khz(rate: Int) = "${rate / 1000.0}".removeSuffix(".0") + " kHz"

    /** Device list; each name is followed only by "(tested)" or "(untested)" for [src], because test results are kept per capture source. */
    private fun deviceItems(src: AudioSourceMode): List<Pair<String, String>> {
        fun mark(key: String) = if (testedCaps(key, src).isNotEmpty()) "(tested)" else "(untested)"
        val devItems = ArrayList<Pair<String, String>>()
        devItems += "${AudioDeviceManager.AUTO_BUILTIN_LABEL} ${mark(AudioDeviceManager.AUTO_BUILTIN_KEY)}" to AudioDeviceManager.AUTO_BUILTIN_KEY
        inputs.forEach { devItems += "${it.label} ${mark(it.key)}" to it.key }
        if (devItems.none { it.second == deviceKeyOf(cfg) }) {
            // The configured device is not connected right now; keep it selectable so the choice is not silently lost.
            val name = if (cfg.inputDeviceType == AppConfig.TYPE_DEFAULT) "System default" else "${AudioDeviceManager.typeName(cfg.inputDeviceType)} ${cfg.inputDeviceName}"
            devItems += "${name.trim()} (not connected)" to deviceKeyOf(cfg)
        }
        return devItems
    }

    private fun populate() {
        val src = currentSource()
        device.set(deviceItems(src), deviceKeyOf(cfg))
        updateDeviceNote()
        source.set(
            AudioSourceMode.values().filter { it != AudioSourceMode.UNPROCESSED || AppRuntime.unprocessedSourceSupported() || cfg.audioSource == it }
                .map { sourceLabel(it) to it }, src
        )
        updateSourceNote()
        val effectItems = EffectMode.values().map { it.label to it }
        noiseSuppression.set(effectItems, cfg.noiseSuppression)
        autoGain.set(effectItems, cfg.autoGainControl)
        echoCancel.set(effectItems, cfg.echoCancellation)
        format.set(listOf("PCM / WAV (uncompressed)" to OutputFormat.PCM, "Opus" to OutputFormat.OPUS, "AAC" to OutputFormat.AAC), cfg.format)
        rebuildRates(cfg.sampleRate)
        rebuildChannels(cfg.inputChannels)
        rebuildOutput(cfg.outputChannels)
        source.onSelected = {
            device.set(deviceItems(currentSource()), device.selected ?: deviceKeyOf(cfg))
            rebuildRates(rate.selected); rebuildChannels(channels.selected); rebuildOutput(outChannels.selected)
            updateDeviceNote(); updateSourceNote()
        }
        device.onSelected = { rebuildRates(rate.selected); rebuildChannels(channels.selected); rebuildOutput(outChannels.selected); updateDeviceNote() }
        format.onSelected = { rebuildRates(rate.selected); rebuildChannels(channels.selected); rebuildOutput(outChannels.selected); updateDependents() }
        rate.onSelected = { rebuildChannels(channels.selected); rebuildOutput(outChannels.selected) }
        channels.onSelected = { rebuildOutput(outChannels.selected) }
    }

    private fun selectedInput(): InputDevice? = inputs.firstOrNull { it.key == device.selected }
    private fun selectedCaps(): DeviceCapabilities? =
        if (device.selected == AudioDeviceManager.AUTO_BUILTIN_KEY && inputs.isEmpty()) AppRuntime.devices.cachedCapabilities(AudioDeviceManager.AUTO_BUILTIN_KEY, currentSource())
        else selectedInput()?.let { AppRuntime.devices.cachedCapabilities(it.key, currentSource()) }

    private fun rebuildRates(keep: Int?) {
        val fmt = format.selected ?: OutputFormat.PCM
        val caps = selectedCaps()
        val rates = AppConfig.OFFERED_RATES.filter { r ->
            StreamParams.formatSupportsRate(fmt, r) && (caps?.forRate(r)?.let { it.mono || it.stereo } ?: true)
        }.ifEmpty { listOf(48000) }
        rate.set(rates.map { "$it Hz" to it }, keep)
    }

    /** The note under the input menu: what kind of input is selected and, once tested, the highest rate it opened at. */
    private fun updateDeviceNote() {
        val key = device.selected ?: return
        val src = currentSource()
        val connected = inputs.firstOrNull { it.key == key }
        val type = key.substringBefore('|').toIntOrNull() ?: AppConfig.TYPE_BUILTIN_MIC
        val note = StringBuilder(
            when {
                key == AudioDeviceManager.AUTO_BUILTIN_KEY -> AudioDeviceManager.AUTO_BUILTIN_DESCRIPTION
                connected != null -> connected.description
                type == AppConfig.TYPE_DEFAULT -> AudioDeviceManager.SYSTEM_DEFAULT_DESCRIPTION
                else -> AudioDeviceManager.typeDescription(type) + " It is not connected right now."
            }
        )
        val caps = testedCaps(key, src)
        if (caps.isNotEmpty()) {
            val top = caps.flatMap { it.supportedRates() }.maxOrNull()
            note.append(if (top != null) " Highest rate: ${khz(top)}." else " No rate opened in the test.")
        }
        if (key == AudioDeviceManager.AUTO_BUILTIN_KEY) {
            val external = inputs.filter { !it.isBuiltIn }
            note.append('\n').append(if (external.isEmpty()) "No external input detected." else "Detected: ${external.joinToString { it.label }}.")
        }
        deviceNote.text = note
    }

    private fun rebuildChannels(keep: InputChannels?) {
        val caps = selectedCaps()
        val r = rate.selected?.let { caps?.forRate(it) }
        val dev = selectedInput()
        val items = ArrayList<Pair<String, InputChannels>>()
        val stereoKnown = r?.stereo == true
        val stereoReported = caps == null && dev?.reportedChannelCounts?.contains(2) == true
        val monoOk = r?.mono ?: true
        if (monoOk || (!stereoKnown && !stereoReported)) items += "Mono (single channel)" to InputChannels.MONO
        if (stereoKnown || stereoReported) {
            val note = when (r?.stereoQuality) {
                StereoQuality.IDENTICAL -> " - both channels are identical on this device"
                StereoQuality.ONE_SILENT -> " - one channel is silent on this device"
                else -> if (stereoReported) " (reported by device, untested)" else ""
            }
            items += "Stereo input: left only$note" to InputChannels.LEFT
            items += "Stereo input: right only$note" to InputChannels.RIGHT
            items += "Stereo input: both channels$note" to InputChannels.BOTH
        }
        if (keep != null && items.none { it.second == keep }) items += "${keep.name.lowercase()} (currently saved, not verified on this input)" to keep
        channels.set(items, keep)
    }

    private fun rebuildOutput(keep: Int?) {
        val items = arrayListOf("Mono" to 1)
        if (channels.selected == InputChannels.BOTH) items += "Stereo" to 2
        outChannels.set(items, keep)
    }

    // ---------------------------------------------------------------- actions

    private fun testInputs() {
        if (AppRuntime.engine != null) {
            AlertDialog.Builder(this).setMessage("Stop monitoring first: most phones allow only one microphone recording at a time.").setPositiveButton("OK", null).show(); return
        }
        if (!permissions.isMicrophoneGranted()) {
            AlertDialog.Builder(this).setMessage("Microphone permission is needed to test inputs. Go back and press Start once to grant it, then return here.").setPositiveButton("OK", null).show(); return
        }
        val dlg = AlertDialog.Builder(this).setTitle("Testing inputs").setMessage("Starting…").setCancelable(false).show()
        val mode = source.selected ?: AudioSourceMode.MIC
        Thread({
            val summary = StringBuilder()
            try {
                val progress = { msg: String -> runOnUiThread { dlg.setMessage(msg) } }
                val found = AppRuntime.devices.listInputs()
                // Some devices (older Android) list no concrete inputs even though recording works: test the automatic mic then.
                val results = if (found.isEmpty()) listOf(AudioDeviceManager.AUTO_BUILTIN_LABEL to AppRuntime.devices.probeAutomatic(mode, progress = progress))
                else found.map { it.label to AppRuntime.devices.probe(it, mode, progress = progress) }
                for ((label, caps) in results) {
                    summary.append("• $label: ").append(
                        caps.supportedRates().maxOrNull()?.let { "up to ${khz(it)}" } ?: "no rate opened"
                    ).append('\n')
                    caps.rates.firstOrNull { it.stereo }?.let { summary.append("   stereo: ${it.stereoQuality.text}\n") }
                }
                val declared = AppRuntime.devices.unprocessedDeclared()
                val opens = AppRuntime.devices.probeUnprocessedOpens(progress)
                summary.append("• Unprocessed source: ").append(
                    when {
                        declared && opens -> "declared by the phone and opens"
                        declared -> "declared by the phone but did not open"
                        opens -> "opens, but the phone does not declare it raw, so Android may still process the audio"
                        else -> "not available on this phone"
                    }
                ).append('\n')
            } catch (t: Throwable) {
                summary.append("Test failed: ${t.message}")
            }
            runOnUiThread {
                dlg.dismiss()
                inputs = AppRuntime.devices.listInputs()
                populate()
                AlertDialog.Builder(this).setTitle("Input test results").setMessage(summary.toString().ifEmpty { "No inputs found." }).setPositiveButton("OK", null).show()
            }
        }, "probe").start()
    }

    private fun intOf(e: EditText, def: Int) = e.text.toString().trim().toIntOrNull() ?: def

    /** The settings as they currently stand on screen (not yet saved). */
    private fun buildConfig(): AppConfig {
        val dev = selectedInput()
        val auto = device.selected == AudioDeviceManager.AUTO_BUILTIN_KEY
        return cfg.copy(
            inputDeviceType = if (auto) AppConfig.TYPE_BUILTIN_MIC else dev?.type ?: cfg.inputDeviceType,
            inputDeviceName = if (auto) "" else dev?.name ?: cfg.inputDeviceName,
            inputDeviceAddress = if (auto) "" else dev?.address ?: cfg.inputDeviceAddress,
            audioSource = source.selected ?: cfg.audioSource,
            noiseSuppression = noiseSuppression.selected ?: cfg.noiseSuppression,
            autoGainControl = autoGain.selected ?: cfg.autoGainControl,
            echoCancellation = echoCancel.selected ?: cfg.echoCancellation,
            sampleRate = rate.selected ?: cfg.sampleRate,
            inputChannels = channels.selected ?: cfg.inputChannels,
            outputChannels = outChannels.selected ?: 1,
            gainDb = gain.value,
            format = format.selected ?: cfg.format,
            opusBitrateKbps = intOf(opusBitrate, -1), opusComplexity = opusComplexity.value, opusRfcChannelCount = opusRfc.isChecked, aacBitrateKbps = intOf(aacBitrate, -1),
            rtspEnabled = rtspEnabled.isChecked, rtspPort = intOf(rtspPort, -1), rtspPath = rtspPath.text.toString(),
            rtspAuthEnabled = rtspAuth.isChecked, rtspUser = rtspUser.text.toString().trim(),
            httpPort = intOf(httpPort, -1), httpAuthEnabled = httpAuth.isChecked, httpUser = httpUser.text.toString().trim(),
            keepAwake = keepAwake.isChecked, startAfterReboot = startAfterReboot.isChecked, autoStartOnLaunch = autoStartOnLaunch.isChecked,
            autoRecover = autoRecover.isChecked, recoveryMaxFastAttempts = intOf(fastAttempts, -1), recoverySlowRetry = slowRetry.isChecked
        )
    }

    private fun save() {
        val new = buildConfig()
        val result = AppRuntime.updateConfig(new, rtspPassword.text.toString().ifEmpty { null }, httpPassword.text.toString().ifEmpty { null })
        if (result.errors.isNotEmpty()) {
            AlertDialog.Builder(this).setTitle("Settings not saved").setMessage(result.errors.joinToString("\n\n• ", prefix = "• ")).setPositiveButton("OK", null).show()
            return
        }
        rtspPassword.setText(""); httpPassword.setText("")
        cfg = AppRuntime.config.load()
        baseline = buildConfig()
        toast("Saved. " + result.notes.joinToString("; "))
    }

    private fun confirmReset() {
        AlertDialog.Builder(this).setTitle("Restore defaults?")
            .setMessage("All settings return to their defaults and stored passwords are removed. Monitoring keeps running with the default settings if it is on.")
            .setPositiveButton("Restore") { _, _ ->
                AppRuntime.resetToDefaults()
                cfg = AppRuntime.config.load()
                recreate()
            }.setNegativeButton("Cancel", null).show()
    }

    private fun openBatterySettings() {
        try {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        }
    }
}
