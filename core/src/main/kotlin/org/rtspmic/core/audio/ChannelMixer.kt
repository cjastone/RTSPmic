package org.rtspmic.core.audio

import kotlin.math.pow

/**
 * Converts captured PCM (1 or 2 interleaved channels) into the configured output layout,
 * applying channel selection, downmixing and software gain. Allocation-free per call.
 *
 * Downmixing averages the two channels ((L+R)/2) instead of discarding one: it cannot clip
 * and keeps content that only appears on one microphone.
 */
class ChannelMixer(
    private val captureChannels: Int,
    private val select: InputChannels,
    private val outputChannels: Int,
    gainDb: Float
) {
    init {
        require(captureChannels == 1 || captureChannels == 2) { "captureChannels" }
        require(outputChannels == 1 || outputChannels == 2) { "outputChannels" }
    }

    @Volatile
    private var gain: Float = dbToLinear(gainDb)

    fun setGainDb(db: Float) {
        gain = dbToLinear(db)
    }

    /** Processes [frames] sample-frames from [input] into [out] (sized frames * outputChannels). */
    fun process(input: ShortArray, frames: Int, out: ShortArray) {
        val g = gain
        if (captureChannels == 1) {
            if (outputChannels == 1) {
                for (i in 0 until frames) out[i] = scale(input[i].toInt(), g)
            } else {
                for (i in 0 until frames) {
                    val v = scale(input[i].toInt(), g)
                    out[2 * i] = v; out[2 * i + 1] = v
                }
            }
            return
        }
        // Stereo capture.
        when {
            select == InputChannels.LEFT || select == InputChannels.RIGHT -> {
                val off = if (select == InputChannels.LEFT) 0 else 1
                if (outputChannels == 1) {
                    for (i in 0 until frames) out[i] = scale(input[2 * i + off].toInt(), g)
                } else {
                    for (i in 0 until frames) {
                        val v = scale(input[2 * i + off].toInt(), g)
                        out[2 * i] = v; out[2 * i + 1] = v
                    }
                }
            }
            outputChannels == 1 -> for (i in 0 until frames) {
                out[i] = scale((input[2 * i].toInt() + input[2 * i + 1].toInt()) shr 1, g)
            }
            else -> for (i in 0 until frames * 2) out[i] = scale(input[i].toInt(), g)
        }
    }

    private fun scale(v: Int, g: Float): Short {
        if (g == 1.0f) return v.toShort()
        val s = v * g
        return when {
            s > 32767f -> 32767
            s < -32768f -> -32768
            else -> s.toInt()
        }.toShort()
    }

    companion object {
        fun dbToLinear(db: Float): Float = 10.0.pow(db / 20.0).toFloat()
    }
}
