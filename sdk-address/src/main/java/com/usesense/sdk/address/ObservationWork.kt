package com.usesense.sdk.address

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.os.Build
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.LocationResult
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/** The scheduled work of one window. The real one is WorkManager; every job carries the window's tag. */
internal interface ObservationScheduler {
    /** The 15-minute floor (8.5): bursts in the period, heartbeats, period edges, uploads. */
    fun schedulePeriodic(windowId: String)

    /** One burst now: expedited on Android 12 and later, ordinary work below (no foreground service, SDK-17). */
    fun enqueueBurst(windowId: String, trigger: String)

    /** An upload with a network constraint, after [delayMs]. */
    fun enqueueUpload(windowId: String, delayMs: Long)

    /** A heartbeat alone, with a network constraint. */
    fun enqueueHeartbeat(windowId: String, reason: String)

    /** Cancels every job of the window. */
    fun cancelAll(windowId: String)
}

internal class WorkObservationScheduler(context: Context) : ObservationScheduler {
    private val wm = WorkManager.getInstance(context.applicationContext)

    private fun data(windowId: String, job: String, extra: String? = null) = Data.Builder()
        .putString(ObservationWorker.KEY_WINDOW, windowId).putString(ObservationWorker.KEY_JOB, job)
        .apply { if (extra != null) putString(ObservationWorker.KEY_EXTRA, extra) }.build()

    private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    override fun schedulePeriodic(windowId: String) {
        val req = PeriodicWorkRequestBuilder<ObservationWorker>(15, TimeUnit.MINUTES)
            .setInputData(data(windowId, ObservationWorker.JOB_PERIODIC))
            .addTag(tag(windowId)).addTag(TAG_ALL)
            .build()
        wm.enqueueUniquePeriodicWork(name(windowId, "periodic"), ExistingPeriodicWorkPolicy.KEEP, req)
    }

    override fun enqueueBurst(windowId: String, trigger: String) {
        val b = OneTimeWorkRequestBuilder<ObservationWorker>()
            .setInputData(data(windowId, ObservationWorker.JOB_BURST, trigger))
            .addTag(tag(windowId)).addTag(TAG_ALL)
        // Expedited work below Android 12 runs as a foreground service; the module never starts one.
        if (Build.VERSION.SDK_INT >= 31) b.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        // One burst at a time per window: a wake-up while one is running adds nothing.
        wm.enqueueUniqueWork(name(windowId, "burst"), ExistingWorkPolicy.KEEP, b.build())
    }

    override fun enqueueUpload(windowId: String, delayMs: Long) {
        val req = OneTimeWorkRequestBuilder<ObservationWorker>()
            .setInputData(data(windowId, ObservationWorker.JOB_UPLOAD))
            .setConstraints(network)
            .setInitialDelay(delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 60, TimeUnit.SECONDS)
            .addTag(tag(windowId)).addTag(TAG_ALL)
            .build()
        enqueueSerial(name(windowId, "upload"), req)
    }

    /**
     * Never REPLACE an upload: replacing cancels one that may be mid-POST
     * (OkHttp does not stop), and the next one sends the same batch again.
     * One already waiting (enqueued or blocked) is kept; one running gets
     * this one appended after it, so a follow-up asked for from inside an
     * upload still runs. [AddressObservation.upload] holds a lock as well.
     */
    private fun enqueueSerial(name: String, req: androidx.work.OneTimeWorkRequest) {
        val infos = runCatching { wm.getWorkInfosForUniqueWork(name).get() }.getOrDefault(emptyList())
        if (infos.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }) return
        val running = infos.any { it.state == WorkInfo.State.RUNNING }
        wm.enqueueUniqueWork(name, if (running) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP, req)
    }

    override fun enqueueHeartbeat(windowId: String, reason: String) {
        val req = OneTimeWorkRequestBuilder<ObservationWorker>()
            .setInputData(data(windowId, ObservationWorker.JOB_HEARTBEAT, reason))
            .setConstraints(network)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 60, TimeUnit.SECONDS)
            .addTag(tag(windowId)).addTag(TAG_ALL)
            .build()
        wm.enqueueUniqueWork(name(windowId, "heartbeat"), ExistingWorkPolicy.REPLACE, req)
    }

    override fun cancelAll(windowId: String) {
        wm.cancelAllWorkByTag(tag(windowId))
    }

    companion object {
        const val TAG_ALL = "usesense.address"
        fun tag(windowId: String) = "usesense.address.window.$windowId"
        fun name(windowId: String, job: String) = "usesense.address.$job.$windowId"
    }
}

/**
 * Broadcast work off the main thread (minor 8): the window list is sealed
 * with the Keystore, the queue is SQLite, and registrations call Play
 * services. goAsync keeps the process for it (a few hundred ms at most).
 */
internal object OffMain {
    /** Tests run receivers inline. */
    @Volatile internal var enabled = true

    val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    fun run(receiver: BroadcastReceiver, block: () -> Unit) {
        if (!enabled) {
            runCatching(block)
            return
        }
        // Null when the receiver is called directly rather than by the system.
        val pending: BroadcastReceiver.PendingResult? = receiver.goAsync()
        scope.launch {
            try {
                runCatching(block)
            } finally {
                pending?.finish()
            }
        }
    }
}

/** Runs one job of [ObservationScheduler]: a burst, an upload, a heartbeat or the periodic floor. */
internal class ObservationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val window = inputData.getString(KEY_WINDOW) ?: return Result.success()
        val extra = inputData.getString(KEY_EXTRA)
        return try {
            when (inputData.getString(KEY_JOB)) {
                JOB_PERIODIC -> AddressObservation.onPeriodic(applicationContext, window)
                JOB_BURST -> AddressObservation.takeBurst(applicationContext, window, extra ?: "periodic")
                JOB_UPLOAD -> AddressObservation.upload(applicationContext, window)
                JOB_HEARTBEAT -> if (!AddressObservation.heartbeat(applicationContext, window, extra ?: "periodic")) return Result.retry()
            }
            Result.success()
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(TAG, "observation job failed (${e.javaClass.simpleName})")
            Result.success()
        }
    }

    companion object {
        const val KEY_WINDOW = "window_id"
        const val KEY_JOB = "job"
        const val KEY_EXTRA = "extra"
        const val JOB_PERIODIC = "periodic"
        const val JOB_BURST = "burst"
        const val JOB_UPLOAD = "upload"
        const val JOB_HEARTBEAT = "heartbeat"
        private const val TAG = "UseSense.Observation"
    }
}

/**
 * Wake-ups from Play services (geofence transitions, fused location
 * updates, activity transitions). Not exported: only this app's own
 * PendingIntents reach it. Each wake-up only records what happened and
 * enqueues a burst; the burst itself runs as work.
 */
internal class ObservationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        OffMain.run(this) { handle(app, intent) }
    }

    private fun handle(app: Context, intent: Intent) {
        when (intent.action) {
            ACTION_GEOFENCE -> {
                val event = runCatching { GeofencingEvent.fromIntent(intent) }.getOrNull() ?: return
                if (event.hasError()) {
                    // GEOFENCE_NOT_AVAILABLE (location turned off): the periodic job registers it again.
                    AddressObservation.geofenceLost(app)
                    return
                }
                val enter = event.geofenceTransition == Geofence.GEOFENCE_TRANSITION_ENTER
                event.triggeringGeofences.orEmpty().mapNotNull { windowOf(it.requestId) }.distinctBy { it.first }.forEach { (window, inner) ->
                    AddressObservation.onGeofence(app, window, enter, inner)
                }
            }
            ACTION_LOCATION -> {
                val result = if (LocationResult.hasResult(intent)) LocationResult.extractResult(intent) else null
                AddressObservation.onLocations(app, result?.locations.orEmpty().map(AndroidObservationPlatform::toFix))
            }
            ACTION_ACTIVITY -> {
                if (!ActivityTransitionResult.hasResult(intent)) return
                val last = ActivityTransitionResult.extractResult(intent)?.transitionEvents?.lastOrNull() ?: return
                val type = activityName(last.activityType)
                AddressObservation.onActivity(app, type, entered = last.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER)
            }
        }
    }

    companion object {
        const val ACTION_GEOFENCE = "com.usesense.address.GEOFENCE"
        const val ACTION_LOCATION = "com.usesense.address.LOCATION"
        const val ACTION_ACTIVITY = "com.usesense.address.ACTIVITY"
        private const val PREFIX = "usesense:"

        fun fenceId(windowId: String, inner: Boolean) = "$PREFIX$windowId:${if (inner) "inner" else "outer"}"

        /** The window and ring of a geofence request id, or null when it is not one of ours. */
        fun windowOf(requestId: String): Pair<String, Boolean>? {
            if (!requestId.startsWith(PREFIX)) return null
            val rest = requestId.removePrefix(PREFIX)
            val i = rest.lastIndexOf(':')
            if (i <= 0) return null
            return rest.substring(0, i) to (rest.substring(i + 1) == "inner")
        }

        fun activityName(t: Int): String = when (t) {
            DetectedActivity.STILL -> "still"
            DetectedActivity.WALKING, DetectedActivity.ON_FOOT -> "walking"
            DetectedActivity.RUNNING -> "running"
            DetectedActivity.ON_BICYCLE -> "on_bicycle"
            DetectedActivity.IN_VEHICLE -> "in_vehicle"
            else -> "unknown"
        }
    }
}

/**
 * HS-5a: since Android 9, ACTION_SHUTDOWN reaches only receivers registered
 * at run time, never one in the manifest (which still serves Android 8 and
 * older). So while the SDK's process is alive (a wake-up, the periodic job,
 * the app in use) this one listens. Best effort: a phone that shuts down
 * while the process is gone records nothing, and the night counts as before.
 */
internal object ShutdownWatch {
    /** The application it is registered with (one per process; a test's new application registers again). */
    @Volatile private var registeredWith: Context? = null

    fun ensure(context: Context) {
        val app = context.applicationContext
        if (registeredWith === app) return
        synchronized(this) {
            if (registeredWith === app) return
            // The system's own broadcast only: not exported, so no other app can claim a shutdown.
            val filter = android.content.IntentFilter(Intent.ACTION_SHUTDOWN)
            if (runCatching { androidx.core.content.ContextCompat.registerReceiver(app, ObservationBootReceiver(), filter, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED) }.isSuccess) {
                registeredWith = app
            }
        }
    }
}

/**
 * BOOT_COMPLETED and an app update: geofences, location updates and
 * activity transitions do not survive either, so they are registered again
 * (8.5). PROVIDERS_CHANGED with location back on: the geofence, which
 * location turned off dropped, is registered again at once. Not exported; the system still delivers these broadcasts to it.
 * In an app that does not observe (no window kept) it returns at once,
 * touching neither the Keystore, the queue nor Play services.
 */
internal class ObservationBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!ObservationStore.inUse(context)) return
        when (intent.action) {
            LocationManager.PROVIDERS_CHANGED_ACTION -> {
                val app = context.applicationContext
                OffMain.run(this) {
                    if (AddressObservation.platformFactory(app).locationEnabled()) AddressObservation.locationRestored(app)
                }
            }
            // HS-5a: the phone is shutting down (a flat battery included). The time is kept and sent with the
            // heartbeats after the next boot, so the night before it can still count. Written at once: the
            // process does not outlive the broadcast.
            Intent.ACTION_SHUTDOWN, ACTION_QUICKBOOT_OFF -> {
                ObservationStore(context.applicationContext).putLongNow(ObservationStore.LAST_SHUTDOWN, AddressObservation.clock())
            }
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, ACTION_QUICKBOOT -> {
                val app = context.applicationContext
                OffMain.run(this) {
                    AddressObservation.restoreAll(app, reason = "boot")
                    // Alarms do not survive a reboot: the reminders still to come (check-in slots included) are set again.
                    if (AddressStore.hasScheduled(app)) runCatching { AddressNotifications.reschedule(app, AddressStore(app)) }
                }
            }
        }
    }

    companion object {
        /** Some makers (HTC, a few Chinese ROMs) send this instead of BOOT_COMPLETED. */
        const val ACTION_QUICKBOOT = "android.intent.action.QUICKBOOT_POWERON"
        /** The same makers' shutdown. */
        const val ACTION_QUICKBOOT_OFF = "android.intent.action.QUICKBOOT_POWEROFF"
    }
}
