package org.rtspmic.app

import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UiPrefsTests {
    private fun errors(json: String) = UiPrefs.validate(JSONObject(json))

    @Test fun validDocumentIsAccepted() = assertEquals(
        emptyList(),
        errors("""{"theme":"l","sections":{"svc":false,"s-audio":true},"analyser":{"lo":0,"hi":15000,"gain":-20,"cm":"Inferno","scale":true,"grid":false}}""")
    )

    @Test fun unknownKeysAreRejectedNotStored() {
        assertTrue(errors("""{"evil":1}""").isNotEmpty())
        assertTrue(errors("""{"analyser":{"zoom":2}}""").isNotEmpty())
    }

    @Test fun typesAndRangesAreChecked() {
        assertTrue(errors("""{"theme":"blue"}""").isNotEmpty())
        assertTrue(errors("""{"analyser":{"gain":-21}}""").isNotEmpty())
        assertTrue(errors("""{"analyser":{"gain":41}}""").isNotEmpty())
        assertTrue(errors("""{"analyser":{"gain":"loud"}}""").isNotEmpty())
        assertTrue(errors("""{"analyser":{"cm":"Rainbow"}}""").isNotEmpty())
        assertTrue(errors("""{"analyser":{"scale":1}}""").isNotEmpty())
        assertTrue(errors("""{"sections":{"svc":"yes"}}""").isNotEmpty())
        assertTrue(errors("""{"sections":{"Bad Name":true}}""").isNotEmpty())
    }

    @Test fun lowFrequencyMustBeBelowHigh() {
        assertTrue(errors("""{"analyser":{"lo":5000,"hi":5000}}""").isNotEmpty())
        assertEquals(emptyList(), errors("""{"analyser":{"lo":4999,"hi":5000}}"""))
    }

    @Test fun sectionCountIsBounded() {
        val many = (0..UiPrefs.MAX_SECTIONS).joinToString(",") { "\"s$it\":true" }
        assertTrue(errors("""{"sections":{$many}}""").isNotEmpty())
    }

    @Test fun mergeKeepsUntouchedValuesAndDoesNotAliasInput() {
        val base = JSONObject("""{"theme":"d","sections":{"svc":false},"analyser":{"gain":-20,"hi":15000}}""")
        val patch = JSONObject("""{"sections":{"mic":false},"analyser":{"gain":5}}""")
        val m = UiPrefs.merge(base, patch)
        assertEquals("d", m.getString("theme"))
        assertEquals(false, m.getJSONObject("sections").getBoolean("svc"))
        assertEquals(false, m.getJSONObject("sections").getBoolean("mic"))
        assertEquals(5, m.getJSONObject("analyser").getInt("gain"))
        assertEquals(15000, m.getJSONObject("analyser").getInt("hi"))
        assertEquals(-20, base.getJSONObject("analyser").getInt("gain"))   // base untouched
    }

    @Test fun mergeCreatesMissingObjectsAndReplacesScalars() {
        val m = UiPrefs.merge(JSONObject("""{"theme":"d"}"""), JSONObject("""{"theme":"l","analyser":{"grid":true}}"""))
        assertEquals("l", m.getString("theme"))
        assertTrue(m.getJSONObject("analyser").getBoolean("grid"))
    }

    @Test fun mergedDocumentIsRevalidated() {
        // each patch is fine on its own, but together lo >= hi
        val merged = UiPrefs.merge(JSONObject("""{"analyser":{"hi":3000}}"""), JSONObject("""{"analyser":{"lo":4000}}"""))
        assertTrue(UiPrefs.validate(merged).isNotEmpty())
    }
}

class DeviceStatsTests {
    @Test fun batteryPercent() {
        assertEquals(87, DeviceStats.percent(87, 100))
        assertEquals(50, DeviceStats.percent(127, 255))
        assertNull(DeviceStats.percent(-1, 100))
        assertNull(DeviceStats.percent(50, 0))
    }

    @Test fun chargeStatesAndPlugs() {
        assertEquals("charging", DeviceStats.chargeState(2))
        assertEquals("discharging", DeviceStats.chargeState(3))
        assertEquals("not charging", DeviceStats.chargeState(4))
        assertEquals("full", DeviceStats.chargeState(5))
        assertEquals("unknown", DeviceStats.chargeState(99))
        assertEquals("ac", DeviceStats.pluggedName(1))
        assertEquals("usb", DeviceStats.pluggedName(2))
        assertEquals("wireless", DeviceStats.pluggedName(4))
        assertEquals("none", DeviceStats.pluggedName(0))
        assertEquals("overheat", DeviceStats.healthName(3))
        assertEquals("severe", DeviceStats.thermalName(3))
    }

    @Test fun appCpuIsShareOfWholeDevice() {
        // 400 ms of CPU in 1 s on an 8-core phone = 5% of the device
        assertEquals(5.0, DeviceStats.appCpuPercent(400, 1000, 8))
        assertEquals(100.0, DeviceStats.appCpuPercent(99999, 1000, 4))
        assertNull(DeviceStats.appCpuPercent(10, 0, 4))
        assertNull(DeviceStats.appCpuPercent(-1, 1000, 4))
    }

    @Test fun procStatParsingAndBusyPercent() {
        val a = DeviceStats.parseProcStat("cpu  100 0 100 700 100 0 0 0 0 0")
        val b = DeviceStats.parseProcStat("cpu  200 0 200 800 100 0 0 0 0 0")
        assertNotNull(a); assertNotNull(b)
        assertEquals(1000L, a[0]); assertEquals(800L, a[1])
        assertEquals(66.7, DeviceStats.round1(DeviceStats.busyPercent(a, b)!!))   // 200 busy of 300
        assertNull(DeviceStats.busyPercent(a, a))
        assertNull(DeviceStats.parseProcStat("cpu0 1 2 3 4 5"))
        assertNull(DeviceStats.parseProcStat(""))
        assertNull(DeviceStats.parseProcStat("cpu  a b c d e"))
    }
}
