package org.rtspmic.app

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager

/** One row of the "Permissions and compatibility" screen. All text is plain English, tuned to the running Android version. */
data class PermissionEntry(
    val id: String,
    val title: String,
    /** What it allows. */
    val what: String,
    /** Why this app needs it. */
    val why: String,
    /** What stops working if it is denied or removed. */
    val ifDenied: String,
    val optional: Boolean,
    /** "Runtime permission", "Normal permission", "System setting". */
    val kind: String,
    /** How this differs between Android versions. */
    val versionNotes: String,
    /** Can the user take it away later, and what then. */
    val revocable: String,
    val status: String,
    val ok: Boolean
)

class PermissionManager(private val context: Context, private val cfg: ConfigurationManager?) {

    fun isMicrophoneGranted() = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun isNotificationAllowed(): Boolean {
        if (Build.VERSION.SDK_INT >= 33) return context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return nm.areNotificationsEnabled()
    }

    fun isIgnoringBatteryOptimisation(): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    /** True when asking again would show no dialog because the user chose "don't ask again" (or Android stopped asking). */
    fun microphonePermanentlyDenied(activity: android.app.Activity): Boolean =
        !isMicrophoneGranted() && (cfg?.permissionAsked(Manifest.permission.RECORD_AUDIO) ?: 0) > 0 &&
            !activity.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)

    fun entries(): List<PermissionEntry> {
        val sdk = Build.VERSION.SDK_INT
        val c = cfg?.load() ?: AppConfig()
        val list = ArrayList<PermissionEntry>()

        list += PermissionEntry(
            id = "microphone", title = "Microphone access",
            what = "Allows the app to capture audio from your phone's microphone.",
            why = "This is the whole purpose of the app: it turns the microphone into a network audio source.",
            ifDenied = "Audio streaming cannot run at all. The app will show an error and will not keep retrying.",
            optional = false, kind = "Runtime permission (Android asks you with a pop-up)",
            versionNotes = when {
                sdk >= 30 -> "Android 11 and newer offer \"Only this time\" and automatically remove permissions from apps that go unused for months. " +
                    "Choose \"While using the app\" or \"Allow\", and for an unattended phone turn off \"Remove permissions if app isn't used\" in this app's system settings."
                sdk >= 29 -> "Android 10 only lets the microphone be used while the app is visible or running its notification service; this app uses the notification service."
                else -> "Android 7-9: asked once with a pop-up; no extra restrictions apply to the foreground service."
            } + if (sdk >= 34) " Android 14+ also refuses to start microphone services from the background, which affects restart after reboot (see below)." else "",
            revocable = "Yes, any time in system Settings > Apps > RTSPmic > Permissions. Android then closes the app; when it restarts the service reports " +
                "\"Microphone permission is missing\" instead of capturing, and resumes automatically once you grant it again.",
            status = if (isMicrophoneGranted()) "Granted" else "Not granted", ok = isMicrophoneGranted()
        )

        list += PermissionEntry(
            id = "notifications", title = "Show notifications",
            what = "Allows the app to show its \"monitoring is running\" notification.",
            why = "Android makes any app that records audio in the background run as a \"foreground service\", which must have a notification. This permission only controls whether that notification is shown to you; it is not needed for recording to work. The notification also shows status and a Stop button.",
            ifDenied = if (sdk >= 33) "Monitoring works exactly the same. You just won't see the notification or its Stop button (Android still lists the app under \"Active apps\" in the notification shade), and the \"Tap to resume\" notice after a reboot cannot be shown."
            else "Monitoring works exactly the same. Before Android 13, Android shows the monitoring notification even if you switch the app's notifications off, but other notices (such as \"Tap to resume\" after a reboot) are hidden.",
            optional = true,
            kind = if (sdk >= 33) "Runtime permission (Android 13+)" else "System setting (allowed by default before Android 13)",
            versionNotes = if (sdk >= 33) "Android 13+ asks with a pop-up, requested once when you first start monitoring."
            else "Android 7-12 allow notifications by default; you can switch them off in system Settings > Notifications.",
            revocable = "Yes, any time. Nothing else is affected.",
            status = if (isNotificationAllowed()) "Allowed" else "Blocked", ok = isNotificationAllowed()
        )

        list += PermissionEntry(
            id = "network", title = "Network access and Wi-Fi status",
            what = "Lets the app open its RTSP and HTTP server ports and notice when Wi-Fi disconnects, reconnects or changes address." +
                if (sdk < 29) " On Android 7-9 it also lets the app read how strong the Wi-Fi signal is." else "",
            why = "Without it nothing could connect to the microphone, and the app could not recover after a Wi-Fi outage." +
                if (sdk < 29) " The signal strength is only shown as a \"Wi-Fi signal\" figure in the web page's phone status; Android 10 and newer provide it without a permission, but Android 7-9 only give it to apps that hold the \"view Wi-Fi connections\" permission." else "",
            ifDenied = "Not applicable: Android grants these automatically at install time and does not let you revoke them (some manufacturers add a separate 'allow data' switch for mobile data).",
            optional = false, kind = "Normal permissions (granted automatically at install)",
            versionNotes = if (sdk < 29) "Android 7-9: also uses \"view Wi-Fi connections\" (granted automatically) for the signal strength only. The app still does not request location, and does not read the Wi-Fi name; it never connects out to the internet."
            else "Same on all versions. The app does not request location, Wi-Fi name or any other Wi-Fi details; it never connects out to the internet.",
            revocable = "No.", status = "Granted automatically", ok = true
        )

        val lock = if (c.keepAwake) "ON" else "OFF"
        list += PermissionEntry(
            id = "wakelock", title = "Keep device awake (currently $lock)",
            what = "Helps prevent Android from suspending audio streaming and Wi-Fi while the screen is off.",
            why = "Without it some phones put the CPU or Wi-Fi to sleep and the audio stream stutters or stops after a while.",
            ifDenied = "If you turn this setting off, streaming may be suspended while the phone idles. Power use rises slightly when it is on, which matters little for a phone that stays plugged in.",
            optional = true, kind = "Normal permission + a setting you control in Settings > Operation",
            versionNotes = "All versions. On Android 12+ the Wi-Fi part is best effort: the system may ignore it when the screen is off, but the CPU lock still applies.",
            revocable = "The permission cannot be revoked; the behaviour is controlled by the setting.",
            status = if (c.keepAwake) "Enabled in settings" else "Disabled in settings", ok = c.keepAwake
        )

        list += PermissionEntry(
            id = "foreground", title = "Run in the background (foreground service)",
            what = "Lets monitoring continue with the screen off, the phone locked or the app closed.",
            why = "Android only allows continuous microphone use in the background through a visible foreground service.",
            ifDenied = "Not applicable: granted automatically. A running service can still be stopped by the user (Stop button, 'Active apps' list) or killed by aggressive manufacturer battery managers.",
            optional = false, kind = "Normal permissions (granted automatically)",
            versionNotes = when {
                sdk >= 34 -> "Android 14+: a separate 'microphone' service type is required and the service may only be STARTED while the app is visible; it cannot be started from the background."
                sdk >= 28 -> "Android 9+: a dedicated foreground-service permission is declared."
                sdk >= 26 -> "Android 8+: background services are stopped soon after the app closes unless they are foreground services."
                else -> "Android 7: no special restrictions; the foreground notification still makes the service far less likely to be killed."
            },
            revocable = "No. Force-stopping the app in system Settings ends the service and nothing can restart it until you open the app again.",
            status = "Granted automatically", ok = true
        )

        val reboot = when {
            sdk >= 34 -> "Android ${sdkName(sdk)} does NOT allow apps to start microphone services right after boot. The app posts a \"Tap to resume monitoring\" notification instead (if notifications are allowed) and you need to tap it once."
            sdk >= 31 -> "Android 12/13: starting after reboot is allowed, but Android may still stop it on phones with strict battery managers."
            else -> "Android 7-11: the service can start automatically after reboot, but only after the phone has been unlocked once (the storage is encrypted until then)."
        }
        list += PermissionEntry(
            id = "boot", title = "Start after reboot (currently ${if (c.startAfterReboot) "ON" else "OFF"})",
            what = "Allows the app to try to resume monitoring after your phone restarts.",
            why = "A permanently-installed bird microphone should come back by itself after a power cut.",
            ifDenied = "After a reboot nothing happens until you open the app and press Start.",
            optional = true, kind = "Normal permission + a setting you control in Settings > Operation",
            versionNotes = reboot + " The phone must also have been unlocked once after boot on Android 7-11 where it uses encrypted storage.",
            revocable = "The permission cannot be revoked; switch the setting off to disable.",
            status = if (c.startAfterReboot) "Enabled in settings" else "Disabled in settings", ok = c.startAfterReboot
        )

        val ign = isIgnoringBatteryOptimisation()
        list += PermissionEntry(
            id = "battery", title = "Battery optimisation exemption",
            what = "Android may restrict background activity to save battery. Excluding this app from battery optimisation can improve reliability during continuous operation.",
            why = "A phone that is permanently plugged in does not need battery saving, and Doze mode can delay network traffic or pause the service on some devices.",
            ifDenied = "Monitoring usually still works, but some manufacturers (Samsung, Xiaomi, Huawei, OnePlus...) may put the app to sleep after hours or days. This is optional and never requested automatically.",
            optional = true, kind = "System setting (the app does not hold a permission for this; you change it in Android's own settings)",
            versionNotes = "Android 7: Doze exists but a foreground service is mostly exempt. Android 8-14: foreground services are generally exempt from Doze, " +
                "but manufacturer 'sleeping apps' lists (e.g. Samsung Device care > Battery > Background usage limits) may still stop the app. Newer Android versions add 'App standby buckets' that also benefit from this exemption.",
            revocable = "Yes, you can change it any time in Settings > Battery. If it is reset, the app keeps running but is less protected.",
            status = if (ign) "Exempt (recommended)" else "Not exempt", ok = ign
        )
        return list
    }

    private fun sdkName(sdk: Int) = when (sdk) { 34 -> "14"; 35 -> "15"; 36 -> "16"; else -> "$sdk (API)" }
}
