package org.rtspmic.app

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import org.rtspmic.core.audio.EncodedFrame
import org.rtspmic.core.audio.PcmFrame
import org.rtspmic.core.audio.StreamParams
import org.rtspmic.core.codec.AudioEncoder
import java.nio.ByteOrder

/**
 * AAC-LC through the platform MediaCodec (a software encoder is guaranteed on every Android device
 * since API 16). Emits raw access units; RTP and ADTS framing are applied per client downstream.
 */
class AacEncoder(private val params: StreamParams) : AudioEncoder {
    private val codec: MediaCodec
    private val info = MediaCodec.BufferInfo()

    init {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, params.sampleRate, params.channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, params.aacBitrateKbps * 1000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, params.frameSamples * params.channels * 2 * 4)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) {
            runCatching { codec.release() }
            throw e
        }
    }

    override fun encode(frame: PcmFrame, sink: (EncodedFrame) -> Unit) {
        val idx = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
        if (idx >= 0) {
            val buf = codec.getInputBuffer(idx) ?: throw IllegalStateException("no input buffer")
            buf.clear()
            buf.order(ByteOrder.nativeOrder()).asShortBuffer().put(frame.samples)
            val ptsUs = frame.ptsSamples * 1_000_000L / params.sampleRate
            codec.queueInputBuffer(idx, 0, frame.samples.size * 2, ptsUs, 0)
        } // else: encoder is behind; this frame is skipped (the output timestamps show the gap)
        drain(sink)
    }

    private fun drain(sink: (EncodedFrame) -> Unit) {
        while (true) {
            val out = codec.dequeueOutputBuffer(info, 0)
            when {
                out >= 0 -> {
                    try {
                        if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                            val buf = codec.getOutputBuffer(out) ?: return
                            buf.position(info.offset); buf.limit(info.offset + info.size)
                            val data = ByteArray(info.size)
                            buf.get(data)
                            val pts = info.presentationTimeUs * params.sampleRate / 1_000_000L
                            sink(EncodedFrame(data, pts, 1024))
                        }
                    } finally {
                        codec.releaseOutputBuffer(out, false)
                    }
                }
                out == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                else -> { /* format / buffers changed: nothing to do with the synchronous API */ }
            }
        }
    }

    override fun close() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    companion object {
        private const val INPUT_TIMEOUT_US = 20_000L
    }
}
