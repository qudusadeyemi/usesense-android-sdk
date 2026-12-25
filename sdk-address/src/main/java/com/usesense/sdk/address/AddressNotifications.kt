package com.usesense.sdk.address

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * Local notifications for the window (SDK-37), so prompts reach the person
 * without the operator's push setup. The texts and times come from the
 * server; the SDK only schedules and shows them. A tap opens the progress
 * screen.
 *
 * Since Phase 2 the SDK's manifest declares POST_NOTIFICATIONS (spec 8.12);
 * a host app may remove it with `tools:node="remove"`. On Android 13 and
 * later, without it (or without the person's grant) nothing is shown and
 * nothing fails. No exact alarm is used: a reminder may arrive a few
 * minutes late, which these messages allow for. Alarms do not survive a
 * reboot; they are set again the next time the module runs ([reschedule]).
 */
internal object AddressNotifications {
    const val CHANNEL = "usesense_address"
    /**
     * Every notification the module posts carries this tag, so its ids never
     * meet the host app's (an id is unique per tag), and the module cancels
     * only what it posted.
     */
    const val TAG = "com.usesense.address"
    private const val EXTRA_ID = "usesense.address.prompt_id"
    const val EXTRA_ACTION = "usesense.address.action"
    const val EXTRA_NOTIFICATION = "usesense.address.notification_id"
    const val EXTRA_WINDOW = "usesense.address.window_id"
    /** The prompt's template and expiry, so an opened NT-UNANNOUNCED starts its countdown (SDK-35). */
    const val EXTRA_TEMPLATE = "usesense.address.template"
    const val EXTRA_EXPIRES = "usesense.address.expires_at_ms"
    /** Inexact window for an alarm: the system may batch it inside this. */
    private const val WINDOW_MS = 10 * 60_000L

    /** NT-4: nothing between 21:00 and 07:00 Place time (notifications/policy.ts). */
    const val QUIET_START_MIN = 21 * 60
    const val QUIET_END_MIN = 7 * 60

    /**
     * Messages the quiet hours do not hold (catalogue.ts quietHours):
     * the unannounced check-in is exempt, and a setup failure is exempt in
     * the hours after setup, which only the server can tell; it is only ever
     * sent while that holds. The device's own reminder at the start of the
     * unannounced slot is exempt too: the person chose that time (RE-24).
     */
    val QUIET_EXEMPT = setOf("NT-UNANNOUNCED", "NT-SETUP-FAIL", UnannouncedCheckIn.REMINDER_TEMPLATE)

    /** True when this app may post: the permission declared (13+), granted, and notifications on. */
    fun canPost(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (!declaresPostNotifications(context)) return false
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    /** Whether to offer to turn reminders on: Android 13+, declared by the host, not granted yet. */
    fun canAsk(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && declaresPostNotifications(context) &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

    fun declaresPostNotifications(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions?.contains("android.permission.POST_NOTIFICATIONS") == true
    }.getOrDefault(false)

    /**
     * What to do with each prompt now: show it, set an alarm for it, or
     * drop it (expired). Pure, so the rules are tested on the JVM.
     */
    enum class Plan { SHOW_NOW, SCHEDULE, DROP }

    fun plan(prompt: LocalPrompt, nowMs: Long): Plan = when {
        prompt.expiresAtMs in 1..nowMs -> Plan.DROP
        prompt.dueAtMs > nowMs -> Plan.SCHEDULE
        else -> Plan.SHOW_NOW
    }

    /** The Place's zone for [prompt]: its own, else the phone's. */
    fun zoneOf(prompt: LocalPrompt): java.time.ZoneId =
        prompt.timeZone?.let { runCatching { java.time.ZoneId.of(it) }.getOrNull() } ?: java.time.ZoneId.systemDefault()

    /**
     * NT-4 at the moment a reminder is due on the device: when it falls in
     * the quiet hours, the time they end (07:00 Place time); otherwise null.
     * Exempt messages are never held.
     */
    fun quietUntil(prompt: LocalPrompt, nowMs: Long, zone: java.time.ZoneId = zoneOf(prompt)): Long? {
        if (prompt.template in QUIET_EXEMPT) return null
        return quietEnd(nowMs, zone)
    }

    /** When [atMs] falls in the quiet hours in [zone], the time they end (07:00); otherwise null. */
    fun quietEnd(atMs: Long, zone: java.time.ZoneId): Long? {
        val local = java.time.Instant.ofEpochMilli(atMs).atZone(zone)
        val minutes = local.hour * 60 + local.minute
        if (minutes in QUIET_END_MIN until QUIET_START_MIN) return null
        val day = if (minutes >= QUIET_START_MIN) local.toLocalDate().plusDays(1) else local.toLocalDate()
        return java.time.ZonedDateTime.of(day, java.time.LocalTime.of(7, 0), zone).toInstant().toEpochMilli()
    }

    /** NT-4 for a time the device plans: [atMs], or 07:00 when it falls inside 21:00 to 07:00 in [zone]. */
    fun outsideQuietHours(atMs: Long, zone: java.time.ZoneId): Long = quietEnd(atMs, zone) ?: atMs

    /** What the alarm does when a scheduled reminder comes due (A4). */
    sealed class Fire {
        object Show : Fire()
        object Drop : Fire()
        data class Hold(val untilMs: Long) : Fire()
    }

    /**
     * A scheduled reminder came due: shown only while its window is still
     * running on this phone (its token held, not ended), outside the quiet
     * hours, and before it expires. In the quiet hours it waits for 07:00,
     * unless it would have expired by then.
     */
    fun onDue(prompt: LocalPrompt, store: AddressStore, nowMs: Long): Fire {
        if (plan(prompt, nowMs) == Plan.DROP) return Fire.Drop
        if (!store.windowActive(prompt.windowId, nowMs)) return Fire.Drop
        val until = quietUntil(prompt, nowMs) ?: return Fire.Show
        return if (prompt.expiresAtMs in 1..until) Fire.Drop else Fire.Hold(until)
    }

    /**
     * Schedules [prompts] (replacing one with the same id) and shows any
     * that are due. What is still to come is remembered in [store].
     */
    fun schedule(context: Context, store: AddressStore, prompts: List<LocalPrompt>, nowMs: Long = System.currentTimeMillis()) {
        if (prompts.isEmpty()) return
        val keep = store.scheduled().filter { old -> prompts.none { it.id == old.id } }.toMutableList()
        for (p in prompts) {
            when (plan(p, nowMs)) {
                Plan.DROP -> cancelAlarm(context, p.id)
                Plan.SHOW_NOW -> show(context, p)
                Plan.SCHEDULE -> {
                    setAlarm(context, p)
                    keep += p
                }
            }
        }
        store.saveScheduled(keep.filter { plan(it, nowMs) == Plan.SCHEDULE })
    }

    /**
     * Replaces the reminders the device planned for [windowId] (ids starting
     * with [idPrefix]) with [planned]: the old ones not planned again lose
     * their alarms, the rest are set (by id, so one planned again is not
     * doubled). Other windows' reminders, the server's prompts, and this
     * window's other reminders stay as they are.
     */
    fun replaceWindowReminders(context: Context, store: AddressStore, windowId: String, idPrefix: String, planned: List<LocalPrompt>, nowMs: Long = System.currentTimeMillis()) {
        val ids = planned.map { it.id }.toSet()
        val all = store.scheduled()
        val stale = all.filter { it.windowId == windowId && it.id.startsWith(idPrefix) && it.id !in ids }
        if (stale.isNotEmpty()) {
            stale.forEach { cancelAlarm(context, it.id) }
            store.saveScheduled(all - stale.toSet())
        }
        schedule(context, store, planned, nowMs)
    }

    /**
     * Cancels the alarms and notifications for one window: its token was
     * refused or forgotten, or it ended. Other windows keep theirs.
     */
    fun cancelWindow(context: Context, store: AddressStore, windowId: String) {
        val all = store.scheduled()
        val mine = all.filter { it.windowId == windowId }
        mine.forEach {
            cancelAlarm(context, it.id)
            runCatching { NotificationManagerCompat.from(context).cancel(TAG, it.id.hashCode()) }
        }
        store.saveScheduled(all - mine.toSet())
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching {
            nm.activeNotifications.filter { it.tag == TAG && it.notification.extras.getString(EXTRA_WINDOW) == windowId }
                .forEach { nm.cancel(TAG, it.id) }
        }
    }

    /** Holds a due reminder until [untilMs] (the quiet hours end). */
    fun hold(context: Context, store: AddressStore, prompt: LocalPrompt, untilMs: Long) {
        val held = prompt.copy(dueAtMs = untilMs)
        store.saveScheduled(store.scheduled().filter { it.id != prompt.id } + held)
        setAlarm(context, held)
    }

    /** Sets the remembered alarms again (after a restart of the app or the phone). */
    fun reschedule(context: Context, store: AddressStore, nowMs: Long = System.currentTimeMillis()) {
        val left = store.scheduled().filter { plan(it, nowMs) == Plan.SCHEDULE }
        left.forEach { setAlarm(context, it) }
        store.saveScheduled(left)
    }

    /**
     * Cancels every alarm and removes every notification the module posted.
     * The host app's own notifications are left alone: only ours carry [TAG].
     */
    fun cancelAll(context: Context, store: AddressStore) {
        store.scheduled().forEach { cancelAlarm(context, it.id) }
        store.saveScheduled(emptyList())
        cancelPosted(context)
    }

    /** Removes the notifications the module posted (tagged [TAG]), and nothing else. */
    fun cancelPosted(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.activeNotifications.filter { it.tag == TAG }.forEach { nm.cancel(TAG, it.id) } }
    }

    private fun alarmIntent(context: Context, id: String, prompt: LocalPrompt?): PendingIntent {
        val intent = Intent(context, AddressNotificationReceiver::class.java).setAction("com.usesense.address.PROMPT.$id")
        prompt?.let { intent.putExtra(EXTRA_ID, it.id) }
        return PendingIntent.getBroadcast(context, id.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun setAlarm(context: Context, prompt: LocalPrompt) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        runCatching { am.setWindow(AlarmManager.RTC_WAKEUP, prompt.dueAtMs, WINDOW_MS, alarmIntent(context, prompt.id, prompt)) }
    }

    private fun cancelAlarm(context: Context, id: String) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        runCatching { am.cancel(alarmIntent(context, id, null)) }
    }

    /** Posts [prompt] when this app may; otherwise does nothing. */
    // canPost checks POST_NOTIFICATIONS (declared and granted) first; the
    // permission is the host app's, so lint cannot see it in our manifest.
    @android.annotation.SuppressLint("MissingPermission")
    fun show(context: Context, prompt: LocalPrompt) {
        if (!canPost(context)) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Address check", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Reminders and results for confirming your address"
            })
        }
        val open = Intent(context, AddressProgressActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(EXTRA_ACTION, prompt.action)
            .putExtra(EXTRA_NOTIFICATION, prompt.id)
            .putExtra(EXTRA_WINDOW, prompt.windowId)
            .putExtra(EXTRA_TEMPLATE, prompt.template)
            .putExtra(EXTRA_EXPIRES, prompt.expiresAtMs)
        val tap = PendingIntent.getActivity(context, prompt.id.hashCode(), open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.usesense_ic_notification)
            .setContentTitle(prompt.title)
            .setContentText(prompt.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(prompt.body))
            .setContentIntent(tap)
            .setAutoCancel(true)
            // NT-6: the lock screen shows the title only.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            // Which window it is about, so ending one window removes only its own.
            .addExtras(android.os.Bundle().apply { putString(EXTRA_WINDOW, prompt.windowId) })
        if (prompt.expiresAtMs > 0) builder.setTimeoutAfter((prompt.expiresAtMs - System.currentTimeMillis()).coerceAtLeast(1L))
        runCatching { NotificationManagerCompat.from(context).notify(TAG, prompt.id.hashCode(), builder.build()) }
    }

    internal fun promptId(intent: Intent): String? = intent.getStringExtra(EXTRA_ID)
}

/** Shows a scheduled prompt when its alarm fires. Not exported. */
internal class AddressNotificationReceiver : BroadcastReceiver() {
    companion object {
        /** Tests only: the time the alarm fires. */
        @Volatile internal var clock: () -> Long = { System.currentTimeMillis() }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val id = AddressNotifications.promptId(intent) ?: return
        val store = AddressStore(context)
        val all = store.scheduled()
        val prompt = all.firstOrNull { it.id == id } ?: return
        store.saveScheduled(all - prompt)
        when (val fire = AddressNotifications.onDue(prompt, store, clock())) {
            AddressNotifications.Fire.Show -> AddressNotifications.show(context, prompt)
            AddressNotifications.Fire.Drop -> Unit
            is AddressNotifications.Fire.Hold -> AddressNotifications.hold(context, store, prompt, fire.untilMs)
        }
    }
}
