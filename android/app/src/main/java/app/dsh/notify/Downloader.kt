package app.dsh.notify

import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.webkit.URLUtil
import android.widget.Toast
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Saves files the page hands over through its download menu.
 *
 * Chromium WebView can read those blob: URLs but cannot save them, so the page streams
 * the bytes in base64 chunks through [DshBridge] and this class writes them into the
 * system Downloads collection (API 29+) or the app's own files directory on older systems.
 */
class Downloader(private val context: Context) {

    private class Sink(val displayName: String, val uri: Uri?, val file: File?, val stream: OutputStream)

    private val sinks = ConcurrentHashMap<String, Sink>()
    private val main = Handler(Looper.getMainLooper())

    fun begin(name: String, mimeType: String): String {
        val label = cleanName(name)
        val sink = try {
            if (Build.VERSION.SDK_INT >= 29) mediaStoreSink(label, mimeType) else legacySink(label)
        } catch (error: Exception) {
            Log.w(Notifier.TAG, "download open failed", error)
            toastRes(R.string.download_failed)
            return ""
        }
        val id = UUID.randomUUID().toString()
        sinks[id] = sink
        toastRes(R.string.download_started, label)
        return id
    }

    fun chunk(id: String, base64: String): Boolean {
        val sink = sinks[id]
        if (sink == null) {
            Log.w(Notifier.TAG, "download chunk for unknown sink")
            return false
        }
        return try {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            sink.stream.write(bytes)
            true
        } catch (error: Exception) {
            Log.w(Notifier.TAG, "download write failed", error)
            abort(id, report = true)
            false
        }
    }

    fun finish(id: String): Boolean {
        val sink = sinks.remove(id)
        if (sink == null) {
            Log.w(Notifier.TAG, "download finish for unknown sink")
            return false
        }
        return try {
            sink.stream.close()
            sink.uri?.let { uri ->
                val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                context.contentResolver.update(uri, values, null, null)
            }
            toastRes(if (sink.uri == null) R.string.download_saved_app else R.string.download_saved, sink.displayName)
            true
        } catch (error: Exception) {
            Log.w(Notifier.TAG, "download finish failed", error)
            deleteQuietly(sink)
            toastRes(R.string.download_failed)
            false
        }
    }

    fun cancel(id: String) {
        abort(id, report = false)
    }

    fun failed(name: String) {
        toastRes(R.string.download_failed)
        Log.w(Notifier.TAG, "download failed for ${cleanName(name)}")
    }

    /** Downloads an http(s) URL the WebView could not render itself, e.g. a file link. */
    fun saveUrl(url: String, contentDisposition: String?, mimeType: String?, cookie: String?) {
        if (!URLUtil.isNetworkUrl(url)) {
            Log.w(Notifier.TAG, "download url rejected")
            return
        }
        val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
        try {
            val request = DownloadManager.Request(Uri.parse(url)).apply {
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setTitle(name)
                if (!cookie.isNullOrBlank()) addRequestHeader("Cookie", cookie)
                if (!mimeType.isNullOrBlank()) setMimeType(mimeType)
            }
            val manager = context.getSystemService(DownloadManager::class.java)
            manager.enqueue(request)
            toastRes(R.string.download_started, name)
        } catch (error: Exception) {
            Log.w(Notifier.TAG, "download enqueue failed", error)
            toastRes(R.string.download_failed)
        }
    }

    private fun mediaStoreSink(name: String, mimeType: String): Sink {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType.ifBlank { "application/octet-stream" })
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException("insert returned null")
        val stream = resolver.openOutputStream(uri) ?: throw IOException("openOutputStream returned null")
        return Sink(name, uri, null, stream)
    }

    private fun legacySink(name: String): Sink {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
        dir.mkdirs()
        val file = uniqueFile(dir, name)
        return Sink(file.name, null, file, file.outputStream())
    }

    private fun uniqueFile(dir: File, name: String): File {
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val suffix = if (dot > 0) name.substring(dot) else ""
        var candidate = File(dir, name)
        var index = 1
        while (candidate.exists()) candidate = File(dir, "$base ($index)$suffix").also { index++ }
        return candidate
    }

    private fun abort(id: String, report: Boolean) {
        val sink = sinks.remove(id) ?: return
        runCatching { sink.stream.close() }
        deleteQuietly(sink)
        if (report) toastRes(R.string.download_failed)
    }

    private fun deleteQuietly(sink: Sink) {
        sink.uri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
        sink.file?.let { runCatching { it.delete() } }
    }

    private fun cleanName(name: String): String {
        val cleaned = name
            .replace(Regex("[\\\\/:*?\"<>|\u0000-\u001f\u007f]"), "_")
            .trim(' ', '.')
            .take(200)
        return cleaned.ifBlank { "file" }
    }

    private fun toastRes(id: Int, arg: String? = null) {
        val text = if (arg == null) {
            context.getString(id)
        } else {
            context.getString(id, arg)
        }
        main.post { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
    }
}
