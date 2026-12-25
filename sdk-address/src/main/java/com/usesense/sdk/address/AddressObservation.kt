package com.usesense.sdk.address

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import com.usesense.sdk.flows.HaaBurst
import com.usesense.sdk.signals.DeviceSignalCollector
import org.json.JSONArray
import org.json.JSONObject

/**
 * Background observation (haa-phase2-contract.md, spec 8.5 to 8.8): what
 * runs after setup, with the app closed. Wake-ups (geofence, fused updates,
 * activity transitions, the 15-minute floor) take bursts into the encrypted
 * queue; uploads send them in batches and apply the server's envelope.
 *
 * No foreground service and no continuous background location (SDK-17).
 * Collection runs only between `collect_from` and `collect_until`, and
 * periodic bursts only inside the daily period plus the margin (SDK-19).
 * Every entry point is best effort and never throws to its caller.
 */
internal object AddressObservation {
    private const val TAG = "UseSense.Observation"

    // ── Seams for tests ──────────────────────────────────────────────────────
    @Volatile internal var platformFactory: (Context) -> ObservationPlatform = { AndroidObservationPlatform(it) }
    @Volatile internal var schedulerFactory: (Context) -> ObservationScheduler = { WorkObservationScheduler(it) }
    @Volatile internal var apiFactory: (String) -> ObservationApi = { ObservationApi(it) }
    @Volatile internal var clock: () -> Long = { System.currentTimeMillis() }
    @Volatile internal var elapsedNanos: () -> Long = { SystemClock.elapsedRealtimeNanos() }
    @Volatile internal var signer: suspend (AddressStore, String, String) -> AddressDeviceKey.Signed? = { store, scope, text -> AddressDeviceKey.sign(store, scope, text) }

    /** The device key's id when it exists and is registered for [scope]; tests replace it. */
    @Volatile internal var deviceKeyId: (AddressStore, String) -> String? = { store, scope ->
        runCatching {
            AddressDeviceKey.backend().publicKey()?.let { AddressDeviceKey.keyId(it.encoded) }?.takeIf { store.isDeviceKeyRegistered(it, scope) && !store.isDeviceKeyRejected(it) }
        }.getOrNull()
    }

    /** A Play Integrity token whose requestHash is SHA-256 of the data given; tests replace it. */
    @Volatile internal var integrityToken: suspend (Context, String) -> String? = { context, data ->
        val project = com.usesense.sdk.UseSense.currentConfig?.googleCloudProjectNumber ?: com.usesense.sdk.UseSenseConfig.DEFAULT_GOOGLE_CLOUD_PROJECT_NUMBER
        val collector = DeviceSignalCollector(context.applicationContext, project)
        try {
            val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
            val r = collector.requestNonceBoundPlayIntegrityToken(scope, data, 8_000L)
            if (r.hasToken) collector.integrityToken else null
        } finally {
            runCatching { collector.release() }
        }
    }

    /** Fixes delivered by fused updates in this process, used by the next burst while fresh. */
    private val recentFixes = ArrayList<ObsFix>()

    const val MODULE = "address-1"
    private const val GEOFENCE_REFRESH_MS = 6 * 3600_000L
    private const val HEARTBEAT_MIN_MS = 60_000L
    /** Batch uploads (SDK-20): when the oldest burst has waited this long, or this many are queued. */
    const val UPLOAD_AFTER_MS = 60 * 60_000L
    const val UPLOAD_AFTER_BURSTS = 12
    /** Triggers whose burst is sent at once (arrival, the setup test). */
    val UPLOAD_NOW = setOf("setup_test", "geofence_enter", "geofence_exit", "foreground")

    private fun store(context: Context) = ObservationStore(context)
    private fun addressStore(context: Context) = AddressStore(context)
    private fun queue(context: Context) = ObservationQueue.shared(context)

    // ── Starting and stopping ────────────────────────────────────────────────

    /**
     * After setup (contract section 3): keeps [window] and, on the passive
     * route, registers its wake-ups and the periodic floor, and takes the
     * first readings at once: the setup_test burst when [setupTest] (RE-32),
     * else a foreground one.
     */
    fun begin(context: Context, window: ObservationWindow, setupTest: Boolean) {
        ShutdownWatch.ensure(context)
        val obs = store(context)
        obs.save(window)
        replaceOlder(context, window)
        if (!window.isPassive || !window.collecting) return
        val now = clock()
        if (ObservationGate.pastCollection(window, now)) {
            stop(context, window.windowId, "window_ended", uploadAfter = true)
            return
        }
        register(context, window, now, force = true)
        val scheduler = schedulerFactory(context)
        scheduler.schedulePeriodic(window.windowId)
        // Dec 2026 field test: setup happens at the place, often already
        // inside the night; its readings are the first evidence, setup test or not.
        scheduler.enqueueBurst(window.windowId, if (setupTest) "setup_test" else "foreground")
        // Setup is in front of the person: the one start Android always allows.
        ObservationKeepAlive.sync(context, now)
    }

    /**
     * Bug 10: the phone follows one check of each kind at a place. An older
     * one of [newer]'s kind at the same place stops here, and a heartbeat
     * tells the server, under the older check's own token, which check
     * replaced it. A check of another place (another person's home on an
     * agent's phone) stands.
     */
    internal fun replaceOlder(context: Context, newer: ObservationWindow) {
        val obs = store(context)
        val here = newer.geofence ?: return
        val older = obs.windows().filter {
            it.windowId != newer.windowId && (it.profile ?: "home") == (newer.profile ?: "home") && it.replacedBy == null &&
                !(!it.collecting && (it.stopReason == "window_ended" || it.stopReason == "replaced")) &&
                it.geofence?.isSamePlace(here) == true
        }
        for (o in older) {
            obs.update(o.windowId) { it.copy(replacedBy = newer.windowId) }
            if (o.collecting) stop(context, o.windowId, "replaced", uploadAfter = true)
            schedulerFactory(context).enqueueHeartbeat(o.windowId, "replaced")
        }
    }

    /**
     * Makes the registrations match the window and the hour: the geofence
     * whenever collection runs (refreshed every 6 hours, or at once when
     * [force]); fused updates and activity transitions only inside the
     * period (SDK-19: outside it the module holds only its geofence).
     */
    internal fun register(context: Context, w: ObservationWindow, now: Long, force: Boolean = false) {
        val platform = platformFactory(context)
        val obs = store(context)
        if (!ObservationGate.inCollection(w, now)) {
            unregister(context, w.windowId, platform)
            return
        }
        w.geofence?.let { g ->
            if (force || now - obs.long(ObservationStore.GEOFENCE_AT, w.windowId) >= GEOFENCE_REFRESH_MS) {
                // Stamped only when Play services added it (its Task succeeded). A failure clears the stamp, so
                // the next periodic job (or location coming back on) registers it again rather than in 6 hours.
                platform.registerGeofence(w.windowId, g, w.collectUntilMs + ObservationGate.GRACE_MS) { ok ->
                    obs.putLong(ObservationStore.GEOFENCE_AT, if (ok) now else 0L, w.windowId)
                }
            }
        }
        val inPeriod = ObservationGate.inPeriod(w, now)
        if (inPeriod) {
            val interval = cadenceSeconds(context, w)
            if (force || !obs.flag(ObservationStore.PERIOD_REGISTERED, w.windowId) || obs.int(ObservationStore.UPDATES_INTERVAL) != interval) {
                platform.requestLocationUpdates(interval)
                obs.putInt(ObservationStore.UPDATES_INTERVAL, interval)
                if (w.activityConsent) platform.registerActivityTransitions() else platform.removeActivityTransitions()
                obs.putFlag(ObservationStore.PERIOD_REGISTERED, true, w.windowId)
            }
        } else if (force || obs.flag(ObservationStore.PERIOD_REGISTERED, w.windowId)) {
            if (otherWindowsInPeriod(context, w.windowId, now).isEmpty()) {
                platform.removeLocationUpdates()
                platform.removeActivityTransitions()
                obs.putInt(ObservationStore.UPDATES_INTERVAL, 0)
            }
            obs.putFlag(ObservationStore.PERIOD_REGISTERED, false, w.windowId)
        }
    }

    private fun otherWindowsInPeriod(context: Context, windowId: String, now: Long) =
        store(context).windows().filter { it.windowId != windowId && ObservationGate.periodicAllowed(it, now) }

    private fun unregister(context: Context, windowId: String, platform: ObservationPlatform = platformFactory(context)) {
        val obs = store(context)
        platform.removeGeofences(windowId)
        val now = clock()
        if (otherWindowsInPeriod(context, windowId, now).isEmpty()) {
            platform.removeLocationUpdates()
            platform.removeActivityTransitions()
            obs.putInt(ObservationStore.UPDATES_INTERVAL, 0)
        }
        obs.putFlag(ObservationStore.PERIOD_REGISTERED, false, windowId)
        obs.putLong(ObservationStore.GEOFENCE_AT, 0L, windowId)
    }

    /**
     * Stops collection for [windowId] (contract section 9, SDK-30):
     * unregisters every geofence, location update and activity transition
     * and every scheduled job of the window, cancels its notifications, then
     * uploads what is queued unless [uploadAfter] is false (after a 410).
     * The token, the queue and the pepper are kept.
     */
    fun stop(context: Context, windowId: String, reason: String, uploadAfter: Boolean) {
        // Bug 6: what was read in the grace past collect_until never goes up.
        store(context).window(windowId)?.collectUntilMs?.takeIf { it > 0L }?.let { until ->
            runCatching { queue(context).deleteBurstsFrom(windowId, until) }
        }
        store(context).update(windowId) { it.copy(collecting = false, stopReason = reason) }
        unregister(context, windowId)
        val scheduler = schedulerFactory(context)
        scheduler.cancelAll(windowId)
        runCatching { AddressNotifications.cancelWindow(context, addressStore(context), windowId) }
        // On the check_in route the window goes on with check-ins, the unannounced one included (RE-24):
        // its slot reminders are set again.
        if (reason == "route_check_in") scheduleSlotReminders(context, windowId)
        if (uploadAfter && runCatching { queue(context).hasWork(windowId) }.getOrDefault(false)) scheduler.enqueueUpload(windowId, 0L)
        ObservationKeepAlive.sync(context, clock())
        Log.i(TAG, "observation stopped ($reason)")
    }

    /**
     * RE-24: the reminder at the start of the chosen unannounced slot on
     * every remaining day, in the Place's zone. Ids carry the date, so a
     * second call (a retuned zone) replaces each day's.
     */
    internal fun scheduleSlotReminders(context: Context, windowId: String) {
        val w = store(context).window(windowId) ?: return
        if (w.unannouncedSlotStart == null) return
        val now = clock()
        runCatching { AddressNotifications.schedule(context, addressStore(context), UnannouncedCheckIn.reminders(w, now), now) }
    }

    /**
     * After a reboot, an app update or a cold start ([AddressCheck.configure]):
     * registers again what the system dropped, stops windows past
     * `collect_until`, and sends a launch heartbeat for each window.
     */
    fun restoreAll(context: Context, reason: String) {
        // An app that never observed (or whose windows are all gone) has nothing to restore.
        if (!ObservationStore.inUse(context)) return
        ShutdownWatch.ensure(context)
        val now = clock()
        val scheduler = schedulerFactory(context)
        for (w in store(context).windows()) {
            // Bug 10: a replacement the server has not heard yet is told again.
            if (w.replacedBy != null) scheduler.enqueueHeartbeat(w.windowId, "replaced")
            if (w.collecting && w.isPassive) {
                if (ObservationGate.pastCollection(w, now)) {
                    stop(context, w.windowId, "collect_until", uploadAfter = true)
                    continue
                }
                if (reason == "boot") {
                    store(context).putFlag(ObservationStore.PERIOD_REGISTERED, false, w.windowId)
                    store(context).putLong(ObservationStore.GEOFENCE_AT, 0L, w.windowId)
                }
                register(context, w, now, force = reason == "boot")
                scheduler.schedulePeriodic(w.windowId)
            } else if (runCatching { queue(context).hasWork(w.windowId) }.getOrDefault(false)) {
                scheduler.enqueueUpload(w.windowId, 0L)
            }
            val token = addressStore(context).tokenFor(w.windowId, now)
            // A token refused with a 401 is tried once more at every app start, whatever its backoff says.
            if (reason == "launch" && token != null && authRefused(context, w.windowId, token.token)) {
                store(context).putLong(ObservationStore.AUTH_RETRY_AT, 0L, w.windowId)
                if (runCatching { queue(context).hasWork(w.windowId) }.getOrDefault(false)) scheduler.enqueueUpload(w.windowId, 0L)
            }
            // A launch heartbeat for each window still observed (contract section 5).
            if (w.collecting && w.isPassive && token != null) scheduler.enqueueHeartbeat(w.windowId, reason)
        }
        // Boot and an app update may start it from the background; a cold start in front too.
        ObservationKeepAlive.sync(context, now)
    }

    /**
     * A new observation token for [windowId] (a reminder link, a reopened
     * run): uploads held after a 401 start again (contract section 4).
     */
    fun tokenRenewed(context: Context, windowId: String) {
        val obs = store(context)
        if (obs.window(windowId) == null) return
        clearAuthHold(obs, windowId)
        if (runCatching { queue(context).hasWork(windowId) }.getOrDefault(false)) schedulerFactory(context).enqueueUpload(windowId, 0L)
    }

    // ── Wake-ups ──────────────────────────────────────────────────────────────

    private fun moving(context: Context): Boolean {
        val obs = store(context)
        val a = obs.string(ObservationStore.ACTIVITY)
        if (a != null && a != "still" && a != "unknown") return true
        // Approaching: the outer ring was entered in the last 30 minutes.
        return clock() - obs.long("approach_ms") < 30 * 60_000L
    }

    /** 8.5: every `moving_seconds` when approaching or moving, `still_seconds` once still (or not known). */
    internal fun cadenceSeconds(context: Context, w: ObservationWindow): Int =
        if (moving(context)) w.cadence.movingSeconds else w.cadence.stillSeconds

    private fun collecting(context: Context): List<ObservationWindow> {
        val now = clock()
        return store(context).windows().filter { ObservationGate.inCollection(it, now) }
    }

    fun onGeofence(context: Context, windowId: String, enter: Boolean, inner: Boolean) {
        val now = clock()
        val obs = store(context)
        obs.putLong(ObservationStore.LAST_WAKE, now)
        if (enter && !inner) obs.putLong("approach_ms", now)
        val w = obs.window(windowId) ?: return
        if (!ObservationGate.inCollection(w, now)) return
        // SDK-19: an arrival is taken at any hour; a departure only inside the period.
        if (enter || ObservationGate.inPeriod(w, now)) {
            schedulerFactory(context).enqueueBurst(windowId, if (enter) "geofence_enter" else "geofence_exit")
        }
        register(context, w, now)        // A geofence event may start a foreground service.
        ObservationKeepAlive.sync(context, now)
    }

    fun onLocations(context: Context, fixes: List<ObsFix>) {
        val now = clock()
        val obs = store(context)
        obs.putLong(ObservationStore.LAST_WAKE, now)
        if (fixes.isNotEmpty()) {
            val nowNanos = elapsedNanos()
            lastRealFix(fixes, now, nowNanos)?.let { obs.putLong(ObservationStore.LAST_FIX, it) }
            synchronized(recentFixes) {
                recentFixes += fixes
                recentFixes.retainAll { BurstAssembler.fresh(it, now, nowNanos) }
            }
        }
        for (w in collecting(context)) {
            if (!ObservationGate.inPeriod(w, now)) continue
            val due = now - obs.long(ObservationStore.LAST_BURST, w.windowId) >= (cadenceSeconds(context, w) - 30) * 1000L
            if (due) schedulerFactory(context).enqueueBurst(w.windowId, "periodic")
        }
    }

    fun onActivity(context: Context, type: String, entered: Boolean) {
        val now = clock()
        val obs = store(context)
        obs.putLong(ObservationStore.LAST_WAKE, now)
        val before = obs.string(ObservationStore.ACTIVITY)
        if (entered) {
            obs.putString(ObservationStore.ACTIVITY, type)
            if (type == "still" && before != "still") obs.putLong(ObservationStore.STILL_SINCE, now)
            if (type != "still") obs.putLong(ObservationStore.STILL_SINCE, 0L)
        } else if (before == type) {
            obs.putString(ObservationStore.ACTIVITY, "unknown")
            if (type == "still") obs.putLong(ObservationStore.STILL_SINCE, 0L)
        }
        fun movingType(t: String?) = t != null && t != "still" && t != "unknown"
        val changed = movingType(before) != movingType(obs.string(ObservationStore.ACTIVITY))
        for (w in collecting(context)) {
            if (!w.activityConsent || !ObservationGate.inPeriod(w, now)) continue
            register(context, w, now)
            if (changed) schedulerFactory(context).enqueueBurst(w.windowId, "activity_change")
        }
    }

    /**
     * Location services came back on (PROVIDERS_CHANGED): geofences are
     * dropped while location is off, so each window still collecting
     * registers its geofence again now, not at its next 6-hourly refresh.
     */
    fun locationRestored(context: Context) {
        if (!ObservationStore.inUse(context)) return
        val obs = store(context)
        val now = clock()
        for (w in obs.windows()) {
            if (!w.collecting || !w.isPassive || !ObservationGate.inCollection(w, now)) continue
            obs.putLong(ObservationStore.GEOFENCE_AT, 0L, w.windowId)
            register(context, w, now)
        }
    }

    fun geofenceLost(context: Context) {
        val obs = store(context)
        obs.windows().forEach { obs.putLong(ObservationStore.GEOFENCE_AT, 0L, it.windowId) }
    }

    /**
     * The 15-minute floor: stops a window past `collect_until`, keeps the
     * registrations in step with the period, takes a periodic burst when one
     * is due inside the period, sends the 6-hourly heartbeat, and starts an
     * upload when one is due.
     */
    /**
     * The server's nightly wake (a high-priority FCM data message, which
     * Doze lets through): a periodic burst for each passive window inside
     * its daily period, and a heartbeat. [windowId] null: every window.
     * Called on the messaging service's thread; the work runs in WorkManager.
     */
    fun onWake(context: Context, windowId: String?) {
        ShutdownWatch.ensure(context)
        val now = clock()
        val scheduler = schedulerFactory(context)
        for (w in store(context).windows()) {
            if (windowId != null && w.windowId != windowId) continue
            if (!w.collecting || !w.isPassive || ObservationGate.pastCollection(w, now)) continue
            if (ObservationGate.periodicAllowed(w, now)) scheduler.enqueueBurst(w.windowId, "periodic")
            scheduler.enqueueHeartbeat(w.windowId, "periodic")
        }
        // A high-priority FCM message may start a foreground service: the service is back if it was stopped.
        ObservationKeepAlive.sync(context, now)
    }

    suspend fun onPeriodic(context: Context, windowId: String) {
        ShutdownWatch.ensure(context)
        val now = clock()
        val obs = store(context)
        obs.putLong(ObservationStore.LAST_WAKE, now)
        val w = obs.window(windowId)
        val scheduler = schedulerFactory(context)
        if (w == null || !w.collecting || !w.isPassive) {
            scheduler.cancelAll(windowId)
            if (w != null && runCatching { queue(context).hasWork(windowId) }.getOrDefault(false)) scheduler.enqueueUpload(windowId, 0L)
            return
        }
        if (ObservationGate.pastCollection(w, now)) {
            stop(context, windowId, "collect_until", uploadAfter = true)
            return
        }
        register(context, w, now)
        if (ObservationGate.periodicAllowed(w, now) && now - obs.long(ObservationStore.LAST_BURST, windowId) >= (cadenceSeconds(context, w) - 60) * 1000L) {
            takeBurst(context, windowId, "periodic")
        } else {
            maybeUpload(context, w, "periodic")
        }
        if (now - obs.long(ObservationStore.LAST_HEARTBEAT, windowId) >= w.cadence.heartbeatSeconds * 1000L) {
            scheduler.enqueueHeartbeat(windowId, "periodic")
        }
    }

    /**
     * One burst (8.4): up to 5 fixes over at most 20 seconds (fused high
     * accuracy when moving, balanced when still), the passive Wi-Fi scan
     * results (a scan asked for at most once per `wifi_scan_min_seconds`),
     * the cells, one pressure sample, and the activity when its consent
     * holds. Queued encrypted; uploaded now for an arrival or the setup test,
     * otherwise in a later batch.
     */
    suspend fun takeBurst(context: Context, windowId: String, trigger: String) {
        val obs = store(context)
        val w = obs.window(windowId) ?: return
        val start = clock()
        val allowed = if (trigger == "setup_test") ObservationGate.setupTestAllowed(w, start) else ObservationGate.inCollection(w, start)
        if (!allowed) return
        obs.putLong(ObservationStore.LAST_WAKE, start)
        obs.putLong(ObservationStore.LAST_BURST, start, windowId)
        val platform = platformFactory(context)
        val pepper = w.pepper
        if (pepper != null && w.radioWifi && start - obs.long(ObservationStore.LAST_SCAN) >= w.cadence.wifiScanMinSeconds * 1000L) {
            if (platform.requestWifiScan()) obs.putLong(ObservationStore.LAST_SCAN, start)
        }
        val fixes = runCatching { platform.fixes(BurstAssembler.MAX_READINGS, BurstAssembler.MAX_BURST_MS, highAccuracy = moving(context)) }.getOrDefault(emptyList())
        val now = clock()
        val nowNanos = elapsedNanos()
        val all = synchronized(recentFixes) { (recentFixes + fixes).also { recentFixes.clear() } }
        val activity = if (w.activityConsent) obs.string(ObservationStore.ACTIVITY)?.let { ObsActivity(it, if (it == "unknown") 0 else 100) } else null
        val burst = BurstAssembler.burst(
            burstId = HaaBurst.newId(),
            trigger = trigger,
            fixes = all,
            nowMs = now,
            nowElapsedNanos = nowNanos,
            activity = activity,
            pressureHpa = runCatching { platform.pressureHpa(2_000L) }.getOrNull(),
            // M6: only what a scan saw near this burst; the platform's last scan may be hours old.
            wifi = if (pepper != null && w.radioWifi) platform.wifiScanResults()?.let { BurstAssembler.freshWifi(it, nowNanos, w.cadence.wifiScanMinSeconds) } else null,
            connectedBssid = if (pepper != null && w.radioWifi) platform.connectedBssid() else null,
            cells = if (pepper != null && w.radioCell) platform.cells() else null,
            pepper = pepper,
        ) ?: return
        lastRealFix(all, now, nowNanos)?.let { obs.putLong(ObservationStore.LAST_FIX, it) }
        queue(context).addBurst(windowId, burst, now)
        maybeUpload(context, w, trigger)
    }

    /** `last_fix_at`: the newest fix that is fresh (SDK-13) and not mocked, or null when there is none. */
    internal fun lastRealFix(fixes: List<ObsFix>, nowMs: Long, nowElapsedNanos: Long): Long? =
        fixes.filter { !it.mock && it.timeMs > 0L && BurstAssembler.fresh(it, nowMs, nowElapsedNanos) }.maxOfOrNull { it.timeMs }

    private fun maybeUpload(context: Context, w: ObservationWindow, trigger: String) {
        val q = queue(context)
        if (!q.hasWork(w.windowId)) return
        val now = clock()
        val obs = store(context)
        val next = obs.long(ObservationStore.NEXT_UPLOAD, w.windowId)
        val due = trigger in UPLOAD_NOW || q.depth(w.windowId) >= UPLOAD_AFTER_BURSTS ||
            now - obs.long(ObservationStore.LAST_UPLOAD, w.windowId) >= UPLOAD_AFTER_MS
        if (due) schedulerFactory(context).enqueueUpload(w.windowId, (next - now).coerceAtLeast(0L))
    }

    // ── Uploads ───────────────────────────────────────────────────────────────

    /** SDK-28: exponential backoff from 1 minute to 1 hour. */
    @JvmStatic
    fun backoffMs(failures: Int): Long {
        if (failures <= 0) return 0L
        val shift = (failures - 1).coerceAtMost(10)
        return (60_000L shl shift).coerceAtMost(3_600_000L)
    }

    internal fun tokenFingerprint(token: String) = BatchAttestation.sha256Hex(token.toByteArray(Charsets.UTF_8)).take(16)

    // ── A refused token (401) ─────────────────────────────────────────────────
    //
    // A 401 does not stop the window for good: a proxy or server fault can
    // answer 401 to a valid token. The queue is kept and collection goes on;
    // the same token is tried again after 15 minutes, 1 hour, 6 hours, then
    // every 24 hours, and once at every app start, until its expiry. Any
    // success, or a new token, clears the hold.

    /** The wait before the [refusals]-th retry of a refused token: 15 min, 1 h, 6 h, then 24 h. */
    @JvmStatic
    fun authRetryMs(refusals: Int): Long = when {
        refusals <= 1 -> 15 * 60_000L
        refusals == 2 -> 3_600_000L
        refusals == 3 -> 6 * 3_600_000L
        else -> 24 * 3_600_000L
    }

    /** True when [token] (the window's current one) was answered 401 and no success has come since. */
    internal fun authRefused(context: Context, windowId: String, token: String): Boolean =
        store(context).string(ObservationStore.UPLOAD_BLOCKED, windowId) == tokenFingerprint(token)

    /**
     * True when a call with the token [fp] names must wait: it was refused
     * and its next retry is not due yet. A hold left by an older token is
     * cleared here.
     */
    private fun authHeld(obs: ObservationStore, windowId: String, fp: String, now: Long): Boolean {
        val blocked = obs.string(ObservationStore.UPLOAD_BLOCKED, windowId) ?: return false
        if (blocked != fp) {
            clearAuthHold(obs, windowId)
            return false
        }
        return now < obs.long(ObservationStore.AUTH_RETRY_AT, windowId)
    }

    private fun clearAuthHold(obs: ObservationStore, windowId: String) {
        obs.putString(ObservationStore.UPLOAD_BLOCKED, null, windowId)
        obs.putLong(ObservationStore.AUTH_HALTED_AT, 0L, windowId)
        obs.putInt(ObservationStore.AUTH_REFUSALS, 0, windowId)
        obs.putLong(ObservationStore.AUTH_RETRY_AT, 0L, windowId)
    }

    /** A success with the window's token: a hold, if any, goes, and held uploads start again. */
    private fun authAccepted(context: Context, obs: ObservationStore, windowId: String, startUploads: Boolean) {
        if (obs.string(ObservationStore.UPLOAD_BLOCKED, windowId) == null) return
        clearAuthHold(obs, windowId)
        if (startUploads && runCatching { queue(context).hasWork(windowId) }.getOrDefault(false)) schedulerFactory(context).enqueueUpload(windowId, 0L)
    }

    /**
     * A 401 to [token]: counted, and the next retry set by [authRetryMs].
     * The retry is scheduled as an upload (the periodic job's heartbeat
     * tries too once it is due), unless it would fall after the token's
     * expiry: then only a new token starts the window again.
     */
    private fun authRefusedNow(context: Context, obs: ObservationStore, windowId: String, token: AddressToken, now: Long) {
        val fp = tokenFingerprint(token.token)
        val same = obs.string(ObservationStore.UPLOAD_BLOCKED, windowId) == fp
        val refusals = if (same) obs.int(ObservationStore.AUTH_REFUSALS, windowId) + 1 else 1
        obs.putString(ObservationStore.UPLOAD_BLOCKED, fp, windowId)
        obs.putInt(ObservationStore.AUTH_REFUSALS, refusals, windowId)
        if (!same || obs.long(ObservationStore.AUTH_HALTED_AT, windowId) == 0L) obs.putLong(ObservationStore.AUTH_HALTED_AT, now, windowId)
        val retryAt = now + authRetryMs(refusals)
        obs.putLong(ObservationStore.AUTH_RETRY_AT, retryAt, windowId)
        Log.w(TAG, "observation token refused (401, $refusals in a row); queue kept, next try in ${(retryAt - now) / 60_000L} min")
        if (token.expiresAtMs in 1..retryAt) return
        if (runCatching { queue(context).hasWork(windowId) }.getOrDefault(false)) schedulerFactory(context).enqueueUpload(windowId, retryAt - now)
    }

    /**
     * Why the phone sends nothing for [windowId] although the check runs,
     * or null: `token_refused` while its token is held after a 401.
     */
    internal fun notWorkingReason(context: Context, windowId: String, nowMs: Long = clock()): String? {
        val token = addressStore(context).tokenFor(windowId, nowMs) ?: return null
        return if (authRefused(context, windowId, token.token)) NOT_WORKING_TOKEN_REFUSED else null
    }

    const val NOT_WORKING_TOKEN_REFUSED = "token_refused"

    /** The `sdk` block of a batch or heartbeat. */
    fun sdkJson(): JSONObject = JSONObject().put("platform", "android").put("version", DeviceSignalCollector.SDK_VERSION).put("module", MODULE)

    /** The Heartbeat (contract section 7), read now. */
    fun heartbeatJson(context: Context, windowId: String): JSONObject {
        val obs = store(context)
        val facts = platformFactory(context).facts(askedPermissions(context), permanentlyDenied(context))
        val now = clock()
        fun iso(ms: Long): Any = if (ms > 0L) HaaBurst.isoTime(ms) else JSONObject.NULL
        val hb = JSONObject()
            .put("at", HaaBurst.isoTime(now))
            .put("boot_at", HaaBurst.isoTime(facts.bootAtMs))
        // HS-5a: the clean shutdown that ended the phone's last run, while it is the one before this boot.
        obs.long(ObservationStore.LAST_SHUTDOWN).takeIf { it in 1..facts.bootAtMs }?.let { hb.put("shutdown_at", HaaBurst.isoTime(it)) }
        hb
            .put("permissions", facts.permissions)
            .put("power", facts.power)
            .put("location_services_on", facts.locationServicesOn)
            .put("last_fix_at", iso(obs.long(ObservationStore.LAST_FIX)))
            .put("last_background_wake_at", iso(obs.long(ObservationStore.LAST_WAKE)))
            .put("queue_depth", runCatching { queue(context).depth(windowId) }.getOrDefault(0))
        val w = obs.window(windowId)
        if (w?.activityConsent == true) {
            val still = obs.long(ObservationStore.STILL_SINCE)
            hb.put("still_since", if (still > 0L) HaaBurst.isoTime(still) else JSONObject.NULL)
        }
        facts.doze?.let { hb.put("doze", it) }
        facts.sim?.let { hb.put("sim", it) }
        return hb
    }

    internal fun askedPermissions(context: Context): Set<String> =
        store(context).let { s -> ALL_PERMISSIONS.filter { s.flag(ObservationStore.ASKED_PREFIX + it) }.toSet() }

    internal fun permanentlyDenied(context: Context): Set<String> =
        store(context).let { s -> ALL_PERMISSIONS.filter { s.flag("denied_forever.$it") }.toSet() }

    private val ALL_PERMISSIONS = listOf(PermissionStates.FINE, PermissionStates.BACKGROUND, PermissionStates.ACTIVITY, PermissionStates.NOTIFICATIONS)

    /**
     * Sends the next batch of [windowId] (contract section 4): the batch
     * waiting for an acknowledgement first (same id, same bytes), else a new
     * one from the oldest bursts. Applies the envelope, or the error rules:
     * 401 keeps the queue and holds uploads (retried after a backoff, at
     * each app start, and at once with a new token), 410 stops and
     * deletes the window's queue, 400 and 409 drop the batch into `dropped`,
     * 413 returns its bursts to be sent in smaller batches, 429 and 503 wait
     * `retry_after` (503 resends the same batch), failures wait (backoff 1
     * minute to 1 hour).
     */
    suspend fun upload(context: Context, windowId: String) = uploadLock.withLock { uploadLocked(context, windowId) }

    /** One upload at a time in this process, so a batch is never posted twice at once. */
    private val uploadLock = kotlinx.coroutines.sync.Mutex()

    /**
     * Runs [block] (a signature, an integrity token): null when it fails,
     * but a cancellation of the caller is rethrown, never read as "no
     * signature", so a cancelled upload posts nothing.
     */
    private suspend fun <T> unlessCancelled(block: suspend () -> T?): T? {
        val r = try {
            block()
        } catch (e: kotlinx.coroutines.CancellationException) {
            kotlin.coroutines.coroutineContext.ensureActive()
            null
        } catch (e: Throwable) {
            null
        }
        kotlin.coroutines.coroutineContext.ensureActive()
        return r
    }

    private suspend fun uploadLocked(context: Context, windowId: String) {
        val obs = store(context)
        var w = obs.window(windowId) ?: return
        // Past its expiry the token is gone: the queue waits for a new one.
        val token = addressStore(context).tokenFor(windowId, clock()) ?: return
        val fp = tokenFingerprint(token.token)
        if (authHeld(obs, windowId, fp, clock())) {
            // Refused (401) and not due yet: the retry waits, the queue stays.
            val retryAt = obs.long(ObservationStore.AUTH_RETRY_AT, windowId)
            if (token.expiresAtMs !in 1..retryAt && runCatching { queue(context).hasWork(windowId) }.getOrDefault(false)) {
                schedulerFactory(context).enqueueUpload(windowId, retryAt - clock())
            }
            return
        }
        // Contract section 6: the integrity refresh goes before the rest of the queue, so the batches of a sync
        // after a long time offline can be raised once it passes. Then the window as it stands after it.
        if (pendingNonce(w, clock()) != null) {
            heartbeat(context, windowId, "integrity")
            w = obs.window(windowId)?.takeIf { !authHeld(obs, windowId, fp, clock()) } ?: return
        }
        val now = clock()
        val scheduler = schedulerFactory(context)
        val sinceLast = now - obs.long(ObservationStore.LAST_UPLOAD, windowId)
        if (sinceLast < w.upload.minIntervalSeconds * 1000L) {
            scheduler.enqueueUpload(windowId, w.upload.minIntervalSeconds * 1000L - sinceLast)
            return
        }
        val q = queue(context)
        val limits = w.upload.copy(maxReadings = (w.upload.maxReadings shr obs.int("shrink", windowId)).coerceAtLeast(5))
        // Contract change (b): readings the server would drop on receipt are left out here and counted in `dropped`.
        val batch = q.pendingBatch(windowId) ?: q.makeBatch(windowId, limits, now, { b -> BurstAssembler.forServer(b, now, w.collectFromMs) }, heldFromMs = w.collectUntilMs) { batchId, seq, bursts, dropped, since ->
            batchBody(context, batchId, windowId, seq, w.pepperVersion, bursts, dropped, since)
        } ?: return
        // A signing cancelled with the upload stops here: the batch waits, unposted, for the next upload.
        val signed = unlessCancelled { signer(addressStore(context), AddressDeviceKey.windowScope(windowId), BatchAttestation.signedText(batch.batchId, windowId, batch.seq, batch.body)) }
        val answer = apiFactory(token.apiBaseUrl).postBatch(token.token, appId(context), batch.gzip(), signed?.let(BatchAttestation::header))
        obs.putLong(ObservationStore.LAST_UPLOAD, now, windowId)
        when (answer) {
            is ObservationApi.Answer.Ok -> {
                q.ack(batch.batchId)
                authAccepted(context, obs, windowId, startUploads = false)
                obs.putInt(ObservationStore.UPLOAD_FAILURES, 0, windowId)
                obs.putLong(ObservationStore.NEXT_UPLOAD, 0L, windowId)
                // A heartbeat inside a batch does not count as one alone (server rate limit, contract section 5).
                obs.putInt("shrink", 0, windowId)
                applyEnvelope(context, windowId, answer.envelope)
                if (q.hasWork(windowId)) scheduler.enqueueUpload(windowId, w.upload.minIntervalSeconds * 1000L)
            }
            is ObservationApi.Answer.Unauthorized -> authRefusedNow(context, obs, windowId, token, now)
            is ObservationApi.Answer.Gone -> windowGone(context, windowId)
            is ObservationApi.Answer.Invalid -> {
                q.reject(batch, now)
                if (q.hasWork(windowId)) scheduler.enqueueUpload(windowId, w.upload.minIntervalSeconds * 1000L)
            }
            ObservationApi.Answer.Conflict -> {
                // Contract section 4: the batch_id belongs elsewhere; that batch is dropped (its readings counted).
                q.reject(batch, now)
                if (q.hasWork(windowId)) scheduler.enqueueUpload(windowId, w.upload.minIntervalSeconds * 1000L)
            }
            is ObservationApi.Answer.Unavailable -> {
                // Nothing stored: the same batch (same batch_id) after retry_after; collection goes on.
                val delay = answer.retryAfterSeconds * 1000L
                obs.putLong(ObservationStore.NEXT_UPLOAD, now + delay, windowId)
                scheduler.enqueueUpload(windowId, delay)
            }
            ObservationApi.Answer.TooLarge -> {
                q.unbatch(batch, now)
                obs.putInt("shrink", (obs.int("shrink", windowId) + 1).coerceAtMost(5), windowId)
                scheduler.enqueueUpload(windowId, w.upload.minIntervalSeconds * 1000L)
            }
            is ObservationApi.Answer.RateLimited -> {
                val delay = answer.retryAfterSeconds * 1000L
                obs.putLong(ObservationStore.NEXT_UPLOAD, now + delay, windowId)
                scheduler.enqueueUpload(windowId, delay)
            }
            is ObservationApi.Answer.Failed -> {
                val failures = obs.int(ObservationStore.UPLOAD_FAILURES, windowId) + 1
                obs.putInt(ObservationStore.UPLOAD_FAILURES, failures, windowId)
                val delay = backoffMs(failures)
                obs.putLong(ObservationStore.NEXT_UPLOAD, now + delay, windowId)
                scheduler.enqueueUpload(windowId, delay)
            }
        }
    }

    /** The batch body before gzip (contract section 4). */
    internal fun batchBody(context: Context, batchId: String, windowId: String, seq: Long, pepperVersion: Int, bursts: JSONArray, dropped: Int, droppedSinceMs: Long?): JSONObject =
        JSONObject()
            .put("batch_id", batchId)
            .put("window_id", windowId)
            .put("seq", seq)
            .put("sdk", sdkJson())
            .put("pepper_version", pepperVersion)
            .put("bursts", bursts)
            .put("dropped", JSONObject().put("readings", dropped).put("since", if (dropped > 0 && droppedSinceMs != null) HaaBurst.isoTime(droppedSinceMs) else JSONObject.NULL))
            .put("heartbeat", heartbeatJson(context, windowId))

    /** 410 `window_ended`: stop without an upload, delete the window's queue, and stop its reminders. */
    private fun windowGone(context: Context, windowId: String) {
        stop(context, windowId, "window_ended", uploadAfter = false)
        runCatching { queue(context).deleteWindow(windowId) }
        addressStore(context).markEnded(windowId)
    }

    /**
     * A heartbeat alone (contract section 5): at a launch, every
     * `heartbeat_seconds` from the periodic job, after "I can't change
     * this", and with the Play Integrity refresh when the envelope asked for
     * one (section 6). False when it should be tried again later.
     */
    suspend fun heartbeat(context: Context, windowId: String, reason: String): Boolean {
        val obs = store(context)
        val w = obs.window(windowId) ?: return true
        val now = clock()
        val token = addressStore(context).tokenFor(windowId, now) ?: return true
        val fp = tokenFingerprint(token.token)
        if (authHeld(obs, windowId, fp, now)) return true
        val pendingNonce = pendingNonce(w, now)
        val replacedBy = w.replacedBy
        if (replacedBy == null && pendingNonce == null && now - obs.long(ObservationStore.LAST_HEARTBEAT, windowId) < HEARTBEAT_MIN_MS) return true
        val body = JSONObject().put("window_id", windowId).put("sdk", sdkJson()).put("heartbeat", heartbeatJson(context, windowId))
        if (replacedBy != null) body.put("replaced_by", replacedBy)
        if (pendingNonce != null) {
            // Single use: cleared whatever happens next.
            obs.update(windowId) { it.copy(integrityNonce = null, integrityNonceExpiresAtMs = 0L) }
            integrityAttestation(context, windowId, pendingNonce)?.let { body.put("attestation", it) }
        }
        val answer = apiFactory(token.apiBaseUrl).postHeartbeat(token.token, appId(context), body)
        // Bug 10: heard (or the window is over, or the token gone): nothing more to tell.
        if (replacedBy != null && answer !is ObservationApi.Answer.Unavailable && answer !is ObservationApi.Answer.Failed && answer !is ObservationApi.Answer.RateLimited) {
            obs.update(windowId) { it.copy(replacedBy = null, collecting = false, stopReason = "replaced") }
        }
        return when (answer) {
            is ObservationApi.Answer.Ok -> {
                obs.putLong(ObservationStore.LAST_HEARTBEAT, now, windowId)
                authAccepted(context, obs, windowId, startUploads = true)
                applyEnvelope(context, windowId, answer.envelope)
                true
            }
            is ObservationApi.Answer.Unauthorized -> {
                authRefusedNow(context, obs, windowId, token, now)
                true
            }
            is ObservationApi.Answer.Gone -> {
                windowGone(context, windowId)
                true
            }
            is ObservationApi.Answer.RateLimited, is ObservationApi.Answer.Invalid, ObservationApi.Answer.TooLarge, ObservationApi.Answer.Conflict -> true
            // Nothing stored: tried again later (WorkManager's backoff).
            is ObservationApi.Answer.Unavailable -> false
            is ObservationApi.Answer.Failed -> reason == "launch" || reason == "cant_change"
        }
    }

    /** The envelope's integrity nonce while it is still good, else null. */
    private fun pendingNonce(w: ObservationWindow, now: Long): String? =
        w.integrityNonce?.takeIf { w.integrityNonceExpiresAtMs == 0L || w.integrityNonceExpiresAtMs > now }

    /**
     * `{kind: "play_integrity", nonce, token, device_key_id, package_name,
     * device_signature}` with requestHash over `nonce|window_id|device_key_id`
     * and `device_signature` = base64 DER SHA256withECDSA over the UTF-8
     * bytes of the nonce, by the key `device_key_id` names; null when the
     * device key is not registered for the window or no token can be had.
     */
    internal suspend fun integrityAttestation(context: Context, windowId: String, nonce: String): JSONObject? {
        val keyId = deviceKeyId(addressStore(context), AddressDeviceKey.windowScope(windowId)) ?: return null
        val token = unlessCancelled { integrityToken(context, BatchAttestation.integrityData(nonce, windowId, keyId)) }?.takeIf { it.isNotEmpty() } ?: return null
        val att = JSONObject().put("kind", "play_integrity").put("nonce", nonce).put("token", token).put("device_key_id", keyId).put("package_name", context.packageName)
        // Contract change (a): proof the named key is held, a DER SHA256withECDSA signature over the UTF-8 nonce,
        // base64, by that same key. Left out (never a wrong one) when the key cannot sign now.
        unlessCancelled { signer(addressStore(context), AddressDeviceKey.windowScope(windowId), nonce) }
            ?.takeIf { it.keyId == keyId }
            ?.let { att.put("device_signature", it.signature) }
        return att
    }

    // ── The envelope ──────────────────────────────────────────────────────────

    /**
     * Applies every field of [env] (contract section 7): retune (cadence,
     * geofence, collect_until, daily_period, daily_periods, time_zone, radio, walkthrough), then stop
     * or the check_in route (section 9), then prompts, then the integrity
     * nonce.
     */
    fun applyEnvelope(context: Context, windowId: String, env: ObservationEnvelope) {
        val obs = store(context)
        val now = clock()
        var w = obs.window(windowId) ?: return
        env.retune?.let { r ->
            w = obs.update(windowId) { cur -> retuned(cur, r) } ?: w
            if (r.has("geofence")) obs.putLong(ObservationStore.GEOFENCE_AT, 0L, windowId)
            // The slot's local start moved with the zone (or the window's end): the reminders follow.
            if (r.optStringOrNull("time_zone") != null || r.has("collect_until")) scheduleSlotReminders(context, windowId)
            obs.putFlag(ObservationStore.PERIOD_REGISTERED, false, windowId)
            if (ObservationGate.pastCollection(w, now)) {
                stop(context, windowId, "collect_until", uploadAfter = true)
            } else if (w.collecting) {
                if (r.has("geofence") && w.geofence == null) platformFactory(context).removeGeofences(windowId)
                register(context, w, now, force = r.has("geofence"))
            }
        }
        env.health?.let { h -> obs.update(windowId) { it.copy(health = h) } }
        if (env.command == "stop") {
            obs.update(windowId) { it.copy(route = env.route ?: it.route) }
            if (w.collecting) stop(context, windowId, env.stopReason ?: "window_ended", uploadAfter = true)
        } else if (env.route == ObservationWindow.ROUTE_CHECK_IN) {
            // The token, the queue and check-ins stay (section 7).
            obs.update(windowId) { it.copy(route = ObservationWindow.ROUTE_CHECK_IN) }
            if (w.collecting) stop(context, windowId, "route_check_in", uploadAfter = true)
        }
        // The server answered: past collect_until it would have extended by now if it meant to (it decides
        // before the last night), so the grace (bug 6) is over at once.
        obs.window(windowId)?.let { cur -> if (cur.collecting && ObservationGate.inGrace(cur, now)) stop(context, windowId, "window_ended", uploadAfter = true) }
        env.prompts?.let { p ->
            val prompts = LocalPrompt.decodeList(p, now, windowId)
            if (prompts.isNotEmpty()) runCatching { AddressNotifications.schedule(context, addressStore(context), prompts, now) }
        }
        if (env.integrityNonce != null) {
            obs.update(windowId) { it.copy(integrityNonce = env.integrityNonce, integrityNonceExpiresAtMs = env.integrityNonceExpiresAtMs) }
            schedulerFactory(context).enqueueHeartbeat(windowId, "integrity")
        }
    }

    /** [w] with every field of `retune` applied. */
    internal fun retuned(w: ObservationWindow, r: JSONObject): ObservationWindow {
        var next = w
        if (r.has("cadence")) next = next.copy(cadence = Cadence.decode(r.optJSONObject("cadence"), next.cadence))
        if (r.has("geofence")) next = next.copy(geofence = ObservationGeofence.decode(r.optJSONObject("geofence")))
        r.optStringOrNull("collect_until")?.let(::parseIso)?.let { next = next.copy(collectUntilMs = it) }
        // Contract section 7: a retune may move the Place's zone; the period and slots are read in it from now on.
        r.optStringOrNull("time_zone")?.let { next = next.copy(timeZone = it) }
        if (r.has("daily_period")) next = next.copy(dailyPeriod = DailyPeriod.decode(r.optJSONObject("daily_period"), next.dailyPeriod?.timeZone))
        // A shop's hours by weekday (contract section 3); an explicit null clears them.
        if (r.has("daily_periods")) next = next.copy(dailyPeriods = DailyPeriods.decode(r.optJSONObject("daily_periods")))
        r.optJSONObject("radio")?.let { radio ->
            next = next.copy(
                radioWifi = if (radio.has("wifi")) radio.optBoolean("wifi") else next.radioWifi,
                radioCell = if (radio.has("cell")) radio.optBoolean("cell") else next.radioCell,
            )
        }
        r.optJSONObject("walkthrough")?.let { Walkthrough.decode(it)?.let { wt -> next = next.copy(walkthrough = wt) } }
        return next
    }

    /** The app id the server reads when the run has no attested one (contract section 2). */
    fun appId(context: Context): String = context.packageName

    /** Every registration and job of every window goes, and what the module keeps (AddressCheck.clear). */
    fun clearAll(context: Context) {
        for (w in store(context).windows()) {
            unregister(context, w.windowId)
            schedulerFactory(context).cancelAll(w.windowId)
        }
        runCatching { queue(context).clearAll() }
        store(context).clearAll()
    }
}
