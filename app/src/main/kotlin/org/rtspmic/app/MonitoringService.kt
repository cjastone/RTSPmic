package org.rtspmic.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import org.rtspmic.core.util.ServiceState

/**
 * The persistent microphone foreground service. It only hosts the [Engine]; all logic lives there so
 * it can be restarted or reconfigured without Android lifecycle entanglement.
 */
class MonitoringService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var engine: Engine? = null
    private var lastNotificationKey = ""
    private var lastNotificationAt = 0L
    private var refreshPending = false
    private var inForeground = false

    override fun onCreate() {
        super.onCreate()
        createChannels(this)
        AppRuntime.log.i(TAG, "Service created")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val log = AppRuntime.log
        val cfg = AppRuntime.config
        if (intent?.action == ACTION_STOP) {
            log.i(TAG, "Stop requested")
            cfg.wantRunning = false
            shutdownEngine(userInitiated = true)
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }
        val restartedBySystem = intent == null
        log.i(TAG, "Service start command (${if (restartedBySystem) "restart by Android" else intent?.getStringExtra(EXTRA_REASON) ?: "start"})")

        if (!PermissionManager(this, cfg).isMicrophoneGranted()) {
            // Starting a microphone-type foreground service without the permission is refused by Android 14+.
            log.w(TAG, "Not starting: microphone permission is missing")
            Notices.post(this, Notices.ID_ATTENTION, "Microphone permission needed", "Open RTSPmic and allow microphone access to resume monitoring.")
            stopSelf()
            return START_NOT_STICKY
        }
        if (!inForeground) {
            if (!enterForeground(buildNotification(null))) {
                log.e(TAG, "Android refused to start the microphone foreground service from the background")
                Notices.post(
                    this, Notices.ID_ATTENTION, "Tap to resume monitoring",
                    "Android does not allow the microphone to be started automatically here. Tap to open RTSPmic and resume."
                )
                stopSelf()
                return START_NOT_STICKY
            }
            inForeground = true
        }
        cfg.wantRunning = true
        Notices.cancel(this, Notices.ID_ATTENTION)
        if (engine == null) {
            val e = Engine(this, cfg, log, AppRuntime.devices) { scheduleNotificationRefresh() }
            engine = e
            AppRuntime.engine = e
            e.start()
        } else {
            engine?.start()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        AppRuntime.log.i(TAG, "Service destroyed")
        main.removeCallbacksAndMessages(null)
        shutdownEngine(userInitiated = false)
        super.onDestroy()
    }

    private fun shutdownEngine(userInitiated: Boolean) {
        val e = engine ?: return
        engine = null
        if (AppRuntime.engine === e) AppRuntime.engine = null
        e.stop(userInitiated)
    }

    private fun enterForeground(n: Notification): Boolean = try {
        // The 'microphone' service type exists from Android 11 (API 30); Android 10 and older take no type.
        if (Build.VERSION.SDK_INT >= 30) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(NOTIFICATION_ID, n)
        true
    } catch (t: Throwable) {
        AppRuntime.log.e(TAG, "startForeground failed", t)
        false
    }

    private fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        inForeground = false
    }

    /** Throttled: at most one notification update per second, and only when the text changed. */
    private fun scheduleNotificationRefresh() {
        if (refreshPending) return
        refreshPending = true
        val wait = (1000 - (System.currentTimeMillis() - lastNotificationAt)).coerceAtLeast(0)
        main.postDelayed({
            refreshPending = false
            val snap = engine?.snapshot() ?: return@postDelayed
            val n = buildNotification(snap)
            val key = n.extras.getCharSequence(Notification.EXTRA_TITLE).toString() + n.extras.getCharSequence(Notification.EXTRA_TEXT)
            if (key != lastNotificationKey && inForeground) {
                lastNotificationKey = key
                lastNotificationAt = System.currentTimeMillis()
                (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, n)
            }
        }, wait)
    }

    private fun buildNotification(s: StatusSnapshot?): Notification {
        val title = when (s?.state) {
            null, ServiceState.STARTING -> "RTSPmic: starting"
            ServiceState.STREAMING -> "RTSPmic: streaming"
            ServiceState.RECOVERING -> "RTSPmic: recovering"
            ServiceState.ERROR -> "RTSPmic: problem"
            ServiceState.STOPPED -> "RTSPmic: stopped"
        }
        val text = when {
            s == null -> "Starting microphone and servers"
            s.state == ServiceState.STREAMING -> (s.rtspUrl ?: s.httpUrl ?: "") + "\n${s.rtspClients.size} RTSP, ${s.httpClients.size} HTTP"
            else -> s.stateDetail
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, MonitoringService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        @Suppress("DEPRECATION")
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this).setPriority(Notification.PRIORITY_LOW)
        return b.setSmallIcon(R.drawable.ic_notification)
            .setColor(0xFF80AB3F.toInt())
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text)) // expanded view shows both lines
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_notification), "Stop", stop).build())
            .build()
    }

    companion object {
        private const val TAG = "Service"
        const val ACTION_START = "org.rtspmic.action.START"
        const val ACTION_STOP = "org.rtspmic.action.STOP"
        const val EXTRA_REASON = "reason"
        const val CHANNEL_ID = "monitoring"
        const val CHANNEL_ATTENTION = "attention"
        const val NOTIFICATION_ID = 1

        fun createChannels(ctx: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Monitoring status", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while the microphone is being monitored"
                    setShowBadge(false)
                }
            )
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ATTENTION, "Needs your attention", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Shown when monitoring could not resume by itself"
                }
            )
        }

        /** Starts the foreground service. Throws if Android refuses (app in the background on newer versions). */
        fun start(ctx: Context, reason: String) {
            val i = Intent(ctx, MonitoringService::class.java).setAction(ACTION_START).putExtra(EXTRA_REASON, reason)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, MonitoringService::class.java).setAction(ACTION_STOP))
        }
    }
}

/** Notices that need the user to act (separate channel from the permanent status notification). */
object Notices {
    const val ID_ATTENTION = 2

    fun post(ctx: Context, id: Int, title: String, text: String) {
        try {
            MonitoringService.createChannels(ctx)
            val open = PendingIntent.getActivity(
                ctx, 2, Intent(ctx, MainActivity::class.java).putExtra(MainActivity.EXTRA_RESUME, true),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            @Suppress("DEPRECATION")
            val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(ctx, MonitoringService.CHANNEL_ATTENTION) else Notification.Builder(ctx)
            val n = b.setSmallIcon(R.drawable.ic_notification).setColor(0xFF80AB3F.toInt()).setContentTitle(title).setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text)).setContentIntent(open).setAutoCancel(true).build()
            (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(id, n)
        } catch (e: Exception) {
            AppRuntime.log.w("Notices", "Could not show notice '$title': ${e.message}")
        }
    }

    fun cancel(ctx: Context, id: Int) {
        (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(id)
    }
}
