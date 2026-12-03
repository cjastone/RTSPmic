package org.rtspmic.core.codec

import org.rtspmic.core.audio.EncodedFrame
import org.rtspmic.core.audio.OutputFormat
import org.rtspmic.core.audio.PcmFrame
import org.rtspmic.core.audio.StreamParams

/** Stateful encoder driven from a single thread. */
interface AudioEncoder : AutoCloseable {
    /** Encodes one 20 ms frame; zero or more output frames are passed to [sink]. */
    fun encode(frame: PcmFrame, sink: (EncodedFrame) -> Unit)
    override fun close()
}

fun interface EncoderFactory {
    /** Throws if the format is unsupported for [params]. */
    fun create(format: OutputFormat, params: StreamParams): AudioEncoder
}

/** PCM and Opus are implemented here; AAC needs the Android MediaCodec and is injected. */
class DefaultEncoderFactory(
    private val aac: ((StreamParams) -> AudioEncoder)? = null
) : EncoderFactory {
    override fun create(format: OutputFormat, params: StreamParams): AudioEncoder {
        require(StreamParams.formatSupportsRate(format, params.sampleRate)) {
            "${format.id} does not support ${params.sampleRate} Hz"
        }
        return when (format) {
            OutputFormat.PCM -> PcmEncoder(params.channels)
            OutputFormat.OPUS -> OpusFrameEncoder(params)
            OutputFormat.AAC -> (aac ?: throw UnsupportedOperationException("AAC encoder not available")).invoke(params)
        }
    }
}

/** Little-endian 16-bit PCM bytes (WAV byte order); converted to network order by the RTP packetizer. */
class PcmEncoder(private val channels: Int) : AudioEncoder {
    override fun encode(frame: PcmFrame, sink: (EncodedFrame) -> Unit) {
        val s = frame.samples
        val out = ByteArray(s.size * 2)
        var o = 0
        for (v in s) {
            out[o++] = v.toInt().toByte()
            out[o++] = (v.toInt() shr 8).toByte()
        }
        sink(EncodedFrame(out, frame.ptsSamples, s.size / channels))
    }

    override fun close() {}
}
