package org.rtspmic.app

import android.content.Context
import android.content.SharedPreferences
import android.media.MediaRecorder
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import org.rtspmic.core.audio.InputChannels
import org.rtspmic.core.audio.OutputFormat
import org.rtspmic.core.audio.StreamParams
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Android capture source. UNPROCESSED/VOICE_RECOGNITION usually bypass phone AGC and noise suppression. */
enum class AudioSourceMode(val id: String, val androidSource: Int, val label: String) {
    MIC("mic", MediaRecorder.AudioSource.MIC, "Standard microphone"),
    UNPROCESSED("unprocessed", 9 /* MediaRecorder.AudioSource.UNPROCESSED, API 24 */, "Unprocessed (raw, if the phone supports it)"),
    VOICE_RECOGNITION("voice_recognition", MediaRecorder.AudioSource.VOICE_RECOGNITION, "Voice recognition (usually little processing)");

    companion object {
        fun fromId(id: String?) = values().firstOrNull { it.id == id }
    }
}

/** What to do with one platform audio effect (noise suppression, AGC, echo cancellation) on the capture session. */
enum class EffectMode(val id: String, val label: String) {
    DEFAULT("default", "Device default"),
    ON("on", "Force on"),
    OFF("off", "Force off");

    companion object {
        fun fromId(id: String?) = values().firstOrNull { it.id == id }
    }
}

/** All user settings except passwords (see [CredentialStore]). */
data class AppConfig(
    /** AudioDeviceInfo.TYPE_* of the chosen input; -1 means "whatever Android picks". */
    val inputDeviceType: Int = TYPE_BUILTIN_MIC,
    val inputDeviceName: String = "",
    val inputDeviceAddress: String = "",
    val audioSource: AudioSourceMode = AudioSourceMode.MIC,
    val noiseSuppression: EffectMode = EffectMode.DEFAULT,
    val autoGainControl: EffectMode = EffectMode.DEFAULT,
    val echoCancellation: EffectMode = EffectMode.DEFAULT,
    val sampleRate: Int = 48000,
    val inputChannels: InputChannels = InputChannels.MONO,
    val outputChannels: Int = 1,
    val gainDb: Int = 0,
    val format: OutputFormat = OutputFormat.PCM,
    val opusBitrateKbps: Int = 64,
    val opusComplexity: Int = 5,
    /** Off by default: RTSP SDP states the real channel count. On: always "opus/48000/2" as RFC 7587 requires. */
    val opusRfcChannelCount: Boolean = false,
    val aacBitrateKbps: Int = 96,

    val rtspEnabled: Boolean = true,
    val rtspPort: Int = 8554,
    val rtspPath: String = "audio",
    val rtspAuthEnabled: Boolean = false,
    val rtspUser: String = "",
    val httpPort: Int = 8080,
    val httpAuthEnabled: Boolean = false,
    val httpUser: String = "",

    val autoStartOnLaunch: Boolean = false,
    val startAfterReboot: Boolean = false,
    val keepAwake: Boolean = true,
    val autoRecover: Boolean = true,
    val recoveryMaxFastAttempts: Int = 10,
    val recoverySlowRetry: Boolean = true
) {
    val captureChannels: Int get() = if (inputChannels == InputChannels.MONO) 1 else 2

    /**
     * The default choice: no specific device. Android routes the recording itself, which means an external
     * microphone (wired headset, USB) is used while one is connected and the built-in microphone otherwise.
     */
    val isAutomaticInput: Boolean get() = inputDeviceType == TYPE_BUILTIN_MIC && inputDeviceName.isBlank() && inputDeviceAddress.isBlank()

    fun streamParams() = StreamParams(sampleRate, outputChannels, format, opusBitrateKbps, opusComplexity, aacBitrateKbps, opusRfcChannelCount)

    companion object {
        const val TYPE_BUILTIN_MIC = 15
        const val TYPE_DEFAULT = -1
        val OFFERED_RATES = intArrayOf(8000, 12000, 16000, 22050, 24000, 32000, 44100, 48000)
    }
}

/** Describes which settings need which part of the pipeline restarted. */
data class ConfigDiff(val audio: Boolean, val encoders: Boolean, val rtsp: Boolean, val http: Boolean, val power: Boolean, val liveGain: Boolean) {
    val any: Boolean get() = audio || encoders || rtsp || http || power || liveGain

    fun describe(): List<String> = buildList {
        if (audio) add("Audio capture restarted")
        if (encoders && !audio) add("Audio encoders restarted (connected clients reconnect)")
        if (rtsp) add("RTSP server restarted")
        if (http) add("HTTP server restarted")
        if (power) add("Power settings updated")
        if (liveGain && !audio) add("Gain applied immediately")
    }

    companion object {
        fun between(a: AppConfig, b: AppConfig, authChanged: Set<String> = emptySet()): ConfigDiff {
            val audio = a.inputDeviceType != b.inputDeviceType || a.inputDeviceName != b.inputDeviceName ||
                a.inputDeviceAddress != b.inputDeviceAddress || a.audioSource != b.audioSource ||
                a.noiseSuppression != b.noiseSuppression || a.autoGainControl != b.autoGainControl || a.echoCancellation != b.echoCancellation ||
                a.sampleRate != b.sampleRate || a.inputChannels != b.inputChannels || a.outputChannels != b.outputChannels
            val encoders = a.format != b.format || a.opusBitrateKbps != b.opusBitrateKbps ||
                a.opusComplexity != b.opusComplexity || a.opusRfcChannelCount != b.opusRfcChannelCount || a.aacBitrateKbps != b.aacBitrateKbps
            val rtsp = a.rtspEnabled != b.rtspEnabled || a.rtspPort != b.rtspPort || a.rtspPath != b.rtspPath ||
                a.rtspAuthEnabled != b.rtspAuthEnabled || a.rtspUser != b.rtspUser || "rtsp" in authChanged || encoders || audio
            val http = a.httpPort != b.httpPort || a.httpAuthEnabled != b.httpAuthEnabled || a.httpUser != b.httpUser || "http" in authChanged
            val power = a.keepAwake != b.keepAwake
            return ConfigDiff(audio, encoders, rtsp, http, power, a.gainDb != b.gainDb)
        }
    }
}

object ConfigValidator {
    private val PATH = Regex("^[A-Za-z0-9._~-]+(/[A-Za-z0-9._~-]+)*$")
    private val USER = Regex("^[A-Za-z0-9._@-]{1,32}$")

    fun normalizePath(p: String) = p.trim().trim('/')

    /**
     * Returns human-readable problems; empty means valid.
     * [rtspPasswordAvailable]/[httpPasswordAvailable]: a password is stored or being supplied with this change.
     */
    fun validate(c: AppConfig, rtspPasswordAvailable: Boolean, httpPasswordAvailable: Boolean): List<String> {
        val e = ArrayList<String>()
        if (c.sampleRate !in AppConfig.OFFERED_RATES) e += "Sample rate ${c.sampleRate} Hz is not one of ${AppConfig.OFFERED_RATES.joinToString()}."
        else if (!StreamParams.formatSupportsRate(c.format, c.sampleRate))
            e += "${c.format.id.uppercase()} cannot be produced at ${c.sampleRate} Hz."
        when (c.inputChannels) {
            InputChannels.MONO, InputChannels.LEFT, InputChannels.RIGHT ->
                if (c.outputChannels != 1) e += "Output must be mono when the input is ${c.inputChannels.name.lowercase()}."
            InputChannels.BOTH -> if (c.outputChannels !in 1..2) e += "Output channels must be 1 or 2."
        }
        if (c.gainDb !in -20..30) e += "Gain must be between -20 and +30 dB."
        if (c.opusBitrateKbps !in 8..256) e += "Opus bitrate must be 8-256 kbit/s."
        if (c.opusComplexity !in 0..10) e += "Opus complexity must be 0-10."
        if (c.aacBitrateKbps !in 16..320) e += "AAC bitrate must be 16-320 kbit/s."
        if (c.rtspPort !in 1024..65535) e += "RTSP port must be 1024-65535 (Android apps cannot use lower ports)."
        if (c.httpPort !in 1024..65535) e += "HTTP port must be 1024-65535 (Android apps cannot use lower ports)."
        if (c.rtspPort == c.httpPort) e += "RTSP and HTTP ports must be different."
        val path = normalizePath(c.rtspPath)
        if (path.length > 64 || !PATH.matches(path) || path.split('/').any { seg -> seg.all { it == '.' } })
            e += "RTSP path may contain only letters, digits and . _ ~ - (and / between parts); '.' and '..' are not allowed as parts."
        if (path.endsWith("trackID=0")) e += "RTSP path is reserved."
        if (c.rtspAuthEnabled) {
            if (!USER.matches(c.rtspUser)) e += "RTSP user name must be 1-32 characters: letters, digits and . _ @ -."
            if (!rtspPasswordAvailable) e += "Enter an RTSP password before enabling RTSP authentication."
        }
        if (c.httpAuthEnabled) {
            if (!USER.matches(c.httpUser)) e += "HTTP user name must be 1-32 characters: letters, digits and . _ @ -."
            if (!httpPasswordAvailable) e += "Enter an HTTP password before enabling HTTP authentication."
        }
        if (c.recoveryMaxFastAttempts !in 1..50) e += "Fast recovery attempts must be 1-50."
        return e
    }

    fun validatePassword(pw: String): String? = when {
        pw.length < 6 -> "Password must be at least 6 characters."
        pw.length > 64 -> "Password must be at most 64 characters."
        pw.any { it.isISOControl() } -> "Password must not contain control characters."
        else -> null
    }
}

/** SharedPreferences-backed settings (private app storage; survives updates and reboots). */
class ConfigurationManager(context: Context) {
    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences("config", Context.MODE_PRIVATE)
    private val state: SharedPreferences = context.applicationContext.getSharedPreferences("state", Context.MODE_PRIVATE)
    val credentials = CredentialStore(context.applicationContext)

    @Synchronized
    fun load(): AppConfig {
        val d = AppConfig()
        return AppConfig(
            inputDeviceType = prefs.getInt("inputDeviceType", d.inputDeviceType),
            inputDeviceName = prefs.getString("inputDeviceName", d.inputDeviceName) ?: "",
            inputDeviceAddress = prefs.getString("inputDeviceAddress", d.inputDeviceAddress) ?: "",
            audioSource = AudioSourceMode.fromId(prefs.getString("audioSource", null)) ?: d.audioSource,
            noiseSuppression = EffectMode.fromId(prefs.getString("noiseSuppression", null)) ?: d.noiseSuppression,
            autoGainControl = EffectMode.fromId(prefs.getString("autoGainControl", null)) ?: d.autoGainControl,
            echoCancellation = EffectMode.fromId(prefs.getString("echoCancellation", null)) ?: d.echoCancellation,
            sampleRate = prefs.getInt("sampleRate", d.sampleRate),
            inputChannels = runCatching { InputChannels.valueOf(prefs.getString("inputChannels", d.inputChannels.name)!!) }.getOrDefault(d.inputChannels),
            outputChannels = prefs.getInt("outputChannels", d.outputChannels),
            gainDb = prefs.getInt("gainDb", d.gainDb),
            format = OutputFormat.fromId(prefs.getString("format", null)) ?: d.format,
            opusBitrateKbps = prefs.getInt("opusBitrateKbps", d.opusBitrateKbps),
            opusComplexity = prefs.getInt("opusComplexity", d.opusComplexity),
            opusRfcChannelCount = prefs.getBoolean("opusRfcChannelCount", d.opusRfcChannelCount),
            aacBitrateKbps = prefs.getInt("aacBitrateKbps", d.aacBitrateKbps),
            rtspEnabled = prefs.getBoolean("rtspEnabled", d.rtspEnabled),
            rtspPort = prefs.getInt("rtspPort", d.rtspPort),
            rtspPath = prefs.getString("rtspPath", d.rtspPath) ?: d.rtspPath,
            rtspAuthEnabled = prefs.getBoolean("rtspAuthEnabled", d.rtspAuthEnabled),
            rtspUser = prefs.getString("rtspUser", d.rtspUser) ?: "",
            httpPort = prefs.getInt("httpPort", d.httpPort),
            httpAuthEnabled = prefs.getBoolean("httpAuthEnabled", d.httpAuthEnabled),
            httpUser = prefs.getString("httpUser", d.httpUser) ?: "",
            autoStartOnLaunch = prefs.getBoolean("autoStartOnLaunch", d.autoStartOnLaunch),
            startAfterReboot = prefs.getBoolean("startAfterReboot", d.startAfterReboot),
            keepAwake = prefs.getBoolean("keepAwake", d.keepAwake),
            autoRecover = prefs.getBoolean("autoRecover", d.autoRecover),
            recoveryMaxFastAttempts = prefs.getInt("recoveryMaxFastAttempts", d.recoveryMaxFastAttempts),
            recoverySlowRetry = prefs.getBoolean("recoverySlowRetry", d.recoverySlowRetry)
        )
    }

    @Synchronized
    fun save(c: AppConfig) {
        prefs.edit()
            .putInt("schema", SCHEMA)
            .putInt("inputDeviceType", c.inputDeviceType)
            .putString("inputDeviceName", c.inputDeviceName)
            .putString("inputDeviceAddress", c.inputDeviceAddress)
            .putString("audioSource", c.audioSource.id)
            .putString("noiseSuppression", c.noiseSuppression.id)
            .putString("autoGainControl", c.autoGainControl.id)
            .putString("echoCancellation", c.echoCancellation.id)
            .putInt("sampleRate", c.sampleRate)
            .putString("inputChannels", c.inputChannels.name)
            .putInt("outputChannels", c.outputChannels)
            .putInt("gainDb", c.gainDb)
            .putString("format", c.format.id)
            .putInt("opusBitrateKbps", c.opusBitrateKbps)
            .putInt("opusComplexity", c.opusComplexity)
            .putBoolean("opusRfcChannelCount", c.opusRfcChannelCount)
            .putInt("aacBitrateKbps", c.aacBitrateKbps)
            .putBoolean("rtspEnabled", c.rtspEnabled)
            .putInt("rtspPort", c.rtspPort)
            .putString("rtspPath", ConfigValidator.normalizePath(c.rtspPath))
            .putBoolean("rtspAuthEnabled", c.rtspAuthEnabled)
            .putString("rtspUser", c.rtspUser)
            .putInt("httpPort", c.httpPort)
            .putBoolean("httpAuthEnabled", c.httpAuthEnabled)
            .putString("httpUser", c.httpUser)
            .putBoolean("autoStartOnLaunch", c.autoStartOnLaunch)
            .putBoolean("startAfterReboot", c.startAfterReboot)
            .putBoolean("keepAwake", c.keepAwake)
            .putBoolean("autoRecover", c.autoRecover)
            .putInt("recoveryMaxFastAttempts", c.recoveryMaxFastAttempts)
            .putBoolean("recoverySlowRetry", c.recoverySlowRetry)
            .apply()
    }

    /** Restores every setting (and removes stored passwords). */
    @Synchronized
    fun resetToDefaults() {
        prefs.edit().clear().apply()
        credentials.clearAll()
        save(AppConfig())
    }

    // ---- small bits of non-user state ----

    /** True while the user wants monitoring running (set by Start/Stop), used to resume after an app update. */
    var wantRunning: Boolean
        get() = state.getBoolean("wantRunning", false)
        set(v) { state.edit().putBoolean("wantRunning", v).apply() }

    var firstStartAcknowledged: Boolean
        get() = state.getBoolean("firstStartAck", false)
        set(v) { state.edit().putBoolean("firstStartAck", v).apply() }

    /** How many times each runtime permission has been requested (to detect permanent denial). */
    fun permissionAsked(name: String): Int = state.getInt("asked_$name", 0)
    fun markPermissionAsked(name: String) { state.edit().putInt("asked_$name", permissionAsked(name) + 1).apply() }

    companion object {
        const val SCHEMA = 1
    }
}

object ConfigJson {
    /** Public representation: never contains passwords, only whether one is set. */
    fun toJson(c: AppConfig, store: CredentialStore): JSONObject = JSONObject().apply {
        put("input", JSONObject().apply {
            put("deviceType", c.inputDeviceType)
            put("deviceName", c.inputDeviceName)
            put("deviceAddress", c.inputDeviceAddress)
            put("audioSource", c.audioSource.id)
            put("noiseSuppression", c.noiseSuppression.id)
            put("autoGainControl", c.autoGainControl.id)
            put("echoCancellation", c.echoCancellation.id)
            put("channels", c.inputChannels.name.lowercase())
        })
        put("audio", JSONObject().apply {
            put("sampleRate", c.sampleRate)
            put("outputChannels", c.outputChannels)
            put("gainDb", c.gainDb)
            put("format", c.format.id)
            put("opusBitrateKbps", c.opusBitrateKbps)
            put("opusComplexity", c.opusComplexity)
            put("opusRfcChannelCount", c.opusRfcChannelCount)
            put("aacBitrateKbps", c.aacBitrateKbps)
        })
        put("rtsp", JSONObject().apply {
            put("enabled", c.rtspEnabled); put("port", c.rtspPort); put("path", c.rtspPath)
            put("authEnabled", c.rtspAuthEnabled); put("user", c.rtspUser); put("passwordSet", store.hasPassword(CredentialStore.RTSP))
        })
        put("http", JSONObject().apply {
            put("port", c.httpPort)
            put("authEnabled", c.httpAuthEnabled); put("user", c.httpUser); put("passwordSet", store.hasPassword(CredentialStore.HTTP))
        })
        put("operation", JSONObject().apply {
            put("autoStartOnLaunch", c.autoStartOnLaunch)
            put("startAfterReboot", c.startAfterReboot)
            put("keepAwake", c.keepAwake)
            put("autoRecover", c.autoRecover)
            put("recoveryMaxFastAttempts", c.recoveryMaxFastAttempts)
            put("recoverySlowRetry", c.recoverySlowRetry)
        })
    }

    class Parsed(val config: AppConfig, val rtspPassword: String?, val httpPassword: String?, val errors: List<String>)

    /**
     * Applies a (possibly partial) JSON update on top of [base]. Unknown keys and wrong types are
     * reported, never silently ignored. Passwords are write-only: `rtsp.password` / `http.password`.
     */
    fun apply(base: AppConfig, json: JSONObject): Parsed {
        val errors = ArrayList<String>()
        var c = base
        var rtspPw: String? = null
        var httpPw: String? = null

        fun section(name: String, known: Set<String>, body: (JSONObject) -> Unit) {
            if (!json.has(name)) return
            val o = json.optJSONObject(name)
            if (o == null) { errors += "'$name' must be an object."; return }
            o.keys().forEach { if (it !in known) errors += "Unknown setting '$name.$it'." }
            body(o)
        }
        fun int(o: JSONObject, k: String, set: (Int) -> Unit) {
            if (!o.has(k)) return
            val v = o.opt(k)
            if (v is Number && v.toDouble() == v.toInt().toDouble()) set(v.toInt()) else errors += "'$k' must be an integer."
        }
        fun bool(o: JSONObject, k: String, set: (Boolean) -> Unit) {
            if (!o.has(k)) return
            val v = o.opt(k)
            if (v is Boolean) set(v) else errors += "'$k' must be true or false."
        }
        fun str(o: JSONObject, k: String, set: (String) -> Unit) {
            if (!o.has(k)) return
            val v = o.opt(k)
            if (v is String) set(v) else errors += "'$k' must be a string."
        }

        json.keys().forEach { if (it !in setOf("input", "audio", "rtsp", "http", "operation")) errors += "Unknown section '$it'." }

        section("input", setOf("deviceType", "deviceName", "deviceAddress", "audioSource", "noiseSuppression", "autoGainControl", "echoCancellation", "channels")) { o ->
            int(o, "deviceType") { c = c.copy(inputDeviceType = it) }
            str(o, "deviceName") { c = c.copy(inputDeviceName = it) }
            str(o, "deviceAddress") { c = c.copy(inputDeviceAddress = it) }
            str(o, "audioSource") { s -> AudioSourceMode.fromId(s)?.let { c = c.copy(audioSource = it) } ?: run { errors += "Unknown audioSource '$s'." } }
            fun effect(k: String, set: (EffectMode) -> Unit) =
                str(o, k) { s -> EffectMode.fromId(s)?.let(set) ?: run { errors += "$k must be default, on or off." } }
            effect("noiseSuppression") { c = c.copy(noiseSuppression = it) }
            effect("autoGainControl") { c = c.copy(autoGainControl = it) }
            effect("echoCancellation") { c = c.copy(echoCancellation = it) }
            str(o, "channels") { s ->
                runCatching { InputChannels.valueOf(s.uppercase()) }.onSuccess { c = c.copy(inputChannels = it) }
                    .onFailure { errors += "channels must be mono, left, right or both." }
            }
        }
        section("audio", setOf("sampleRate", "outputChannels", "gainDb", "format", "opusBitrateKbps", "opusComplexity", "opusRfcChannelCount", "aacBitrateKbps")) { o ->
            int(o, "sampleRate") { c = c.copy(sampleRate = it) }
            int(o, "outputChannels") { c = c.copy(outputChannels = it) }
            int(o, "gainDb") { c = c.copy(gainDb = it) }
            str(o, "format") { s -> OutputFormat.fromId(s)?.let { c = c.copy(format = it) } ?: run { errors += "format must be pcm, opus or aac." } }
            int(o, "opusBitrateKbps") { c = c.copy(opusBitrateKbps = it) }
            int(o, "opusComplexity") { c = c.copy(opusComplexity = it) }
            bool(o, "opusRfcChannelCount") { c = c.copy(opusRfcChannelCount = it) }
            int(o, "aacBitrateKbps") { c = c.copy(aacBitrateKbps = it) }
        }
        section("rtsp", setOf("enabled", "port", "path", "authEnabled", "user", "password", "passwordSet")) { o ->
            bool(o, "enabled") { c = c.copy(rtspEnabled = it) }
            int(o, "port") { c = c.copy(rtspPort = it) }
            str(o, "path") { c = c.copy(rtspPath = ConfigValidator.normalizePath(it)) }
            bool(o, "authEnabled") { c = c.copy(rtspAuthEnabled = it) }
            str(o, "user") { c = c.copy(rtspUser = it) }
            str(o, "password") { rtspPw = it }
        }
        section("http", setOf("port", "authEnabled", "user", "password", "passwordSet")) { o ->
            int(o, "port") { c = c.copy(httpPort = it) }
            bool(o, "authEnabled") { c = c.copy(httpAuthEnabled = it) }
            str(o, "user") { c = c.copy(httpUser = it) }
            str(o, "password") { httpPw = it }
        }
        section("operation", setOf("autoStartOnLaunch", "startAfterReboot", "keepAwake", "autoRecover", "recoveryMaxFastAttempts", "recoverySlowRetry")) { o ->
            bool(o, "autoStartOnLaunch") { c = c.copy(autoStartOnLaunch = it) }
            bool(o, "startAfterReboot") { c = c.copy(startAfterReboot = it) }
            bool(o, "keepAwake") { c = c.copy(keepAwake = it) }
            bool(o, "autoRecover") { c = c.copy(autoRecover = it) }
            int(o, "recoveryMaxFastAttempts") { c = c.copy(recoveryMaxFastAttempts = it) }
            bool(o, "recoverySlowRetry") { c = c.copy(recoverySlowRetry = it) }
        }
        return Parsed(c, rtspPw, httpPw, errors)
    }
}

/**
 * Stores the RTSP/HTTP passwords AES-256-GCM encrypted with a key that lives in the Android
 * Keystore (hardware-backed where available) and never leaves it. Ciphertext sits in private prefs.
 * If the key becomes unusable the password reads as absent and authentication fails closed.
 */
class CredentialStore(context: Context) {
    private val prefs = context.getSharedPreferences("secrets", Context.MODE_PRIVATE)

    fun hasPassword(which: String) = prefs.contains(which)

    @Synchronized
    fun setPassword(which: String, password: String?) {
        if (password == null) { prefs.edit().remove(which).apply(); return }
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val ct = cipher.doFinal(password.toByteArray(Charsets.UTF_8))
        val blob = cipher.iv + ct
        prefs.edit().putString(which, Base64.encodeToString(blob, Base64.NO_WRAP)).apply()
    }

    /** null if not set or not decryptable (e.g. Keystore key lost after a restore or lock-screen reset). */
    @Synchronized
    fun getPassword(which: String): String? {
        val s = prefs.getString(which, null) ?: return null
        return try {
            val blob = Base64.decode(s, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, blob, 0, 12))
            String(cipher.doFinal(blob, 12, blob.size - 12), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    fun clearAll() {
        prefs.edit().clear().apply()
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    companion object {
        const val RTSP = "rtsp_password"
        const val HTTP = "http_password"
        private const val ALIAS = "rtspmic_credentials_v1"
        private const val TRANSFORM = "AES/GCM/NoPadding"
    }
}
