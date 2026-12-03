package org.rtspmic.app

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import org.json.JSONArray
import org.json.JSONObject
import org.rtspmic.core.util.Logger
import kotlin.math.abs
import kotlin.math.sqrt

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
        val base = if (name.isBlank() || name == typeName) typeName else "$typeName: $name"
        // Phones often expose several built-in mics (bottom, back) under the same product name; the address says which.
        return if (isBuiltIn && address.isNotBlank()) "$base ($address)" else base
    }
}

enum class StereoQuality(val text: String) {
    TRUE_STEREO("two independent channels"),
    IDENTICAL("opens as stereo but both channels are identical (effectively mono)"),
    ONE_SILENT("opens as stereo but one channel is silent"),
    UNKNOWN("not analysed")
}

data class RateCapability(val rate: Int, val mono: Boolean, val stereo: Boolean, val stereoQuality: StereoQuality)

/** Result of actually opening the device; persisted so the settings screen can show it while streaming. */
data class DeviceCapabilities(val deviceKey: String, val probedAtMillis: Long, val rates: List<RateCapability>) {
    fun forRate(rate: Int) = rates.firstOrNull { it.rate == rate }
    fun supportedRates() = rates.filter { it.mono || it.stereo }.map { it.rate }
}

class AudioDeviceManager(context: Context, private val logger: Logger) {
    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val capsPrefs: SharedPreferences = context.applicationContext.getSharedPreferences("capabilities", Context.MODE_PRIVATE)

    fun listInputs(): List<InputDevice> =
        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter { it.isSource && it.type != TYPE_TELEPHONY && it.type != TYPE_REMOTE_SUBMIX }
            .map { toInput(it) }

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
        if (cfg.inputDeviceType == AppConfig.TYPE_DEFAULT) return null
        val candidates = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { it.isSource && it.type == cfg.inputDeviceType }
        if (candidates.isEmpty()) return null
        val exact = candidates.firstOrNull {
            it.productName?.toString().orEmpty() == cfg.inputDeviceName &&
                (android.os.Build.VERSION.SDK_INT < 28 || it.address.orEmpty() == cfg.inputDeviceAddress)
        }
        return exact ?: candidates.firstOrNull { it.productName?.toString().orEmpty() == cfg.inputDeviceName }
            ?: candidates.singleOrNull()
    }

    fun findById(id: Int): AudioDeviceInfo? = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.id == id }

    // ---- capability probing ----

    fun cachedCapabilities(deviceKey: String): DeviceCapabilities? {
        val s = capsPrefs.getString(deviceKey, null) ?: return null
        return runCatching {
            val o = JSONObject(s)
            val arr = o.getJSONArray("rates")
            DeviceCapabilities(deviceKey, o.getLong("at"), (0 until arr.length()).map {
                val r = arr.getJSONObject(it)
                RateCapability(r.getInt("rate"), r.getBoolean("mono"), r.getBoolean("stereo"),
                    runCatching { StereoQuality.valueOf(r.getString("q")) }.getOrDefault(StereoQuality.UNKNOWN))
            })
        }.getOrNull()
    }

    private fun store(c: DeviceCapabilities) {
        val arr = JSONArray()
        c.rates.forEach { arr.put(JSONObject().put("rate", it.rate).put("mono", it.mono).put("stereo", it.stereo).put("q", it.stereoQuality.name)) }
        capsPrefs.edit().putString(c.deviceKey, JSONObject().put("at", c.probedAtMillis).put("rates", arr).toString()).apply()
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

    private fun probeInternal(key: String, label: String, info: AudioDeviceInfo?, source: AudioSourceMode, rates: IntArray, progress: (String) -> Unit): DeviceCapabilities {
        val out = ArrayList<RateCapability>()
        for (rate in rates) {
            progress("Testing $label at $rate Hz")
            val mono = tryOpen(source, rate, 1, info, analyse = false)
            val stereo = tryOpen(source, rate, 2, info, analyse = true)
            out += RateCapability(rate, mono.opened, stereo.opened, stereo.quality)
            logger.i("Audio", "Probe $label @ $rate Hz: mono=${mono.opened} stereo=${stereo.opened} (${stereo.quality})")
        }
        return DeviceCapabilities(key, System.currentTimeMillis(), out).also { store(it) }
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
        const val AUTO_BUILTIN_LABEL = "Built-in mic (automatic)"

        private const val TYPE_TELEPHONY = 18
        private const val TYPE_REMOTE_SUBMIX = 25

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
