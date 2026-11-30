package com.usesense.sdk.flows

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat

/**
 * Takes one location burst for a location step, then stops.
 *
 * A burst is up to five readings inside the step's wait budget, reduced to
 * the single best fix by [LocationBurst]. The caller hears about every
 * improvement, so the person can continue with the best fix so far at any
 * moment instead of waiting for the burst to end.
 *
 * Uses the platform LocationManager rather than the fused provider from Google
 * Play services, deliberately. play-services-location is not currently a
 * dependency of this SDK, adding it would grow every integrator's APK, and it
 * would make address capture silently useless on devices without Play
 * services. Those are not an edge case in the markets this feature is built
 * for. The platform API is enough: we need a single dwelling-level fix, not
 * continuous navigation-grade tracking.
 *
 * Every failure path resolves rather than throwing, because the caller must
 * submit either way: a denied permission still advances the step with the
 * descriptors alone. There is no error to propagate, only a state to report.
 *
 * Foreground only. Fine or coarse location is all this needs and nothing here
 * asks for ACCESS_BACKGROUND_LOCATION. Passive home inference is a separate,
 * separately consented instrument.
 */
internal class LocationFixer(private val context: Context) {

    private val handler = Handler(Looper.getMainLooper())
    private var listener: LocationListener? = null
    private var timeout: Runnable? = null
    private var finished = false
    private var callback: ((LocationFix?, LocationCaptureState) -> Unit)? = null
    private val listening = LinkedHashSet<String>()
    private val readings = ArrayList<LocationReading>()

    /**
     * What the app holds right now. A refusal reads as [LocationGrant.DENIED]:
     * whether the system would prompt again is only known to the Activity,
     * after a prompt returns.
     */
    fun currentGrant(): LocationGrant = LocationPermissions.grant(
        fineGranted = isGranted(Manifest.permission.ACCESS_FINE_LOCATION),
        coarseGranted = isGranted(Manifest.permission.ACCESS_COARSE_LOCATION),
        canAskAgain = true,
    )

    private fun isGranted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    /**
     * Starts the burst. [maxWaitMs] bounds the whole attempt so a subject on a
     * device that never resolves a fix is not held indefinitely.
     * [accuracyTargetM] ends it early once met; it is never a requirement.
     *
     * [onResult] runs on the main thread: once per improvement with the best
     * fix so far, or once with no fix and the reason there is none.
     */
    fun start(maxWaitMs: Int, accuracyTargetM: Double?, onResult: (LocationFix?, LocationCaptureState) -> Unit) {
        callback = onResult

        val grant = currentGrant()
        if (!grant.canLocate) {
            finish(null, LocationCaptureState.DENIED)
            return
        }

        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (manager == null) {
            finish(null, LocationCaptureState.UNAVAILABLE)
            return
        }

        val providers = LocationPermissions.providers(grant, enabledProviders(manager), Build.VERSION.SDK_INT)
        if (providers.isEmpty()) {
            // Location switched off at the system level, or no provider this
            // grant may use. Recoverable: the subject continues with descriptors.
            finish(null, LocationCaptureState.UNAVAILABLE)
            return
        }

        val found = if (grant == LocationGrant.APPROXIMATE) LocationCaptureState.APPROXIMATE else LocationCaptureState.READY
        val l = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                // A reading the device got wrong (zeroes, out of range) or one
                // that is stale is not part of the burst: keep listening.
                val reading = readingFrom(location)
                if (finished || !LocationBurst.accepts(reading)) return
                readings.add(reading)
                deliver(LocationBurst.reduce(readings), found)
                if (LocationBurst.isComplete(readings, accuracyTargetM)) stop()
            }

            // Required on API 28 and 29; removed in later platform versions.
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) = Unit

            override fun onProviderDisabled(provider: String) {
                listening.remove(provider)
                if (listening.isEmpty()) endOfWait()
            }

            override fun onProviderEnabled(provider: String) = Unit
        }
        listener = l

        for (provider in providers) {
            try {
                manager.requestLocationUpdates(provider, 0L, 0f, l, Looper.getMainLooper())
                listening.add(provider)
            } catch (_: SecurityException) {
                // This provider is not open to this grant. Not a refusal by
                // the person: try the next provider.
            } catch (_: IllegalArgumentException) {
                // The provider does not exist on this device.
            }
        }
        if (finished) return
        if (listening.isEmpty()) {
            // No provider accepted us. Only a permission revoked between the
            // check above and here is a denial; anything else is unavailable.
            val state = if (currentGrant().canLocate) LocationCaptureState.UNAVAILABLE else LocationCaptureState.DENIED
            finish(null, state)
            return
        }

        val work = Runnable { endOfWait() }
        timeout = work
        handler.postDelayed(work, LocationBurst.waitMs(maxWaitMs).toLong())
    }

    /** Stops listening and reports nothing further. */
    fun cancel() {
        callback = null
        stop()
    }

    /** The wait ran out, or every provider went away: keep what we have. */
    private fun endOfWait() {
        if (readings.isEmpty()) finish(null, LocationCaptureState.UNAVAILABLE) else stop()
    }

    companion object {
        /**
         * True when the app's merged manifest declares fine or coarse
         * location. A host app that does not use location steps can remove
         * both with tools:node="remove"; the runner then does not announce
         * the capability.
         */
        fun permissionDeclared(context: Context): Boolean {
            val requested = runCatching {
                context.packageManager
                    .getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
                    .requestedPermissions
            }.getOrNull() ?: return false
            return requested.any {
                it == Manifest.permission.ACCESS_FINE_LOCATION || it == Manifest.permission.ACCESS_COARSE_LOCATION
            }
        }
    }

    private fun enabledProviders(manager: LocationManager): List<String> =
        listOf(LocationPermissions.GPS, LocationPermissions.NETWORK, LocationPermissions.FUSED).filter { p ->
            runCatching { manager.isProviderEnabled(p) }.getOrDefault(false)
        }

    /**
     * Turns a platform reading into a burst reading.
     *
     * A mocked location is kept and flagged rather than rejected: the fix is
     * submitted with `attested = false`. It records a weaker evidence class,
     * and rejecting it outright would push honest subjects on rooted or
     * unusual handsets off the ladder entirely, which the capture strategy
     * explicitly forbids.
     */
    private fun readingFrom(location: Location): LocationReading {
        val mocked = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            location.isMock
        } else {
            @Suppress("DEPRECATION")
            location.isFromMockProvider
        }
        val ageNanos = SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos
        return LocationReading(
            latitude = location.latitude,
            longitude = location.longitude,
            accuracyM = if (location.hasAccuracy()) location.accuracy else null,
            mock = mocked,
            ageMs = ageNanos / 1_000_000L,
        )
    }

    private fun deliver(fix: LocationFix?, state: LocationCaptureState) {
        val done = callback ?: return
        handler.post { if (callback === done) done(fix, state) }
    }

    /** Ends the attempt with no fix and says why. */
    private fun finish(fix: LocationFix?, state: LocationCaptureState) {
        if (finished) return
        deliver(fix, state)
        stop()
    }

    private fun stop() {
        finished = true
        timeout?.let(handler::removeCallbacks)
        timeout = null
        listener?.let { l ->
            val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            runCatching { manager?.removeUpdates(l) }
        }
        listener = null
        listening.clear()
    }
}
