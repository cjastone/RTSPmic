package org.rtspmic.core.codec

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusEncoder
import org.rtspmic.core.audio.EncodedFrame
import org.rtspmic.core.audio.PcmFrame
import org.rtspmic.core.audio.StreamParams

/** Opus (RFC 6716) via Concentus, 20 ms frames, VBR. */
class OpusFrameEncoder(private val params: StreamParams) : AudioEncoder {
    private val enc = OpusEncoder(params.sampleRate, params.channels, OpusApplication.OPUS_APPLICATION_AUDIO).also {
        it.setBitrate(params.opusBitrateKbps * 1000)
        it.setComplexity(params.opusComplexity.coerceIn(0, 10))
        it.setUseVBR(true)
    }
    private val scratch = ByteArray(1275)
    private val frameSamples = params.frameSamples

    /** Encoder look-ahead in samples at the input rate (used for the Ogg pre-skip field). */
    val lookahead: Int get() = enc.getLookahead()

    override fun encode(frame: PcmFrame, sink: (EncodedFrame) -> Unit) {
        val n = enc.encode(frame.samples, 0, frameSamples, scratch, 0, scratch.size)
        sink(EncodedFrame(scratch.copyOf(n), frame.ptsSamples, frameSamples))
    }

    override fun close() {}
}
