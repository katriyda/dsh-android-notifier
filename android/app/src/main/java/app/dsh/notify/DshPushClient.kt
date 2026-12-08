package app.dsh.notify

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** One push event published by the DSH plugin. */
data class PushEvent(
    val seq: Long,
    val timeMs: Long,
    val kind: String,
    val sessionId: String,
    val title: String,
    val summary: String = "",
    val awaitingKind: String? = null,
    val reason: String? = null,
    val startedAtMs: Long = 0,
)

/** What the push client reports to the service besides plain connectivity. */
interface PushListener {
    fun onEvent(event: PushEvent)

    /** Replaces the island registry with the plugin's authoritative snapshot. */
    fun onSnapshot(seq: Long, sessions: List<SnapshotSession>)

    /** The plugin does not speak the island protocol (it predates `/state` and the v2 stream). */
    fun onProtocolLegacy()
}

/** In-process connection state shared by the service and the screen. */
object PushRuntime {
    val connected = MutableStateFlow(false)

    fun markConnected(value: Boolean) {
        connected.value = value
    }
}

/**
 * Reads the DSH plugin's push endpoint and hands the events to the island registry.
 *
 * The stream is a plain `text/event-stream` over a long-lived HTTP GET, so it is read with
 * [HttpURLConnection] on a dedicated thread: no HTTP client dependency is needed for one
 * endpoint, and the socket can be torn down by cancelling the connection.
 */
class DshPushClient(
    private val context: Context,
    private val baseUrl: String,
    private val listener: PushListener,
) {
    private val settings = Settings(context)

    @Volatile
    private var running = false

    @Volatile
    private var connection: HttpURLConnection? = null

    /** Events at or below this sequence are already covered by the snapshot. */
    private var snapshotFloor = -1L

    private var thread: Thread? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    fun start() {
        if (running) return
        running = true
        watchNetwork()
        thread = Thread({ loop() }, "dsh-push").apply { isDaemon = true }.also { it.start() }
    }

    fun stop() {
        running = false
        unwatchNetwork()
        closeConnection()
        thread?.interrupt()
        thread = null
        PushRuntime.markConnected(false)
    }

    /** A wifi switch must reopen the stream at once instead of waiting out the backoff. */
    private fun watchNetwork() {
        if (networkCallback != null) return
        try {
            val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (running) closeConnection()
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

    private fun loop() {
        var attempt = 0
        while (running) {
            val opened = try {
                stream()
            } catch (error: Exception) {
                if (running) Log.w(Notifier.TAG, "PUSH stream failed: ${error.message}")
                false
            }
            if (!running) return
            PushRuntime.markConnected(false)
            // A stream that had opened and then ended is a server-side close; reconnect quickly.
            attempt = if (opened) 0 else minOf(attempt + 1, MAX_ATTEMPT)
            val delay = if (attempt == 0) RECONNECT_MS else minOf(BACKOFF_MS * attempt, MAX_BACKOFF_MS)
            try {
                Thread.sleep(delay)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    /** Streams events until the server closes or the client stops; true means the stream opened. */
    private fun stream(): Boolean {
        refreshSnapshot()
        val since = settings.cursor
        Log.i(Notifier.TAG, "PUSH connect since=${if (since < 0) "latest" else since}")
        val http = (URL(endpoint("stream", if (since < 0) "latest" else since.toString()) + "&v=2").openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = 0
            setRequestProperty("Accept", "text/event-stream")
            setRequestProperty("Cache-Control", "no-cache")
        }
        connection = http
        try {
            if (http.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${http.responseCode}")
            PushRuntime.markConnected(true)
            Log.i(Notifier.TAG, "PUSH open")
            val reader = http.inputStream.bufferedReader()
            val data = StringBuilder()
            while (running) {
                val line = reader.readLine() ?: break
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
            Log.i(Notifier.TAG, "PUSH closed")
            return true
        } finally {
            if (connection === http) connection = null
            try {
                http.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Fetches `/state` before every (re)connect: the registry is replaced wholesale, so a
     * reconnect after a missed window cannot keep ghost sessions from before.
     */
    private fun refreshSnapshot() {
        val url = root() + "/_dsh-notify/state"
        val http = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
        }
        try {
            val code = http.responseCode
            if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                Log.i(Notifier.TAG, "PUSH state unavailable: plugin is older")
                listener.onProtocolLegacy()
                snapshotFloor = -1L
                return
            }
            if (code != HttpURLConnection.HTTP_OK) {
                Log.w(Notifier.TAG, "PUSH state HTTP $code")
                return
            }
            val body = JSONObject(http.inputStream.bufferedReader().use { it.readText() })
            val sessions = mutableListOf<SnapshotSession>()
            val array = body.optJSONArray("sessions")
            for (index in 0 until (array?.length() ?: 0)) {
                val entry = array?.optJSONObject(index) ?: continue
                val id = entry.optString("id")
                if (id.isBlank()) continue
                sessions += SnapshotSession(
                    id = id,
                    title = entry.optString("title"),
                    phase = entry.optString("phase"),
                    awaitingKind = entry.optString("awaitingKind").takeIf { it.isNotBlank() && it != "null" },
                    summary = entry.optString("summary"),
                    sinceMs = entry.optLong("sinceMs", 0L),
                    updatedAt = entry.optLong("updatedAt", 0L),
                )
            }
            val seq = body.optLong("seq", 0L)
            snapshotFloor = seq
            if (settings.cursor < 0 || settings.cursor > seq) settings.cursor = seq
            Log.i(Notifier.TAG, "PUSH state seq=$seq sessions=${sessions.size}")
            listener.onSnapshot(seq, sessions)
        } catch (error: Exception) {
            Log.w(Notifier.TAG, "PUSH state failed: ${error.message}")
        } finally {
            http.disconnect()
        }
    }

    private fun handle(data: String) {
        val json = runCatching { JSONObject(data) }.getOrNull() ?: return
        if (json.optString("type") == "ready") {
            val latest = json.optLong("latest", 0L)
            if (json.has("protocol")) {
                settings.pluginLegacy = false
            } else {
                settings.pluginLegacy = true
            }
            if (settings.cursor < 0 || settings.cursor > latest) settings.cursor = latest
            return
        }
        val seq = json.optLong("seq", -1L)
        val sessionId = json.optString("sessionId")
        if (sessionId.isBlank()) return
        if (seq <= snapshotFloor) {
            // A replay from before the snapshot would roll the island backwards.
            if (seq > settings.cursor) settings.cursor = seq
            return
        }
        val startedAt = json.optLong("startedAt", 0L)
        val event = PushEvent(
            seq = seq,
            timeMs = json.optLong("time", 0L) * 1000L,
            kind = json.optString("kind"),
            sessionId = sessionId,
            title = json.optString("title"),
            summary = json.optString("summary"),
            awaitingKind = json.optString("awaitingKind").takeIf { it.isNotBlank() && it != "null" },
            reason = json.optString("reason").takeIf { it.isNotBlank() && it != "null" },
            startedAtMs = startedAt,
        )
        listener.onEvent(event)
        // Advance only after the event is applied so a crash cannot silently drop it.
        settings.cursor = seq
    }

    private fun root(): String = baseUrl.trimEnd('/')

    private fun endpoint(path: String, since: String): String = root() + "/_dsh-notify/" + path + "?since=" + since

    companion object {
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 10_000
        private const val RECONNECT_MS = 1_000L
        private const val BACKOFF_MS = 2_000L
        private const val MAX_BACKOFF_MS = 4_000L
        private const val MAX_ATTEMPT = 12

        /** Fetch the backlog once; used by the periodic catch-up job. */
        fun poll(context: Context, baseUrl: String): Int {
            val settings = Settings(context)
            val notifier = Notifier(context)
            val since = settings.cursor
            val root = baseUrl.trimEnd('/')
            val url = "$root/_dsh-notify/poll?since=" + if (since < 0) "latest" else since.toString() + "&v=2"
            val http = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
            }
            try {
                if (http.responseCode != HttpURLConnection.HTTP_OK) return 0
                val body = JSONObject(http.inputStream.bufferedReader().use { it.readText() })
                val latest = body.optLong("latest", 0L)
                if (since < 0 || since > latest) {
                    settings.cursor = latest
                    return 0
                }
                val events = body.optJSONArray("events") ?: return 0
                var delivered = 0
                for (index in 0 until events.length()) {
                    val event = events.optJSONObject(index) ?: continue
                    val seq = event.optLong("seq", -1L)
                    if (seq <= settings.cursor) continue
                    val sessionId = event.optString("sessionId")
                    if (sessionId.isBlank()) continue
                    notifier.onNotify(
                        PushEvent(
                            seq = seq,
                            timeMs = event.optLong("time", 0L) * 1000L,
                            kind = event.optString("kind"),
                            sessionId = sessionId,
                            title = event.optString("title"),
                            summary = event.optString("summary"),
                            awaitingKind = event.optString("awaitingKind").takeIf { it.isNotBlank() && it != "null" },
                            reason = event.optString("reason").takeIf { it.isNotBlank() && it != "null" },
                        ),
                        allowInForeground = false,
                    )
                    settings.cursor = seq
                    delivered += 1
                }
                return delivered
            } finally {
                http.disconnect()
            }
        }
    }
}
