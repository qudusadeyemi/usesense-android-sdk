package com.usesense.sdk.address

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/**
 * What background observation keeps between wake-ups. The windows (with the
 * geofence centre, which is the person's address, and the pepper) are
 * sealed with the same Keystore-backed [SecretBox] as the tokens. The
 * timers and counters next to them say nothing about the person and are
 * kept in the clear so a wake-up can read them cheaply.
 */
internal class ObservationStore(
    context: Context,
    private val box: SecretBox = AddressStore.boxOverride ?: KeystoreSecretBox(),
) {
    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun windows(): List<ObservationWindow> = synchronized(LOCK) {
        memory?.let { return@synchronized it }
        val raw = prefs.getString(KEY_WINDOWS, null) ?: return@synchronized emptyList()
        runCatching {
            val arr = JSONArray(String(box.open(Base64.decode(raw, Base64.NO_WRAP)), Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(ObservationWindow::fromJson) }
        }.getOrElse {
            // Unreadable (the key went with a backup restore): nothing to observe.
            prefs.edit().remove(KEY_WINDOWS).apply()
            emptyList()
        }
    }

    fun window(windowId: String): ObservationWindow? = windows().firstOrNull { it.windowId == windowId }

    /** Replaces [w] (by id) or adds it. */
    fun save(w: ObservationWindow) = synchronized(LOCK) {
        write(windows().filter { it.windowId != w.windowId } + w)
    }

    /** Applies [change] to the stored window, if there is one, and returns the result. */
    fun update(windowId: String, change: (ObservationWindow) -> ObservationWindow): ObservationWindow? = synchronized(LOCK) {
        val cur = window(windowId) ?: return@synchronized null
        val next = change(cur)
        save(next)
        next
    }

    fun remove(windowId: String) = synchronized(LOCK) {
        write(windows().filter { it.windowId != windowId })
        prefs.edit().apply { prefs.all.keys.filter { it.endsWith("|$windowId") }.forEach { remove(it) } }.apply()
    }

    private fun write(list: List<ObservationWindow>) {
        if (list.isEmpty()) {
            memory = null
            prefs.edit().remove(KEY_WINDOWS).apply()
            return
        }
        val sealed = runCatching { box.seal(JSONArray(list.map { it.toJson() }).toString().toByteArray(Charsets.UTF_8)) }.getOrNull()
        if (sealed == null) {
            // Never in the clear: held for this process only.
            memory = list
            prefs.edit().remove(KEY_WINDOWS).apply()
            return
        }
        memory = null
        prefs.edit().putString(KEY_WINDOWS, Base64.encodeToString(sealed, Base64.NO_WRAP)).commit()
    }

    // ── Timers and counters (not personal) ───────────────────────────────────

    fun long(key: String, windowId: String? = null): Long = prefs.getLong(k(key, windowId), 0L)

    fun putLong(key: String, value: Long, windowId: String? = null) {
        prefs.edit().putLong(k(key, windowId), value).apply()
    }

    /** Written before returning: for a broadcast the process may not outlive (ACTION_SHUTDOWN). */
    fun putLongNow(key: String, value: Long, windowId: String? = null) {
        prefs.edit().putLong(k(key, windowId), value).commit()
    }

    fun int(key: String, windowId: String? = null): Int = prefs.getInt(k(key, windowId), 0)

    fun putInt(key: String, value: Int, windowId: String? = null) {
        prefs.edit().putInt(k(key, windowId), value).apply()
    }

    fun string(key: String, windowId: String? = null): String? = prefs.getString(k(key, windowId), null)

    fun putString(key: String, value: String?, windowId: String? = null) {
        prefs.edit().apply { if (value == null) remove(k(key, windowId)) else putString(k(key, windowId), value) }.apply()
    }

    fun flag(key: String, windowId: String? = null): Boolean = prefs.getBoolean(k(key, windowId), false)

    fun putFlag(key: String, value: Boolean, windowId: String? = null) {
        prefs.edit().putBoolean(k(key, windowId), value).apply()
    }

    private fun k(key: String, windowId: String?) = if (windowId == null) key else "$key|$windowId"

    /** The last progress read, for [AddressCheck.status] without a network call. */
    fun lastProgress(windowId: String): JSONObject? = string(KEY_PROGRESS, windowId)?.let { runCatching { JSONObject(it) }.getOrNull() }

    fun saveLastProgress(windowId: String, summary: JSONObject) = putString(KEY_PROGRESS, summary.toString(), windowId)

    fun clearAll() = synchronized(LOCK) {
        memory = null
        prefs.edit().clear().commit()
    }

    companion object {
        /**
         * True when a window is kept on this install: cheap (no Keystore, no
         * SQLite), so a broadcast in an app that never observed returns at once.
         */
        @JvmStatic
        fun inUse(context: Context): Boolean = memory != null ||
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(KEY_WINDOWS)

        const val PREFS = "com.usesense.address.observation"
        private const val KEY_WINDOWS = "windows"
        private const val KEY_PROGRESS = "progress"
        private val LOCK = Any()
        @Volatile private var memory: List<ObservationWindow>? = null

        // Timer keys.
        const val LAST_BURST = "last_burst_ms"
        const val LAST_SCAN = "last_scan_ms"
        const val LAST_HEARTBEAT = "last_heartbeat_ms"
        const val LAST_UPLOAD = "last_upload_ms"
        const val NEXT_UPLOAD = "next_upload_ms"
        const val UPLOAD_FAILURES = "upload_failures"
        /** The fingerprint of a token the server answered 401 to (never the token itself). */
        const val UPLOAD_BLOCKED = "upload_blocked"
        /** When that token was first refused, and how many 401s in a row since. */
        const val AUTH_HALTED_AT = "auth_halted_at_ms"
        const val AUTH_REFUSALS = "auth_refusals"
        /** When the refused token is tried again (0: at once). */
        const val AUTH_RETRY_AT = "auth_retry_at_ms"
        const val LAST_FIX = "last_fix_ms"
        /** HS-5a: when the phone last shut down cleanly (ACTION_SHUTDOWN), sent with heartbeats after the boot. */
        const val LAST_SHUTDOWN = "last_shutdown_ms"
        const val LAST_WAKE = "last_wake_ms"
        const val ACTIVITY = "activity"
        const val STILL_SINCE = "still_since_ms"
        const val PERIOD_REGISTERED = "period_registered"
        const val GEOFENCE_AT = "geofence_registered_ms"
        const val UPDATES_INTERVAL = "updates_interval_s"
        const val ASKED_PREFIX = "asked."
    }
}
