package com.usesense.sdk.address

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Hosted push (optional): when the organisation added its Firebase service
 * account in Sense, Sense pushes address messages straight to the app. The
 * app hands the SDK its FCM token; the SDK registers it for every address
 * check this phone holds, and again whenever a new one starts.
 *
 * A Sense message's data keys start `usesense_`: usesense_notification_id,
 * usesense_template, usesense_window_id, usesense_claim_id,
 * usesense_visit_id, usesense_expires_at. The nightly wake (passive route)
 * is data only: usesense_kind = observation_wake, usesense_window_id.
 */
internal object AddressPush {
    private const val PREFS = "usesense_address_push"
    private const val KEY_TOKEN = "fcm_token"
    const val DATA_NOTIFICATION = "usesense_notification_id"
    const val DATA_WINDOW = "usesense_window_id"
    const val DATA_TEMPLATE = "usesense_template"
    const val DATA_EXPIRES = "usesense_expires_at"
    const val DATA_KIND = "usesense_kind"
    const val KIND_WAKE = "observation_wake"

    /** Tests replace it to run the registration inline. */
    internal var launch: (suspend () -> Unit) -> Unit = { work -> scope.launch { runCatching { work() } } }
    /** Tests replace it to see the requests. */
    internal var client: (String) -> AddressClient = { AddressClient(it) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun token(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() }

    fun setToken(context: Context, fcmToken: String) {
        val t = fcmToken.trim()
        if (t.isEmpty()) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_TOKEN, t).apply()
        launch { register(context, AddressStore(context).tokens(), t) }
    }

    fun forget(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_TOKEN).apply()
    }

    fun onWindowSaved(context: Context, window: AddressToken) {
        val t = token(context) ?: return
        if (!window.isObservation) return
        launch { register(context, listOf(window), t) }
    }

    /** Quiet on failure: the app hands the token over again at its next start. */
    internal fun register(@Suppress("UNUSED_PARAMETER") context: Context, windows: List<AddressToken>, fcmToken: String) {
        for (w in windows) {
            if (!w.isObservation || w.windowId == null) continue
            runCatching { client(w.apiBaseUrl).registerPush(w, fcmToken) }
        }
    }

    fun isOurs(data: Map<String, String>): Boolean = !data[DATA_NOTIFICATION].isNullOrBlank() || isWake(data)

    /** The server's nightly wake: no notification, the SDK takes its readings. */
    fun isWake(data: Map<String, String>): Boolean = data[DATA_KIND] == KIND_WAKE

    /** The prompt a tapped Sense push stands for (Android puts the data in the launch intent's extras). */
    fun tapLink(intent: Intent): AddressDeepLink? {
        val n = intent.getStringExtra(DATA_NOTIFICATION)?.takeIf { it.isNotBlank() } ?: return null
        return AddressDeepLink(n, null, intent.getStringExtra(DATA_WINDOW)?.takeIf { it.isNotBlank() }, null, null)
    }

    fun show(context: Context, data: Map<String, String>, title: String?, body: String?): Boolean {
        if (isWake(data)) {
            AddressObservation.onWake(context, data[DATA_WINDOW]?.takeIf { it.isNotBlank() })
            return true
        }
        if (!isOurs(data) || title.isNullOrBlank()) return false
        val expires = data[DATA_EXPIRES]?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0L
        if (expires in 1..System.currentTimeMillis()) return true
        AddressNotifications.show(
            context,
            LocalPrompt(
                id = data.getValue(DATA_NOTIFICATION), template = data[DATA_TEMPLATE] ?: "", title = title, body = body ?: "",
                dueAtMs = 0L, expiresAtMs = expires, action = data["usesense_actions"]?.split(",")?.firstOrNull()?.takeIf { it.isNotBlank() }, windowId = data[DATA_WINDOW],
            ),
        )
        return true
    }
}
