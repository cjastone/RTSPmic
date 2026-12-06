package org.rtspmic.app

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import org.rtspmic.core.util.Logger
import kotlin.math.abs
import kotlin.math.sqrt

/** AudioDeviceInfo types that come from the 3.5 mm jack: wired headset (3), wired headphones (4), analog line (5). */
private val ANALOG_JACK_TYPES = setOf(3, 4, 5)

data class InputDevice(
    val id: Int,
    val type: Int,
    val typeName: String,
    val name: String,
    val address: String,
    val reportedRates: List<Int>,
    val reportedChannelCounts: List<Int>
) {
    /** Stable across reboots (the numeric [id] is not). */
    val key: String get() = "$type|$name|$address"
    val isBuiltIn: Boolean get() = type == AppConfig.TYPE_BUILTIN_MIC
    val label: String get() {
        // Analog jack inputs report the phone's own model as their product name, which says nothing about the microphone.
        val base = if (name.isBlank() || name == typeName || type in ANALOG_JACK_TYPES) typeName else "$typeName: $name"
        // Phones often expose several built-in mics (bottom, back) under the same product name; the address says which.
        return if (isBuiltIn && address.isNotBlank()) "$base ($address)" else base
    }

    /** One plain sentence saying what kind of input this is. */
    val description: String get() = AudioDeviceManager.typeDescription(type)
}

enum class StereoQuality(val text: String) {
    TRUE_STEREO("two independent channels"),
    IDENTICAL("opens as stereo but both channels are identical (effectively mono)"),
    ONE_SILENT("opens as stereo but one channel is silent"),
    UNKNOWN("not analysed")
}

data class RateCapability(val rate: Int, val mono: Boolean, val stereo: Boolean, val stereoQuality: StereoQuality)

/** Result of actually opening the device with one capture [source]; persisted so the settings screen can show it while streaming. */
data class DeviceCapabilities(val deviceKey: String, val source: AudioSourceMode, val probedAtMillis: Long, val rates: List<RateCapability>) {
    fun forRate(rate: Int) = rates.firstOrNull { it.rate == rate }
    fun supportedRates() = rates.filter { it.mono || it.stereo }.map { it.rate }
}

class AudioDeviceManager(context: Context, private val logger: Logger) {
    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val capsPrefs: SharedPreferences = context.applicationContext.getSharedPreferences("capabilities", Context.MODE_PRIVATE)

    fun listInputs(): List<InputDevice> =
        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter { it.isSource && it.type !in NON_MICROPHONE_TYPES }
            .map { toInput(it) }

    /** Physical microphones the phone reports (API 28+; empty on older Android). */
    fun microphones(): List<MicInfo> = Microphones.all(audioManager)

    private fun toInput(d: AudioDeviceInfo) = InputDevice(
        id = d.id, type = d.type, typeName = typeName(d.type),
        name = d.productName?.toString().orEmpty(),
        address = if (android.os.Build.VERSION.SDK_INT >= 28) d.address.orEmpty() else "",
        reportedRates = d.sampleRates.toList(),
        reportedChannelCounts = d.channelCounts.toList()
    )

    /**
     * The device matching the configuration, or null when it is not currently connected.
     * With [AppConfig.TYPE_DEFAULT] the result is also null (let Android choose).
     */
    fun resolve(cfg: AppConfig): AudioDeviceInfo? {
        // Automatic: do not pin anything, so Android prefers a connected external mic (wired headset, USB) over the built-in one.
        if (cfg.inputDeviceType == AppConfig.TYPE_DEFAULT || cfg.isAutomaticInput) return null
        val candidates = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { it.isSource && it.type == cfg.inputDeviceType }
        if (candidates.isEmpty()) return null
        val exact = candidates.firstOrNull {
            it.productName?.toString().orEmpty() == cfg.inputDeviceName &&
                (android.os.Build.VERSION.SDK_INT < 28 || it.address.orEmpty() == cfg.inputDeviceAddress)
        }
        return exact ?: candidates.firstOrNull { it.productName?.toString().orEmpty() == cfg.inputDeviceName }
            ?: candidates.singleOrNull()
    }

    /** The built-in microphone when the phone has exactly one; null otherwise (Android then picks, which is the built-in one with nothing else connected). */
    fun builtinMic(): AudioDeviceInfo? =
        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { it.isSource && it.type == AppConfig.TYPE_BUILTIN_MIC }.singleOrNull()

    // ---- connection changes ----

    private val watchers = HashMap<Any, AudioDeviceCallback>()

    /** Calls [onChange] on the main thread whenever an audio device is plugged in or removed. Pair with [unwatch]. */
    fun watch(owner: Any, onChange: () -> Unit) {
        unwatch(owner)
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = onChange()
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = onChange()
        }
        watchers[owner] = cb
        audioManager.registerAudioDeviceCallback(cb, Handler(Looper.getMainLooper()))
    }

    fun unwatch(owner: Any) {
        watchers.remove(owner)?.let { runCatching { audioManager.unregisterAudioDeviceCallback(it) } }
    }

    fun findById(id: Int): AudioDeviceInfo? = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.id == id }

    // ---- capability probing ----

    /** Probe results depend on the capture source (processing paths differ), so they are stored per device and source. */
    private fun cacheKey(deviceKey: String, source: AudioSourceMode) = "$deviceKey#${source.id}"

    fun cachedCapabilities(deviceKey: String, source: AudioSourceMode): DeviceCapabilities? {
        val s = capsPrefs.getString(cacheKey(deviceKey, source), null) ?: return null
        return runCatching {
            val o = JSONObject(s)
            val arr = o.getJSONArray("rates")
            DeviceCapabilities(deviceKey, source, o.getLong("at"), (0 until arr.length()).map {
                val r = arr.getJSONObject(it)
                RateCapability(r.getInt("rate"), r.getBoolean("mono"), r.getBoolean("stereo"),
                    runCatching { StereoQuality.valueOf(r.getString("q")) }.getOrDefault(StereoQuality.UNKNOWN))
            })
        }.getOrNull()
    }

    private fun store(c: DeviceCapabilities) {
        val arr = JSONArray()
        c.rates.forEach { arr.put(JSONObject().put("rate", it.rate).put("mono", it.mono).put("stereo", it.stereo).put("q", it.stereoQuality.name)) }
        capsPrefs.edit().putString(cacheKey(c.deviceKey, c.source), JSONObject().put("at", c.probedAtMillis).put("rates", arr).toString()).apply()
    }

    /**
     * Opens the device for each candidate rate in mono and stereo and records what really works.
     * Needs RECORD_AUDIO and must not run while capture is active (many devices allow only one
     * recorder at a time). Takes a few seconds. [source] is the Android audio source to test with.
     */
    fun probe(device: InputDevice, source: AudioSourceMode, rates: IntArray = AppConfig.OFFERED_RATES, progress: (String) -> Unit = {}): DeviceCapabilities =
        probeInternal(device.key, device.label, findById(device.id), source, rates, progress)

    /**
     * Probes the automatic built-in microphone (no preferred device, Android routes it). Used when Android
     * lists no concrete input devices at all, which some older devices (e.g. Android 8) do.
     */
    fun probeAutomatic(source: AudioSourceMode, rates: IntArray = AppConfig.OFFERED_RATES, progress: (String) -> Unit = {}): DeviceCapabilities =
        probeInternal(AUTO_BUILTIN_KEY, AUTO_BUILTIN_LABEL, null, source, rates, progress)

    // ---- UNPROCESSED source ----

    /** Raw value of the platform's SUPPORT_AUDIO_SOURCE_UNPROCESSED property; null when the phone does not define it. */
    fun unprocessedProperty(): String? = audioManager.getProperty(UNPROCESSED_PROPERTY)

    /** The phone itself states that UNPROCESSED is a real raw source. */
    fun unprocessedDeclared(): Boolean = unprocessedProperty() == "true"

    /** Whether the source opened the last time it was tested; null if never tested. Says nothing about the audio being raw. */
    fun unprocessedOpens(): Boolean? = if (capsPrefs.contains(UNPROCESSED_OPENS_KEY)) capsPrefs.getBoolean(UNPROCESSED_OPENS_KEY, false) else null

    /** Offered when the phone declares support, or when a test showed that it opens anyway. */
    fun unprocessedUsable(): Boolean = unprocessedDeclared() || unprocessedOpens() == true

    /**
     * Test-opens the UNPROCESSED source on the default input and remembers the outcome. Needs RECORD_AUDIO and
     * no active capture. A successful open does not prove the audio is unprocessed: some phones silently apply their normal processing.
     */
    fun probeUnprocessedOpens(progress: (String) -> Unit = {}): Boolean {
        progress("Testing the Unprocessed source")
        val opens = intArrayOf(48000, 44100, 16000).any { tryOpen(AudioSourceMode.UNPROCESSED, it, 1, null, analyse = false).opened }
        capsPrefs.edit().putBoolean(UNPROCESSED_OPENS_KEY, opens).apply()
        logger.i("Audio", "Unprocessed source: property ${unprocessedProperty()?.let { "= \"$it\"" } ?: "not set"}, test open ${if (opens) "succeeded" else "failed"}")
        return opens
    }

    private fun probeInternal(key: String, label: String, info: AudioDeviceInfo?, source: AudioSourceMode, rates: IntArray, progress: (String) -> Unit): DeviceCapabilities {
        val out = ArrayList<RateCapability>()
        for (rate in rates) {
            progress("Testing $label at $rate Hz")
            val mono = tryOpen(source, rate, 1, info, analyse = false)
            val stereo = tryOpen(source, rate, 2, info, analyse = true)
            out += RateCapability(rate, mono.opened, stereo.opened, stereo.quality)
            logger.i("Audio", "Probe $label @ $rate Hz: mono=${mono.opened} stereo=${stereo.opened} (${stereo.quality})")
        }
        return DeviceCapabilities(key, source, System.currentTimeMillis(), out).also { store(it) }
    }

    private class OpenResult(val opened: Boolean, val quality: StereoQuality)

    private fun tryOpen(source: AudioSourceMode, rate: Int, channels: Int, device: AudioDeviceInfo?, analyse: Boolean): OpenResult {
        var rec: AudioRecord? = null
        try {
            rec = RecorderFactory.create(source.androidSource, rate, channels, device, bufferMs = 200)
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) return OpenResult(false, StereoQuality.UNKNOWN)
            val n = rate * channels / 4 // 250 ms
            val buf = ShortArray(n)
            var got = 0
            val deadline = System.currentTimeMillis() + 1500
            while (got < n && System.currentTimeMillis() < deadline) {
                val r = rec.read(buf, got, n - got)
                if (r < 0) return OpenResult(false, StereoQuality.UNKNOWN)
                got += r
            }
            if (got < n / 2) return OpenResult(false, StereoQuality.UNKNOWN)
            val q = if (analyse && channels == 2) classifyStereo(buf, got / 2) else StereoQuality.UNKNOWN
            return OpenResult(true, q)
        } catch (e: Exception) {
            return OpenResult(false, StereoQuality.UNKNOWN)
        } finally {
            runCatching { rec?.stop() }
            runCatching { rec?.release() }
        }
    }

    private fun classifyStereo(buf: ShortArray, frames: Int): StereoQuality {
        if (frames < 100) return StereoQuality.UNKNOWN
        var sl = 0.0; var sr = 0.0; var diff = 0.0
        for (i in 0 until frames) {
            val l = buf[2 * i].toDouble(); val r = buf[2 * i + 1].toDouble()
            sl += l * l; sr += r * r; diff += abs(l - r)
        }
        val rmsL = sqrt(sl / frames); val rmsR = sqrt(sr / frames)
        val meanDiff = diff / frames
        return when {
            rmsL < 1.0 && rmsR < 1.0 -> StereoQuality.UNKNOWN // quiet room: cannot tell
            rmsL < 1.0 || rmsR < 1.0 -> StereoQuality.ONE_SILENT
            meanDiff < 0.5 -> StereoQuality.IDENTICAL
            else -> StereoQuality.TRUE_STEREO
        }
    }

    companion object {
        /** Stored choice for "built-in mic, let Android pick which one": no name, no address. This is the default configuration. */
        const val AUTO_BUILTIN_KEY = "${AppConfig.TYPE_BUILTIN_MIC}||"
        const val AUTO_BUILTIN_LABEL = "Automatic"

        /**
         * Inputs that are deliberately ignored everywhere: not offered in the input menu, never selected and never treated as a microphone being
         * plugged in. Tuners, the telephony uplink, the remote submix and the echo reference are not microphones; some phones (for example the
         * Nokia 2.3) always list an FM tuner input.
         */
        fun isExternalInput(d: AudioDeviceInfo) = d.isSource && d.type != AppConfig.TYPE_BUILTIN_MIC && d.type !in NON_MICROPHONE_TYPES

        /** False for the inputs that are deliberately ignored (see [NON_MICROPHONE_TYPES]). */
        fun isListedInput(d: AudioDeviceInfo) = d.type !in NON_MICROPHONE_TYPES

        private val NON_MICROPHONE_TYPES = setOf(TYPE_FM_TUNER, TYPE_TV_TUNER, TYPE_TELEPHONY, TYPE_REMOTE_SUBMIX, TYPE_ECHO_REFERENCE)

        /** How the configured input choice is described to the user. */
        fun describe(cfg: AppConfig): String = when {
            cfg.inputDeviceType == AppConfig.TYPE_DEFAULT -> "system default"
            cfg.isAutomaticInput -> "automatic"
            else -> "${typeName(cfg.inputDeviceType)} ${cfg.inputDeviceName}".trim()
        }

        const val AUTO_BUILTIN_DESCRIPTION = "Android selected input: an external microphone if one is connected, otherwise the phone's built-in microphone."
        const val SYSTEM_DEFAULT_DESCRIPTION = "Whatever input Android currently routes to. The app does not choose it."

        /** What an input of this Android type is, in one plain sentence (shown under the input menu). */
        fun typeDescription(type: Int): String = when (type) {
            AppConfig.TYPE_DEFAULT -> SYSTEM_DEFAULT_DESCRIPTION
            15 -> "The phone's own microphone. If available, the specific input (back, bottom, etc) is also shown."
            3 -> "A headset with a microphone on the 3.5 mm or USB-C jack."
            4 -> "Headphones on the jack. Most have no microphone, so this input may be silent."
            5 -> "An analog line-level input."
            6 -> "A digital line input, such as S/PDIF."
            7 -> "A Bluetooth headset used as a call-quality microphone."
            8 -> "A Bluetooth stereo music link. Normally output only, so it rarely works as a microphone."
            26 -> "A Bluetooth Low Energy (LE Audio) headset microphone."
            9 -> "An audio input on the HDMI connection."
            10 -> "An audio input on the HDMI return-channel connection."
            11 -> "A USB audio device, such as a USB microphone or interface."
            22 -> "A headset with a microphone, connected by USB."
            12 -> "An accessory connected in USB accessory mode."
            13 -> "A microphone in a docking station."
            14 -> "A built-in FM radio audio input."
            21 -> "A vehicle or system audio bus input."
            else -> "An audio input that Android reports but the app does not recognise."
        }

        private const val UNPROCESSED_PROPERTY = "android.media.property.SUPPORT_AUDIO_SOURCE_UNPROCESSED"
        private const val UNPROCESSED_OPENS_KEY = "unprocessed_opens"
        private const val TYPE_FM_TUNER = 16
        private const val TYPE_TV_TUNER = 17
        private const val TYPE_TELEPHONY = 18
        private const val TYPE_REMOTE_SUBMIX = 25
        private const val TYPE_ECHO_REFERENCE = 28

        fun typeName(type: Int): String = when (type) {
            15 -> "Built-in mic"
            3 -> "Wired headset"
            4 -> "Wired headphones"
            7 -> "Bluetooth SCO headset"
            8 -> "Bluetooth A2DP"
            9 -> "HDMI"
            11 -> "USB device"
            12 -> "USB accessory"
            22 -> "USB headset"
            5 -> "Line (analog)"
            6 -> "Line (digital)"
            10 -> "HDMI ARC"
            13 -> "Dock"
            14 -> "FM"
            16 -> "FM tuner"
            17 -> "TV tuner"
            21 -> "Bus"
            26 -> "BLE headset"
            else -> "Input (type $type)"
        }
    }
}

/** Single place that builds AudioRecord objects so capture and probing behave identically. */
object RecorderFactory {
    fun create(source: Int, rate: Int, channels: Int, device: AudioDeviceInfo?, bufferMs: Int): AudioRecord {
        val mask = if (channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
        val min = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) throw UnsupportedOperationException("$rate Hz / $channels ch not supported (getMinBufferSize=$min)")
        val wanted = rate * channels * 2 * bufferMs / 1000
        val bytes = maxOf(min * 2, wanted)
        val rec = try {
            AudioRecord.Builder()
                .setAudioSource(source)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(mask)
                        .build()
                )
                .setBufferSizeInBytes(bytes)
                .build()
        } catch (e: SecurityException) {
            throw SecurityException("Microphone permission is missing", e)
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            throw IllegalStateException("AudioRecord failed to initialise")
        }
        if (device != null && !rec.setPreferredDevice(device)) {
            // Not fatal: Android may still route to it; the caller verifies getRoutedDevice().
        }
        return rec
    }
}
