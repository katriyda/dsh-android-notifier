package app.dsh.notify

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log

/** Builds the three channels and posts per-session notifications. */
class Notifier(private val context: Context) {

    companion object {
        const val TAG = "DshNotify"
        const val CH_ATTENTION = "dsh_attention"
        const val CH_COMPLETE = "dsh_complete"
        const val CH_SERVICE = "dsh_service"
        const val SERVICE_ID = 1001

        @Volatile
        var foreground = false

        @Volatile
        private var channelsReady = false

        fun ensureChannels(context: Context) {
            if (channelsReady) return
            synchronized(this) {
                if (channelsReady) return
                createChannels(context)
                channelsReady = true
            }
        }

        private fun createChannels(context: Context) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val attention = NotificationChannel(CH_ATTENTION, context.getString(R.string.channel_attention), NotificationManager.IMPORTANCE_HIGH).apply {
                description = context.getString(R.string.channel_attention_desc)
                enableVibration(true)
            }
            val complete = NotificationChannel(CH_COMPLETE, context.getString(R.string.channel_complete), NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = context.getString(R.string.channel_complete_desc)
                enableVibration(false)
            }
            val service = NotificationChannel(CH_SERVICE, context.getString(R.string.channel_service), NotificationManager.IMPORTANCE_LOW).apply {
                description = context.getString(R.string.channel_service_desc)
            }
            manager.createNotificationChannels(listOf(attention, complete, service))
        }

        fun openAppIntent(context: Context, sessionId: String? = null): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                if (sessionId != null) putExtra("dsh_session", sessionId)
            }
            return PendingIntent.getActivity(
                context,
                sessionId?.hashCode() ?: 0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
    }

    private val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    fun onNotify(kind: String, sessionId: String, title: String, allowInForeground: Boolean = false) {
        if (!allowInForeground && foreground) {
            Log.i(TAG, "SUPPRESS foreground session=$sessionId kind=$kind")
            return
        }
        ensureChannels(context)
        val label = title.ifBlank { context.getString(R.string.session_fallback) }
        val notification = when (kind) {
            "question", "approval", "plan-review" -> attention(kind, sessionId, label)
            else -> complete(sessionId, label)
        }
        val id = sessionId.hashCode()
        try {
            manager.notify(sessionId, id, notification)
            Log.i(TAG, "SHOW id=$id kind=$kind session=$sessionId")
        } catch (error: SecurityException) {
            Log.w(TAG, "SHOW failed: notifications not permitted", error)
        }
    }

    fun showTest() {
        ensureChannels(context)
        onNotify("done", "test-session", context.getString(R.string.test_notification), allowInForeground = true)
    }

    private fun attention(kind: String, sessionId: String, title: String): Notification {
        val text = when (kind) {
            "approval" -> context.getString(R.string.notify_approval_title, title)
            "plan-review" -> context.getString(R.string.notify_plan_title, title)
            else -> context.getString(R.string.notify_question_title, title)
        }
        val hint = hintFor(kind)
        return base(CH_ATTENTION)
            .setContentTitle(text)
            .setContentText(hint)
            .setStyle(Notification.BigTextStyle().bigText("$text\n$hint"))
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setPriority(Notification.PRIORITY_HIGH)
            .setDefaults(Notification.DEFAULT_SOUND or Notification.DEFAULT_VIBRATE)
            .setAutoCancel(true)
            .setContentIntent(openIntent(sessionId))
            .build()
    }

    private fun complete(sessionId: String, title: String): Notification =
        base(CH_COMPLETE)
            .setContentTitle(context.getString(R.string.notify_done_title, title))
            .setContentText(context.getString(R.string.notify_done_text))
            .setCategory(Notification.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(openIntent(sessionId))
            .build()

    private fun hintFor(kind: String): String = when (kind) {
        "approval" -> context.getString(R.string.notify_approval_hint)
        "plan-review" -> context.getString(R.string.notify_plan_hint)
        else -> context.getString(R.string.notify_question_hint)
    }

    private fun base(channel: String): Notification.Builder =
        Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_dsh)
            .setShowWhen(true)
            .setWhen(System.currentTimeMillis())

    private fun openIntent(sessionId: String): PendingIntent = openAppIntent(context, sessionId)
}

/** Mirrors the Activity lifecycle for foreground suppression. */
object AppVisibility {
    @Volatile
    private var count = 0

    fun onActivityResumed() {
        count += 1
        Notifier.foreground = count > 0
    }

    fun onActivityPaused() {
        count = (count - 1).coerceAtLeast(0)
        Notifier.foreground = count > 0
    }
}

/** Asks for the notification permission once; the system stops showing the prompt anyway. */
internal fun Activity.ensureNotificationPermission() {
    if (android.os.Build.VERSION.SDK_INT < 33) return
    val settings = Settings(this)
    if (settings.notificationsAsked) return
    settings.notificationsAsked = true
    if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED) return
    requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
}
