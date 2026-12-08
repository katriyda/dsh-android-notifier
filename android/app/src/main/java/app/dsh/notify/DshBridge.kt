package app.dsh.notify

import android.webkit.JavascriptInterface

/** The only surface the page can reach: page-driven downloads. */
class DshBridge(private val activity: MainActivity) {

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

}
