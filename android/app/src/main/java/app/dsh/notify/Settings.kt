package app.dsh.notify

import android.content.Context
import org.json.JSONObject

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

    var islandHintShown: Boolean
        get() = prefs.getBoolean("island_hint_shown", false)
        set(value) = prefs.edit().putBoolean("island_hint_shown", value).apply()

    var pluginLegacy: Boolean
        get() = prefs.getBoolean("plugin_legacy", false)
        set(value) = prefs.edit().putBoolean("plugin_legacy", value).apply()

    var bootId: String?
        get() = prefs.getString("boot_id", null)?.takeIf { it.isNotBlank() }
        set(value) = prefs.edit().putString("boot_id", value).apply()

    var cursorBoot: String?
        get() = prefs.getString("cursor_boot", null)?.takeIf { it.isNotBlank() }
        set(value) = prefs.edit().putString("cursor_boot", value).apply()

    var lastConnectedAt: Long
        get() = prefs.getLong("last_connected_at", 0L)
        set(value) = prefs.edit().putLong("last_connected_at", value).apply()

    var lastByteAt: Long
        get() = prefs.getLong("last_byte_at", 0L)
        set(value) = prefs.edit().putLong("last_byte_at", value).apply()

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

    fun resetCursor(seq: Long, boot: String?) {
        prefs.edit().putLong("push_cursor", seq).putString("cursor_boot", boot).apply()
    }

    fun alertKeys(): Set<String> = ledgerKeys(readLedger()).toSet()

    fun markAlert(key: String) {
        if (key.isBlank()) return
        val ledger = readLedger()
        if (ledger.has(key)) return
        ledger.put(key, System.currentTimeMillis())
        writeLedger(ledger)
    }

    fun pruneAlerts(nowMs: Long, keepMs: Long = 24 * 60 * 60_000L) {
        val ledger = readLedger()
        val stale = ledgerKeys(ledger).filter { key -> nowMs - ledger.optLong(key, nowMs) > keepMs }
        if (stale.isEmpty()) return
        for (key in stale) ledger.remove(key)
        writeLedger(ledger)
    }

    private fun readLedger(): JSONObject =
        runCatching { JSONObject(prefs.getString("alert_ledger", null) ?: "{}") }.getOrElse { JSONObject() }

    private fun writeLedger(ledger: JSONObject) {
        prefs.edit().putString("alert_ledger", ledger.toString()).apply()
    }

    private fun ledgerKeys(ledger: JSONObject): List<String> {
        val keys = mutableListOf<String>()
        val iterator = ledger.keys()
        while (iterator.hasNext()) keys += iterator.next()
        return keys
    }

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
