package org.rtspmic.app

import android.app.Application
import org.rtspmic.core.audio.InputChannels
import org.rtspmic.core.util.Logger

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        AppRuntime.init(this)
        AppRuntime.log.i("App", "Application started (build ${BuildConfig.BUILD_HASH}, Android API ${android.os.Build.VERSION.SDK_INT}, ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL})")
        AppRuntime.log.i("App", "Platform audio effects: ${CaptureEffects.describeAvailability()}")
        AppRuntime.log.i(
            "App",
            "Unprocessed source: SUPPORT_AUDIO_SOURCE_UNPROCESSED ${AppRuntime.devices.unprocessedProperty()?.let { "= \"$it\"" } ?: "is not set"}" +
                when (AppRuntime.devices.unprocessedOpens()) { null -> " (not test-opened yet)"; true -> ", test open succeeded"; false -> ", test open failed" }
        )
        AppRuntime.log.i("App", "Microphones reported by the phone: ${if (android.os.Build.VERSION.SDK_INT < 28) "not available before Android 9" else Microphones.describe(AppRuntime.devices.microphones())}")
        AppRuntime.log.i("App", "Microphone permission: ${if (PermissionManager(this, AppRuntime.config).isMicrophoneGranted()) "granted" else "not granted"}")
    }
}

data class UpdateResult(val errors: List<String>, val notes: List<String>)

/** Process-wide singletons. The Engine exists only while the service is running. */
object AppRuntime {
    lateinit var app: Application
        private set
    lateinit var config: ConfigurationManager
        private set
    lateinit var log: LoggingManager
        private set
    lateinit var devices: AudioDeviceManager
        private set
    lateinit var uiPrefs: UiPrefsStore
        private set
    lateinit var deviceStats: DeviceStats
        private set

    @Volatile
    var engine: Engine? = null

    fun init(application: Application) {
        app = application
        log = LoggingManager(application)
        config = ConfigurationManager(application)
        devices = AudioDeviceManager(application, log)
        uiPrefs = UiPrefsStore(application)
        deviceStats = DeviceStats(application)
    }

    fun unprocessedSourceSupported(): Boolean = devices.unprocessedUsable()

    /**
     * The single entry point for changing settings (used by the settings screen and the HTTP API).
     * Validates everything first; nothing is saved unless the whole change is valid. Changes that need a
     * restart of a component are applied by the running Engine without touching healthy components.
     */
    @Synchronized
    fun updateConfig(new: AppConfig, rtspPassword: String?, httpPassword: String?): UpdateResult {
        val store = config.credentials
        val normalized = new.copy(rtspPath = ConfigValidator.normalizePath(new.rtspPath))
        val errors = ArrayList<String>()
        rtspPassword?.let { ConfigValidator.validatePassword(it)?.let { m -> errors += "RTSP: $m" } }
        httpPassword?.let { ConfigValidator.validatePassword(it)?.let { m -> errors += "HTTP: $m" } }
        errors += ConfigValidator.validate(
            normalized,
            rtspPasswordAvailable = rtspPassword != null || store.hasPassword(CredentialStore.RTSP),
            httpPasswordAvailable = httpPassword != null || store.hasPassword(CredentialStore.HTTP)
        )
        errors += capabilityErrors(normalized)
        if (errors.isNotEmpty()) return UpdateResult(errors, emptyList())

        val old = config.load()
        val authChanged = HashSet<String>()
        if (rtspPassword != null) { store.setPassword(CredentialStore.RTSP, rtspPassword); authChanged += "rtsp" }
        if (httpPassword != null) { store.setPassword(CredentialStore.HTTP, httpPassword); authChanged += "http" }
        config.save(normalized)
        val diff = ConfigDiff.between(old, normalized, authChanged)
        val running = engine
        running?.applyConfig(normalized, authChanged)
        log.i("Config", "Settings saved" + if (diff.any) " (changed: ${diff.describe().joinToString(", ").ifEmpty { "no restart needed" }})" else " (no changes)")
        val notes = when {
            !diff.any -> listOf("No changes.")
            running == null -> listOf("Saved. The settings take effect when monitoring starts.")
            else -> diff.describe().ifEmpty { listOf("Applied.") }
        }
        return UpdateResult(emptyList(), notes)
    }

    fun resetToDefaults() {
        config.resetToDefaults()
        uiPrefs.clear()
        engine?.applyConfig(config.load(), setOf("rtsp", "http"))
        log.i("Config", "Settings restored to defaults")
    }

    /** Rejects combinations the device is *known* (from a real probe) not to support. Unknown = allowed; capture will verify. */
    private fun capabilityErrors(c: AppConfig): List<String> {
        val dev = devices.resolve(c)?.let { d -> devices.listInputs().firstOrNull { it.id == d.id } } ?: return emptyList()
        val caps = devices.cachedCapabilities(dev.key, c.audioSource) ?: return emptyList()
        val r = caps.forRate(c.sampleRate) ?: return emptyList()
        val errors = ArrayList<String>()
        val needStereo = c.inputChannels != InputChannels.MONO
        if (needStereo && !r.stereo) errors += "${dev.label} did not open in stereo at ${c.sampleRate} Hz when tested, so left/right/both cannot be used."
        if (!needStereo && !r.mono && !r.stereo) errors += "${dev.label} did not open at ${c.sampleRate} Hz when tested."
        if (!needStereo && !r.mono && r.stereo) errors += "${dev.label} only opens in stereo at ${c.sampleRate} Hz; choose Left, Right or Both."
        return errors
    }
}
