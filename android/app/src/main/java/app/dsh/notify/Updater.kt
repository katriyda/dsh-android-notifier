package app.dsh.notify

import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Reads the latest GitHub release so the settings panel can offer an upgrade link. */
object Updater {

    private const val API = "https://api.github.com/repos/katriyda/dsh-android-notifier/releases/latest"

    data class Release(val tag: String, val pageUrl: String, val apkUrl: String?)

    sealed interface Outcome {
        data class Newer(val release: Release) : Outcome
        data object UpToDate : Outcome
        data object Failed : Outcome
    }

    /** Runs the network call off the UI thread; the callback fires on the calling thread. */
    fun check(installedVersion: String, onDone: (Outcome) -> Unit) {
        Thread {
            val outcome = try {
                query(installedVersion)
            } catch (error: Exception) {
                Log.w(Notifier.TAG, "update check failed", error)
                Outcome.Failed
            }
            onDone(outcome)
        }.apply { isDaemon = true }.start()
    }

    private fun query(installedVersion: String): Outcome {
        val connection = (URL(API).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "dsh-notifier/$installedVersion")
        }
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                Log.w(Notifier.TAG, "update check HTTP $code")
                return Outcome.Failed
            }
            val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            val tag = json.optString("tag_name")
            if (tag.isBlank()) return Outcome.Failed
            var apkUrl: String? = null
            val assets = json.optJSONArray("assets")
            for (index in 0 until (assets?.length() ?: 0)) {
                val asset = assets?.optJSONObject(index) ?: continue
                if (!asset.optString("name").endsWith(".apk")) continue
                apkUrl = asset.optString("browser_download_url").takeIf { it.isNotBlank() }
                break
            }
            val pageUrl = json.optString("html_url")
                .ifBlank { "https://github.com/katriyda/dsh-android-notifier/releases" }
            val latest = tag.removePrefix("v")
            return if (compare(latest, installedVersion) > 0) {
                Outcome.Newer(Release(latest, pageUrl, apkUrl))
            } else {
                Outcome.UpToDate
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun compare(latest: String, installed: String): Int {
        val left = parts(latest)
        val right = parts(installed)
        for (index in 0 until maxOf(left.size, right.size)) {
            val diff = (left.getOrNull(index) ?: 0) - (right.getOrNull(index) ?: 0)
            if (diff != 0) return if (diff > 0) 1 else -1
        }
        return 0
    }

    private fun parts(version: String): List<Int> =
        version.trim().removePrefix("v").split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
}
