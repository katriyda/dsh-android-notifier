package app.dsh.notify

import android.content.Context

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

    var cursor: Long
        get() = prefs.getLong("push_cursor", -1L)
        set(value) = prefs.edit().putLong("push_cursor", value).apply()

    var gearTop: Int
        get() = prefs.getInt("gear_top", 56)
        set(value) = prefs.edit().putInt("gear_top", value).apply()

    var gearEnd: Int
        get() = prefs.getInt("gear_end", 10)
        set(value) = prefs.edit().putInt("gear_end", value).apply()

    var islandEnabled: Boolean
        get() = prefs.getBoolean("island_enabled", true)
        set(value) = prefs.edit().putBoolean("island_enabled", value).apply()

    var perSessionAlert: Boolean
        get() = prefs.getBoolean("per_session_alert", true)
        set(value) = prefs.edit().putBoolean("per_session_alert", value).apply()

    var doneDwellSec: Int
        get() = prefs.getInt("done_dwell_sec", 15)
        set(value) = prefs.edit().putInt("done_dwell_sec", value).apply()

    var quietEnabled: Boolean
        get() = prefs.getBoolean("quiet_enabled", false)
        set(value) = prefs.edit().putBoolean("quiet_enabled", value).apply()

    var hideOnLock: Boolean
        get() = prefs.getBoolean("hide_on_lock", true)
        set(value) = prefs.edit().putBoolean("hide_on_lock", value).apply()

    var doneNotify: Boolean
        get() = prefs.getBoolean("done_notify", false)
        set(value) = prefs.edit().putBoolean("done_notify", value).apply()

    var offlineAlert: Boolean
        get() = prefs.getBoolean("offline_alert", true)
        set(value) = prefs.edit().putBoolean("offline_alert", value).apply()

    var islandHintShown: Boolean
        get() = prefs.getBoolean("island_hint_shown", false)
        set(value) = prefs.edit().putBoolean("island_hint_shown", value).apply()

    var pluginLegacy: Boolean
        get() = prefs.getBoolean("plugin_legacy", false)
        set(value) = prefs.edit().putBoolean("plugin_legacy", value).apply()

    var focusSession: String?
        get() = prefs.getString("focus_session", null)
        set(value) = prefs.edit().putString("focus_session", value).apply()

    var focusAtMs: Long
        get() = prefs.getLong("focus_at_ms", 0L)
        set(value) = prefs.edit().putLong("focus_at_ms", value).apply()

    fun focus(sessionId: String) {
        focusSession = sessionId
        focusAtMs = System.currentTimeMillis()
    }

    fun focusedSession(): String? =
        focusSession?.takeIf { System.currentTimeMillis() - focusAtMs < focusWindowMs }

    fun quietNow(): Boolean {
        if (!quietEnabled) return false
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        return hour >= 23 || hour < 8
    }

    companion object {
        const val focusWindowMs = 60_000L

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
