package org.rtspmic.core.audio

/** Output encodings offered to clients. */
enum class OutputFormat(val id: String) {
    /** Uncompressed 16-bit PCM (WAV over HTTP, L16 over RTP). */
    PCM("pcm"),
    OPUS("opus"),
    AAC("aac");

    companion object {
        fun fromId(id: String?): OutputFormat? = values().firstOrNull { it.id.equals(id, ignoreCase = true) }
    }
}

/** Which of the captured channels feeds the output. */
enum class InputChannels {
    /** Device captured as a single channel. */
    MONO,
    LEFT,
    RIGHT,
    /** Both channels: downmixed for mono output, passed through for stereo output. */
    BOTH
}

/** Immutable description of the stream every client receives. */
data class StreamParams(
    val sampleRate: Int,
    val channels: Int,
    val defaultFormat: OutputFormat,
    val opusBitrateKbps: Int = 64,
    val opusComplexity: Int = 5,
    val aacBitrateKbps: Int = 96,
    /** Advertise Opus over RTSP as "opus/48000/2" as RFC 7587 requires, even for a mono stream (see OpusPacketizer). */
    val opusRfcChannelCount: Boolean = false
) {
    /** Samples per channel in one pipeline frame (20 ms). */
    val frameSamples: Int get() = sampleRate / FRAMES_PER_SECOND

    companion object {
        const val FRAMES_PER_SECOND = 50
        val OPUS_RATES = intArrayOf(8000, 12000, 16000, 24000, 48000)
        val AAC_RATES = intArrayOf(8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000)

        fun formatSupportsRate(format: OutputFormat, rate: Int): Boolean = when (format) {
            OutputFormat.PCM -> rate in 8000..192000 && rate % FRAMES_PER_SECOND == 0
            OutputFormat.OPUS -> rate in OPUS_RATES
            OutputFormat.AAC -> rate in AAC_RATES && rate % FRAMES_PER_SECOND == 0
        }
    }
}

/** One 20 ms block of interleaved signed 16-bit PCM. [ptsSamples] counts samples per channel. */
class PcmFrame(val samples: ShortArray, val ptsSamples: Long)

/** An encoded unit shared (read-only) between all clients of a format. */
class EncodedFrame(val data: ByteArray, val ptsSamples: Long, val durationSamples: Int)
