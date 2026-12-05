package org.rtspmic.core

import org.rtspmic.core.audio.ChannelMixer
import org.rtspmic.core.audio.FrameBroadcaster
import org.rtspmic.core.audio.InputChannels
import org.rtspmic.core.auth.Credentials
import org.rtspmic.core.auth.DigestAuthenticator
import org.rtspmic.core.container.Aac
import org.rtspmic.core.container.OggOpusWriter
import org.rtspmic.core.container.WavHeader
import org.rtspmic.core.rtp.Rtcp
import org.rtspmic.core.rtp.L16Packetizer
import org.rtspmic.core.audio.EncodedFrame
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OpusSdpTest {
    private fun rtpmap(p: org.rtspmic.core.rtp.OpusPacketizer) = p.sdpAttributes().first { it.startsWith("a=rtpmap") }.substringAfter(' ')

    @Test fun defaultAdvertisesRealChannelCount() {
        assertEquals("opus/48000/1", rtpmap(org.rtspmic.core.rtp.OpusPacketizer(48000, 1)))
        assertEquals("opus/48000/2", rtpmap(org.rtspmic.core.rtp.OpusPacketizer(48000, 2)))
    }

    @Test fun rfcOptionAlwaysAdvertisesTwoChannelsButKeepsFmtpHonest() {
        val mono = org.rtspmic.core.rtp.OpusPacketizer(48000, 1, rfcChannelCount = true)
        assertEquals("opus/48000/2", rtpmap(mono))
        assertTrue(mono.sdpAttributes().any { "stereo=0" in it && "sprop-stereo=0" in it })
    }
}

class ChannelMixerTest {
    private val stereo = shortArrayOf(1000, -1000, 2000, 0, 3000, 5000) // 3 frames: L,R pairs

    private fun mix(cap: Int, sel: InputChannels, out: Int, db: Float = 0f, input: ShortArray = stereo): ShortArray {
        val frames = input.size / cap
        val o = ShortArray(frames * out)
        ChannelMixer(cap, sel, out, db).process(input, frames, o)
        return o
    }

    @Test fun leftOnly() = assertContentEquals(shortArrayOf(1000, 2000, 3000), mix(2, InputChannels.LEFT, 1))
    @Test fun rightOnly() = assertContentEquals(shortArrayOf(-1000, 0, 5000), mix(2, InputChannels.RIGHT, 1))
    @Test fun downmixAveragesBothChannels() = assertContentEquals(shortArrayOf(0, 1000, 4000), mix(2, InputChannels.BOTH, 1))
    @Test fun stereoPassThrough() = assertContentEquals(stereo, mix(2, InputChannels.BOTH, 2))
    @Test fun leftToDualMono() = assertContentEquals(shortArrayOf(1000, 1000, 2000, 2000, 3000, 3000), mix(2, InputChannels.LEFT, 2))
    @Test fun monoCaptureToStereoDuplicates() = assertContentEquals(shortArrayOf(5, 5, 6, 6), mix(1, InputChannels.MONO, 2, input = shortArrayOf(5, 6)))

    @Test fun gainDoublesAmplitudeAtSixDb() {
        val o = mix(1, InputChannels.MONO, 1, 6.0206f, shortArrayOf(1000, -2000))
        assertTrue(o[0] in 1998..2002 && o[1] in -4002..-3998, o.toList().toString())
    }

    @Test fun gainClipsInsteadOfWrapping() {
        val o = mix(1, InputChannels.MONO, 1, 20f, shortArrayOf(30000, -30000))
        assertEquals(32767, o[0].toInt()); assertEquals(-32768, o[1].toInt())
    }
}

class BroadcasterTest {
    @Test fun slowSubscriberDropsOldestAndNeverBlocksPublisher() {
        val b = FrameBroadcaster<Int>()
        val slow = b.subscribe(4)
        val fast = b.subscribe(1000)
        val t0 = System.nanoTime()
        for (i in 0 until 500) b.publish(i)
        assertTrue((System.nanoTime() - t0) < 500_000_000L, "publish must not block")
        assertEquals(496L, slow.dropped)
        assertEquals(496, slow.poll(10))        // oldest were dropped, newest kept
        assertEquals(0, fast.poll(10))          // healthy client lost nothing
        assertEquals(0L, fast.dropped)
    }

    @Test fun closedSubscriptionIsRemovedAndReportsClosed() {
        val b = FrameBroadcaster<Int>()
        var closedCallbacks = 0
        val s = b.subscribe(2) { closedCallbacks++ }
        assertEquals(1, b.subscriberCount)
        s.close(); s.close()
        assertEquals(0, b.subscriberCount)
        assertEquals(1, closedCallbacks)
        assertNull(s.poll(1))
        assertTrue(s.isClosed)
    }
}

class ContainerTests {
    @Test fun wavHeaderFinite() {
        val h = WavHeader.build(48000, 1, 96000)
        assertEquals("RIFF", String(h, 0, 4)); assertEquals("data", String(h, 36, 4))
        assertEquals(96000 + 36, (h[4].toInt() and 0xFF) or ((h[5].toInt() and 0xFF) shl 8) or ((h[6].toInt() and 0xFF) shl 16))
    }

    @Test fun aacConfigFor48kMono() {
        // AOT 2 (LC), freq index 3 (48 kHz), 1 channel -> 0x1188
        assertEquals("1188", Aac.hex(Aac.audioSpecificConfig(48000, 1)))
        assertEquals("1190", Aac.hex(Aac.audioSpecificConfig(48000, 2)))
    }

    @Test fun adtsHeaderLengthField() {
        val h = Aac.adtsHeader(100, 48000, 1)
        val len = ((h[3].toInt() and 3) shl 11) or ((h[4].toInt() and 0xFF) shl 3) or ((h[5].toInt() and 0xFF) shr 5)
        assertEquals(107, len)
    }

    @Test fun oggCrcKnownVector() {
        // CRC of the ASCII string "123456789" with Ogg parameters (poly 0x04C11DB7, init 0, no reflect, no xorout) = 0x89A1897F
        assertEquals(0x89A1897F.toInt(), OggOpusWriter.crc("123456789".toByteArray()))
    }
}

class RtpTests {
    @Test fun l16SplitsFramesAndSwapsBytes() {
        val pk = L16Packetizer(48000, 1)
        val data = ByteArray(1920) { (it and 0xFF).toByte() }
        val out = ArrayList<ByteArray>()
        pk.packetize(EncodedFrame(data, 0, 960), out)
        assertEquals(2, out.size)
        assertTrue(out.all { it.size <= 12 + 1024 })
        assertEquals(data[1], out[0][12]); assertEquals(data[0], out[0][13]) // swapped
        val ts0 = ((out[0][4].toLong() and 0xFF) shl 24) or ((out[0][5].toLong() and 0xFF) shl 16) or ((out[0][6].toLong() and 0xFF) shl 8) or (out[0][7].toLong() and 0xFF)
        val ts1 = ((out[1][4].toLong() and 0xFF) shl 24) or ((out[1][5].toLong() and 0xFF) shl 16) or ((out[1][6].toLong() and 0xFF) shl 8) or (out[1][7].toLong() and 0xFF)
        assertEquals(512, (ts1 - ts0) and 0xFFFFFFFFL)
        assertEquals(0x80, out[0][0].toInt() and 0xFF)
        assertEquals(96, out[0][1].toInt() and 0x7F)
    }

    @Test fun senderReportIsWellFormed() {
        val pk = L16Packetizer(48000, 1)
        pk.packetize(EncodedFrame(ByteArray(1920), 0, 960), ArrayList())
        val sr = Rtcp.senderReport(pk, System.currentTimeMillis())
        assertEquals(200, sr[1].toInt() and 0xFF)
        assertEquals(0, sr.size % 4)
        assertEquals(2, (sr[23].toInt() and 0xFF) + 0) // packet count low byte == 2 packets
    }
}

class DigestAuthTests {
    private val auth = DigestAuthenticator("RTSPmic", Credentials("bird", "s3cret"))

    private fun md5(s: String) = DigestAuthenticator.md5Hex(s)

    private fun header(user: String, pass: String, method: String, uri: String, nonce: String): String {
        val ha1 = md5("$user:RTSPmic:$pass"); val ha2 = md5("$method:$uri")
        val resp = md5("$ha1:$nonce:00000001:abc:auth:$ha2")
        return "Digest username=\"$user\", realm=\"RTSPmic\", nonce=\"$nonce\", uri=\"$uri\", qop=auth, nc=00000001, cnonce=\"abc\", response=\"$resp\""
    }

    private fun nonceOf(challenge: String) = Regex("nonce=\"([0-9a-f]+)\"").find(challenge)!!.groupValues[1]

    @Test fun acceptsCorrectCredentials() {
        val n = nonceOf(auth.challenge())
        assertEquals(DigestAuthenticator.Result.OK, auth.verify("GET", header("bird", "s3cret", "GET", "/api/status", n)))
    }

    @Test fun rejectsWrongPasswordUserAndForgedNonce() {
        val n = nonceOf(auth.challenge())
        assertEquals(DigestAuthenticator.Result.UNAUTHORIZED, auth.verify("GET", header("bird", "wrong", "GET", "/", n)))
        assertEquals(DigestAuthenticator.Result.UNAUTHORIZED, auth.verify("GET", header("eve", "s3cret", "GET", "/", n)))
        assertEquals(DigestAuthenticator.Result.UNAUTHORIZED, auth.verify("GET", header("bird", "s3cret", "GET", "/", "0".repeat(42))))
        assertEquals(DigestAuthenticator.Result.UNAUTHORIZED, auth.verify("GET", null))
        assertEquals(DigestAuthenticator.Result.UNAUTHORIZED, auth.verify("GET", "Basic Ymlyd...="))
    }

    @Test fun methodIsBoundIntoTheResponse() {
        val n = nonceOf(auth.challenge())
        assertEquals(DigestAuthenticator.Result.UNAUTHORIZED, auth.verify("POST", header("bird", "s3cret", "GET", "/x", n)))
    }

    @Test fun credentialsToStringHidesPassword() {
        assertTrue("s3cret" !in Credentials("bird", "s3cret").toString())
    }
}
