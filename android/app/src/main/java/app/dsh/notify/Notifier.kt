package app.dsh.notify

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/** Builds the channels, the status island and the per-session notifications. */
class Notifier(private val context: Context) {

    companion object {
        const val TAG = "DshNotify"
        const val CH_ATTENTION = "dsh_attention"
        const val CH_COMPLETE = "dsh_complete"
        const val CH_SERVICE = "dsh_service"
        const val CH_ISLAND = "dsh_island"
        const val SERVICE_ID = 1001

        private const val PROMOTED_EXTRA = "android.requestPromotedOngoing"
        private const val POST_GAP_MS = 600L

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
            // The island lives on its own channel: a channel's importance can never be raised
            // after creation, and promotion requires something above IMPORTANCE_MIN.
            val island = NotificationChannel(CH_ISLAND, context.getString(R.string.island_channel_name), NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = context.getString(R.string.island_channel_desc)
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
            manager.createNotificationChannels(listOf(attention, complete, service, island))
        }

        /** Whether this device would actually draw the notification as a live update. */
        fun canPromote(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < 36) return false
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (!manager.areNotificationsEnabled()) return false
            val channel = manager.getNotificationChannel(CH_ISLAND)
            if (channel != null && channel.importance <= NotificationManager.IMPORTANCE_MIN) return false
            return manager.canPostPromotedNotifications()
        }

        fun openAppIntent(context: Context, sessionId: String? = null, panel: String? = null): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                if (sessionId != null) putExtra("dsh_session", sessionId)
                if (panel != null) putExtra("dsh_panel", panel)
            }
            val request = when {
                sessionId != null -> sessionId.hashCode()
                panel != null -> panel.hashCode()
                else -> 0
            }
            return PendingIntent.getActivity(
                context,
                request,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /** Host shown in the offline body; the port is noise there. */
        fun hostOf(baseUrl: String?): String {
            if (baseUrl == null) return "DSH"
            return try {
                Uri.parse(baseUrl).host ?: "DSH"
            } catch (_: Exception) {
                "DSH"
            }
        }
    }

    private val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val settings by lazy { Settings(context) }
    private val handler = Handler(Looper.getMainLooper())
    private val postLock = Any()
    private var lastPostAt = 0L
    private var pendingPost: (() -> Unit)? = null

    // ---------------------------------------------------------------- per-session notifications

    fun onNotify(event: PushEvent, allowInForeground: Boolean = false) {
        val attention = event.kind in setOf("question", "approval", "plan-review")
        if (attention) {
            if (!settings.perSessionAlert) {
                Log.i(TAG, "SKIP reason=per-session-off session=${event.sessionId}")
                return
            }
            if (settings.quietNow()) {
                Log.i(TAG, "SKIP reason=quiet session=${event.sessionId}")
                return
            }
        } else if (event.kind == "done") {
            if (!settings.doneNotify) {
                Log.i(TAG, "SKIP reason=done-notify-off session=${event.sessionId}")
                return
            }
        } else {
            return
        }
        if (!allowInForeground && foreground) {
            Log.i(TAG, "SUPPRESS foreground session=${event.sessionId} kind=${event.kind}")
            return
        }
        ensureChannels(context)
        val label = IslandRegistry.labelText(event.title).ifBlank { context.getString(R.string.session_fallback) }
        val notification = if (attention) {
            attention(event.kind, event.sessionId, label, event.summary)
        } else {
            complete(event.sessionId, label)
        }
        val id = event.sessionId.hashCode()
        try {
            manager.notify(event.sessionId, id, notification)
            Log.i(TAG, "SHOW id=$id kind=${event.kind} session=${event.sessionId}")
        } catch (error: SecurityException) {
            Log.w(TAG, "SHOW failed: notifications not permitted", error)
        }
    }

    fun showTest() {
        ensureChannels(context)
        onNotify(
            PushEvent(
                seq = 0,
                timeMs = System.currentTimeMillis(),
                kind = "approval",
                sessionId = "test-session",
                title = context.getString(R.string.test_notification),
                summary = context.getString(R.string.notify_approval_hint),
            ),
            allowInForeground = true,
        )
    }

    private fun attention(kind: String, sessionId: String, title: String, summary: String): Notification {
        val text = when (kind) {
            "approval" -> context.getString(R.string.notify_approval_title, title)
            "plan-review" -> context.getString(R.string.notify_plan_title, title)
            else -> context.getString(R.string.notify_question_title, title)
        }
        val hint = summary.ifBlank { hintFor(kind) }
        return base(CH_ATTENTION)
            .setContentTitle(text)
            .setContentText(hint)
            .setStyle(Notification.BigTextStyle().bigText("$text\n$hint"))
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setPriority(Notification.PRIORITY_HIGH)
            .setDefaults(Notification.DEFAULT_SOUND or Notification.DEFAULT_VIBRATE)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context, sessionId))
            .build()
    }

    private fun complete(sessionId: String, title: String): Notification =
        base(CH_COMPLETE)
            .setContentTitle(context.getString(R.string.notify_done_title, title))
            .setContentText(context.getString(R.string.notify_done_text))
            .setCategory(Notification.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context, sessionId))
            .build()

    private fun hintFor(kind: String): String = when (kind) {
        "approval" -> context.getString(R.string.notify_approval_hint)
        "plan-review" -> context.getString(R.string.notify_plan_hint)
        else -> context.getString(R.string.notify_question_hint)
    }

    // ---------------------------------------------------------------- status island

    /** Old, minimal foreground notice used when the island is switched off. */
    fun serviceFallbackNotification(): Notification = run {
        ensureChannels(context)
        Notification.Builder(context, CH_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_dsh)
            .setContentTitle(context.getString(R.string.service_title))
            .setContentText(context.getString(R.string.service_text))
            .setOngoing(true)
            .setContentIntent(openAppIntent(context))
            .build()
    }

    /** Reposts the minimal foreground notice when the island is off. */
    fun showServiceFallback() {
        try {
            manager.notify(SERVICE_ID, serviceFallbackNotification())
        } catch (error: SecurityException) {
            Log.w(TAG, "SERVICE failed: notifications not permitted", error)
        }
    }

    /** The fixed-id (1001) ongoing notification that is the island; also the foreground-service notice. */
    fun islandNotification(model: IslandModel, connected: Boolean, host: String): Notification {
        ensureChannels(context)
        val chip = IslandText.chip(context, model)
        val title = IslandText.title(context, model)
        val body = IslandText.body(context, model, host)
        val expanded = IslandText.expanded(context, model)
        val whenMs = when (model.overall) {
            Overall.AWAITING -> model.earliestWaiting?.sinceMs ?: System.currentTimeMillis()
            Overall.RUNNING -> model.slowestRunning?.sinceMs ?: System.currentTimeMillis()
            Overall.OFFLINE -> System.currentTimeMillis()
            Overall.DONE, Overall.ERROR -> System.currentTimeMillis()
            Overall.IDLE -> 0L
        }
        val chronometer = model.overall == Overall.RUNNING
        val showWhen = model.overall != Overall.IDLE

        val builder = Notification.Builder(context, CH_ISLAND)
            .setSmallIcon(iconFor(model.overall))
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(expanded.ifEmpty { body }))
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(if (settings.hideOnLock) Notification.VISIBILITY_PRIVATE else Notification.VISIBILITY_PUBLIC)
            .setShowWhen(showWhen)
            .setWhen(if (showWhen) whenMs else 0L)
            .setUsesChronometer(chronometer)
            .setContentIntent(contentIntent(model))
            .setDeleteIntent(swipeIntent())

        primaryAction(model)?.let { (label, intent) ->
            @Suppress("DEPRECATION")
            builder.addAction(0, label, intent)
        }
        if (model.overall == Overall.AWAITING && model.awaitingCount >= 2) {
            @Suppress("DEPRECATION")
            builder.addAction(0, context.getString(R.string.island_action_all), openAppIntent(context))
        }

        if (Build.VERSION.SDK_INT >= 36 && canPromote(context)) {
            builder.addExtras(Bundle().apply { putBoolean(PROMOTED_EXTRA, true) })
        }
        if (Build.VERSION.SDK_INT >= 36) {
            chip?.let { builder.setShortCriticalText(it) }
        }
        if (settings.hideOnLock) {
            builder.setPublicVersion(publicVersion(model, chip))
        }
        return builder.build()
    }

    /** Posts (or updates in place) the island; updates are coalesced to one per 600 ms. */
    fun showIsland(model: IslandModel, connected: Boolean, host: String) {
        synchronized(postLock) {
            val elapsed = SystemClock.elapsedRealtime() - lastPostAt
            if (elapsed in 0 until POST_GAP_MS) {
                pendingPost = { postIsland(model, connected, host) }
                handler.removeCallbacksAndMessages(null)
                handler.postDelayed({ takePending()?.invoke() }, POST_GAP_MS - elapsed)
                Log.i(TAG, "SKIP reason=throttle state=${model.overall}")
                return
            }
            postIsland(model, connected, host)
        }
    }

    private fun takePending(): (() -> Unit)? = synchronized(postLock) {
        val block = pendingPost
        pendingPost = null
        block
    }

    private fun postIsland(model: IslandModel, connected: Boolean, host: String) {
        val notification = islandNotification(model, connected, host)
        try {
            manager.notify(SERVICE_ID, notification)
            lastPostAt = SystemClock.elapsedRealtime()
            Log.i(
                TAG,
                "ISLAND state=${model.overall} awaiting=${model.awaitingCount} running=${model.runningCount} " +
                    "done=${model.doneCount} chip=${IslandText.chip(context, model) ?: "-"}",
            )
        } catch (error: SecurityException) {
            Log.w(TAG, "ISLAND failed: notifications not permitted", error)
        }
    }

    private fun publicVersion(model: IslandModel, chip: String?): Notification {
        val builder = Notification.Builder(context, CH_ISLAND)
            .setSmallIcon(iconFor(model.overall))
            .setContentTitle(IslandText.publicTitle(context, model))
            .setContentText(IslandText.publicBody(context, model))
            .setStyle(Notification.BigTextStyle().bigText(IslandText.publicBody(context, model)))
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(model.overall != Overall.IDLE)
            .setWhen(System.currentTimeMillis())
            .setContentIntent(openAppIntent(context, panel = "gear"))
        if (Build.VERSION.SDK_INT >= 36) chip?.let { builder.setShortCriticalText(it) }
        return builder.build()
    }

    private fun contentIntent(model: IslandModel): PendingIntent = when (model.overall) {
        Overall.OFFLINE -> openAppIntent(context, panel = "gear")
        Overall.IDLE -> openAppIntent(context)
        else -> model.primary?.let { openAppIntent(context, it.sessionId) } ?: openAppIntent(context)
    }

    private fun primaryAction(model: IslandModel): Pair<String, PendingIntent>? = when (model.overall) {
        Overall.OFFLINE -> context.getString(R.string.island_action_reconnect) to reconnectIntent()
        Overall.IDLE -> context.getString(R.string.island_action_open) to openAppIntent(context)
        Overall.AWAITING -> {
            val label = when (model.primary?.kind) {
                RowKind.APPROVAL -> context.getString(R.string.island_action_approve)
                else -> context.getString(R.string.island_action_answer)
            }
            label to (model.primary?.let { openAppIntent(context, it.sessionId) } ?: openAppIntent(context))
        }
        Overall.RUNNING, Overall.DONE, Overall.ERROR ->
            context.getString(R.string.island_action_view) to
                (model.primary?.let { openAppIntent(context, it.sessionId) } ?: openAppIntent(context))
    }

    private fun reconnectIntent(): PendingIntent = PendingIntent.getService(
        context,
        20,
        Intent(context, NotifyService::class.java).setAction(NotifyService.ACTION_RECONNECT),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun swipeIntent(): PendingIntent = PendingIntent.getBroadcast(
        context,
        30,
        Intent(context, IslandSwipeReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun iconFor(overall: Overall): Int = when (overall) {
        Overall.AWAITING -> R.drawable.ic_island_awaiting
        Overall.RUNNING -> R.drawable.ic_island_running
        Overall.DONE -> R.drawable.ic_island_done
        Overall.ERROR -> R.drawable.ic_island_error
        Overall.OFFLINE -> R.drawable.ic_island_offline
        Overall.IDLE -> R.drawable.ic_island_idle
    }

    private fun base(channel: String): Notification.Builder =
        Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_dsh)
            .setShowWhen(true)
            .setWhen(System.currentTimeMillis())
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

/** Reports a swiped-away island so the service can put it back. */
class IslandSwipeReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Log.i(Notifier.TAG, "ISLAND swiped")
        NotifyService.requestRepost(context)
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
