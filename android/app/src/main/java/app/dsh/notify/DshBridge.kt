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
