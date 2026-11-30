package com.usesense.sdk.address

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.PendingIntent
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.telephony.CellIdentityGsm
import android.telephony.CellIdentityLte
import android.telephony.CellIdentityNr
import android.telephony.CellIdentityWcdma
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.TelephonyManager
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionRequest
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.DetectedActivity
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * Everything background observation asks of the phone. The real one is
 * [AndroidObservationPlatform]; tests give a fake that records what is
 * registered, so "no registration survives a stop" is checked on the JVM.
 */
internal interface ObservationPlatform {
    /**
     * A geofence (inner and outer ring) for [windowId], replacing any earlier
     * one. [onResult] hears whether Play services added it (its Task
     * succeeded), once, on any thread; false when it could not be added.
     */
    fun registerGeofence(windowId: String, g: ObservationGeofence, expiresAtMs: Long, onResult: (Boolean) -> Unit)

    /** True when location services are on (a geofence can be registered). */
    fun locationEnabled(): Boolean

    fun removeGeofences(windowId: String)

    /** Fused location updates to [ObservationReceiver], batched by the system. */
    fun requestLocationUpdates(intervalSeconds: Int): Boolean

    fun removeLocationUpdates()

    /** Activity Recognition transitions to [ObservationReceiver]. */
    fun registerActivityTransitions(): Boolean

    fun removeActivityTransitions()

    /** Up to [maxFixes] fixes over at most [maxMs]; [highAccuracy] when moving (8.5). */
    suspend fun fixes(maxFixes: Int, maxMs: Long, highAccuracy: Boolean): List<ObsFix>

    /** The last scan's access points with when each was seen, read passively; null when not permitted or no Wi-Fi. */
    fun wifiScanResults(): List<ObsWifi>?

    /** The BSSID of the connected network (to mark it), never its SSID. */
    fun connectedBssid(): String?

    /** Asks for a scan (the caller limits it to once per `wifi_scan_min_seconds`). */
    fun requestWifiScan(): Boolean

    fun cells(): List<ObsCell>?

    /** One TYPE_PRESSURE sample, or null without the sensor or within [timeoutMs]. */
    suspend fun pressureHpa(timeoutMs: Long): Float?

    /** The facts a heartbeat reports, read now. */
    fun facts(asked: Set<String>, permanentlyDenied: Set<String>): DeviceFacts
}

/** What a heartbeat says about the phone (contract section 7). */
internal data class DeviceFacts(
    val permissions: JSONObject,
    val power: JSONObject,
    val locationServicesOn: Boolean,
    val doze: Boolean?,
    val sim: JSONObject?,
    val bootAtMs: Long,
)

/**
 * SDK-21: each permission's state from what the platform says, what this
 * module asked, and what the person refused for good. Pure, so it is tested
 * on the JVM for every API level the SDK supports.
 */
internal object PermissionStates {
    data class Input(
        val api: Int,
        val declared: Set<String>,
        val granted: Set<String>,
        /** Permissions this module asked for at some point. */
        val asked: Set<String>,
        /** Permissions refused with "don't ask again" (no rationale after a denial). */
        val permanentlyDenied: Set<String>,
        val notificationsEnabled: Boolean,
    )

    const val FINE = Manifest.permission.ACCESS_FINE_LOCATION
    const val COARSE = Manifest.permission.ACCESS_COARSE_LOCATION
    const val BACKGROUND = "android.permission.ACCESS_BACKGROUND_LOCATION"
    const val ACTIVITY = "android.permission.ACTIVITY_RECOGNITION"
    const val ACTIVITY_GMS = "com.google.android.gms.permission.ACTIVITY_RECOGNITION"
    const val NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"

    private fun refused(p: String, i: Input): String = when {
        p in i.permanentlyDenied -> "permanently_denied"
        p in i.asked -> "denied"
        else -> "not_asked"
    }

    fun location(i: Input): String = when {
        FINE !in i.declared && COARSE !in i.declared -> "unavailable"
        FINE in i.granted || COARSE in i.granted -> "granted"
        else -> refused(FINE, i)
    }

    fun precision(i: Input): String = if (FINE in i.granted) "precise" else "approximate"

    fun backgroundLocation(i: Input): String {
        val fg = location(i)
        if (i.api < 29) return if (fg == "granted") "granted" else fg
        if (BACKGROUND !in i.declared) return "unavailable"
        if (fg != "granted") return fg
        if (BACKGROUND in i.granted) return "granted"
        // Location while the app is in use only: the person kept or chose it.
        return "while_in_use"
    }

    fun activity(i: Input): String = when {
        i.api >= 29 && ACTIVITY !in i.declared -> "unavailable"
        i.api >= 29 && ACTIVITY in i.granted -> "granted"
        i.api >= 29 -> refused(ACTIVITY, i)
        // Below Android 10 the permission is granted at install, when declared.
        ACTIVITY_GMS in i.declared || ACTIVITY in i.declared -> "granted"
        else -> "unavailable"
    }

    fun notifications(i: Input): String = when {
        i.api >= 33 && NOTIFICATIONS !in i.declared -> "unavailable"
        i.api >= 33 && NOTIFICATIONS in i.granted -> if (i.notificationsEnabled) "granted" else "denied"
        i.api >= 33 -> refused(NOTIFICATIONS, i)
        i.notificationsEnabled -> "granted"
        else -> "denied"
    }

    /** `Permissions` (contract section 7). */
    fun json(i: Input): JSONObject = JSONObject()
        .put("location", location(i))
        .put("precision", precision(i))
        .put("background_location", backgroundLocation(i))
        .put("activity", activity(i))
        .put("notifications", notifications(i))

    /** Reads the platform's grants for [context]. */
    fun read(context: Context, asked: Set<String>, permanentlyDenied: Set<String>): Input {
        val declared = runCatching {
            context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions?.toSet()
        }.getOrNull().orEmpty()
        val granted = declared.filter { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }.toSet()
        return Input(Build.VERSION.SDK_INT, declared, granted, asked, permanentlyDenied, NotificationManagerCompat.from(context).areNotificationsEnabled())
    }
}

/** The real phone. Every call is best effort: a failure reads as "not available", never as a crash. */
internal class AndroidObservationPlatform(context: Context) : ObservationPlatform {
    private val app = context.applicationContext

    private fun has(p: String) = ContextCompat.checkSelfPermission(app, p) == PackageManager.PERMISSION_GRANTED

    private fun canLocate() = has(Manifest.permission.ACCESS_FINE_LOCATION) || has(Manifest.permission.ACCESS_COARSE_LOCATION)

    private fun pending(action: String, code: Int): PendingIntent {
        val intent = Intent(app, ObservationReceiver::class.java).setAction(action)
        // Mutable: Play services adds the event to the intent.
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        return PendingIntent.getBroadcast(app, code, intent, flags)
    }

    @SuppressLint("MissingPermission")
    override fun registerGeofence(windowId: String, g: ObservationGeofence, expiresAtMs: Long, onResult: (Boolean) -> Unit) {
        if (!has(Manifest.permission.ACCESS_FINE_LOCATION)) return onResult(false)
        val left = (expiresAtMs - System.currentTimeMillis()).coerceAtLeast(60_000L)
        fun fence(id: String, r: Float) = Geofence.Builder()
            .setRequestId(id)
            .setCircularRegion(g.lat, g.lng, r)
            .setExpirationDuration(left)
            .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_EXIT)
            // Battery (SDK-20): transitions may arrive up to 5 minutes late.
            .setNotificationResponsiveness(300_000)
            .build()
        val fences = buildList {
            add(fence(ObservationReceiver.fenceId(windowId, inner = true), g.radiusM))
            if (g.outerRadiusM > g.radiusM) add(fence(ObservationReceiver.fenceId(windowId, inner = false), g.outerRadiusM))
        }
        val request = GeofencingRequest.Builder().setInitialTrigger(0).addGeofences(fences).build()
        val task = runCatching {
            LocationServices.getGeofencingClient(app).addGeofences(request, pending(ObservationReceiver.ACTION_GEOFENCE, 7101))
        }.getOrNull() ?: return onResult(false)
        task.addOnCompleteListener { t -> onResult(t.isSuccessful) }
    }

    override fun locationEnabled(): Boolean =
        runCatching { (app.getSystemService(Context.LOCATION_SERVICE) as? LocationManager)?.isLocationEnabled }.getOrNull() ?: false

    override fun removeGeofences(windowId: String) {
        runCatching {
            LocationServices.getGeofencingClient(app).removeGeofences(
                listOf(ObservationReceiver.fenceId(windowId, true), ObservationReceiver.fenceId(windowId, false)),
            )
        }
    }

    @SuppressLint("MissingPermission")
    override fun requestLocationUpdates(intervalSeconds: Int): Boolean {
        if (!canLocate()) return false
        val ms = intervalSeconds * 1000L
        val request = LocationRequest.Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY, ms)
            .setMinUpdateIntervalMillis(ms / 2)
            // Battery (SDK-20): let the system batch deliveries.
            .setMaxUpdateDelayMillis(ms * 2)
            .build()
        return runCatching {
            LocationServices.getFusedLocationProviderClient(app).requestLocationUpdates(request, pending(ObservationReceiver.ACTION_LOCATION, 7102))
            true
        }.getOrDefault(false)
    }

    override fun removeLocationUpdates() {
        runCatching { LocationServices.getFusedLocationProviderClient(app).removeLocationUpdates(pending(ObservationReceiver.ACTION_LOCATION, 7102)) }
    }

    @SuppressLint("MissingPermission")
    override fun registerActivityTransitions(): Boolean {
        if (Build.VERSION.SDK_INT >= 29 && !has(PermissionStates.ACTIVITY)) return false
        val types = listOf(DetectedActivity.STILL, DetectedActivity.WALKING, DetectedActivity.RUNNING, DetectedActivity.ON_BICYCLE, DetectedActivity.IN_VEHICLE)
        val transitions = types.flatMap { t ->
            listOf(
                ActivityTransition.Builder().setActivityType(t).setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_ENTER).build(),
                ActivityTransition.Builder().setActivityType(t).setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_EXIT).build(),
            )
        }
        return runCatching {
            ActivityRecognition.getClient(app).requestActivityTransitionUpdates(ActivityTransitionRequest(transitions), pending(ObservationReceiver.ACTION_ACTIVITY, 7103))
            true
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    override fun removeActivityTransitions() {
        runCatching { ActivityRecognition.getClient(app).removeActivityTransitionUpdates(pending(ObservationReceiver.ACTION_ACTIVITY, 7103)) }
    }

    @SuppressLint("MissingPermission")
    override suspend fun fixes(maxFixes: Int, maxMs: Long, highAccuracy: Boolean): List<ObsFix> {
        if (!canLocate()) return emptyList()
        val client = LocationServices.getFusedLocationProviderClient(app)
        val out = ArrayList<ObsFix>()
        val deadline = SystemClock.elapsedRealtime() + maxMs
        var lastNanos = 0L
        while (out.size < maxFixes) {
            val left = deadline - SystemClock.elapsedRealtime()
            if (left < 1_000L) break
            val cts = CancellationTokenSource()
            val request = CurrentLocationRequest.Builder()
                .setPriority(if (highAccuracy) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY)
                .setDurationMillis(left)
                .setMaxUpdateAgeMillis(0L)
                .build()
            val loc = withTimeoutOrNull(left) {
                runCatching { client.getCurrentLocation(request, cts.token).await() }.getOrNull()
            }
            if (loc == null) {
                cts.cancel()
                break
            }
            if (loc.elapsedRealtimeNanos != lastNanos) {
                out += toFix(loc)
                lastNanos = loc.elapsedRealtimeNanos
            }
            // Battery: three good fixes are enough; the rest add nothing.
            if (out.count { (it.accuracyM ?: Float.MAX_VALUE) <= 30f } >= 3) break
        }
        return out
    }

    override fun wifiScanResults(): List<ObsWifi>? {
        if (!has(Manifest.permission.ACCESS_FINE_LOCATION) || !has(Manifest.permission.ACCESS_WIFI_STATE)) return null
        val wm = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
        return runCatching {
            // The BSSID and signal only: the SSID is never read.
            @Suppress("MissingPermission")
            wm.scanResults.map { ObsWifi(it.BSSID ?: "", it.level, it.timestamp) }
        }.getOrNull()
    }

    override fun connectedBssid(): String? {
        if (!has(Manifest.permission.ACCESS_WIFI_STATE)) return null
        val wm = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
        @Suppress("DEPRECATION")
        return runCatching { wm.connectionInfo?.bssid }.getOrNull()
    }

    override fun requestWifiScan(): Boolean {
        if (!has("android.permission.CHANGE_WIFI_STATE") || !has(Manifest.permission.ACCESS_FINE_LOCATION)) return false
        val wm = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return false
        @Suppress("DEPRECATION")
        return runCatching { wm.startScan() }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    override fun cells(): List<ObsCell>? {
        if (!has(Manifest.permission.ACCESS_FINE_LOCATION)) return null
        val tm = app.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return null
        val all = runCatching { tm.allCellInfo }.getOrNull() ?: return null
        return all.mapNotNull(::toCell)
    }

    override suspend fun pressureHpa(timeoutMs: Long): Float? {
        val sm = app.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return null
        val sensor = sm.getDefaultSensor(Sensor.TYPE_PRESSURE) ?: return null
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val listener = object : SensorEventListener {
                    override fun onSensorChanged(event: SensorEvent) {
                        sm.unregisterListener(this)
                        if (cont.isActive) cont.resume(event.values.firstOrNull())
                    }

                    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
                }
                sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
                cont.invokeOnCancellation { sm.unregisterListener(listener) }
            }
        }
    }

    override fun facts(asked: Set<String>, permanentlyDenied: Set<String>): DeviceFacts {
        val perms = PermissionStates.json(PermissionStates.read(app, asked, permanentlyDenied))
        val pm = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val bm = app.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val usm = app.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
        val power = JSONObject()
            .put("battery_pct", runCatching { bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) }.getOrNull()?.takeIf { it in 0..100 } ?: JSONObject.NULL)
            .put("charging", runCatching { bm?.isCharging }.getOrNull() ?: false)
            .put("power_save", runCatching { pm?.isPowerSaveMode }.getOrNull() ?: false)
        runCatching { pm?.isIgnoringBatteryOptimizations(app.packageName) }.getOrNull()?.let { power.put("ignoring_optimizations", it) }
        runCatching { am?.isBackgroundRestricted }.getOrNull()?.let { power.put("background_restricted", it) }
        runCatching { usm?.appStandbyBucket }.getOrNull()?.let { power.put("standby_bucket", bucket(it)) }
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        return DeviceFacts(
            permissions = perms,
            power = power,
            locationServicesOn = runCatching { lm?.isLocationEnabled }.getOrNull() ?: false,
            doze = runCatching { pm?.isDeviceIdleMode }.getOrNull(),
            sim = sim(),
            bootAtMs = System.currentTimeMillis() - SystemClock.elapsedRealtime(),
        )
    }

    /**
     * SDK-25: the SIM block, read without any phone permission: the
     * operator code, carrier id, country and state, and the number of
     * slots. ICCID, IMSI and the phone number are never read.
     */
    private fun sim(): JSONObject? {
        val tm = app.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return null
        return runCatching {
            JSONObject()
                .put("operator", tm.simOperator?.takeIf { it.isNotEmpty() } ?: JSONObject.NULL)
                .put("carrier_id", tm.simCarrierId.takeIf { it >= 0 } ?: JSONObject.NULL)
                .put("country", tm.simCountryIso?.lowercase(java.util.Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: JSONObject.NULL)
                .put("state", ObservationFacts.simState(tm.simState))
                .put("slots", if (Build.VERSION.SDK_INT >= 30) tm.activeModemCount else @Suppress("DEPRECATION") tm.phoneCount)
        }.getOrNull()
    }

    private fun bucket(b: Int): String = when (b) {
        UsageStatsManager.STANDBY_BUCKET_ACTIVE -> "active"
        UsageStatsManager.STANDBY_BUCKET_WORKING_SET -> "working_set"
        UsageStatsManager.STANDBY_BUCKET_FREQUENT -> "frequent"
        UsageStatsManager.STANDBY_BUCKET_RARE -> "rare"
        45 -> "restricted"
        else -> "other"
    }

    companion object {
        /** Tests only: Robolectric has no Play services. */
        @Volatile internal var playServicesOverride: Boolean? = null

        /** True when Play services can serve fused location, geofences and activity transitions. */
        fun playServicesAvailable(context: Context): Boolean = playServicesOverride ?: runCatching {
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
        }.getOrDefault(false)

        fun toFix(loc: Location): ObsFix = ObsFix(
            lat = loc.latitude,
            lng = loc.longitude,
            accuracyM = if (loc.hasAccuracy()) loc.accuracy else null,
            timeMs = loc.time,
            elapsedRealtimeNanos = loc.elapsedRealtimeNanos,
            mock = if (Build.VERSION.SDK_INT >= 31) loc.isMock else @Suppress("DEPRECATION") loc.isFromMockProvider,
            provider = when (loc.provider) {
                LocationManager.GPS_PROVIDER -> "gps"
                LocationManager.NETWORK_PROVIDER -> "network"
                else -> "fused"
            },
            altM = if (loc.hasAltitude()) loc.altitude else null,
            speedMps = if (loc.hasSpeed()) loc.speed else null,
        )

        private const val UNAVAILABLE = Int.MAX_VALUE

        fun toCell(c: CellInfo): ObsCell? {
            fun i(v: Int): Long? = v.takeIf { it != UNAVAILABLE && it >= 0 }?.toLong()
            return when (c) {
                // Contract section 4: CDMA cells are never sent (RadioHash.cellMessage refuses the rat too).
                is android.telephony.CellInfoCdma -> null
                is CellInfoLte -> {
                    val id: CellIdentityLte = c.cellIdentity
                    ObsCell("lte", id.mccString, id.mncString, i(id.tac), i(id.ci), c.cellSignalStrength.dbm.takeIf { it != UNAVAILABLE }, c.isRegistered)
                }
                is CellInfoGsm -> {
                    val id: CellIdentityGsm = c.cellIdentity
                    ObsCell("gsm", id.mccString, id.mncString, i(id.lac), i(id.cid), c.cellSignalStrength.dbm.takeIf { it != UNAVAILABLE }, c.isRegistered)
                }
                is CellInfoWcdma -> {
                    val id: CellIdentityWcdma = c.cellIdentity
                    ObsCell("wcdma", id.mccString, id.mncString, i(id.lac), i(id.cid), c.cellSignalStrength.dbm.takeIf { it != UNAVAILABLE }, c.isRegistered)
                }
                else -> if (Build.VERSION.SDK_INT >= 29 && c is CellInfoNr) {
                    val id = c.cellIdentity as CellIdentityNr
                    val nci = id.nci.takeIf { it != Long.MAX_VALUE && it >= 0 }
                    ObsCell("nr", id.mccString, id.mncString, i(id.tac), nci, c.cellSignalStrength.dbm.takeIf { it != UNAVAILABLE }, c.isRegistered)
                } else {
                    // TD-SCDMA and anything newer: not one of the contract's four rats, skipped.
                    null
                }
            }
        }
    }
}

/** Small mappings shared by the heartbeat. */
internal object ObservationFacts {
    fun simState(s: Int): String = when (s) {
        TelephonyManager.SIM_STATE_READY -> "ready"
        TelephonyManager.SIM_STATE_ABSENT -> "absent"
        TelephonyManager.SIM_STATE_PIN_REQUIRED, TelephonyManager.SIM_STATE_PUK_REQUIRED, TelephonyManager.SIM_STATE_NETWORK_LOCKED -> "locked"
        TelephonyManager.SIM_STATE_NOT_READY -> "not_ready"
        TelephonyManager.SIM_STATE_PERM_DISABLED -> "disabled"
        TelephonyManager.SIM_STATE_CARD_IO_ERROR, TelephonyManager.SIM_STATE_CARD_RESTRICTED -> "error"
        else -> "unknown"
    }
}

/** Awaits a Play services task without kotlinx-coroutines-play-services. */
internal suspend fun <T> Task<T>.await(): T? = suspendCancellableCoroutine { cont ->
    addOnCompleteListener { t -> if (cont.isActive) cont.resume(if (t.isSuccessful) t.result else null) }
}
