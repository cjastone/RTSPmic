package org.rtspmic.app

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.Process
import org.rtspmic.core.audio.ChannelMixer
import org.rtspmic.core.audio.PcmFrame
import org.rtspmic.core.util.Logger

/** Receives every captured, mixed 20 ms frame. Must never block. */
fun interface PcmSink {
    fun publish(frame: PcmFrame)
}

/** What the microphone is really doing, as verified after AudioRecord initialisation. */
data class EffectiveCapture(
    val requestedDevice: String,
    val routedDevice: String,
    val usingFallbackDevice: Boolean,
    val sampleRate: Int,
    val captureChannels: Int,
    val selectedChannels: String,
    val outputChannels: Int,
    val audioSource: String,
    val bufferMs: Int,
    val effects: List<EffectReport> = emptyList()
)

/**
 * Owns the AudioRecord and the capture thread. Capture is completely independent of network
 * clients: the thread only ever calls [StreamHub.publishPcm], which never blocks.
 */
class AudioCaptureManager(
    context: Context,
    private val devices: AudioDeviceManager,
    private val logger: Logger,
    private val listener: Listener
) {
    interface Listener {
        fun onCaptureFailed(reason: String)
        fun onSilenceChanged(silent: Boolean)
        /** The configured input appeared again while we are running on a fallback input. */
        fun onPreferredDeviceAvailable()
    }

    sealed class StartResult {
        data class Ok(val effective: EffectiveCapture) : StartResult()
        data class Failed(val reason: String) : StartResult()
    }

    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val main = Handler(Looper.getMainLooper())

    private var record: AudioRecord? = null
    private var thread: Thread? = null
    private var mixer: ChannelMixer? = null
    private var effects: AttachedEffects? = null
    private var config: AppConfig? = null
    private var routedId = -1
    @Volatile private var routedType = -1
    /** Ids of the audio devices connected when capture started, plus any added since. Written by start() and the main-thread callback. */
    private val knownDeviceIds: MutableSet<Int> = java.util.Collections.synchronizedSet(HashSet<Int>())

    @Volatile private var running = false
    @Volatile var effective: EffectiveCapture? = null
        private set

    // ---- statistics for status / health checks ----
    @Volatile var lastDataAtMillis = 0L; private set
    @Volatile var startedAtMillis = 0L; private set
    @Volatile var framesCaptured = 0L; private set
    @Volatile var suspectedOverruns = 0L; private set
    @Volatile var silent = false; private set
    @Volatile var usingFallback = false; private set
    @Volatile var lastPeak = 0; private set
    @Volatile var activeMicrophones: List<MicInfo> = emptyList(); private set

    val isRunning: Boolean get() = running && thread?.isAlive == true

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            val id = routedId
            for (d in removed) {
                knownDeviceIds.remove(d.id)
                logger.i(TAG, "Audio input removed: ${AudioDeviceManager.typeName(d.type)} ${d.productName}")
                if (running && d.isSource && d.id == id) fail("The selected input device was disconnected")
            }
        }

        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
            // Android calls this straight after registration with every device that is already connected. Those are not
            // plug-in events: reacting to them restarts capture, which registers again, which reports them again, forever.
            val fresh = added.filter { knownDeviceIds.add(it.id) }
            for (d in fresh) if (d.isSource && AudioDeviceManager.isListedInput(d)) logger.i(TAG, "Audio input added: ${AudioDeviceManager.typeName(d.type)} ${d.productName}")
            if (fresh.isEmpty()) return
            val cfg = config ?: return
            if (running && usingFallback && devices.resolve(cfg) != null) requestDeviceRestart("The selected input is available again")
            // Automatic input: an external mic that appears while the built-in one is in use should take over.
            if (running && cfg.isAutomaticInput && routedType == AppConfig.TYPE_BUILTIN_MIC && fresh.any { AudioDeviceManager.isExternalInput(it) }) {
                requestDeviceRestart("External microphone connected")
            }
        }
    }

    // Device changes may restart capture at most once per interval, whatever Android reports.
    private val restartLimiter = RestartLimiter(DEVICE_RESTART_MIN_INTERVAL_MS) { SystemClock.elapsedRealtime() }
    private var restartDeferred = false // main thread only

    private fun requestDeviceRestart(why: String) {
        val wait = restartLimiter.tryAcquire()
        if (wait == 0L) {
            logger.i(TAG, "$why; restarting capture so Android can route to it")
            listener.onPreferredDeviceAvailable()
            return
        }
        if (restartDeferred) return
        restartDeferred = true
        logger.w(TAG, "$why, but capture was already restarted for a device change less than ${DEVICE_RESTART_MIN_INTERVAL_MS / 1000} s ago; deferring by ${wait / 1000 + 1} s")
        main.postDelayed({
            restartDeferred = false
            if (running && deviceRestartStillWanted()) requestDeviceRestart(why)
        }, wait)
    }

    private fun deviceRestartStillWanted(): Boolean {
        val cfg = config ?: return false
        if (usingFallback && devices.resolve(cfg) != null) return true
        return cfg.isAutomaticInput && routedType == AppConfig.TYPE_BUILTIN_MIC &&
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).any { AudioDeviceManager.isExternalInput(it) }
    }

    @Synchronized
    fun start(cfg: AppConfig, sink: PcmSink): StartResult {
        stop()
        val requested = devices.resolve(cfg)
        // Automatic and system-default leave routing to Android; only a named device is pinned.
        val wantsSpecific = cfg.inputDeviceType != AppConfig.TYPE_DEFAULT && !cfg.isAutomaticInput
        var fallback = false
        var device: AudioDeviceInfo? = requested
        if (device == null && wantsSpecific) {
            if (cfg.inputDeviceType != AppConfig.TYPE_BUILTIN_MIC) {
                logger.w(TAG, "Selected input '${AudioDeviceManager.typeName(cfg.inputDeviceType)} ${cfg.inputDeviceName}' is not connected; using the built-in microphone instead")
                fallback = true
            }
            device = devices.builtinMic()
        }

        var channels = cfg.captureChannels
        var rec: AudioRecord? = null
        var failure: String? = null
        var attemptChannels = channels
        while (rec == null) {
            try {
                rec = RecorderFactory.create(cfg.audioSource.androidSource, cfg.sampleRate, attemptChannels, device, bufferMs = BUFFER_MS)
            } catch (e: SecurityException) {
                return StartResult.Failed("Microphone permission is missing")
            } catch (e: Exception) {
                failure = "${cfg.sampleRate} Hz ${if (attemptChannels == 1) "mono" else "stereo"} capture failed: ${e.message}"
                logger.w(TAG, failure)
                if (attemptChannels == 2 && fallback) { attemptChannels = 1; continue } // fallback input may be mono-only
                return StartResult.Failed(failure)
            }
        }
        channels = attemptChannels

        val fx = CaptureEffects.attach(rec, cfg, logger)
        try {
            rec.startRecording()
        } catch (e: Exception) {
            fx.release(); rec.release()
            return StartResult.Failed("startRecording failed: ${e.message}")
        }
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            fx.release(); rec.release()
            return StartResult.Failed("The microphone did not start recording (in use by another app or blocked by the system?)")
        }

        // Verify what we actually got rather than trusting the request.
        val actualRate = rec.sampleRate
        val actualCh = rec.channelCount
        if (actualRate != cfg.sampleRate || actualCh != channels) {
            rec.stop(); fx.release(); rec.release()
            return StartResult.Failed("Android opened ${actualRate} Hz / $actualCh ch instead of ${cfg.sampleRate} Hz / $channels ch")
        }
        fx.verify(rec, logger)
        val routed = rec.routedDevice
        routedId = routed?.id ?: -1
        routedType = routed?.type ?: -1
        val routedText = routed?.let { "${AudioDeviceManager.typeName(it.type)} ${it.productName}".trim() } ?: "system default"
        if (device != null && routed != null && routed.id != device.id) {
            logger.w(TAG, "Android routed the recording to '$routedText' although '${device.productName}' was requested")
        }

        val outCh = cfg.outputChannels // the output layout is fixed by the configuration, whatever the input does
        val m = ChannelMixer(channels, cfg.inputChannels, outCh, cfg.gainDb.toFloat())
        val bufMs = rec.bufferSizeInFrames * 1000 / actualRate
        val eff = EffectiveCapture(
            requestedDevice = AudioDeviceManager.describe(cfg),
            routedDevice = routedText,
            usingFallbackDevice = fallback,
            sampleRate = actualRate,
            captureChannels = channels,
            selectedChannels = if (channels == 1) "mono" else cfg.inputChannels.name.lowercase(),
            outputChannels = outCh,
            audioSource = cfg.audioSource.id,
            bufferMs = bufMs,
            effects = fx.reports
        )
        logger.i(
            TAG,
            "Capture initialised: ${eff.sampleRate} Hz, ${eff.captureChannels} ch captured -> ${eff.selectedChannels} -> ${eff.outputChannels} ch output, " +
                "source=${eff.audioSource}, buffer=${eff.bufferMs} ms, routed to ${eff.routedDevice}" + if (fallback) " (FALLBACK input)" else ""
        )
        logger.i(TAG, "Audio effects: " + fx.reports.joinToString("; ") { "${it.kind.label.lowercase()} ${if (it.available) "available" else "unavailable"}, ${it.result}" })
        activeMicrophones = emptyList()
        if (cfg.audioSource == AudioSourceMode.UNPROCESSED && fx.reports.any { it.requested == EffectMode.ON }) {
            logger.w(TAG, "Effects were forced on with the Unprocessed source; the platform may ignore them for this source")
        }

        record = rec
        effects = fx
        mixer = m
        config = cfg
        effective = eff
        usingFallback = fallback
        framesCaptured = 0; suspectedOverruns = 0; silent = false
        startedAtMillis = System.currentTimeMillis()
        lastDataAtMillis = startedAtMillis
        running = true
        knownDeviceIds.clear()
        for (d in audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)) knownDeviceIds.add(d.id)
        audioManager.registerAudioDeviceCallback(deviceCallback, main)
        thread = Thread({ readLoop(rec, m, sink, cfg.sampleRate / 50, channels, outCh) }, "audio-capture").also {
            it.priority = Thread.MAX_PRIORITY
            it.start()
        }
        return StartResult.Ok(eff)
    }

    fun setGainDb(db: Int) {
        mixer?.setGainDb(db.toFloat())
    }

    @Synchronized
    fun stop() {
        val t = thread
        val rec = record
        running = false
        runCatching { audioManager.unregisterAudioDeviceCallback(deviceCallback) }
        runCatching { rec?.stop() } // unblocks a pending read()
        if (t != null && t !== Thread.currentThread()) runCatching { t.join(1500) }
        runCatching { effects?.release() }
        runCatching { rec?.release() }
        thread = null
        record = null
        effects = null
        activeMicrophones = emptyList()
        mixer = null
        effective = null
        routedId = -1
        routedType = -1
    }

    private fun fail(reason: String) {
        if (!running) return
        running = false
        logger.e(TAG, "Capture failed: $reason")
        listener.onCaptureFailed(reason)
    }

    private fun readLoop(rec: AudioRecord, mixer: ChannelMixer, sink: PcmSink, frameSamples: Int, capCh: Int, outCh: Int) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        val inBuf = ShortArray(frameSamples * capCh)
        var pts = 0L
        var zeroReads = 0
        var silentFrames = 0
        var lastFrameDone = System.nanoTime()
        val overrunGapNanos = (effective?.bufferMs ?: 200) * 900_000L
        try {
            while (running) {
                var off = 0
                while (off < inBuf.size && running) {
                    val r = rec.read(inBuf, off, inBuf.size - off)
                    if (r < 0) {
                        if (running) fail("AudioRecord.read error ${readError(r)}")
                        return
                    }
                    if (r == 0) {
                        if (++zeroReads > 200) { fail("AudioRecord returned no data"); return }
                        Thread.sleep(5)
                        continue
                    }
                    zeroReads = 0
                    off += r
                }
                if (!running) break
                val now = System.nanoTime()
                if (now - lastFrameDone > overrunGapNanos) {
                    suspectedOverruns++
                    logger.w(TAG, "Capture thread was delayed ${(now - lastFrameDone) / 1_000_000} ms; audio may have been lost (buffer overrun)")
                }
                lastFrameDone = now

                var peak = 0
                for (v in inBuf) { val a = if (v < 0) -v.toInt() else v.toInt(); if (a > peak) peak = a }
                lastPeak = peak
                if (peak == 0) {
                    if (++silentFrames == SILENT_FRAMES_LIMIT) {
                        silent = true
                        logger.w(TAG, "Microphone delivers only digital silence for ${SILENT_FRAMES_LIMIT / 50} s (another app using the mic, or blocked by Android?)")
                        listener.onSilenceChanged(true)
                    }
                } else {
                    if (silent) { silent = false; logger.i(TAG, "Microphone signal returned"); listener.onSilenceChanged(false) }
                    silentFrames = 0
                }

                // The platform often reports no active microphone until audio is flowing, so look at the first frame and again after 1 s.
                if (Build.VERSION.SDK_INT >= 29 && activeMicrophones.isEmpty() && (framesCaptured == 0L || framesCaptured == 50L)) {
                    val mics = Microphones.active(rec)
                    if (mics.isNotEmpty() || framesCaptured == 50L) {
                        activeMicrophones = mics
                        logger.i(TAG, "Active microphones: ${Microphones.describe(mics)}")
                    }
                }

                val out = ShortArray(frameSamples * outCh)
                mixer.process(inBuf, frameSamples, out)
                sink.publish(PcmFrame(out, pts))
                pts += frameSamples
                framesCaptured++
                lastDataAtMillis = System.currentTimeMillis()
            }
        } catch (e: InterruptedException) {
            // stopping
        } catch (e: Throwable) {
            fail("capture thread crashed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun readError(code: Int) = when (code) {
        AudioRecord.ERROR_DEAD_OBJECT -> "ERROR_DEAD_OBJECT (audio server restarted or device lost)"
        AudioRecord.ERROR_INVALID_OPERATION -> "ERROR_INVALID_OPERATION"
        AudioRecord.ERROR_BAD_VALUE -> "ERROR_BAD_VALUE"
        else -> "ERROR ($code)"
    }

    companion object {
        private const val TAG = "Audio"
        private const val BUFFER_MS = 400
        private const val DEVICE_RESTART_MIN_INTERVAL_MS = 30_000L
        /** 10 s of all-zero samples. */
        private const val SILENT_FRAMES_LIMIT = 500
    }
}
