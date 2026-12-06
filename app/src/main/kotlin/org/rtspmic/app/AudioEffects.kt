package org.rtspmic.app

import android.media.AudioRecord
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import org.rtspmic.core.util.Logger
import java.util.UUID

/** The platform pre-processing effects that can be attached to a capture session. */
enum class EffectKind(val label: String, val type: UUID) {
    NOISE_SUPPRESSION("Noise suppression", AudioEffect.EFFECT_TYPE_NS),
    AUTO_GAIN("Automatic gain control", AudioEffect.EFFECT_TYPE_AGC),
    ECHO_CANCELLATION("Echo cancellation", AudioEffect.EFFECT_TYPE_AEC);

    /** True when the platform has an implementation. This says nothing about whether it is currently active. */
    fun isAvailable(): Boolean = runCatching {
        when (this) {
            NOISE_SUPPRESSION -> NoiseSuppressor.isAvailable()
            AUTO_GAIN -> AutomaticGainControl.isAvailable()
            ECHO_CANCELLATION -> AcousticEchoCanceler.isAvailable()
        }
    }.getOrDefault(false)

    fun create(session: Int): AudioEffect? = when (this) {
        NOISE_SUPPRESSION -> NoiseSuppressor.create(session)
        AUTO_GAIN -> AutomaticGainControl.create(session)
        ECHO_CANCELLATION -> AcousticEchoCanceler.create(session)
    }

    fun modeIn(c: AppConfig): EffectMode = when (this) {
        NOISE_SUPPRESSION -> c.noiseSuppression
        AUTO_GAIN -> c.autoGainControl
        ECHO_CANCELLATION -> c.echoCancellation
    }
}

/** Whether a forced effect setting could be checked against what Android reports. */
enum class Confirmation(val id: String) {
    /** Nothing was forced (device default), or the effect does not exist on this phone. */
    NOT_REQUESTED("not_requested"),
    /** Android's own recording status agrees with the request. */
    CONFIRMED("confirmed"),
    /** Android gave no usable status for this setting, so it cannot be known whether it took effect. */
    UNCONFIRMED("unconfirmed"),
    /** Android reports the opposite of what was requested. */
    CONTRADICTED("contradicted"),
    /** The effect could not be created, controlled or changed. */
    FAILED("failed")
}

/**
 * What happened to one effect when capture started. [active] is the state Android reports for the recording
 * (null = could not be read) and [source] says where that came from. [confirmation] says whether a forced
 * setting is backed by feedback. All of it is evidence, not proof: vendor processing in the audio hardware
 * layer can be invisible to the app.
 */
data class EffectReport(
    val kind: EffectKind,
    val available: Boolean,
    val requested: EffectMode,
    val result: String,
    val active: Boolean? = null,
    val confirmation: Confirmation = Confirmation.NOT_REQUESTED,
    val source: String? = null,
    /** True when a force request was applied to the effect (before any checking). */
    val applied: Boolean = false
)

/** Effects held for the lifetime of one AudioRecord; they must be released before the recorder is. */
class AttachedEffects(private val held: Map<EffectKind, AudioEffect>, reports: List<EffectReport>) {
    var reports: List<EffectReport> = reports
        private set

    fun release() {
        held.values.forEach { runCatching { it.release() } }
    }

    /**
     * Checks every available effect against what Android reports. Call after recording has started. The
     * recording status (Android 10+) is the primary source; the effect object's own state is only a weak fallback
     * because it mostly echoes what was just set, so a forced setting backed only by it stays unconfirmed.
     */
    fun verify(rec: AudioRecord, logger: Logger) {
        val expected = reports.filter { it.available && it.applied }.associate { it.kind to (it.requested == EffectMode.ON) }
        val system = CaptureEffects.systemActiveTypes(rec, expected)
        reports = reports.map { r ->
            if (!r.available) return@map r
            val sys = system?.contains(r.kind.type)
            val engine = readState(r.kind, held[r.kind], rec)
            val observed = sys ?: engine
            val source = when { sys != null -> SOURCE_SYSTEM; engine != null -> SOURCE_ENGINE; else -> null }
            val state = observed?.let { if (it) "on" else "off" }
            val out = when {
                r.requested == EffectMode.DEFAULT -> r.copy(
                    result = if (state == null) "left at device default; current state could not be read"
                    else "left at device default; currently $state ($source)"
                )
                !r.applied -> r.copy(confirmation = Confirmation.FAILED)
                else -> {
                    val want = r.requested == EffectMode.ON
                    val wantText = if (want) "on" else "off"
                    when {
                        sys != null && sys == want -> r.copy(result = "forced $wantText, confirmed by $SOURCE_SYSTEM", confirmation = Confirmation.CONFIRMED)
                        sys != null -> r.copy(result = "requested $wantText but $SOURCE_SYSTEM shows it $state", confirmation = Confirmation.CONTRADICTED)
                        engine != null && engine != want -> r.copy(result = "requested $wantText but the $SOURCE_ENGINE reports it $state", confirmation = Confirmation.CONTRADICTED)
                        engine == want -> r.copy(result = "forced $wantText, unconfirmed: the effect accepted the change but Android gives no recording status to check it against", confirmation = Confirmation.UNCONFIRMED)
                        else -> r.copy(result = "forced $wantText, unconfirmed: Android gave no feedback on whether it took effect", confirmation = Confirmation.UNCONFIRMED)
                    }
                }
            }.copy(active = observed, source = source)
            if (out.confirmation == Confirmation.UNCONFIRMED || out.confirmation == Confirmation.CONTRADICTED) logger.w("Audio", "${r.kind.label}: ${out.result}")
            out
        }
    }

    private fun readState(kind: EffectKind, existing: AudioEffect?, rec: AudioRecord): Boolean? = try {
        if (existing != null) {
            existing.enabled
        } else {
            val fx = kind.create(rec.audioSessionId)
            if (fx == null) null else try { fx.enabled } finally { fx.release() }
        }
    } catch (e: Exception) {
        null
    }

    private companion object {
        const val SOURCE_SYSTEM = "Android's recording status"
        const val SOURCE_ENGINE = "effect engine"
    }
}

object CaptureEffects {
    /** Android 10 added the recording status that lists the effects in use. */
    fun statusCheckSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    fun availability(): Map<EffectKind, Boolean> = EffectKind.values().associateWith { it.isAvailable() }

    fun describeAvailability(): String =
        availability().entries.joinToString(", ") { "${it.key.label.lowercase()}: ${if (it.value) "available" else "not available"}" }

    /** Plain-language advice that covers only what this phone and Android version can do. */
    fun advice(): String {
        val offered = EffectKind.values().filter { it.isAvailable() }
        val offers = if (offered.isEmpty()) "This phone provides no adjustable noise suppression, automatic gain control or echo cancellation, so those settings are not shown."
        else "This phone lets you adjust: ${offered.joinToString(", ") { it.label.lowercase() }}."
        val check = if (statusCheckSupported()) " Android reports which effects are active, so a forced setting is shown as confirmed, contradicted or unconfirmed." else ""
        return offers + check
    }

    /**
     * Every available effect that is set to something other than the device default, alphabetically, each as
     * "Noise suppression (forced off)" or "Automatic gain control (forced on)". Whether the setting took effect is
     * [concerns]'s job, so a forced setting is listed even when it is unconfirmed. Empty when everything is at default.
     */
    fun forced(reports: List<EffectReport>): List<String> =
        reports.filter { it.available && it.requested != EffectMode.DEFAULT }
            .sortedBy { it.kind.label }
            .map { "${it.kind.label} (forced ${if (it.requested == EffectMode.ON) "on" else "off"})" }

    /** [forced] as one line: "Automatic gain control (forced on), noise suppression (forced off)", or "Device default". */
    fun processingText(reports: List<EffectReport>): String {
        val names = forced(reports)
        if (names.isEmpty()) return "Device default"
        return names.mapIndexed { i, s -> if (i == 0) s else s.replaceFirstChar { it.lowercase() } }.joinToString(", ")
    }

    /**
     * One plain sentence about the forced settings that are not backed by feedback or did not apply; null when every
     * forced setting is confirmed (or nothing is forced). Effects with the same problem share a sentence, for example
     * "Noise suppression and echo cancellation are unconfirmed and cannot be guaranteed active." Shown after a bold "Warning:".
     * The web interface passes [brief] = true to drop "and cannot be guaranteed active".
     */
    fun concerns(reports: List<EffectReport>, brief: Boolean = false): String? {
        val guarantee = if (brief) "" else " and cannot be guaranteed active"
        // Problem wording (singular, plural) -> the effect names that have it, in order.
        val groups = LinkedHashMap<Pair<String, String>, MutableList<String>>()
        for (r in reports) {
            if (r.requested == EffectMode.DEFAULT) continue
            val problem = when {
                !r.available -> "is not available on this phone" to "are not available on this phone"
                r.confirmation == Confirmation.UNCONFIRMED -> "is unconfirmed$guarantee" to "are unconfirmed$guarantee"
                r.confirmation == Confirmation.CONTRADICTED -> "was not applied, Android reports the opposite" to "were not applied, Android reports the opposite"
                r.confirmation == Confirmation.FAILED -> "could not be applied (${r.result})".let { it to it }
                else -> null
            } ?: continue
            groups.getOrPut(problem) { ArrayList() }.add(r.kind.label)
        }
        if (groups.isEmpty()) return null
        return groups.entries.joinToString("; ") { (problem, labels) ->
            // Only the first name keeps its capital letter.
            val names = labels.mapIndexed { i, s -> if (i == 0) s else s.replaceFirstChar { it.lowercase() } }
            val joined = if (names.size == 1) names[0] else names.dropLast(1).joinToString(", ") + " and " + names.last()
            "$joined ${if (names.size == 1) problem.first else problem.second}"
        } + "."
    }

    /** Shown prominently (after a bold "Warning:") when forced settings can never be checked on this Android version; null otherwise. */
    fun warning(brief: Boolean = false): String? =
        if (statusCheckSupported()) null
        else "This Android version cannot report which effects are active, so forcing noise suppression, automatic gain control or echo cancellation is unconfirmed" + (if (brief) "." else " and cannot be guaranteed active.")

    /**
     * The effect types Android lists on the active recording (applied by the app or by default for the source),
     * or null when that status cannot be read (before Android 10, or the recording is not listed). The status can
     * lag a moment behind startRecording, so this waits briefly for it to agree with [expected].
     */
    fun systemActiveTypes(rec: AudioRecord, expected: Map<EffectKind, Boolean>): Set<UUID>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        var last: Set<UUID>? = null
        repeat(10) { attempt ->
            val cfg = try { rec.activeRecordingConfiguration } catch (e: Exception) { return last }
            if (cfg != null) {
                val types = (cfg.clientEffects + cfg.effects).map { it.type }.toSet()
                last = types
                if (expected.all { (k, want) -> types.contains(k.type) == want }) return types
            }
            if (attempt < 9) try { Thread.sleep(30) } catch (e: InterruptedException) { Thread.currentThread().interrupt(); return last }
        }
        return last
    }

    /**
     * Applies the configured effect modes to [rec]'s session. Effects set to "device default" are not touched.
     * Never throws: a refused or failed effect is reported and capture carries on.
     */
    fun attach(rec: AudioRecord, cfg: AppConfig, logger: Logger): AttachedEffects {
        val held = LinkedHashMap<EffectKind, AudioEffect>()
        val reports = ArrayList<EffectReport>()
        for (kind in EffectKind.values()) {
            val mode = kind.modeIn(cfg)
            val available = kind.isAvailable()
            var applied = false
            val result = when {
                mode == EffectMode.DEFAULT -> "left at device default"
                !available -> "not available on this device"
                else -> {
                    val want = mode == EffectMode.ON
                    try {
                        val fx = kind.create(rec.audioSessionId)
                        if (fx == null) {
                            "could not be created"
                        } else {
                            held[kind] = fx
                            if (!fx.hasControl()) {
                                "control is held elsewhere"
                            } else {
                                val rc = fx.setEnabled(want)
                                when {
                                    rc != AudioEffect.SUCCESS -> "refused (error $rc)"
                                    fx.enabled != want -> "did not change state"
                                    else -> { applied = true; if (want) "forced on" else "forced off" }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        "failed: ${e.message}"
                    }
                }
            }
            if (mode != EffectMode.DEFAULT && !applied) logger.w("Audio", "${kind.label}: $result")
            val confirmation = if (mode != EffectMode.DEFAULT && available && !applied) Confirmation.FAILED else Confirmation.NOT_REQUESTED
            reports += EffectReport(kind, available, mode, result, confirmation = confirmation, applied = applied)
        }
        return AttachedEffects(held, reports)
    }
}
