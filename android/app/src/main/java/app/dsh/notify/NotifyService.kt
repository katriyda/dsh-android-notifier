package app.dsh.notify

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class NotifyService : Service(), PushListener {

    companion object {
        const val ACTION_RECONNECT = "app.dsh.notify.RECONNECT"
        const val ACTION_REPOST = "app.dsh.notify.REPOST"
        const val ACTION_RESUME = "app.dsh.notify.RESUME"
        const val ACTION_TEST_ISLAND = "app.dsh.notify.TEST_ISLAND"
        const val ACTION_PAGE_ONLINE = "app.dsh.notify.PAGE_ONLINE"
        const val EXTRA_PAGE_ONLINE = "page_online"
        const val ACTION_READ = "app.dsh.notify.READ"
        const val EXTRA_SESSION_ID = "session_id"

        const val OFFLINE_GRACE_MS = 30_000L
        const val STALE_DATA_MS = 90_000L
        private const val HEARTBEAT_IDLE_MS = 240_000L
        private const val HEARTBEAT_WAITING_MS = 60_000L
        private const val GRACE_WAIT_MS = 25_000L
        private const val ALERT_KEEP_MS = 24 * 60 * 60_000L
        private const val RECONCILE_IDLE_MS = 5 * 60_000L
        private const val RECONCILE_WAITING_MS = 60_000L
        private const val RECONCILE_TICK_MS = 10_000L
        private const val MAX_REPOSTS = 2
        private const val CHILD_KEY = ":child"

        private val LEGACY_WAIT_KINDS = setOf("question", "approval", "plan-review")

        @Volatile
        var pageOnline = false
            private set

        fun requestRepost(context: Context) {
            val intent = Intent(context, NotifyService::class.java).setAction(ACTION_REPOST)
            try {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
            } catch (error: Exception) {
                Log.w(Notifier.TAG, "island repost unavailable", error)
            }
        }

        fun requestResume(context: Context) {
            val intent = Intent(context, NotifyService::class.java).setAction(ACTION_RESUME)
            try {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
            } catch (error: Exception) {
                Log.w(Notifier.TAG, "resume refresh unavailable", error)
            }
        }

        fun startTestIsland(context: Context) {
            val intent = Intent(context, NotifyService::class.java).setAction(ACTION_TEST_ISLAND)
            try {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
            } catch (error: Exception) {
                Log.w(Notifier.TAG, "test island unavailable", error)
            }
        }

        fun requestRead(context: Context, sessionId: String) {
            val intent = Intent(context, NotifyService::class.java)
                .setAction(ACTION_READ)
                .putExtra(EXTRA_SESSION_ID, sessionId)
            try {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
            } catch (error: Exception) {
                Log.w(Notifier.TAG, "read state unavailable", error)
            }
        }

        fun setPageOnline(context: Context, value: Boolean) {
            pageOnline = value
            Log.i(Notifier.TAG, "PAGE online=$value")
            val intent = Intent(context, NotifyService::class.java)
                .setAction(ACTION_PAGE_ONLINE)
                .putExtra(EXTRA_PAGE_ONLINE, value)
            try {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
            } catch (error: Exception) {
                Log.w(Notifier.TAG, "page state unavailable", error)
            }
        }
    }

    private val notifier by lazy { Notifier(this) }
    private val settings by lazy { Settings(this) }
    private val registry = IslandRegistry()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val projections = HashMap<String, Projection>()
    private val graceJobs = HashMap<String, Job>()

    private var wakeLock: PowerManager.WakeLock? = null
    private var push: DshPushClient? = null
    private var heartbeat: Job? = null
    private var previewRefresh: Job? = null
    private var dwellRefresh: Job? = null
    private var offlineRefresh: Job? = null
    private var reconcileLoop: Job? = null
    private var reconcileJob: Job? = null
    private var knownWaitIds: Set<String> = emptySet()
    private var connectedAtMs = 0L
    private var reposts = 0
    private var awaitingState = false
    private var foregroundStarted = false

    @Volatile
    private var lastDataAtMs = 0L

    override fun onCreate() {
        super.onCreate()
        Notifier.ensureChannels(this)
        connectedAtMs = System.currentTimeMillis()
        scope.launch {
            PushRuntime.connected.collect { connected ->
                if (!connected) scheduleOfflineRefresh()
                refresh()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        var pageChanged = false
        if (intent != null && intent.hasExtra(EXTRA_PAGE_ONLINE)) {
            pageOnline = intent.getBooleanExtra(EXTRA_PAGE_ONLINE, pageOnline)
            pageChanged = true
        }
        when (intent?.action) {
            ACTION_RECONNECT -> {
                Log.i(Notifier.TAG, "PUSH reconnect requested")
                reconnect()
            }
            ACTION_REPOST -> {
                if (reposts >= MAX_REPOSTS) {
                    Log.i(Notifier.TAG, "ISLAND repost skipped: swiped twice")
                } else {
                    reposts += 1
                    Log.i(Notifier.TAG, "ISLAND repost #$reposts")
                    refresh()
                    scheduleReconcile("repost")
                }
            }
            ACTION_RESUME -> {
                reposts = 0
                Log.i(Notifier.TAG, "ISLAND resume")
                refresh()
                scheduleReconcile("resume")
            }
            ACTION_PAGE_ONLINE -> pageChanged = true
            ACTION_READ -> {
                val sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
                if (sessionId != null) {
                    registry.markRead(sessionId)
                    notifier.clearAttention(sessionId)
                    Log.i(Notifier.TAG, "READ session=$sessionId")
                    refresh()
                }
            }
            ACTION_TEST_ISLAND -> {
                Log.i(Notifier.TAG, "ISLAND preview seeded")
                registry.injectTest()
                reposts = 0
                refresh()
                previewRefresh?.cancel()
                previewRefresh = scope.launch {
                    delay(IslandRegistry.PREVIEW_MS + 500L)
                    registry.clearDemo()
                    refresh()
                }
            }
        }
        startIsland()
        applyWakeLock()
        connectPush()
        startHeartbeat()
        startReconcileLoop()
        if (pageChanged || registry.size() > 0) refresh()
        return START_STICKY
    }

    private fun startIsland() {
        val notification = foregroundNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(Notifier.SERVICE_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(Notifier.SERVICE_ID, notification)
        }
        foregroundStarted = true
        Log.i(Notifier.TAG, "ISLAND promote=${Notifier.canPromote(this)} island=${settings.islandEnabled}")
    }

    private fun foregroundNotification(): Notification {
        if (!settings.islandEnabled) return notifier.serviceFallbackNotification()
        val now = System.currentTimeMillis()
        val link = currentLink()
        val model = registry.build(
            now = now,
            dwellMs = settings.doneDwellSec * 1000L,
            link = link,
            focusSession = settings.focusedSession(),
            staleAtMs = lastDataAtMs,
        )
        awaitingState = model.overall == Overall.AWAITING
        return notifier.islandNotification(model, Notifier.hostOf(settings.baseUrl))
    }

    private fun currentLink(): Link {
        val now = System.currentTimeMillis()
        val dataAge = if (lastDataAtMs > 0L) now - lastDataAtMs else Long.MAX_VALUE
        if (PushRuntime.connected.value) {
            return if (dataAge > STALE_DATA_MS) Link.STALE else Link.LIVE
        }
        if (pageOnline) return Link.STALE
        if (dataAge <= STALE_DATA_MS) return Link.STALE
        val lastConnect = settings.lastConnectedAt
        val since = when {
            lastConnect > 0L -> lastConnect
            connectedAtMs > 0L -> connectedAtMs
            else -> now
        }
        return if (now - since <= OFFLINE_GRACE_MS) Link.STALE else Link.OFFLINE
    }

    private fun dispatch(block: () -> Unit) {
        scope.launch { block() }
    }

    private fun refresh() {
        if (!foregroundStarted) return
        val now = System.currentTimeMillis()
        val link = currentLink()
        val model = registry.build(
            now = now,
            dwellMs = settings.doneDwellSec * 1000L,
            link = link,
            focusSession = settings.focusedSession(),
            staleAtMs = lastDataAtMs,
        )
        awaitingState = model.overall == Overall.AWAITING
        scheduleDwellRefresh(model)
        if (settings.islandEnabled) {
            notifier.showIsland(model, Notifier.hostOf(settings.baseUrl))
        } else {
            notifier.showServiceFallback()
        }
    }

    private fun scheduleOfflineRefresh() {
        if (offlineRefresh?.isActive == true) return
        val now = System.currentTimeMillis()
        val lastConnect = settings.lastConnectedAt
        val since = when {
            lastConnect > 0L -> lastConnect
            connectedAtMs > 0L -> connectedAtMs
            else -> now
        }
        val due = since + OFFLINE_GRACE_MS + 200L - now
        if (due < 0L) return
        offlineRefresh = scope.launch {
            delay(due)
            refresh()
        }
    }

    private fun scheduleDwellRefresh(model: IslandModel) {
        dwellRefresh?.cancel()
        val dwellMs = settings.doneDwellSec * 1000L
        if (model.doneCount <= 0 || dwellMs <= 0) return
        dwellRefresh = scope.launch {
            delay(dwellMs + 200)
            refresh()
        }
    }

    private fun reconnect() {
        push?.stop()
        push = null
        connectedAtMs = System.currentTimeMillis()
        PushRuntime.markConnected(false)
        connectPush()
        refresh()
        scheduleReconcile("reconnect")
    }

    private fun connectPush() {
        val base = settings.baseUrl ?: return
        if (push != null) return
        push = DshPushClient(this, base, this).also { it.start() }
    }

    private fun startHeartbeat() {
        if (heartbeat != null) return
        heartbeat = scope.launch {
            while (true) {
                delay(if (awaitingState) HEARTBEAT_WAITING_MS else HEARTBEAT_IDLE_MS)
                Log.i(Notifier.TAG, "ISLAND heartbeat")
                refresh()
            }
        }
    }

    private fun startReconcileLoop() {
        if (reconcileLoop != null) return
        reconcileLoop = scope.launch {
            var waited = 0L
            while (true) {
                delay(RECONCILE_TICK_MS)
                waited += RECONCILE_TICK_MS
                val interval = if (hasWait()) RECONCILE_WAITING_MS else RECONCILE_IDLE_MS
                if (waited < interval) continue
                waited = 0L
                scheduleReconcile("timer")
            }
        }
    }

    private fun hasWait(): Boolean =
        registry.awaitingIds().isNotEmpty() || projections.values.any { it.interaction == Interaction.NONE && it.childrenAwaiting > 0 }

    private fun scheduleReconcile(reason: String) {
        if (reconcileJob?.isActive == true) return
        val base = settings.baseUrl ?: return
        val bootBefore = settings.bootId
        reconcileJob = scope.launch {
            try {
                withContext(Dispatchers.IO) { DshPushClient.catchUp(this@NotifyService, base, this@NotifyService) }
                if (settings.bootId != bootBefore) resetGeneration()
                Log.i(Notifier.TAG, "RECONCILE $reason")
            } catch (error: Exception) {
                Log.w(Notifier.TAG, "RECONCILE $reason failed", error)
            }
            refresh()
        }
    }

    private fun resetGeneration() {
        Log.i(Notifier.TAG, "PUSH generation replaced boot=${settings.bootId}")
        registry.reset()
        projections.clear()
        knownWaitIds = emptySet()
        cancelGraceJobs()
        notifier.reconcileAttention(emptySet(), emptySet())
    }

    override fun onReady(bootId: String, latest: Long) {
        val fresh = settings.bootId != bootId
        settings.bootId = bootId
        lastDataAtMs = System.currentTimeMillis()
        dispatch {
            if (fresh) {
                Log.i(Notifier.TAG, "PUSH new generation boot=$bootId")
                settings.pluginLegacy = false
                resetGeneration()
                evaluateNotifications()
            }
            refresh()
        }
    }

    override fun onSnapshot(snapshot: StateSnapshot) {
        lastDataAtMs = System.currentTimeMillis()
        dispatch {
            registry.replaceFromSnapshot(snapshot)
            for (projection in snapshot.sessions) {
                val current = projections[projection.sessionId]
                if (current == null || projection.revision >= current.revision) projections[projection.sessionId] = projection
            }
            if (snapshot.complete) {
                val present = snapshot.sessions.map { it.sessionId }.toSet()
                projections.keys.retainAll(present)
            }
            reposts = 0
            evaluateNotifications()
            refresh()
        }
    }

    override fun onProjection(projection: Projection, notify: Boolean) {
        lastDataAtMs = System.currentTimeMillis()
        dispatch {
            registry.applyProjection(projection)
            val current = projections[projection.sessionId]
            if (current == null || projection.revision >= current.revision) projections[projection.sessionId] = projection
            reposts = 0
            evaluateNotifications()
            refresh()
        }
    }

    override fun onRemoved(sessionId: String, revision: Long) {
        dispatch {
            registry.remove(sessionId)
            projections.remove(sessionId)
            notifier.clearAttention(sessionId)
            evaluateNotifications()
            refresh()
        }
    }

    override fun onLegacyEvent(event: PushEvent) {
        lastDataAtMs = System.currentTimeMillis()
        dispatch {
            registry.applyLegacy(event)
            legacyAlert(event)
            refresh()
        }
    }

    override fun onGap() {
        Log.i(Notifier.TAG, "PUSH gap")
        dispatch { scheduleReconcile("gap") }
    }

    override fun onProtocolLegacy() {
        settings.pluginLegacy = true
        dispatch { refresh() }
    }

    override fun onLinkState(state: PushLinkState) {
        val connected = state == PushLinkState.CONNECTED
        PushRuntime.markConnected(connected)
        dispatch {
            if (connected) {
                connectedAtMs = System.currentTimeMillis()
                scheduleReconcile("connected")
            } else {
                scheduleOfflineRefresh()
            }
            refresh()
        }
    }


    private fun legacyAlert(event: PushEvent) {
        val now = System.currentTimeMillis()
        if (event.kind in LEGACY_WAIT_KINDS) {
            if (!settings.perSessionAlert) {
                Log.i(Notifier.TAG, "SKIP reason=per-session-off session=${event.sessionId}")
                return
            }
            if (settings.quietNow()) {
                Log.i(Notifier.TAG, "SKIP reason=quiet session=${event.sessionId}")
                return
            }
            val viewed = Notifier.foreground && settings.focusedSession() == event.sessionId
            val key = legacyKey(event, "wait")
            if (viewed || key in settings.alertKeys()) return
            val interaction = when (event.awaitingKind ?: event.kind) {
                "APPROVAL", "approval" -> Interaction.APPROVAL
                "PLAN", "plan-review" -> Interaction.PLAN
                else -> Interaction.QUESTION
            }
            val projection = Projection.unknown(
                sessionId = event.sessionId,
                title = event.title,
                revision = if (event.seq > 0L) event.seq else 1L,
                nowMs = now,
            ).copy(
                turn = Turn.OPEN,
                interaction = interaction,
                summary = event.summary,
                sinceMs = if (event.timeMs > 0L) minOf(event.timeMs, now) else now,
                lastActivityMs = now,
                turnSeq = if (event.seq > 0L) event.seq else 0L,
                interactionSeq = if (event.seq > 0L) event.seq else 0L,
            )
            notifier.showWait(projection, labelOf(projection))
            settings.markAlert(key)
            Log.i(Notifier.TAG, "ALERT wait session=${event.sessionId} key=$key")
            return
        }
        if (event.kind == "done") {
            if (!settings.doneNotify) {
                Log.i(Notifier.TAG, "SKIP reason=done-notify-off session=${event.sessionId}")
                return
            }
            val viewed = Notifier.foreground && settings.focusedSession() == event.sessionId
            val key = legacyKey(event, "done")
            if (key in settings.alertKeys()) return
            settings.markAlert(key)
            if (viewed) return
            val projection = Projection.unknown(
                sessionId = event.sessionId,
                title = event.title,
                revision = if (event.seq > 0L) event.seq else 1L,
                nowMs = now,
            ).copy(
                turn = Turn.CLOSED,
                outcome = Outcome.COMPLETED,
                summary = event.summary,
            )
            notifier.showDone(projection, labelOf(projection))
            Log.i(Notifier.TAG, "ALERT done session=${event.sessionId} key=$key")
            return
        }
        if (!registry.isAwaiting(event.sessionId)) {
            notifier.clearAttention(event.sessionId)
            Log.i(Notifier.TAG, "CLEAR resolve session=${event.sessionId}")
        }
    }

    private fun legacyKey(event: PushEvent, kind: String): String =
        event.sessionId + ":" + kind + ":" + (if (event.seq > 0L) event.seq else event.timeMs)

    private fun evaluateNotifications() {
        val now = System.currentTimeMillis()
        if (settings.pluginLegacy) {
            evaluateLegacyAlerts(now)
            return
        }
        val seen = settings.alertKeys()
        val activeWaitIds = HashSet<String>()
        val activeKeys = HashSet<String>()

        for (projection in registry.waiting()) {
            activeWaitIds += projection.sessionId
            val key = projection.waitKey()
            activeKeys += key
            if (key in seen) continue
            scheduleGrace(projection, key, child = false)
        }

        for (projection in projections.values) {
            if (projection.interaction != Interaction.NONE) continue
            if (projection.childrenAwaiting <= 0) continue
            if (projection.sessionId in activeWaitIds) continue
            activeWaitIds += projection.sessionId
            val key = projection.waitKey() + CHILD_KEY
            activeKeys += key
            if (key in seen) continue
            scheduleGrace(projection, key, child = true)
        }

        val retainedFailureIds = HashSet<String>()
        for (projection in registry.failed()) {
            if (Notifier.foreground && settings.focusedSession() == projection.sessionId) continue
            retainedFailureIds += projection.sessionId
            val key = failureKey(projection)
            if (key in seen) continue
            notifier.showFailure(projection, labelOf(projection))
            settings.markAlert(key)
            Log.i(Notifier.TAG, "ALERT failure session=${projection.sessionId} key=$key")
        }

        if (settings.doneNotify) {
            for (projection in projections.values) {
                if (projection.outcome != Outcome.COMPLETED || projection.turn == Turn.OPEN) continue
                val key = doneKey(projection)
                if (key in seen) continue
                settings.markAlert(key)
                if (Notifier.foreground && settings.focusedSession() == projection.sessionId) continue
                notifier.showDone(projection, labelOf(projection))
                Log.i(Notifier.TAG, "ALERT done session=${projection.sessionId} key=$key")
            }
        }

        for (sessionId in knownWaitIds) {
            if (sessionId in activeWaitIds) continue
            if (sessionId in retainedFailureIds) continue
            notifier.clearAttention(sessionId)
            Log.i(Notifier.TAG, "CLEAR resolve session=$sessionId")
        }

        cancelStaleGraceJobs(activeKeys)
        notifier.reconcileAttention(activeWaitIds, retainedFailureIds)
        Log.i(Notifier.TAG, "RECONCILE applied=${activeWaitIds.size} retained=${retainedFailureIds.size} keys=${activeKeys.size}")
        knownWaitIds = activeWaitIds.toSet()
        settings.pruneAlerts(now, ALERT_KEEP_MS)
    }

    private fun evaluateLegacyAlerts(now: Long) {
        val activeWaitIds = registry.awaitingIds()
        for (sessionId in knownWaitIds) {
            if (sessionId in activeWaitIds) continue
            notifier.clearAttention(sessionId)
            Log.i(Notifier.TAG, "CLEAR resolve session=$sessionId")
        }
        notifier.reconcileAttention(activeWaitIds)
        Log.i(Notifier.TAG, "RECONCILE applied=${activeWaitIds.size} retained=0 keys=0")
        knownWaitIds = activeWaitIds
        settings.pruneAlerts(now, ALERT_KEEP_MS)
    }

    private fun failureKey(projection: Projection): String = projection.sessionId + ":" + projection.turnSeq

    private fun doneKey(projection: Projection): String = projection.sessionId + ":" + projection.turnSeq + ":done"

    private fun scheduleGrace(projection: Projection, key: String, child: Boolean) {
        if (graceJobs.containsKey(key)) return
        val sessionId = projection.sessionId
        graceJobs[key] = scope.launch {
            delay(GRACE_WAIT_MS)
            graceJobs.remove(key)
            if (!settings.perSessionAlert) {
                Log.i(Notifier.TAG, "SKIP reason=per-session-off session=$sessionId")
                return@launch
            }
            if (settings.quietNow()) {
                Log.i(Notifier.TAG, "SKIP reason=quiet session=$sessionId")
                return@launch
            }
            if (Notifier.foreground && settings.focusedSession() == sessionId) {
                Log.i(Notifier.TAG, "SKIP reason=viewing session=$sessionId")
                return@launch
            }
            if (key in settings.alertKeys()) return@launch
            val current = currentWait(sessionId, key, child) ?: return@launch
            notifier.showWait(current, labelOf(current), child)
            settings.markAlert(key)
            Log.i(Notifier.TAG, "ALERT wait session=$sessionId key=$key")
        }
    }

    private fun currentWait(sessionId: String, key: String, child: Boolean): Projection? {
        if (child) {
            val projection = projections[sessionId] ?: return null
            if (projection.interaction != Interaction.NONE || projection.childrenAwaiting <= 0) return null
            return projection.takeIf { it.waitKey() + CHILD_KEY == key }
        }
        val projection = registry.waiting().firstOrNull { it.sessionId == sessionId } ?: return null
        return projection.takeIf { it.waitKey() == key }
    }

    private fun cancelStaleGraceJobs(activeKeys: Set<String>) {
        val stale = graceJobs.keys.filter { it !in activeKeys }
        for (key in stale) graceJobs.remove(key)?.cancel()
    }

    private fun cancelGraceJobs() {
        for (job in graceJobs.values) job.cancel()
        graceJobs.clear()
    }

    private fun labelOf(projection: Projection): String =
        IslandRegistry.labelText(projection.title).ifBlank { getString(R.string.session_fallback) }

    private fun applyWakeLock() {
        val wanted = settings.keepAwake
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
        heartbeat?.cancel()
        heartbeat = null
        previewRefresh?.cancel()
        previewRefresh = null
        dwellRefresh?.cancel()
        dwellRefresh = null
        offlineRefresh?.cancel()
        offlineRefresh = null
        reconcileLoop?.cancel()
        reconcileLoop = null
        reconcileJob?.cancel()
        reconcileJob = null
        cancelGraceJobs()
        push?.stop()
        push = null
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}