package org.rtspmic.app

import android.annotation.TargetApi
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MicrophoneInfo
import android.os.Build
import org.json.JSONObject

/** One physical microphone as described by the platform (API 28+). Unknown values are null. */
data class MicInfo(
    val id: String,
    val description: String,
    val deviceType: String,
    val location: String,
    val directionality: String,
    val sensitivityDbfsPerPa: Float?,
    val maxSplDb: Float?,
    val minSplDb: Float?,
    val group: Int
) {
    fun label(): String = buildString {
        append(description.ifBlank { id })
        append(" (").append(location)
        if (directionality != "unknown") append(", ").append(directionality)
        append(")")
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("description", description); put("deviceType", deviceType)
        put("location", location); put("directionality", directionality); put("group", group)
        put("sensitivityDbfsPerPa", sensitivityDbfsPerPa ?: JSONObject.NULL)
        put("maxSplDb", maxSplDb ?: JSONObject.NULL)
        put("minSplDb", minSplDb ?: JSONObject.NULL)
    }
}

object Microphones {
    /** Every microphone the phone reports (API 28+). Empty on older Android or when the platform refuses. */
    fun all(audioManager: AudioManager): List<MicInfo> {
        if (Build.VERSION.SDK_INT < 28) return emptyList()
        return try {
            audioManager.microphones.map { convert(it) }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** The microphones feeding a running recording (API 29+). May be empty for a moment after recording starts. */
    fun active(rec: AudioRecord): List<MicInfo> {
        if (Build.VERSION.SDK_INT < 29) return emptyList()
        return try {
            rec.activeMicrophones.map { convert(it) }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun describe(list: List<MicInfo>): String = if (list.isEmpty()) "none reported" else list.joinToString("; ") { it.label() }

    @TargetApi(28)
    private fun convert(m: MicrophoneInfo): MicInfo = MicInfo(
        id = m.id.toString(),
        description = m.description.orEmpty(),
        deviceType = AudioDeviceManager.typeName(m.type),
        location = when (m.location) {
            MicrophoneInfo.LOCATION_MAINBODY -> "main body"
            MicrophoneInfo.LOCATION_MAINBODY_MOVABLE -> "main body, movable"
            MicrophoneInfo.LOCATION_PERIPHERAL -> "peripheral"
            else -> "unknown location"
        },
        directionality = when (m.directionality) {
            MicrophoneInfo.DIRECTIONALITY_OMNI -> "omnidirectional"
            MicrophoneInfo.DIRECTIONALITY_BI_DIRECTIONAL -> "bidirectional"
            MicrophoneInfo.DIRECTIONALITY_CARDIOID -> "cardioid"
            MicrophoneInfo.DIRECTIONALITY_HYPER_CARDIOID -> "hypercardioid"
            MicrophoneInfo.DIRECTIONALITY_SUPER_CARDIOID -> "supercardioid"
            else -> "unknown"
        },
        sensitivityDbfsPerPa = m.sensitivity.takeIf { it != MicrophoneInfo.SENSITIVITY_UNKNOWN },
        maxSplDb = m.maxSpl.takeIf { it != MicrophoneInfo.SPL_UNKNOWN },
        minSplDb = m.minSpl.takeIf { it != MicrophoneInfo.SPL_UNKNOWN },
        group = m.group
    )
}
