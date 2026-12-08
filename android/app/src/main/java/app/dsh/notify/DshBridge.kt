package app.dsh.notify

import android.webkit.JavascriptInterface

class DshBridge(private val activity: MainActivity) {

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

}
