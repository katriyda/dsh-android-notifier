package app.dsh.notify

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** One notification event published by the DSH plugin. */
data class PushEvent(
    val seq: Long,
    val kind: String,
    val sessionId: String,
    val title: String,
)

/** In-process connection state shared by the service and the screen. */
object PushRuntime {
    val connected = MutableStateFlow(false)

    fun markConnected(value: Boolean) {
        connected.value = value
    }
}

/**
 * Reads the DSH plugin's push endpoint and posts the events as Android notifications.
 *
 * The stream is a plain `text/event-stream` over a long-lived HTTP GET, so it is read with
 * [HttpURLConnection] on a dedicated thread: no HTTP client dependency is needed for one
 * endpoint, and the socket can be torn down by cancelling the connection.
 */
class DshPushClient(
    private val context: Context,
    private val baseUrl: String,
) {
    private val settings = Settings(context)
    private val notifier = Notifier(context)

    @Volatile
    private var running = false

    @Volatile
    private var connection: HttpURLConnection? = null

    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "dsh-push").apply { isDaemon = true }.also { it.start() }
    }

    fun stop() {
        running = false
        closeConnection()
        thread?.interrupt()
        thread = null
        PushRuntime.markConnected(false)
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
        val since = settings.cursor
        Log.i(Notifier.TAG, "PUSH connect since=${if (since < 0) "latest" else since}")
        val http = (URL(endpoint("stream", if (since < 0) "latest" else since.toString())).openConnection() as HttpURLConnection).apply {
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

    private fun handle(data: String) {
        val json = runCatching { JSONObject(data) }.getOrNull() ?: return
        if (json.optString("type") == "ready") {
            val latest = json.optLong("latest", 0L)
            if (settings.cursor < 0 || settings.cursor > latest) settings.cursor = latest
            return
        }
        val seq = json.optLong("seq", -1L)
        val sessionId = json.optString("sessionId")
        if (seq <= settings.cursor || sessionId.isBlank()) return
        val event = PushEvent(seq, json.optString("kind"), sessionId, json.optString("title"))
        notifier.onNotify(event.kind, event.sessionId, event.title)
        // Advance only after the notification is posted so a crash cannot silently drop it.
        settings.cursor = seq
    }

    private fun endpoint(path: String, since: String): String =
        baseUrl.trimEnd('/') + "/_dsh-notify/" + path + "?since=" + since

    companion object {
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 10_000
        private const val RECONNECT_MS = 1_000L
        private const val BACKOFF_MS = 5_000L
        private const val MAX_BACKOFF_MS = 60_000L
        private const val MAX_ATTEMPT = 12

        /** Fetch the backlog once; used by the periodic catch-up job. */
        fun poll(context: Context, baseUrl: String): Int {
            val settings = Settings(context)
            val notifier = Notifier(context)
            val since = settings.cursor
            val root = baseUrl.trimEnd('/')
            val url = "$root/_dsh-notify/poll?since=" + if (since < 0) "latest" else since.toString()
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
                    notifier.onNotify(event.optString("kind"), sessionId, event.optString("title"))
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
