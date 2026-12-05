package org.rtspmic.core.rtp

import org.rtspmic.core.audio.EncodedFrame
import org.rtspmic.core.audio.OutputFormat
import org.rtspmic.core.audio.StreamParams
import org.rtspmic.core.container.Aac
import java.security.SecureRandom

/**
 * Per-session RTP packetizer. Sequence number, SSRC and timestamp base are random per session
 * (RFC 3550). Timestamps derive from the capture sample position, not the wall clock, so they
 * stay perfectly regular and a gap caused by dropped frames shows up as a timestamp jump.
 */
abstract class RtpPacketizer(val payloadType: Int, val clockRate: Int) {
    private val rnd = SecureRandom()
    val ssrc: Int = rnd.nextInt()
    private var seq: Int = rnd.nextInt(0x10000)
    private val tsBase: Long = rnd.nextInt().toLong() and 0xFFFFFFFFL
    private var firstPts = Long.MIN_VALUE
    private var first = true

    var packetCount = 0L
        private set
    var octetCount = 0L
        private set

    /** RTP timestamp of the most recently produced packet (for RTCP sender reports). */
    @Volatile
    var lastTimestamp: Long = tsBase
        private set

    /** Appends the RTP packets for [frame] to [out]. */
    abstract fun packetize(frame: EncodedFrame, out: MutableList<ByteArray>)

    /** Converts a sample distance at the capture rate into this stream RTP clock. */
    protected abstract fun ptsToClock(ptsSamples: Long): Long

    protected fun timestampFor(ptsSamples: Long): Long {
        if (firstPts == Long.MIN_VALUE) firstPts = ptsSamples
        return (tsBase + ptsToClock(ptsSamples - firstPts)) and 0xFFFFFFFFL
    }

    protected fun buildPacket(timestamp: Long, marker: Boolean, payloadSize: Int, fill: (ByteArray, Int) -> Unit): ByteArray {
        val p = ByteArray(12 + payloadSize)
        p[0] = 0x80.toByte()
        p[1] = ((if (marker) 0x80 else 0) or payloadType).toByte()
        p[2] = (seq shr 8).toByte(); p[3] = seq.toByte()
        seq = (seq + 1) and 0xFFFF
        p[4] = (timestamp shr 24).toByte(); p[5] = (timestamp shr 16).toByte()
        p[6] = (timestamp shr 8).toByte(); p[7] = timestamp.toByte()
        p[8] = (ssrc shr 24).toByte(); p[9] = (ssrc shr 16).toByte(); p[10] = (ssrc shr 8).toByte(); p[11] = ssrc.toByte()
        fill(p, 12)
        packetCount++
        octetCount += payloadSize
        lastTimestamp = timestamp
        return p
    }

    protected fun firstMarker(): Boolean = first.also { first = false }

    /** Lines for the SDP media section describing this payload. */
    abstract fun sdpAttributes(): List<String>

    companion object {
        const val DYNAMIC_PT = 96

        fun create(format: OutputFormat, params: StreamParams): RtpPacketizer = when (format) {
            OutputFormat.PCM -> L16Packetizer(params.sampleRate, params.channels)
            OutputFormat.OPUS -> OpusPacketizer(params.sampleRate, params.channels, params.opusRfcChannelCount)
            OutputFormat.AAC -> AacPacketizer(params.sampleRate, params.channels)
        }
    }
}

/** RFC 3551 L16: signed 16-bit big-endian PCM. A 20 ms frame is split to stay under the MTU. */
class L16Packetizer(private val sampleRate: Int, private val channels: Int) :
    RtpPacketizer(DYNAMIC_PT, sampleRate) {
    private val framesPerPacket = MAX_PAYLOAD / (2 * channels)

    override fun ptsToClock(ptsSamples: Long) = ptsSamples

    override fun packetize(frame: EncodedFrame, out: MutableList<ByteArray>) {
        val data = frame.data
        val totalFrames = data.size / (2 * channels)
        var start = 0
        while (start < totalFrames) {
            val n = minOf(framesPerPacket, totalFrames - start)
            val bytes = n * 2 * channels
            val src = start * 2 * channels
            val ts = timestampFor(frame.ptsSamples + start)
            out.add(buildPacket(ts, firstMarker(), bytes) { p, o ->
                // WAV order (little-endian) to network order (big-endian)
                var i = 0
                while (i < bytes) {
                    p[o + i] = data[src + i + 1]
                    p[o + i + 1] = data[src + i]
                    i += 2
                }
            })
            start += n
        }
    }

    override fun sdpAttributes() = listOf("a=rtpmap:$payloadType L16/$sampleRate/$channels")

    companion object {
        /** Keeps every datagram well below a 1500-byte MTU. */
        const val MAX_PAYLOAD = 1024
    }
}

/** RFC 7587. The RTP clock is always 48 kHz regardless of the encoder input rate. */
class OpusPacketizer(private val sampleRate: Int, private val channels: Int, private val rfcChannelCount: Boolean = false) :
    RtpPacketizer(DYNAMIC_PT, 48000) {
    override fun ptsToClock(ptsSamples: Long) = ptsSamples * 48000L / sampleRate

    override fun packetize(frame: EncodedFrame, out: MutableList<ByteArray>) {
        val d = frame.data
        out.add(buildPacket(timestampFor(frame.ptsSamples), firstMarker(), d.size) { p, o ->
            System.arraycopy(d, 0, p, o, d.size)
        })
    }

    // RFC 7587 says the rtpmap must read "opus/48000/2" and that mono is signalled by the fmtp alone. But ffmpeg/ffprobe
    // (and similar clients) take the channel count from the rtpmap and ignore stereo/sprop-stereo, so a mono stream
    // would be reported as stereo. By default we advertise the real channel count (decoders accept a mono stream either
    // way); [rfcChannelCount] switches to the strictly compliant "/2" for clients or servers that reject anything else.
    override fun sdpAttributes() = listOf(
        "a=rtpmap:$payloadType opus/48000/${if (rfcChannelCount) 2 else channels}",
        "a=fmtp:$payloadType sprop-stereo=${if (channels == 2) 1 else 0};stereo=${if (channels == 2) 1 else 0}"
    )
}

/** RFC 3640 mpeg4-generic, mode AAC-hbr: one complete access unit per packet. */
class AacPacketizer(private val sampleRate: Int, private val channels: Int) :
    RtpPacketizer(DYNAMIC_PT, sampleRate) {
    override fun ptsToClock(ptsSamples: Long) = ptsSamples

    override fun packetize(frame: EncodedFrame, out: MutableList<ByteArray>) {
        val d = frame.data
        require(d.size < 8192) { "AAC access unit too large" }
        out.add(buildPacket(timestampFor(frame.ptsSamples), true, 4 + d.size) { p, o ->
            // AU-headers-length = 16 bits; AU-header = size(13 bits) | index(3 bits)
            p[o] = 0; p[o + 1] = 16
            p[o + 2] = (d.size shr 5).toByte()
            p[o + 3] = ((d.size and 0x1F) shl 3).toByte()
            System.arraycopy(d, 0, p, o + 4, d.size)
        })
    }

    override fun sdpAttributes(): List<String> {
        val config = Aac.hex(Aac.audioSpecificConfig(sampleRate, channels))
        return listOf(
            "a=rtpmap:$payloadType mpeg4-generic/$sampleRate/$channels",
            "a=fmtp:$payloadType streamtype=5;profile-level-id=1;mode=AAC-hbr;sizelength=13;indexlength=3;indexdeltalength=3;config=$config"
        )
    }
}

object Rtcp {
    private const val NTP_EPOCH_OFFSET = 2208988800L // seconds from 1900 to 1970

    /** Sender report (RFC 3550 section 6.4.1) plus an SDES CNAME item, as one compound packet. */
    fun senderReport(p: RtpPacketizer, nowMillis: Long, cname: String = "rtspmic@android"): ByteArray {
        val cn = cname.toByteArray(Charsets.US_ASCII)
        val sdesLen = 4 + 4 + 2 + cn.size + 1
        val padded = (sdesLen + 3) / 4 * 4
        val b = ByteArray(28 + padded)
        b[0] = 0x80.toByte(); b[1] = 200.toByte(); b[2] = 0; b[3] = 6
        put32(b, 4, p.ssrc.toLong() and 0xFFFFFFFFL)
        val secs = nowMillis / 1000 + NTP_EPOCH_OFFSET
        val frac = ((nowMillis % 1000) shl 32) / 1000
        put32(b, 8, secs); put32(b, 12, frac)
        put32(b, 16, p.lastTimestamp)
        put32(b, 20, p.packetCount and 0xFFFFFFFFL)
        put32(b, 24, p.octetCount and 0xFFFFFFFFL)
        val o = 28
        b[o] = 0x81.toByte(); b[o + 1] = 202.toByte()
        val words = padded / 4 - 1
        b[o + 2] = (words shr 8).toByte(); b[o + 3] = words.toByte()
        put32(b, o + 4, p.ssrc.toLong() and 0xFFFFFFFFL)
        b[o + 8] = 1; b[o + 9] = cn.size.toByte()
        System.arraycopy(cn, 0, b, o + 10, cn.size)
        return b
    }

    private fun put32(b: ByteArray, o: Int, v: Long) {
        b[o] = (v shr 24).toByte(); b[o + 1] = (v shr 16).toByte(); b[o + 2] = (v shr 8).toByte(); b[o + 3] = v.toByte()
    }
}

object Sdp {
    fun build(packetizer: RtpPacketizer, serverIp: String, sessionName: String = "RTSPmic audio"): String {
        val sessionId = System.currentTimeMillis() / 1000
        return buildString {
            append("v=0\r\n")
            append("o=- $sessionId 1 IN IP4 $serverIp\r\n")
            append("s=$sessionName\r\n")
            append("c=IN IP4 0.0.0.0\r\n")
            append("t=0 0\r\n")
            append("a=tool:RTSPmic\r\n")
            append("a=type:broadcast\r\n")
            append("a=control:*\r\n")
            append("m=audio 0 RTP/AVP ${packetizer.payloadType}\r\n")
            for (a in packetizer.sdpAttributes()) append(a).append("\r\n")
            append("a=control:trackID=0\r\n")
        }
    }
}
