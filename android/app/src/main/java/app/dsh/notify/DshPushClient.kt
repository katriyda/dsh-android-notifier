package app.dsh.notify

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.random.Random

private const val CONNECT_TIMEOUT_MS = 8_000
private const val READ_TIMEOUT_MS = 10_000
private const val STREAM_READ_TIMEOUT_MS = 45_000
private const val WATCHDOG_INTERVAL_MS = 5_000L
private const val STALL_MS = 60_000L
private const val PAUSE_SLICE_MS = 200L
private const val JITTER_FLOOR_MS = 500L
private const val JITTER_RATIO = 0.2
private const val BYTE_PERSIST_MS = 10_000L
private const val BOOT_ID = "bootId"

private val BACKOFF_STEPS = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L)

private val LEGACY_KINDS = setOf(
    "running", "turn-end", "approval", "question", "plan-review",
    "answer", "answered", "done", "session-end",
)

private class HttpReply(val code: Int, val body: String?)

private sealed class Fetch {
    class Snapshot(val value: StateSnapshot) : Fetch()

    object Legacy : Fetch()

    object Failed : Fetch()
}

private fun httpGet(url: String, readTimeoutMs: Int = READ_TIMEOUT_MS): HttpReply {
    val http = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = CONNECT_TIMEOUT_MS
        readTimeout = readTimeoutMs
    }
    try {
        val code = http.responseCode
        val body = if (code == HttpURLConnection.HTTP_OK) {
            http.inputStream.bufferedReader().use { it.readText() }
        } else {
            null
        }
        return HttpReply(code, body)
    } finally {
        try {
            http.disconnect()
        } catch (_: Exception) {
        }
    }
}

private fun readProjection(json: JSONObject): Projection? {
    val sessionId = json.optString("id")
    if (sessionId.isBlank()) return null
    val jobs = json.optJSONObject("jobs")
    val children = json.optJSONObject("children")
    val goal = json.optJSONObject("goal")
    val outcome = json.optJSONObject("outcome")
    val notice = json.optJSONObject("notice")
    val activityRaw = json.optString("activity")
    return Projection(
        sessionId = sessionId,
        title = json.optString("title"),
        revision = json.optLong("revision", 0L),
        turn = ProtocolJson.turn(json.optString("turn")),
        interaction = ProtocolJson.interaction(json.optString("interaction")),
        summary = json.optString("summary"),
        activity = if (activityRaw.isBlank()) Activity.NONE else ProtocolJson.activity(activityRaw),
        activityLabel = json.optString("activityLabel"),
        jobsRunning = jobs?.optInt("running", 0) ?: 0,
        jobsStopping = jobs?.optInt("stopping", 0) ?: 0,
        childrenRunning = children?.optInt("running", 0) ?: 0,
        childrenAwaiting = children?.optInt("awaiting", 0) ?: 0,
        childrenFailed = children?.optInt("failed", 0) ?: 0,
        goal = ProtocolJson.goal(goal?.optString("state")),
        goalRound = goal?.optInt("round", 0) ?: 0,
        goalMax = goal?.optInt("max", 0) ?: 0,
        queued = json.optInt("queued", 0),
        outcome = ProtocolJson.outcome(outcome?.optString("kind")),
        outcomeMessage = outcome?.optString("message") ?: "",
        outcomeCause = outcome?.optString("cause") ?: "",
        sinceMs = json.optLong("sinceMs", 0L),
        ageMs = json.optLong("ageMs", 0L),
        lastActivityMs = json.optLong("lastActivityMs", 0L),
        turnSeq = json.optLong("turnSeq", 0L),
        interactionSeq = json.optLong("interactionSeq", 0L),
        notice = if (notice == null || notice.isNull("text")) {
            null
        } else {
            Notice(notice.optString("text"), notice.optLong("atMs", 0L))
        },
    )
}

private fun readSnapshot(body: JSONObject): StateSnapshot {
    val sessions = mutableListOf<Projection>()
    val array = body.optJSONArray("sessions") ?: JSONArray()
    for (index in 0 until array.length()) {
        val entry = array.optJSONObject(index) ?: continue
        readProjection(entry)?.let { sessions += it }
    }
    return StateSnapshot(
        bootId = body.optString(BOOT_ID),
        serverTimeMs = body.optLong("serverTime", 0L),
        streamSeq = body.optLong("streamSeq", body.optLong("seq", 0L)),
        complete = body.optBoolean("complete", false),
        sessions = sessions,
    )
}

private fun readLegacyEvent(json: JSONObject, seq: Long, sessionId: String, kind: String): PushEvent = PushEvent(
    seq = seq,
    timeMs = json.optLong("time", 0L) * 1000L,
    kind = kind,
    sessionId = sessionId,
    title = json.optString("title"),
    summary = json.optString("summary"),
    awaitingKind = json.optString("awaitingKind").takeIf { it.isNotBlank() && it != "null" },
    reason = json.optString("reason").takeIf { it.isNotBlank() && it != "null" },
    outcome = json.optString("outcome").takeIf { it.isNotBlank() && it != "null" },
    startedAtMs = json.optLong("startedAt", 0L),
)

object PushRuntime {
    val connected = MutableStateFlow(false)

    fun markConnected(value: Boolean) {
        connected.value = value
    }
}

class DshPushClient(
    private val context: Context,
    private val baseUrl: String,
    private val listener: PushListener,
) {
    private val settings = Settings(context)
    private val root = baseUrl.trimEnd('/')

    @Volatile
    private var running = false

    @Volatile
    private var connection: HttpURLConnection? = null

    @Volatile
    private var lastByteAt = 0L

    @Volatile
    private var skipDelay = false

    @Volatile
    private var reconnectPending = false

    @Volatile
    private var linked = false

    private var legacy = false
    private var bytesPersistedAt = 0L
    private var thread: Thread? = null
    private var watchdog: Thread? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    fun start() {
        if (running) return
        running = true
        skipDelay = false
        reconnectPending = false
        linked = false
        lastByteAt = System.currentTimeMillis()
        bytesPersistedAt = lastByteAt
        watchNetwork()
        thread = Thread({ loop() }, "dsh-push").apply { isDaemon = true }.also { it.start() }
        watchdog = Thread({ liveness() }, "dsh-push-watchdog").apply { isDaemon = true }.also { it.start() }
    }

    fun forceRefresh() {
        skipDelay = true
        closeConnection()
    }

    fun stop() {
        running = false
        unwatchNetwork()
        closeConnection()
        thread?.interrupt()
        thread = null
        watchdog?.interrupt()
        watchdog = null
        linked = false
        PushRuntime.markConnected(false)
    }

    private fun watchNetwork() {
        if (networkCallback != null) return
        try {
            val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!running) return
                    Log.i(Notifier.TAG, "PUSH network available")
                    skipDelay = true
                    closeConnection()
                }

                override fun onLost(network: Network) {
                    if (!running) return
                    Log.i(Notifier.TAG, "PUSH network lost")
                    closeConnection()
                    markLink(PushLinkState.DISCONNECTED)
                }
            }
            manager.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        } catch (error: Exception) {
            Log.w(Notifier.TAG, "network watch unavailable", error)
        }
    }

    private fun unwatchNetwork() {
        val callback = networkCallback ?: return
        networkCallback = null
        try {
            context.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback)
        } catch (_: Exception) {
        }
    }

    private fun closeConnection() {
        val current = connection
        connection = null
        try {
            current?.disconnect()
        } catch (error: Exception) {
            Log.w(Notifier.TAG, "PUSH disconnect failed", error)
        }
    }

    private fun markLink(state: PushLinkState) {
        val connected = state == PushLinkState.CONNECTED
        val changed = linked != connected
        linked = connected
        PushRuntime.markConnected(connected)
        if (connected) settings.lastConnectedAt = System.currentTimeMillis()
        if (changed) listener.onLinkState(state)
    }

    private fun liveness() {
        while (running) {
            try {
                Thread.sleep(WATCHDOG_INTERVAL_MS)
            } catch (_: InterruptedException) {
                return
            }
            if (!running) return
            val silence = System.currentTimeMillis() - lastByteAt
            if (silence <= STALL_MS) continue
            Log.w(Notifier.TAG, "PUSH stalled silence=${silence}ms")
            closeConnection()
        }
    }

    private fun loop() {
        var attempt = 0
        while (running) {
            val opened = try {
                connectOnce()
            } catch (error: Exception) {
                if (running) Log.w(Notifier.TAG, "PUSH stream failed: ${error.message}")
                false
            }
            if (!running) return
            markLink(PushLinkState.DISCONNECTED)
            if (opened) {
                attempt = 0
                Log.i(Notifier.TAG, "PUSH closed")
            }
            val delayMs = nextDelay(attempt)
            attempt = (attempt + 1).coerceAtMost(BACKOFF_STEPS.size - 1)
            Log.i(Notifier.TAG, "PUSH retry in ${delayMs}ms")
            if (!pause(delayMs)) return
        }
    }

    private fun nextDelay(attempt: Int): Long {
        val base = BACKOFF_STEPS[attempt.coerceIn(0, BACKOFF_STEPS.size - 1)]
        val factor = 1.0 + Random.nextDouble(-JITTER_RATIO, JITTER_RATIO)
        return (base * factor).toLong().coerceAtLeast(JITTER_FLOOR_MS)
    }

    private fun pause(delayMs: Long): Boolean {
        var remaining = delayMs
        while (remaining > 0L) {
            if (!running) return false
            if (skipDelay) {
                skipDelay = false
                return true
            }
            val slice = minOf(remaining, PAUSE_SLICE_MS)
            try {
                Thread.sleep(slice)
            } catch (_: InterruptedException) {
                return false
            }
            remaining -= slice
        }
        skipDelay = false
        return running
    }

    private fun connectOnce(): Boolean {
        reconnectPending = false
        when (val fetched = fetchState()) {
            is Fetch.Failed -> return false
            is Fetch.Legacy -> {
                legacy = true
                settings.pluginLegacy = true
                listener.onProtocolLegacy()
            }
            is Fetch.Snapshot -> {
                legacy = false
                settings.pluginLegacy = false
                applySnapshot(fetched.value)
            }
        }
        return stream()
    }

    private fun fetchState(): Fetch {
        val reply = try {
            httpGet("$root/_dsh-notify/state")
        } catch (error: Exception) {
            Log.w(Notifier.TAG, "PUSH state failed: ${error.message}")
            return Fetch.Failed
        }
        if (reply.code == HttpURLConnection.HTTP_NOT_FOUND) {
            Log.i(Notifier.TAG, "PUSH state unavailable: plugin is older")
            return Fetch.Legacy
        }
        if (reply.code != HttpURLConnection.HTTP_OK) {
            Log.w(Notifier.TAG, "PUSH state HTTP ${reply.code}")
            return Fetch.Failed
        }
        val body = runCatching { JSONObject(reply.body ?: "") }.getOrNull()
        if (body == null) {
            Log.w(Notifier.TAG, "PUSH state malformed")
            return Fetch.Failed
        }
        val bootId = body.optString(BOOT_ID)
        if (bootId.isBlank() || body.optInt("protocol", 0) == 2) {
            Log.i(Notifier.TAG, "PUSH state without generation: plugin is older")
            return Fetch.Legacy
        }
        val snapshot = readSnapshot(body)
        Log.i(Notifier.TAG, "PUSH state seq=${snapshot.streamSeq} sessions=${snapshot.sessions.size}")
        return Fetch.Snapshot(snapshot)
    }

    private fun applySnapshot(snapshot: StateSnapshot) {
        val fresh = settings.bootId != snapshot.bootId
        if (fresh) {
            settings.bootId = snapshot.bootId
            settings.resetCursor(snapshot.streamSeq, snapshot.bootId)
            Log.i(Notifier.TAG, "PUSH generation bootId=${snapshot.bootId} since=${snapshot.streamSeq}")
            listener.onReady(snapshot.bootId, snapshot.streamSeq)
        } else if (settings.cursor < 0L || settings.cursor > snapshot.streamSeq || settings.cursorBoot != snapshot.bootId) {
            settings.resetCursor(snapshot.streamSeq, snapshot.bootId)
        }
        settings.lastConnectedAt = System.currentTimeMillis()
        listener.onSnapshot(snapshot)
    }

    private fun stream(): Boolean {
        val cursor = settings.cursor
        val since = if (cursor < 0L) "latest" else cursor.toString()
        val version = if (legacy) 2 else 3
        Log.i(Notifier.TAG, "PUSH connect since=$since v=$version")
        val http = (URL("$root/_dsh-notify/stream?since=$since&v=$version").openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = STREAM_READ_TIMEOUT_MS
            setRequestProperty("Accept", "text/event-stream")
            setRequestProperty("Cache-Control", "no-cache")
        }
        connection = http
        lastByteAt = System.currentTimeMillis()
        var opened = false
        try {
            if (http.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${http.responseCode}")
            opened = true
            markLink(PushLinkState.CONNECTED)
            Log.i(Notifier.TAG, "PUSH open")
            val reader = http.inputStream.bufferedReader()
            val data = StringBuilder()
            while (running && !reconnectPending && connection === http) {
                val line = reader.readLine() ?: break
                lastByteAt = System.currentTimeMillis()
                if (lastByteAt - bytesPersistedAt >= BYTE_PERSIST_MS) {
                    bytesPersistedAt = lastByteAt
                    settings.lastByteAt = lastByteAt
                }
                if (line.isEmpty()) {
                    if (data.isNotEmpty()) {
                        handle(data.toString())
                        data.clear()
                    }
                } else if (line.startsWith("data:")) {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(line.removePrefix("data:").trimStart())
                }
            }
        } finally {
            if (connection === http) connection = null
            try {
                http.disconnect()
            } catch (_: Exception) {
            }
        }
        return opened
    }

    private fun handle(data: String) {
        val json = runCatching { JSONObject(data) }.getOrNull() ?: return
        when (json.optString("type")) {
            "ready" -> handleReady(json)
            "state" -> handleStateFrame(json)
            else -> handleLegacyFrame(json)
        }
    }

    private fun handleReady(json: JSONObject) {
        val bootId = json.optString(BOOT_ID)
        val latest = json.optLong("latest", 0L)
        if (json.optInt("protocol", 0) != 3) {
            if (legacy) return
            Log.i(Notifier.TAG, "PUSH protocol=legacy")
            legacy = true
            settings.pluginLegacy = true
            listener.onProtocolLegacy()
            skipDelay = true
            reconnectPending = true
            return
        }
        if (bootId.isBlank()) return
        val local = settings.bootId
        if (local == bootId) {
            if (settings.cursor < 0L) settings.resetCursor(latest, bootId)
            return
        }
        Log.i(Notifier.TAG, "PUSH generation switched bootId=$bootId previous=${local ?: "-"}")
        settings.bootId = bootId
        settings.resetCursor(latest, bootId)
        listener.onReady(bootId, latest)
        skipDelay = true
        reconnectPending = true
    }

    private fun handleStateFrame(json: JSONObject) {
        val seq = json.optLong("seq", -1L)
        if (json.optBoolean("removed", false)) {
            val sessionId = json.optString("sessionId")
            if (sessionId.isBlank()) return
            val revision = json.optLong("revision", 0L)
            Log.i(Notifier.TAG, "PUSH removed seq=$seq session=$sessionId revision=$revision")
            listener.onRemoved(sessionId, revision)
            advance(seq)
            return
        }
        val session = json.optJSONObject("session") ?: return
        val projection = readProjection(session) ?: return
        Log.i(Notifier.TAG, "PUSH state seq=$seq session=${projection.sessionId} revision=${projection.revision}")
        listener.onProjection(projection, json.optBoolean("notify", false))
        advance(seq)
    }

    private fun handleLegacyFrame(json: JSONObject) {
        if (!legacy) return
        val seq = json.optLong("seq", -1L)
        if (seq < 0L) return
        val kind = json.optString("kind")
        if (kind !in LEGACY_KINDS) return
        val sessionId = json.optString("sessionId")
        if (sessionId.isBlank()) return
        val event = readLegacyEvent(json, seq, sessionId, kind)
        listener.onLegacyEvent(event)
        advance(seq)
    }

    private fun advance(seq: Long) {
        if (seq > settings.cursor) settings.cursor = seq
    }

    companion object {
        private fun deliverFrame(frame: JSONObject, listener: PushListener) {
            val kind = frame.optString("kind")
            if (kind.isNotBlank()) {
                if (kind !in LEGACY_KINDS) return
                val sessionId = frame.optString("sessionId")
                if (sessionId.isBlank()) return
                listener.onLegacyEvent(readLegacyEvent(frame, frame.optLong("seq", -1L), sessionId, kind))
                return
            }
            if (frame.optBoolean("removed", false)) {
                val sessionId = frame.optString("sessionId")
                if (sessionId.isNotBlank()) listener.onRemoved(sessionId, frame.optLong("revision", 0L))
                return
            }
            val session = frame.optJSONObject("session") ?: return
            val projection = readProjection(session) ?: return
            listener.onProjection(projection, frame.optBoolean("notify", false))
        }

        fun catchUp(context: Context, baseUrl: String, listener: PushListener? = null): Int {
            val settings = Settings(context)
            val root = baseUrl.trimEnd('/')
            val bootBefore = settings.bootId
            val state = runCatching { httpGet("$root/_dsh-notify/state") }.getOrNull()
            var legacy = state == null || state.code == HttpURLConnection.HTTP_NOT_FOUND
            if (state != null && !legacy) {
                if (state.code != HttpURLConnection.HTTP_OK) {
                    Log.w(Notifier.TAG, "PUSH catch-up state HTTP ${state.code}")
                    return 0
                }
                val body = runCatching { JSONObject(state.body ?: "") }.getOrNull()
                val bootId = body?.optString(BOOT_ID).orEmpty()
                if (body == null || bootId.isBlank()) {
                    legacy = true
                } else {
                    settings.bootId = bootId
                    val snapshot = readSnapshot(body)
                    val changed = bootBefore != bootId
                    settings.resetCursor(snapshot.streamSeq, bootId)
                    settings.pluginLegacy = false
                    settings.lastConnectedAt = System.currentTimeMillis()
                    if (listener != null) {
                        if (changed) listener.onReady(bootId, snapshot.streamSeq)
                        listener.onSnapshot(snapshot)
                    }
                    Log.i(Notifier.TAG, "PUSH catch-up state seq=${settings.cursor}")
                }
            }
            if (legacy) {
                settings.pluginLegacy = true
                settings.lastConnectedAt = System.currentTimeMillis()
                Log.i(Notifier.TAG, "PUSH catch-up state unavailable: plugin is older")
            }
            val cursor = settings.cursor
            val since = if (cursor < 0L) "latest" else cursor.toString()
            val version = if (legacy) 2 else 3
            val reply = runCatching { httpGet("$root/_dsh-notify/poll?since=$since&v=$version") }.getOrNull()
            if (reply == null) {
                Log.w(Notifier.TAG, "PUSH catch-up poll failed")
                return 0
            }
            if (reply.code != HttpURLConnection.HTTP_OK) {
                Log.w(Notifier.TAG, "PUSH catch-up poll HTTP ${reply.code}")
                return 0
            }
            val body = runCatching { JSONObject(reply.body ?: "") }.getOrNull()
            if (body == null) {
                Log.w(Notifier.TAG, "PUSH catch-up poll malformed")
                return 0
            }
            val latest = body.optLong("latest", 0L)
            val oldest = body.optLong("oldestSeq", 0L)
            val gap = body.optBoolean("gap", false) || (cursor >= 0L && oldest > 0L && cursor < oldest - 1L)
            if (gap) {
                Log.i(Notifier.TAG, "PUSH gap since=$since oldest=$oldest")
                listener?.onGap()
            }
            var consumed = 0
            val events = body.optJSONArray("events") ?: JSONArray()
            for (index in 0 until events.length()) {
                val frame = events.optJSONObject(index) ?: continue
                val seq = frame.optLong("seq", -1L)
                if (seq < 0L) continue
                if (seq > settings.cursor) settings.cursor = seq
                if (listener != null) deliverFrame(frame, listener)
                consumed += 1
            }
            if (latest > settings.cursor) settings.cursor = latest
            Log.i(Notifier.TAG, "PUSH catch-up frames=$consumed latest=$latest gap=$gap cursor=${settings.cursor}")
            return consumed
        }
    }
}