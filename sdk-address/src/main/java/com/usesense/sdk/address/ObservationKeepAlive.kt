package com.usesense.sdk.address

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Dec 2026 prod night test (iOS): the system ended the app in the
 * background and the wake push could not bring it back. On Android the
 * fused updates and the wake push survive a killed process, but Doze, app
 * standby and makers' battery savers still delay or drop them.
 *
 * While a passive check collects, the module runs a location foreground
 * service. The app is then never treated as background: fused updates come
 * at the interval asked for, work runs on time, and battery savers leave it
 * alone. Android requires a notification for it; it is silent and low
 * importance. A ticker takes a periodic burst every 30 minutes inside the
 * daily period. The service stops when no window collects.
 *
 * Opt-in: the host declares FOREGROUND_SERVICE and
 * FOREGROUND_SERVICE_LOCATION (docs/address-observation.md). Without them,
 * or without background location, nothing changes.
 */
internal object ObservationKeepAlive {
    private const val TAG = "UseSense.KeepAlive"
    const val CHANNEL = "usesense_address_running"
    const val NOTIFICATION_ID = 7201
    const val TICK_MS = 30 * 60_000L

    /** Starts or stops the service; tests replace it. */
    @Volatile internal var controller: (Context, Boolean) -> Unit = { context, run -> if (run) startService(context) else stopService(context) }

    /** The host opted in and the permissions the service needs are granted; tests replace it. */
    @Volatile internal var available: (Context) -> Boolean = { context -> permitted(context) }

    @Volatile internal var running = false

    fun permitted(context: Context): Boolean {
        fun has(p: String) = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
        if (!has(Manifest.permission.FOREGROUND_SERVICE)) return false
        if (Build.VERSION.SDK_INT >= 34 && !has(Manifest.permission.FOREGROUND_SERVICE_LOCATION)) return false
        // Started from the background, a location service needs background location (Android 14).
        return has(Manifest.permission.ACCESS_FINE_LOCATION) && has(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    }

    /** Whether any window wants the service now. */
    fun wanted(context: Context, now: Long): Boolean =
        ObservationStore(context).windows().any { it.collecting && it.isPassive && !ObservationGate.pastCollection(it, now) }

    /** Matches the service to the windows: on while one collects, off otherwise. */
    fun sync(context: Context, now: Long) {
        val run = available(context) && wanted(context, now)
        if (run == running) return
        controller(context.applicationContext, run)
    }

    private fun startService(context: Context) {
        val intent = Intent(context, ObservationKeepAliveService::class.java)
        try {
            ContextCompat.startForegroundService(context, intent)
            running = true
        } catch (e: Exception) {
            // Android 12+: not started from the background without an exemption (boot, the wake push,
            // a geofence and the app in front are exempt). The next of those starts it.
            if (Build.VERSION.SDK_INT >= 31 && e is ForegroundServiceStartNotAllowedException) Log.i(TAG, "not allowed from the background now")
            else Log.w(TAG, "start failed: ${e.javaClass.simpleName}")
        }
    }

    private fun stopService(context: Context) {
        context.stopService(Intent(context, ObservationKeepAliveService::class.java))
        running = false
    }

    fun notification(context: Context): Notification {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Address check running", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            })
        }
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val tap = open?.let { PendingIntent.getActivity(context, NOTIFICATION_ID, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE) }
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.usesense_ic_notification)
            .setContentTitle("Checking your address")
            .setContentText("On while your address check runs. It stops when the check ends.")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .apply { if (tap != null) setContentIntent(tap) }
            .build()
    }

    /** One tick: a periodic burst for each window inside its daily period, then the service is matched again. */
    fun tick(context: Context, now: Long) {
        val scheduler = AddressObservation.schedulerFactory(context)
        for (w in ObservationStore(context).windows()) {
            if (!w.collecting || !w.isPassive) continue
            if (ObservationGate.pastCollection(w, now)) {
                AddressObservation.stop(context, w.windowId, "collect_until", uploadAfter = true)
                continue
            }
            if (ObservationGate.periodicAllowed(w, now)) scheduler.enqueueBurst(w.windowId, "periodic")
        }
        sync(context, now)
    }
}

/** The location foreground service ([ObservationKeepAlive]). Not exported. */
class ObservationKeepAliveService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            ObservationKeepAlive.tick(applicationContext, AddressObservation.clock())
            handler.postDelayed(this, ObservationKeepAlive.TICK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        try {
            ServiceCompat.startForeground(this, ObservationKeepAlive.NOTIFICATION_ID, ObservationKeepAlive.notification(this), type)
        } catch (e: Exception) {
            Log.w("UseSense.KeepAlive", "startForeground failed: ${e.javaClass.simpleName}")
            ObservationKeepAlive.running = false
            stopSelf()
            return START_NOT_STICKY
        }
        ObservationKeepAlive.running = true
        handler.removeCallbacks(ticker)
        handler.postDelayed(ticker, ObservationKeepAlive.TICK_MS)
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        ObservationKeepAlive.running = false
        super.onDestroy()
    }
}
