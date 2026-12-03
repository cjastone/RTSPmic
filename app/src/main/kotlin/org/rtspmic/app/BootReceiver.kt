package org.rtspmic.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Resumes monitoring after a reboot (if the user enabled "Start after reboot") or after the app was
 * updated while it was running. Android may refuse to start a microphone service in the background
 * (Android 14+): that is detected and turned into a "Tap to resume" notice instead of silently failing.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val log = AppRuntime.log
        val cfg = AppRuntime.config
        val action = intent.action
        val shouldStart = when (action) {
            Intent.ACTION_BOOT_COMPLETED -> cfg.load().startAfterReboot
            Intent.ACTION_MY_PACKAGE_REPLACED -> cfg.wantRunning
            else -> return
        }
        log.i("Boot", "Received $action; resume monitoring = $shouldStart")
        if (!shouldStart) return
        if (!PermissionManager(context, cfg).isMicrophoneGranted()) {
            Notices.post(context, Notices.ID_ATTENTION, "Microphone permission needed", "Open RTSPmic and allow microphone access to resume monitoring.")
            return
        }
        try {
            MonitoringService.start(context, if (action == Intent.ACTION_BOOT_COMPLETED) "boot" else "app updated")
        } catch (e: Exception) {
            // e.g. ForegroundServiceStartNotAllowedException on Android 12+ when started from the background
            log.w("Boot", "Android refused to start the service from the background: ${e.javaClass.simpleName}")
            Notices.post(context, Notices.ID_ATTENTION, "Tap to resume monitoring", "Android does not allow RTSPmic to start the microphone by itself here. Tap to open it and resume.")
        }
    }
}
