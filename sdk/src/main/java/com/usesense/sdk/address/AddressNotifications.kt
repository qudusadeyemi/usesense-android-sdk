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
import com.usesense.sdk.R

/**
 * Local notifications for the window (SDK-37), so prompts reach the person
 * without the operator's push setup. The texts and times come from the
 * server; the SDK only schedules and shows them. A tap opens the progress
 * screen.
 *
 * The SDK does not declare POST_NOTIFICATIONS. On Android 13 and later the
 * host app declares it if it uses address steps; without it (or without the
 * person's grant) nothing is shown and nothing fails. No exact alarm is
 * used: a reminder may arrive a few minutes late, which these messages
 * allow for. Alarms do not survive a reboot; they are set again the next
 * time the module runs ([reschedule]).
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
    /** Inexact window for an alarm: the system may batch it inside this. */
    private const val WINDOW_MS = 10 * 60_000L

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
        if (prompt.expiresAtMs > 0) builder.setTimeoutAfter((prompt.expiresAtMs - System.currentTimeMillis()).coerceAtLeast(1L))
        runCatching { NotificationManagerCompat.from(context).notify(TAG, prompt.id.hashCode(), builder.build()) }
    }

    internal fun promptId(intent: Intent): String? = intent.getStringExtra(EXTRA_ID)
}

/** Shows a scheduled prompt when its alarm fires. Not exported. */
internal class AddressNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = AddressNotifications.promptId(intent) ?: return
        val store = AddressStore(context)
        val all = store.scheduled()
        val prompt = all.firstOrNull { it.id == id } ?: return
        store.saveScheduled(all - prompt)
        if (AddressNotifications.plan(prompt, System.currentTimeMillis()) != AddressNotifications.Plan.DROP) {
            AddressNotifications.show(context, prompt)
        }
    }
}
