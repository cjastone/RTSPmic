package org.rtspmic.app

import org.json.JSONObject
import org.rtspmic.core.audio.InputChannels
import org.rtspmic.core.audio.OutputFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConfigValidatorTests {
    private val ok = AppConfig()
    private fun errors(c: AppConfig, rtspPw: Boolean = false, httpPw: Boolean = false) = ConfigValidator.validate(c, rtspPw, httpPw)

    @Test fun defaultsAreValid() = assertEquals(emptyList(), errors(ok))
    @Test fun defaultsAre48kMonoBuiltInMic() {
        assertEquals(48000, ok.sampleRate); assertEquals(1, ok.outputChannels); assertEquals(AppConfig.TYPE_BUILTIN_MIC, ok.inputDeviceType)
    }

    @Test fun opusRejects44100() = assertTrue(errors(ok.copy(format = OutputFormat.OPUS, sampleRate = 44100)).any { "44100" in it })
    @Test fun aacAndPcmAccept44100() {
        assertEquals(emptyList(), errors(ok.copy(format = OutputFormat.AAC, sampleRate = 44100)))
        assertEquals(emptyList(), errors(ok.copy(format = OutputFormat.PCM, sampleRate = 44100)))
    }

    @Test fun stereoOutputOnlyWithBothChannels() {
        assertTrue(errors(ok.copy(inputChannels = InputChannels.LEFT, outputChannels = 2)).isNotEmpty())
        assertTrue(errors(ok.copy(inputChannels = InputChannels.MONO, outputChannels = 2)).isNotEmpty())
        assertEquals(emptyList(), errors(ok.copy(inputChannels = InputChannels.BOTH, outputChannels = 2)))
    }

    @Test fun portsMustBeUnprivilegedAndDistinct() {
        assertTrue(errors(ok.copy(rtspPort = 554)).isNotEmpty())
        assertTrue(errors(ok.copy(httpPort = 70000)).isNotEmpty())
        assertTrue(errors(ok.copy(httpPort = ok.rtspPort)).isNotEmpty())
    }

    @Test fun pathValidation() {
        assertEquals(emptyList(), errors(ok.copy(rtspPath = "birds/yard-1")))
        assertTrue(errors(ok.copy(rtspPath = "a b")).isNotEmpty())
        assertTrue(errors(ok.copy(rtspPath = "../x")).isNotEmpty())
        assertTrue(errors(ok.copy(rtspPath = "")).isNotEmpty())
        assertEquals("audio", ConfigValidator.normalizePath("/audio/"))
    }

    @Test fun authNeedsUserAndPassword() {
        assertTrue(errors(ok.copy(rtspAuthEnabled = true, rtspUser = "bird")).any { "password" in it })
        assertTrue(errors(ok.copy(rtspAuthEnabled = true, rtspUser = ""), rtspPw = true).any { "user" in it })
        assertEquals(emptyList(), errors(ok.copy(rtspAuthEnabled = true, rtspUser = "bird"), rtspPw = true))
        assertEquals(emptyList(), errors(ok.copy(httpAuthEnabled = true, httpUser = "me"), httpPw = true))
    }

    @Test fun gainAndBitrateRanges() {
        assertTrue(errors(ok.copy(gainDb = 31)).isNotEmpty())
        assertTrue(errors(ok.copy(gainDb = -21)).isNotEmpty())
        assertTrue(errors(ok.copy(opusBitrateKbps = 4)).isNotEmpty())
        assertTrue(errors(ok.copy(recoveryMaxFastAttempts = 0)).isNotEmpty())
    }

    @Test fun passwordRules() {
        assertTrue(ConfigValidator.validatePassword("abc") != null)
        assertTrue(ConfigValidator.validatePassword("ok-password") == null)
        assertTrue(ConfigValidator.validatePassword("bad\u0007pw1234") != null)
    }
}

class ConfigDiffTests {
    private val base = AppConfig()

    @Test fun noChange() = assertTrue(!ConfigDiff.between(base, base).any)
    @Test fun gainIsLive() = ConfigDiff.between(base, base.copy(gainDb = 6)).let { assertTrue(it.liveGain && !it.audio && !it.rtsp && !it.http) }
    @Test fun formatChangeRestartsEncodersAndRtspButNotCaptureOrHttp() =
        ConfigDiff.between(base, base.copy(format = OutputFormat.OPUS)).let { assertTrue(it.encoders && it.rtsp && !it.audio && !it.http) }
    @Test fun rtspPortOnlyTouchesRtsp() = ConfigDiff.between(base, base.copy(rtspPort = 9000)).let { assertTrue(it.rtsp && !it.http && !it.audio && !it.encoders) }
    @Test fun httpPortOnlyTouchesHttp() = ConfigDiff.between(base, base.copy(httpPort = 9090)).let { assertTrue(it.http && !it.rtsp && !it.audio) }
    @Test fun sampleRateRestartsCapture() = assertTrue(ConfigDiff.between(base, base.copy(sampleRate = 24000)).audio)
    @Test fun newPasswordRestartsOnlyThatServer() {
        assertTrue(ConfigDiff.between(base, base, setOf("rtsp")).let { it.rtsp && !it.http })
        assertTrue(ConfigDiff.between(base, base, setOf("http")).let { it.http && !it.rtsp })
    }
}

class ConfigJsonTests {
    @Test fun partialUpdateKeepsOtherSettings() {
        val p = ConfigJson.apply(AppConfig(), JSONObject("""{"audio":{"format":"opus","gainDb":6}}"""))
        assertEquals(emptyList(), p.errors)
        assertEquals(OutputFormat.OPUS, p.config.format); assertEquals(6, p.config.gainDb); assertEquals(48000, p.config.sampleRate)
    }

    @Test fun opusRfcChannelCountIsOffByDefaultAndSettableViaJson() {
        assertEquals(false, AppConfig().opusRfcChannelCount)
        val p = ConfigJson.apply(AppConfig(), JSONObject("""{"audio":{"opusRfcChannelCount":true}}"""))
        assertEquals(emptyList(), p.errors)
        assertEquals(true, p.config.opusRfcChannelCount)
        assertEquals(true, p.config.streamParams().opusRfcChannelCount)
        assertTrue(ConfigDiff.between(AppConfig(), p.config).let { it.encoders && it.rtsp })
    }

    @Test fun audioEffectsDefaultToDeviceDefaultAndRestartCaptureWhenChanged() {
        val d = AppConfig()
        assertEquals(EffectMode.DEFAULT, d.noiseSuppression); assertEquals(EffectMode.DEFAULT, d.autoGainControl); assertEquals(EffectMode.DEFAULT, d.echoCancellation)
        val p = ConfigJson.apply(d, JSONObject("""{"input":{"noiseSuppression":"off","autoGainControl":"off","echoCancellation":"on"}}"""))
        assertEquals(emptyList(), p.errors)
        assertEquals(EffectMode.OFF, p.config.noiseSuppression); assertEquals(EffectMode.OFF, p.config.autoGainControl); assertEquals(EffectMode.ON, p.config.echoCancellation)
        assertTrue(ConfigDiff.between(d, p.config).audio)
    }

    @Test fun badEffectModeIsAnError() {
        val p = ConfigJson.apply(AppConfig(), JSONObject("""{"input":{"autoGainControl":"maybe"}}"""))
        assertEquals(1, p.errors.size, p.errors.toString())
    }

    @Test fun unknownKeysAndWrongTypesAreReportedNotIgnored() {
        val p = ConfigJson.apply(AppConfig(), JSONObject("""{"audio":{"sampleRte":1,"gainDb":"loud"},"nope":{}}"""))
        assertEquals(3, p.errors.size, p.errors.toString())
    }

    @Test fun passwordsAreCapturedSeparatelyFromConfig() {
        val p = ConfigJson.apply(AppConfig(), JSONObject("""{"rtsp":{"authEnabled":true,"user":"u","password":"secret1"}}"""))
        assertEquals("secret1", p.rtspPassword)
        assertTrue("secret1" !in p.config.toString())
    }

    @Test fun badEnumsAreErrors() {
        assertTrue(ConfigJson.apply(AppConfig(), JSONObject("""{"audio":{"format":"mp3"}}""")).errors.isNotEmpty())
        assertTrue(ConfigJson.apply(AppConfig(), JSONObject("""{"input":{"channels":"center"}}""")).errors.isNotEmpty())
    }
}
