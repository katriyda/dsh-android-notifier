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

class NotifyService : Service(), PushListener {

    companion object {
        const val ACTION_RECONNECT = "app.dsh.notify.RECONNECT"
        const val ACTION_REPOST = "app.dsh.notify.REPOST"
        const val ACTION_TEST_ISLAND = "app.dsh.notify.TEST_ISLAND"

        const val OFFLINE_GRACE_MS = 30_000L
        private const val HEARTBEAT_IDLE_MS = 240_000L
        private const val HEARTBEAT_WAITING_MS = 60_000L
        private const val MAX_REPOSTS = 2
        private const val LEGACY_LIVE_TTL_MS = 30 * 60_000L

        fun requestRepost(context: Context) {
            val intent = Intent(context, NotifyService::class.java).setAction(ACTION_REPOST)
            try {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
            } catch (error: Exception) {
                Log.w(Notifier.TAG, "island repost unavailable", error)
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
    }

    private val notifier by lazy { Notifier(this) }
    private val settings by lazy { Settings(this) }
    private val registry = IslandRegistry()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var wakeLock: PowerManager.WakeLock? = null
    private var push: DshPushClient? = null
    private var heartbeat: Job? = null
    private var previewRefresh: Job? = null
    private var dwellRefresh: Job? = null
    private var offlineRefresh: Job? = null
    private var disconnectedSince = 0L
    private var reposts = 0
    private var awaitingState = false
    private var foregroundStarted = false

    override fun onCreate() {
        super.onCreate()
        Notifier.ensureChannels(this)
        if (disconnectedSince == 0L) disconnectedSince = System.currentTimeMillis()
        scope.launch {
            PushRuntime.connected.collect { connected ->
                if (connected) {
                    disconnectedSince = 0L
                    offlineRefresh?.cancel()
                    offlineRefresh = null
                } else {
                    if (disconnectedSince == 0L) disconnectedSince = System.currentTimeMillis()
                    scheduleOfflineRefresh()
                }
                refresh()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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
        if (registry.size() > 0) refresh()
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
        val connected = connectedOrGrace()
        val model = registry.build(
            now = System.currentTimeMillis(),
            dwellMs = settings.doneDwellSec * 1000L,
            connected = connected,
            focusSession = settings.focusedSession(),
            liveTtlMs = liveTtlMs(),
        )
        awaitingState = model.overall == Overall.AWAITING
        return notifier.islandNotification(model, connected, Notifier.hostOf(settings.baseUrl))
    }

    private fun connectedOrGrace(): Boolean {
        if (PushRuntime.connected.value) return true
        val since = disconnectedSince
        return since != 0L && System.currentTimeMillis() - since < OFFLINE_GRACE_MS
    }

    private fun liveTtlMs(): Long =
        if (settings.pluginLegacy) LEGACY_LIVE_TTL_MS else IslandRegistry.NEVER_EXPIRE_MS

    private fun refresh() {
        if (!foregroundStarted) return
        val connected = connectedOrGrace()
        val model = registry.build(
            now = System.currentTimeMillis(),
            dwellMs = settings.doneDwellSec * 1000L,
            connected = connected,
            focusSession = settings.focusedSession(),
            liveTtlMs = liveTtlMs(),
        )
        awaitingState = model.overall == Overall.AWAITING
        scheduleDwellRefresh(model)
        notifier.reconcileAttention(registry.awaitingIds())
        if (settings.islandEnabled) {
            notifier.showIsland(model, connected, Notifier.hostOf(settings.baseUrl))
        } else {
            notifier.showServiceFallback()
        }
    }

    private fun scheduleOfflineRefresh() {
        if (offlineRefresh?.isActive == true) return
        offlineRefresh = scope.launch {
            delay(OFFLINE_GRACE_MS + 200)
            if (!PushRuntime.connected.value) refresh()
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
        disconnectedSince = System.currentTimeMillis()
        PushRuntime.markConnected(false)
        connectPush()
        refresh()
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

    override fun onEvent(event: PushEvent) {
        Log.i(Notifier.TAG, "PUSH event kind=${event.kind} session=${event.sessionId} seq=${event.seq}")
        registry.applyEvent(event)
        notifier.onNotify(event)
        if (!registry.isAwaiting(event.sessionId)) notifier.clearAttention(event.sessionId)
        reposts = 0
        refresh()
    }

    override fun onSnapshot(seq: Long, sessions: List<SnapshotSession>) {
        registry.replaceFromSnapshot(seq, sessions)
        notifier.reconcileAttention(registry.awaitingIds())
        reposts = 0
        refresh()
    }

    override fun onProtocolLegacy() {
        settings.pluginLegacy = true
        refresh()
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
        heartbeat?.cancel()
        heartbeat = null
        previewRefresh?.cancel()
        previewRefresh = null
        dwellRefresh?.cancel()
        dwellRefresh = null
        offlineRefresh?.cancel()
        offlineRefresh = null
        push?.stop()
        push = null
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
