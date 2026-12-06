package org.rtspmic.app

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings

/** Plain-English explanation of every permission and special setting, with the current status. */
class PermissionsActivity : BaseActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = getString(R.string.title_permissions)
    }

    override fun onResume() {
        super.onResume()
        build()
    }

    private fun build() {
        val entries = PermissionManager(this, AppRuntime.config).entries()
        show(ui.screen(title = getString(R.string.title_permissions), onBack = { finish() }) {
            with(ui) {
                card {
                    body("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}")
                    help("RTSPmic asks for as little as possible: no location, contacts, camera, phone, Bluetooth or storage access. Each item below says what it does, why it is needed and what happens without it.")
                }
                for (e in entries) {
                    // A warning that is fixed in an Android setting opens that setting when the card is tapped.
                    val fix: (() -> Unit)? = if (e.ok) null else when (e.id) {
                        "microphone" -> ::openAppSettings
                        "notifications" -> if (Build.VERSION.SDK_INT >= 26) ::openNotifications else ::openAppSettings
                        "battery" -> ::openBattery
                        else -> null
                    }
                    val c = card {
                        cardTitle(e.title)
                        val chip = statusChip(top = 8)
                        chip.set(e.status + if (e.optional) "  ·  optional" else "  ·  required", color(if (e.ok) R.color.state_streaming else R.color.state_error))
                        if (fix != null) help("Tap this card to open the Android setting.")
                        help("Type: ${e.kind}")
                        fact("What it allows", e.what)
                        fact("Why it is needed", e.why)
                        fact("If it is denied", e.ifDenied)
                        fact("On your Android version", e.versionNotes)
                        fact("Can it be removed later?", e.revocable)
                    }
                    tappable(c, 20, fix)
                }
                section("Fix problems")
                card {
                    button("Open this app's system settings") { openAppSettings() }
                    button("Battery optimisation settings") { openBattery() }
                    if (Build.VERSION.SDK_INT >= 26) button("Notification settings") { openNotifications() }
                }
                section("Things Android does not let any app overcome")
                card {
                    body(
                        "Force-stopping the app (Settings > Apps > Force stop) ends monitoring until you open the app again.\n\n" +
                            "If you take the microphone permission away, Android closes the app; monitoring cannot continue until you allow it again.\n\n" +
                            "Some manufacturers (Samsung, Xiaomi, Huawei, OnePlus, Oppo...) add their own battery managers that can stop apps despite the exemption. On Samsung phones: Settings > Battery > Background usage limits > Never sleeping apps > add RTSPmic.\n\n" +
                            "Android 14 and newer do not allow a microphone service to start by itself after a reboot; you will get a \"Tap to resume\" notification instead.\n\n" +
                            "Another app using the microphone (a phone call, a voice assistant) can silence or take over the input; RTSPmic detects this and recovers when the microphone is free again.\n\n" +
                            "Android 11 and newer remove permissions from apps that are not opened for months. Turn off \"Remove permissions if app isn't used\" in this app's system settings, or open the app now and then."
                    )
                }
            }
        })
    }

    private fun openAppSettings() = startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))

    private fun openBattery() {
        try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (e: Exception) { openAppSettings() }
    }

    @android.annotation.TargetApi(26)
    private fun openNotifications() {
        startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
    }
}
