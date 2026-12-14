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
        private const val TEST_SESSION_ID = "test-session"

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

            val island = NotificationChannel(CH_ISLAND, context.getString(R.string.island_channel_name), NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = context.getString(R.string.island_channel_desc)
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
            manager.createNotificationChannels(listOf(attention, complete, service, island))
        }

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

    fun showWait(projection: Projection, label: String, child: Boolean = false) {
        ensureChannels(context)
        val title = when {
            child -> context.getString(R.string.notify_child_title, label)
            projection.interaction == Interaction.APPROVAL -> context.getString(R.string.notify_approval_title, label)
            projection.interaction == Interaction.PLAN -> context.getString(R.string.notify_plan_title, label)
            else -> context.getString(R.string.notify_question_title, label)
        }
        val text = projection.summary.ifBlank { hintFor(projection.interaction, child) }
        val notification = base(CH_ATTENTION)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText("$title\n$text"))
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setPriority(Notification.PRIORITY_HIGH)
            .setDefaults(Notification.DEFAULT_SOUND or Notification.DEFAULT_VIBRATE)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context, projection.sessionId))
            .build()
        post(projection.sessionId, notification)
        Log.i(TAG, "SHOW wait session=${projection.sessionId} child=$child")
    }

    fun showFailure(projection: Projection, label: String) {
        ensureChannels(context)
        val title = context.getString(R.string.notify_failed_title, label)
        val text = projection.outcomeMessage.ifBlank { context.getString(R.string.notify_failed_hint) }
        val notification = base(CH_ATTENTION)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText("$title\n$text"))
            .setCategory(Notification.CATEGORY_ERROR)
            .setPriority(Notification.PRIORITY_HIGH)
            .setDefaults(Notification.DEFAULT_SOUND or Notification.DEFAULT_VIBRATE)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent(context, projection.sessionId))
            .build()
        post(projection.sessionId, notification)
        Log.i(TAG, "SHOW failure session=${projection.sessionId}")
    }

    fun showDone(projection: Projection, label: String) {
        ensureChannels(context)
        val notification = complete(projection.sessionId, label)
        post(projection.sessionId, notification)
        Log.i(TAG, "SHOW done session=${projection.sessionId}")
    }

    fun clearAttention(sessionId: String) {
        try {
            manager.cancel(sessionId, sessionId.hashCode())
        } catch (error: SecurityException) {
            Log.w(TAG, "CLEAR failed: notifications not permitted", error)
        }
    }

    fun reconcileAttention(activeWaitIds: Set<String>, retainedFailureIds: Set<String> = emptySet()) {
        var cancelled = 0
        try {
            for (active in manager.activeNotifications) {
                val tag = active.tag ?: continue
                if (active.notification.channelId != CH_ATTENTION) continue
                if (active.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) continue
                if (tag == TEST_SESSION_ID) continue
                if (tag in activeWaitIds || tag in retainedFailureIds) continue
                manager.cancel(tag, active.id)
                cancelled += 1
            }
        } catch (error: Exception) {
            Log.w(TAG, "CLEAR reconcile failed", error)
        }
        Log.i(TAG, "CLEAR reconcile removed=$cancelled")
    }

    fun showTest() {
        ensureChannels(context)
        val now = System.currentTimeMillis()
        val projection = Projection.unknown(TEST_SESSION_ID, context.getString(R.string.test_notification), 1L, now).copy(
            turn = Turn.OPEN,
            interaction = Interaction.APPROVAL,
            sinceMs = now,
            lastActivityMs = now,
            turnSeq = 1L,
            interactionSeq = 1L,
        )
        showWait(projection, context.getString(R.string.test_notification))
    }

    private fun post(sessionId: String, notification: Notification) {
        try {
            manager.notify(sessionId, sessionId.hashCode(), notification)
        } catch (error: SecurityException) {
            Log.w(TAG, "SHOW failed: notifications not permitted", error)
        }
    }

    private fun hintFor(interaction: Interaction, child: Boolean): String = when {
        child -> context.getString(R.string.island_hint_child_wait)
        interaction == Interaction.APPROVAL -> context.getString(R.string.notify_approval_hint)
        interaction == Interaction.PLAN -> context.getString(R.string.notify_plan_hint)
        else -> context.getString(R.string.notify_question_hint)
    }

    private fun complete(sessionId: String, title: String): Notification =
        base(CH_COMPLETE)
            .setContentTitle(context.getString(R.string.notify_done_title, title))
            .setContentText(context.getString(R.string.notify_done_text))
            .setCategory(Notification.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context, sessionId))
            .build()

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

    fun showServiceFallback() {
        try {
            manager.notify(SERVICE_ID, serviceFallbackNotification())
        } catch (error: SecurityException) {
            Log.w(TAG, "SERVICE failed: notifications not permitted", error)
        }
    }

    fun islandNotification(model: IslandModel, host: String): Notification {
        ensureChannels(context)
        val chip = IslandText.chip(context, model)
        val title = IslandText.title(context, model)
        val body = IslandText.body(context, model, host)
        val expanded = IslandText.expanded(context, model)
        val whenMs = syncTime(model)
        val chronometer = model.overall == Overall.RUNNING
        val showWhen = model.overall != Overall.IDLE

        val builder = Notification.Builder(context, CH_ISLAND)
            .setSmallIcon(iconFor(model))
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
        if (!model.demo && model.overall == Overall.AWAITING && model.awaitingCount >= 2) {
            @Suppress("DEPRECATION")
            builder.addAction(0, context.getString(R.string.island_action_all), openAppIntent(context))
        }

        if (Build.VERSION.SDK_INT >= 36 && canPromote(context) && model.overall != Overall.IDLE) {
            builder.addExtras(Bundle().apply { putBoolean(PROMOTED_EXTRA, true) })
        }
        if (Build.VERSION.SDK_INT >= 36) {
            chip?.let { builder.setShortCriticalText(it) }
        }
        if (settings.hideOnLock) {
            builder.setPublicVersion(publicVersion(model))
        }
        return builder.build()
    }

    private fun syncTime(model: IslandModel): Long {
        val now = System.currentTimeMillis()
        val sync = model.lastSyncAtMs.takeIf { it > 0L } ?: now
        if (model.link != Link.LIVE) return sync
        return when (model.overall) {
            Overall.AWAITING -> model.earliestWaiting?.sinceMs ?: sync
            Overall.RUNNING -> model.slowestRunning?.sinceMs ?: sync
            Overall.ERROR -> model.primary?.sinceMs ?: sync
            Overall.DONE -> model.primary?.sinceMs ?: sync
            Overall.UNKNOWN -> sync
            Overall.IDLE -> 0L
            Overall.OFFLINE -> sync
        }
    }

    fun showIsland(model: IslandModel, host: String) {
        synchronized(postLock) {
            val elapsed = SystemClock.elapsedRealtime() - lastPostAt
            if (elapsed in 0 until POST_GAP_MS) {
                pendingPost = { postIsland(model, host) }
                handler.removeCallbacksAndMessages(null)
                handler.postDelayed({ takePending()?.invoke() }, POST_GAP_MS - elapsed)
                Log.i(TAG, "SKIP reason=throttle state=${model.overall}")
                return
            }
            postIsland(model, host)
        }
    }

    private fun takePending(): (() -> Unit)? = synchronized(postLock) {
        val block = pendingPost
        pendingPost = null
        block
    }

    private fun postIsland(model: IslandModel, host: String) {
        val notification = islandNotification(model, host)
        try {
            manager.notify(SERVICE_ID, notification)
            lastPostAt = SystemClock.elapsedRealtime()
            Log.i(
                TAG,
                "ISLAND state=${model.overall} link=${model.link} awaiting=${model.awaitingCount} running=${model.runningCount} " +
                    "done=${model.doneCount} chip=${IslandText.chip(context, model) ?: "-"}",
            )
        } catch (error: SecurityException) {
            Log.w(TAG, "ISLAND failed: notifications not permitted", error)
        }
    }

    private fun publicVersion(model: IslandModel): Notification {
        val builder = Notification.Builder(context, CH_ISLAND)
            .setSmallIcon(iconFor(model))
            .setContentTitle(IslandText.publicTitle(context, model))
            .setContentText(IslandText.publicBody(context, model))
            .setStyle(Notification.BigTextStyle().bigText(IslandText.publicBody(context, model)))
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(model.overall != Overall.IDLE)
            .setWhen(syncTime(model))
            .setContentIntent(openAppIntent(context, panel = "gear"))
        val chip = IslandText.chip(context, model)
        if (Build.VERSION.SDK_INT >= 36) chip?.let { builder.setShortCriticalText(it) }
        return builder.build()
    }

    private fun contentIntent(model: IslandModel): PendingIntent = if (model.demo) {
        openAppIntent(context)
    } else when (model.overall) {
        Overall.OFFLINE -> openAppIntent(context, panel = "gear")
        Overall.IDLE -> openAppIntent(context)
        else -> model.primary?.let { openAppIntent(context, it.sessionId) } ?: openAppIntent(context)
    }

    private fun primaryAction(model: IslandModel): Pair<String, PendingIntent>? = if (model.demo) {
        null
    } else when (model.overall) {
        Overall.OFFLINE -> context.getString(R.string.island_action_reconnect) to reconnectIntent()
        Overall.IDLE -> null
        Overall.AWAITING -> {
            val label = if (model.primary?.kind == StatusKind.APPROVAL) {
                context.getString(R.string.island_action_approve)
            } else {
                context.getString(R.string.island_action_answer)
            }
            label to (model.primary?.let { openAppIntent(context, it.sessionId) } ?: openAppIntent(context))
        }
        Overall.RUNNING, Overall.DONE, Overall.ERROR, Overall.UNKNOWN ->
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

    private fun iconFor(model: IslandModel): Int = when {
        model.link == Link.OFFLINE -> R.drawable.ic_island_offline
        model.overall == Overall.AWAITING -> R.drawable.ic_island_awaiting
        model.overall == Overall.RUNNING -> R.drawable.ic_island_running
        model.overall == Overall.DONE -> R.drawable.ic_island_done
        model.overall == Overall.ERROR -> R.drawable.ic_island_error
        model.overall == Overall.OFFLINE -> R.drawable.ic_island_offline
        else -> R.drawable.ic_stat_dsh
    }

    private fun base(channel: String): Notification.Builder =
        Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_dsh)
            .setShowWhen(true)
            .setWhen(System.currentTimeMillis())
}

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

class IslandSwipeReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Log.i(Notifier.TAG, "ISLAND swiped")
        NotifyService.requestRepost(context)
    }
}

internal fun Activity.ensureNotificationPermission() {
    if (android.os.Build.VERSION.SDK_INT < 33) return
    val settings = Settings(this)
    if (settings.notificationsAsked) return
    settings.notificationsAsked = true
    if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED) return
    requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
}