package org.rtspmic.core.container

import java.io.ByteArrayOutputStream

/** RIFF/WAVE header for 16-bit PCM. */
object WavHeader {
    /** [dataBytes] null = unknown length (live stream): sizes are set to 0xFFFFFFFF. */
    fun build(sampleRate: Int, channels: Int, dataBytes: Long?): ByteArray {
        val b = ByteArray(44)
        fun le32(o: Int, v: Long) {
            b[o] = v.toByte(); b[o + 1] = (v shr 8).toByte(); b[o + 2] = (v shr 16).toByte(); b[o + 3] = (v shr 24).toByte()
        }
        fun le16(o: Int, v: Int) {
            b[o] = v.toByte(); b[o + 1] = (v shr 8).toByte()
        }
        fun tag(o: Int, s: String) {
            for (i in s.indices) b[o + i] = s[i].code.toByte()
        }
        val dataSize = dataBytes ?: 0xFFFFFFFFL
        tag(0, "RIFF"); le32(4, if (dataBytes == null) 0xFFFFFFFFL else 36 + dataSize); tag(8, "WAVE")
        tag(12, "fmt "); le32(16, 16); le16(20, 1); le16(22, channels)
        le32(24, sampleRate.toLong()); le32(28, sampleRate.toLong() * channels * 2)
        le16(32, channels * 2); le16(34, 16)
        tag(36, "data"); le32(40, dataSize)
        return b
    }
}

/** AAC helpers: AudioSpecificConfig (for RTP/SDP) and ADTS framing (for HTTP). */
object Aac {
    private val RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

    fun rateIndex(rate: Int): Int = RATES.indexOf(rate).also { require(it >= 0) { "Unsupported AAC rate $rate" } }

    /** 2-byte AudioSpecificConfig for AAC-LC. */
    fun audioSpecificConfig(sampleRate: Int, channels: Int): ByteArray {
        val aot = 2
        val v = (aot shl 11) or (rateIndex(sampleRate) shl 7) or (channels shl 3)
        return byteArrayOf((v shr 8).toByte(), v.toByte())
    }

    fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

    /** 7-byte ADTS header (no CRC) for an AAC-LC frame of [rawLength] bytes. */
    fun adtsHeader(rawLength: Int, sampleRate: Int, channels: Int): ByteArray {
        val len = rawLength + 7
        val h = ByteArray(7)
        h[0] = 0xFF.toByte()
        h[1] = 0xF1.toByte() // MPEG-4, layer 0, no CRC
        h[2] = (((2 - 1) shl 6) or (rateIndex(sampleRate) shl 2) or (channels shr 2)).toByte()
        h[3] = (((channels and 3) shl 6) or (len shr 11)).toByte()
        h[4] = ((len shr 3) and 0xFF).toByte()
        h[5] = (((len and 7) shl 5) or 0x1F).toByte()
        h[6] = 0xFC.toByte()
        return h
    }
}

/**
 * Minimal Ogg Opus muxer (RFC 3533 / RFC 7845) for one client stream. Not thread-safe.
 * Packets are grouped into pages of [packetsPerPage] (default 5 = 100 ms) to cut overhead.
 */
class OggOpusWriter(
    private val channels: Int,
    private val inputSampleRate: Int,
    private val preSkip48k: Int,
    private val packetsPerPage: Int = 5,
    private val serial: Int = (System.nanoTime() and 0x7FFFFFFF).toInt()
) {
    private var pageSeq = 0
    private var granule = 0L
    private val pending = ArrayList<ByteArray>()
    private var pendingGranule = 0L

    /** The two header pages (OpusHead, OpusTags). */
    fun headerPages(): ByteArray {
        val head = ByteArray(19)
        "OpusHead".forEachIndexed { i, c -> head[i] = c.code.toByte() }
        head[8] = 1; head[9] = channels.toByte()
        head[10] = preSkip48k.toByte(); head[11] = (preSkip48k shr 8).toByte()
        for (i in 0..3) head[12 + i] = (inputSampleRate shr (8 * i)).toByte()
        // output gain (2 bytes) = 0, channel mapping family = 0
        val vendor = "RTSPmic".toByteArray(Charsets.US_ASCII)
        val tags = ByteArrayOutputStream()
        tags.write("OpusTags".toByteArray(Charsets.US_ASCII))
        for (i in 0..3) tags.write(vendor.size shr (8 * i))
        tags.write(vendor)
        for (i in 0..3) tags.write(0) // zero user comments
        val out = ByteArrayOutputStream()
        out.write(page(listOf(head), 0L, bos = true, eos = false))
        out.write(page(listOf(tags.toByteArray()), 0L, bos = false, eos = false))
        return out.toByteArray()
    }

    /** Adds a packet covering [samples48k] samples at 48 kHz; returns a page when one is full, else null. */
    fun add(packet: ByteArray, samples48k: Int): ByteArray? {
        granule += samples48k
        pending.add(packet)
        pendingGranule = granule + preSkip48k
        return if (pending.size >= packetsPerPage) flush() else null
    }

    fun flush(eos: Boolean = false): ByteArray? {
        if (pending.isEmpty()) return null
        val bytes = page(pending.toList(), pendingGranule, bos = false, eos = eos)
        pending.clear()
        return bytes
    }

    private fun page(packets: List<ByteArray>, granulePos: Long, bos: Boolean, eos: Boolean): ByteArray {
        val lacing = ByteArrayOutputStream()
        for (p in packets) {
            var n = p.size
            while (n >= 255) { lacing.write(255); n -= 255 }
            lacing.write(n)
        }
        val lacingBytes = lacing.toByteArray()
        require(lacingBytes.size <= 255) { "too many lacing values" }
        val bodySize = packets.sumOf { it.size }
        val out = ByteArray(27 + lacingBytes.size + bodySize)
        "OggS".forEachIndexed { i, c -> out[i] = c.code.toByte() }
        out[4] = 0
        out[5] = ((if (bos) 2 else 0) or (if (eos) 4 else 0)).toByte()
        for (i in 0..7) out[6 + i] = (granulePos shr (8 * i)).toByte()
        for (i in 0..3) out[14 + i] = (serial shr (8 * i)).toByte()
        for (i in 0..3) out[18 + i] = (pageSeq shr (8 * i)).toByte()
        pageSeq++
        out[26] = lacingBytes.size.toByte()
        System.arraycopy(lacingBytes, 0, out, 27, lacingBytes.size)
        var o = 27 + lacingBytes.size
        for (p in packets) { System.arraycopy(p, 0, out, o, p.size); o += p.size }
        val crc = crc(out)
        for (i in 0..3) out[22 + i] = (crc shr (8 * i)).toByte()
        return out
    }

    companion object {
        private val TABLE = IntArray(256).also { t ->
            for (i in 0 until 256) {
                var r = i shl 24
                for (j in 0 until 8) r = if (r and Int.MIN_VALUE != 0) (r shl 1) xor 0x04C11DB7 else r shl 1
                t[i] = r
            }
        }

        /** Ogg CRC-32: polynomial 0x04C11DB7, init 0, no reflection, no final xor. */
        fun crc(data: ByteArray): Int {
            var c = 0
            for (b in data) c = (c shl 8) xor TABLE[((c ushr 24) xor (b.toInt() and 0xFF)) and 0xFF]
            return c
        }
    }
}
