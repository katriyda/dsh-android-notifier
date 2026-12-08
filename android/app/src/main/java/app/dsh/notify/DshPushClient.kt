package app.dsh.notify

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** One notification event published by the DSH plugin. */
data class PushEvent(
    val seq: Long,
    val kind: String,
    val sessionId: String,
    val title: String,
)

/** In-process connection state shared by the service, the screen and the catch-up job. */
object PushRuntime {
    val connected = MutableStateFlow(false)
    val lastEventAt = MutableStateFlow(0L)

    fun markConnected(value: Boolean) {
        connected.value = value
    }
}

/** Reads the DSH plugin's push endpoint and posts the events as Android notifications. */
class DshPushClient(
    private val context: Context,
    private val baseUrl: String,
    private val key: String,
) {
    private val settings = Settings(context)
    private val notifier = Notifier(context)
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private var source: EventSource? = null
    private var retryAt = 0L
    private var attempts = 0

    fun start() {
        attempts = 0
        connect()
    }

    fun stop() {
        source?.cancel()
        source = null
        PushRuntime.markConnected(false)
    }

    private fun connect() {
        val since = settings.cursor
        val url = endpoint("stream").newBuilder()
            .addQueryParameter("since", if (since < 0) "latest" else since.toString())
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Accept", "text/event-stream")
            .build()
        Log.i(Notifier.TAG, "PUSH connect since=${if (since < 0) "latest" else since}")
        source = EventSources.createFactory(http).newEventSource(request, object : EventSourceListener() {
            override fun onOpen(eventSource: EventSource, response: Response) {
                attempts = 0
                PushRuntime.markConnected(true)
                Log.i(Notifier.TAG, "PUSH open")
            }

            override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                handle(data)
            }

            override fun onClosed(eventSource: EventSource) {
                PushRuntime.markConnected(false)
                Log.i(Notifier.TAG, "PUSH closed")
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                PushRuntime.markConnected(false)
                Log.w(Notifier.TAG, "PUSH failed: ${t?.message ?: response?.code}")
                retry()
            }
        })
    }

    private fun retry() {
        val delay = minOf(5_000L * (attempts + 1), 60_000L)
        attempts += 1
        retryAt = System.currentTimeMillis() + delay
        Thread {
            Thread.sleep(delay)
            if (retryAt <= System.currentTimeMillis() + 1000) {
                source?.cancel()
                connect()
            }
        }.apply { isDaemon = true }.start()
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
        settings.cursor = seq
        val event = PushEvent(seq, json.optString("kind"), sessionId, json.optString("title"))
        PushRuntime.lastEventAt.value = System.currentTimeMillis()
        notifier.onNotify(event.kind, event.sessionId, event.title)
    }

    private fun endpoint(path: String): HttpUrl {
        val root = baseUrl.trimEnd('/')
        val builder = "$root/_dsh-notify/$path".toHttpUrl().newBuilder()
        if (key.isNotBlank()) builder.addQueryParameter("key", key)
        return builder.build()
    }

    companion object {
        /** Fetch the backlog once; used by the periodic catch-up job. */
        fun poll(context: Context, baseUrl: String, key: String): Int {
            val settings = Settings(context)
            val notifier = Notifier(context)
            val since = settings.cursor
            val root = baseUrl.trimEnd('/')
            val url = "$root/_dsh-notify/poll".toHttpUrl().newBuilder()
                .addQueryParameter("since", if (since < 0) "latest" else since.toString())
                .apply { if (key.isNotBlank()) addQueryParameter("key", key) }
                .build()
            val request = Request.Builder().url(url).build()
            val client = OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return 0
                val body = JSONObject(response.body?.string().orEmpty())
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
                    settings.cursor = seq
                    val kind = event.optString("kind")
                    val sessionId = event.optString("sessionId")
                    if (sessionId.isBlank()) continue
                    notifier.onNotify(kind, sessionId, event.optString("title"))
                    delivered += 1
                }
                return delivered
            }
        }
    }
}
