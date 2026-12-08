package app.dsh.notify

import android.content.Context

/** Small preference store; nothing secret is persisted beyond the saved base URL. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("dsh-notifier", Context.MODE_PRIVATE)

    var baseUrl: String?
        get() = prefs.getString("base_url", null)?.takeIf { it.isNotBlank() }
        set(value) = prefs.edit().putString("base_url", value).apply()

    var keepAwake: Boolean
        get() = prefs.getBoolean("keep_awake", false)
        set(value) = prefs.edit().putBoolean("keep_awake", value).apply()

    var notificationsAsked: Boolean
        get() = prefs.getBoolean("notifications_asked", false)
        set(value) = prefs.edit().putBoolean("notifications_asked", value).apply()

    /** Last push sequence the app has handled; -1 means "start from the server's latest". */
    var cursor: Long
        get() = prefs.getLong("push_cursor", -1L)
        set(value) = prefs.edit().putLong("push_cursor", value).apply()

    /** Optional shared key checked by the plugin endpoint. */
    var pushKey: String
        get() = prefs.getString("push_key", "") ?: ""
        set(value) = prefs.edit().putString("push_key", value).apply()

    /** Gear position in dp, measured from the content area's top and end edge. */
    var gearTop: Int
        get() = prefs.getInt("gear_top", 56)
        set(value) = prefs.edit().putInt("gear_top", value).apply()

    var gearEnd: Int
        get() = prefs.getInt("gear_end", 10)
        set(value) = prefs.edit().putInt("gear_end", value).apply()

    companion object {
        /** Strips a startup link's query and fragment, keeping only scheme, host, port and path. */
        fun normalize(input: String): String? {
            val trimmed = input.trim()
            if (trimmed.isEmpty()) return null
            val withScheme = if (trimmed.contains("://")) trimmed else "http://$trimmed"
            return try {
                val uri = android.net.Uri.parse(withScheme)
                if (uri.host.isNullOrBlank()) return null
                "${uri.scheme}://${uri.host}${if (uri.port > 0) ":" + uri.port else ""}/"
            } catch (_: Exception) {
                null
            }
        }
    }
}
