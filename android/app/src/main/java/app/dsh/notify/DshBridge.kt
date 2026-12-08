package app.dsh.notify

import android.util.Log
import android.webkit.JavascriptInterface
import org.json.JSONObject

/** The only surface the page can reach: page-driven downloads and a liveness hello. */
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
}
