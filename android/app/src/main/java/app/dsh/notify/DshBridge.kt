package app.dsh.notify

import android.util.Log
import android.webkit.JavascriptInterface
import org.json.JSONObject

/** The only surface the page can reach; every call is logged under the DshNotify tag. */
class DshBridge(private val activity: MainActivity) {

    @JavascriptInterface
    fun hello(payload: String) {
        val version = runCatching { JSONObject(payload).optInt("v", 0) }.getOrDefault(0)
        Log.i(Notifier.TAG, "HELLO v$version")
        activity.runOnUiThread { activity.onPluginReady() }
    }

    /** Opens a destination for a page-driven download; the empty string means it was refused. */
    @JavascriptInterface
    fun downloadStart(name: String, mimeType: String): String = activity.beginDownload(name, mimeType)

    @JavascriptInterface
    fun downloadChunk(id: String, base64: String): Boolean = activity.appendDownload(id, base64)

    @JavascriptInterface
    fun downloadEnd(id: String): Boolean = activity.endDownload(id)

    @JavascriptInterface
    fun downloadCancel(id: String) {
        activity.cancelDownload(id)
    }

    @JavascriptInterface
    fun downloadFailed(name: String) {
        activity.failDownload(name)
    }

    @JavascriptInterface
    fun downloadUrl(url: String, contentDisposition: String, mimeType: String) {
        activity.downloadFromUrl(url, contentDisposition, mimeType)
    }

    @JavascriptInterface
    fun notify(payload: String) {
        val json = runCatching { JSONObject(payload) }.getOrNull()
        if (json == null) {
            Log.w(Notifier.TAG, "NOTIFY malformed payload")
            return
        }
        val kind = json.optString("kind", "")
        val sessionId = json.optString("sessionId", "")
        val title = json.optString("title", "")
        Log.i(Notifier.TAG, "NOTIFY kind=$kind session=$sessionId")
        activity.deliverNotification(kind, sessionId, title)
    }
}
