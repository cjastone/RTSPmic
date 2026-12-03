package org.rtspmic.app

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import org.json.JSONObject
import java.io.File

/**
 * Health of the phone itself (battery, temperature, CPU, memory, storage, power state), for the web interface's
 * "Phone status" section. Needs no permissions. Every source is read independently and a failing or unavailable
 * one is reported as null, so this can never break /api/status.
 *
 * Whole-system CPU load is only reported where Android lets an app read /proc/stat (it is blocked from Android 8),
 * so the reliable CPU figure is this app's own share of the CPU.
 */
class DeviceStats(context: Context) {
    private val ctx = context.applicationContext
    private val cores = Runtime.getRuntime().availableProcessors()

    private var lastWall = 0L
    private var lastCpuMs = 0L
    private var appPct: Double? = null

    private var prevStat: LongArray? = null
    private var statWall = 0L
    private var sysPct: Double? = null
    private var statBlocked = false

    private var pssAt = 0L
    private var pssKb = -1L

    @Synchronized
    fun snapshot(): JSONObject = JSONObject().apply {
        put("battery", section { battery() })
        put("cpu", section { cpu() })
        put("memory", section { memory() })
        put("storage", section { storage() })
        put("power", section { power() })
        put("wifiSignalDbm", runCatching { wifiSignal() }.getOrNull() ?: JSONObject.NULL)
        put("uptimeSeconds", SystemClock.elapsedRealtime() / 1000)
    }

    private fun section(block: () -> JSONObject): Any = try { block() } catch (e: Exception) { JSONObject.NULL }

    private fun battery(): JSONObject {
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return JSONObject()
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val temp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        val volt = i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)
        return JSONObject().apply {
            put("percent", percent(level, scale) ?: JSONObject.NULL)
            put("state", chargeState(i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)))
            put("plugged", pluggedName(i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)))
            put("temperatureC", if (temp == Int.MIN_VALUE) JSONObject.NULL else temp / 10.0)
            put("voltageMv", if (volt > 0) volt else JSONObject.NULL)
            put("health", healthName(i.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)))
        }
    }

    private fun cpu(): JSONObject {
        val wall = SystemClock.elapsedRealtime()
        val cpuMs = Process.getElapsedCpuTime()
        if (lastWall == 0L) { lastWall = wall; lastCpuMs = cpuMs }
        else if (wall - lastWall >= MIN_SAMPLE_MS) {
            appPct = appCpuPercent(cpuMs - lastCpuMs, wall - lastWall, cores)
            lastWall = wall; lastCpuMs = cpuMs
        }
        if (!statBlocked && wall - statWall >= MIN_SAMPLE_MS) {
            try {
                val cur = parseProcStat(File("/proc/stat").bufferedReader().use { it.readLine() ?: "" })
                if (cur == null) statBlocked = true
                else { prevStat?.let { sysPct = busyPercent(it, cur) }; prevStat = cur; statWall = wall }
            } catch (e: Exception) { statBlocked = true }
        }
        val freqs = (0 until cores).mapNotNull { runCatching { File("/sys/devices/system/cpu/cpu$it/cpufreq/scaling_cur_freq").readText().trim().toInt() / 1000 }.getOrNull() }
        return JSONObject().apply {
            put("cores", cores)
            put("appPercent", appPct?.let { round1(it) } ?: JSONObject.NULL)
            put("systemPercent", if (statBlocked) JSONObject.NULL else sysPct?.let { round1(it) } ?: JSONObject.NULL)
            put("maxFreqMhz", freqs.maxOrNull() ?: JSONObject.NULL)
            put("thermalStatus", if (Build.VERSION.SDK_INT >= 29) thermalName((ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus) else JSONObject.NULL)
        }
    }

    private fun memory(): JSONObject {
        val mi = ActivityManager.MemoryInfo()
        (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi)
        val now = SystemClock.elapsedRealtime()
        if (pssKb < 0 || now - pssAt > PSS_CACHE_MS) {   // PSS is comparatively expensive to compute
            val d = Debug.MemoryInfo(); Debug.getMemoryInfo(d); pssKb = d.totalPss.toLong(); pssAt = now
        }
        return JSONObject().apply {
            put("totalBytes", mi.totalMem)
            put("availableBytes", mi.availMem)
            put("lowMemory", mi.lowMemory)
            put("appPssKb", pssKb)
        }
    }

    private fun storage(): JSONObject {
        val s = StatFs(ctx.filesDir.path)
        return JSONObject().put("totalBytes", s.totalBytes).put("freeBytes", s.availableBytes)
    }

    private fun power(): JSONObject {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        return JSONObject().apply {
            put("powerSave", pm.isPowerSaveMode)
            put("screenOn", pm.isInteractive)
            put("idle", pm.isDeviceIdleMode)
            put("batteryOptimisationExempt", pm.isIgnoringBatteryOptimizations(ctx.packageName))
        }
    }

    /**
     * Android 10+: signal strength from the active network's capabilities (no permission).
     * Android 7-9: that API does not exist, so read the connected Wi-Fi's RSSI from WifiManager, which needs only the
     * normal ACCESS_WIFI_STATE permission (declared with maxSdkVersion=28). The Wi-Fi name/address are not read.
     */
    @Suppress("DEPRECATION")
    private fun wifiSignal(): Int? {
        if (Build.VERSION.SDK_INT < 29) {
            val wm = ctx.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager ?: return null
            if (ctx.checkSelfPermission(android.Manifest.permission.ACCESS_WIFI_STATE) != android.content.pm.PackageManager.PERMISSION_GRANTED) return null
            val info = wm.connectionInfo ?: return null
            if (info.networkId == -1) return null // not connected to an access point
            return info.rssi.takeIf { it in -126..-1 }
        }
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return null) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
        return caps.signalStrength.takeIf { it != NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED }
    }

    companion object {
        private const val MIN_SAMPLE_MS = 1000L
        private const val PSS_CACHE_MS = 10_000L

        fun round1(v: Double) = Math.round(v * 10) / 10.0

        fun percent(level: Int, scale: Int): Int? = if (level < 0 || scale <= 0) null else Math.round(level * 100f / scale).coerceIn(0, 100)

        fun chargeState(status: Int): String = when (status) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
            BatteryManager.BATTERY_STATUS_FULL -> "full"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not charging"
            else -> "unknown"
        }

        fun pluggedName(plugged: Int): String = when {
            plugged and BatteryManager.BATTERY_PLUGGED_AC != 0 -> "ac"
            plugged and BatteryManager.BATTERY_PLUGGED_USB != 0 -> "usb"
            plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS != 0 -> "wireless"
            else -> "none"
        }

        fun healthName(health: Int): String = when (health) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "good"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheat"
            BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "over voltage"
            BatteryManager.BATTERY_HEALTH_COLD -> "cold"
            BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "failure"
            else -> "unknown"
        }

        fun thermalName(status: Int): String = when (status) {
            0 -> "none"; 1 -> "light"; 2 -> "moderate"; 3 -> "severe"; 4 -> "critical"; 5 -> "emergency"; 6 -> "shutdown"
            else -> "unknown"
        }

        /** This process's CPU use as a percentage of the whole device (all cores), from CPU-time and wall-clock deltas in ms. */
        fun appCpuPercent(cpuDeltaMs: Long, wallDeltaMs: Long, cores: Int): Double? =
            if (wallDeltaMs <= 0 || cores <= 0 || cpuDeltaMs < 0) null else (cpuDeltaMs * 100.0 / (wallDeltaMs * cores)).coerceIn(0.0, 100.0)

        /** First line of /proc/stat to {total, idle} jiffies, or null if it is not the aggregate "cpu" line. */
        fun parseProcStat(line: String): LongArray? {
            val p = line.trim().split(Regex("\\s+"))
            if (p.size < 5 || p[0] != "cpu") return null
            val v = p.drop(1).take(8).map { it.toLongOrNull() ?: return null }
            return longArrayOf(v.sum(), v[3] + (v.getOrNull(4) ?: 0))
        }

        fun busyPercent(prev: LongArray, cur: LongArray): Double? {
            val total = cur[0] - prev[0]
            if (total <= 0) return null
            return ((total - (cur[1] - prev[1])) * 100.0 / total).coerceIn(0.0, 100.0)
        }
    }
}
