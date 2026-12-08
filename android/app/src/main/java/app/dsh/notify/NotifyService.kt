package app.dsh.notify

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/** Keeps the push connection alive while the app is in the background. */
class NotifyService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var push: DshPushClient? = null

    override fun onCreate() {
        super.onCreate()
        Notifier.ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification: Notification = Notification.Builder(this, Notifier.CH_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_dsh)
            .setContentTitle(getString(R.string.service_title))
            .setContentText(getString(R.string.service_text))
            .setOngoing(true)
            .setContentIntent(Notifier.openAppIntent(this))
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(Notifier.SERVICE_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(Notifier.SERVICE_ID, notification)
        }
        applyWakeLock()
        connectPush()
        return START_STICKY
    }

    private fun connectPush() {
        val base = Settings(this).baseUrl ?: return
        if (push != null) return
        push = DshPushClient(this, base, Settings(this).pushKey).also { it.start() }
    }

    private fun applyWakeLock() {
        val wanted = Settings(this).keepAwake
        if (wanted && wakeLock == null) {
            val power = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dsh-notifier:keep-awake").apply {
                setReferenceCounted(false)
                acquire()
            }
        } else if (!wanted) {
            wakeLock?.takeIf { it.isHeld }?.release()
            wakeLock = null
        }
    }

    override fun onDestroy() {
        push?.stop()
        push = null
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
