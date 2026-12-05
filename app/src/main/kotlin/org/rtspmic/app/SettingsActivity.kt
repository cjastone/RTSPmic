package org.rtspmic.app

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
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
    private lateinit var channels: ValueSpinner<InputChannels>
    private lateinit var outChannels: ValueSpinner<Int>
    private lateinit var rate: ValueSpinner<Int>
    private lateinit var format: ValueSpinner<OutputFormat>
    private lateinit var deviceNote: TextView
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
        outChannels = ValueSpinner(this); rate = ValueSpinner(this); format = ValueSpinner(this)
        val store = AppRuntime.config.credentials

        show(ui.screen(
            title = getString(R.string.title_settings),
            onBack = { finish() },
            footer = { with(ui) { button("Save settings", Tone.PRIMARY) { save() } } }
        ) {
            with(ui) {
                // ------------------------------------------------ Audio
                section("Audio")
                card {
                    cardTitle("Input")
                    label("Input device"); place(device.view, 6)
                    deviceNote = help("")
                    button("Test inputs") { testInputs() }
                    help("Opens each microphone to find out which sample rates and channel layouts really work. Needs microphone permission and monitoring stopped.")
                    label("Capture source"); place(source.view, 6)
                    help("\"Unprocessed\" and \"Voice recognition\" usually bypass the phone's automatic volume control and noise suppression, which are designed for speech.")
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

    private fun updateBatteryStatus() {
        batteryStatus.text = if (permissions.isIgnoringBatteryOptimisation()) "Status: excluded from battery optimisation (recommended)" else "Status: subject to battery optimisation"
    }

    // ---------------------------------------------------------------- populating and dependencies

    private fun deviceKeyOf(c: AppConfig) = "${c.inputDeviceType}|${c.inputDeviceName}|${c.inputDeviceAddress}"

    private fun populate() {
        val devItems = ArrayList<Pair<String, String>>()
        devItems += AudioDeviceManager.AUTO_BUILTIN_LABEL to AudioDeviceManager.AUTO_BUILTIN_KEY
        inputs.forEach { devItems += (it.label + if (AppRuntime.devices.cachedCapabilities(it.key) != null) "  ✓ tested" else "") to it.key }
        if (devItems.none { it.second == deviceKeyOf(cfg) }) {
            // The configured device is not connected right now; keep it selectable so the choice is not silently lost.
            val name = if (cfg.inputDeviceType == AppConfig.TYPE_DEFAULT) "System default" else "${AudioDeviceManager.typeName(cfg.inputDeviceType)} ${cfg.inputDeviceName} (not connected)"
            devItems += name.trim() to deviceKeyOf(cfg)
        }
        device.set(devItems, deviceKeyOf(cfg))
        source.set(
            AudioSourceMode.values().filter { it != AudioSourceMode.UNPROCESSED || AppRuntime.unprocessedSourceSupported() || cfg.audioSource == it }
                .map { it.label to it }, cfg.audioSource
        )
        format.set(listOf("PCM / WAV (uncompressed)" to OutputFormat.PCM, "Opus" to OutputFormat.OPUS, "AAC" to OutputFormat.AAC), cfg.format)
        rebuildRates(cfg.sampleRate)
        rebuildChannels(cfg.inputChannels)
        rebuildOutput(cfg.outputChannels)
        device.onSelected = { rebuildRates(rate.selected); rebuildChannels(channels.selected); rebuildOutput(outChannels.selected) }
        format.onSelected = { rebuildRates(rate.selected); rebuildChannels(channels.selected); rebuildOutput(outChannels.selected); updateDependents() }
        rate.onSelected = { rebuildChannels(channels.selected); rebuildOutput(outChannels.selected) }
        channels.onSelected = { rebuildOutput(outChannels.selected) }
    }

    private fun selectedInput(): InputDevice? = inputs.firstOrNull { it.key == device.selected }
    private fun selectedCaps(): DeviceCapabilities? =
        if (device.selected == AudioDeviceManager.AUTO_BUILTIN_KEY && inputs.isEmpty()) AppRuntime.devices.cachedCapabilities(AudioDeviceManager.AUTO_BUILTIN_KEY)
        else selectedInput()?.let { AppRuntime.devices.cachedCapabilities(it.key) }

    private fun rebuildRates(keep: Int?) {
        val fmt = format.selected ?: OutputFormat.PCM
        val caps = selectedCaps()
        val rates = AppConfig.OFFERED_RATES.filter { r ->
            StreamParams.formatSupportsRate(fmt, r) && (caps?.forRate(r)?.let { it.mono || it.stereo } ?: true)
        }.ifEmpty { listOf(48000) }
        rate.set(rates.map { "$it Hz" to it }, keep)
        deviceNote.text = when {
            device.selected == AudioDeviceManager.AUTO_BUILTIN_KEY -> "Automatic: Android chooses the built-in microphone. Pick a specific mic to pin it or to test it."
            selectedInput() == null -> "This input is not connected right now."
            caps == null -> "Not tested yet: only standard options are shown. Tap \"Test inputs\" to find out what this input really supports."
            else -> "Tested ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(caps.probedAtMillis))}: supports ${caps.supportedRates().joinToString { "${it / 1000.0} kHz".replace(".0 ", " ") }}."
        }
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
                        caps.supportedRates().joinToString { "${it / 1000.0}".removeSuffix(".0") + " kHz" }.ifEmpty { "no rate opened" }
                    ).append('\n')
                    caps.rates.firstOrNull { it.stereo }?.let { summary.append("   stereo: ${it.stereoQuality.text}\n") }
                }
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

    private fun save() {
        val dev = selectedInput()
        val auto = device.selected == AudioDeviceManager.AUTO_BUILTIN_KEY
        val new = cfg.copy(
            inputDeviceType = if (auto) AppConfig.TYPE_BUILTIN_MIC else dev?.type ?: cfg.inputDeviceType,
            inputDeviceName = if (auto) "" else dev?.name ?: cfg.inputDeviceName,
            inputDeviceAddress = if (auto) "" else dev?.address ?: cfg.inputDeviceAddress,
            audioSource = source.selected ?: cfg.audioSource,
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
        val result = AppRuntime.updateConfig(new, rtspPassword.text.toString().ifEmpty { null }, httpPassword.text.toString().ifEmpty { null })
        if (result.errors.isNotEmpty()) {
            AlertDialog.Builder(this).setTitle("Settings not saved").setMessage(result.errors.joinToString("\n\n• ", prefix = "• ")).setPositiveButton("OK", null).show()
            return
        }
        rtspPassword.setText(""); httpPassword.setText("")
        cfg = AppRuntime.config.load()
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
