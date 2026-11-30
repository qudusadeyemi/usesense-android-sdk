package com.usesense.sdk.flows

import android.Manifest
import android.app.Application
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The platform half of location capture, on Robolectric's LocationManager.
 * The wire payload and the permission mapping are covered without the
 * framework in [LocationCaptureTest]; these drive the real listener wiring.
 */
@RunWith(RobolectricTestRunner::class)
class LocationFixerTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val manager: LocationManager get() = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private fun enable(vararg providers: String) {
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            shadowOf(manager).setProviderEnabled(p, p in providers)
        }
    }

    private fun reading(provider: String, lat: Double, lng: Double, accuracy: Float): Location =
        Location(provider).apply {
            latitude = lat
            longitude = lng
            this.accuracy = accuracy
            time = System.currentTimeMillis()
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test
    @Config(sdk = [30])
    fun `an approximate-only grant gets a position from the network provider`() {
        // HaA spec SDK-4. Below Android 12 the GPS provider refuses a
        // coarse-only app, and that refusal used to be reported as a denial.
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        enable(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        val results = mutableListOf<Pair<LocationFix?, LocationCaptureState>>()

        val fixer = LocationFixer(app)
        assertEquals(LocationGrant.APPROXIMATE, fixer.currentGrant())
        fixer.start(20_000) { fix, state -> results += fix to state }

        assertTrue(shadowOf(manager).getLocationRequests(LocationManager.GPS_PROVIDER).isEmpty())
        assertEquals(1, shadowOf(manager).getLocationRequests(LocationManager.NETWORK_PROVIDER).size)

        shadowOf(manager).simulateLocation(reading(LocationManager.NETWORK_PROVIDER, 6.43, 3.42, 1800f))
        idle()

        val (fix, state) = results.last()
        assertEquals(LocationCaptureState.APPROXIMATE, state)
        assertNotNull(fix)
        assertEquals(1800f, fix!!.accuracyM)
    }

    @Test
    @Config(sdk = [34])
    fun `a precise grant reports a precise fix`() {
        shadowOf(app).grantPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        enable(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        val results = mutableListOf<Pair<LocationFix?, LocationCaptureState>>()

        LocationFixer(app).start(20_000) { fix, state -> results += fix to state }
        shadowOf(manager).simulateLocation(reading(LocationManager.GPS_PROVIDER, 6.4281, 3.4219, 12f))
        idle()

        val (fix, state) = results.last()
        assertEquals(LocationCaptureState.READY, state)
        assertEquals(6.4281, fix!!.latitude, 0.0)
        assertTrue(fix.attested)
    }

    @Test
    @Config(sdk = [34])
    fun `no permission is reported as denied without touching a provider`() {
        enable(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        val results = mutableListOf<Pair<LocationFix?, LocationCaptureState>>()

        LocationFixer(app).start(20_000) { fix, state -> results += fix to state }
        idle()

        assertEquals(listOf<Pair<LocationFix?, LocationCaptureState>>(null to LocationCaptureState.DENIED), results)
    }

    @Test
    @Config(sdk = [34])
    fun `location switched off is unavailable, not denied`() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        enable()
        val results = mutableListOf<Pair<LocationFix?, LocationCaptureState>>()

        LocationFixer(app).start(20_000) { fix, state -> results += fix to state }
        idle()

        assertEquals(LocationCaptureState.UNAVAILABLE, results.single().second)
        assertNull(results.single().first)
    }

    @Test
    @Config(sdk = [34])
    fun `no fix before the timeout is unavailable`() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        enable(LocationManager.GPS_PROVIDER)
        val results = mutableListOf<Pair<LocationFix?, LocationCaptureState>>()

        LocationFixer(app).start(5_000) { fix, state -> results += fix to state }
        idle()
        assertTrue(results.isEmpty())

        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(5_000))

        assertEquals(LocationCaptureState.UNAVAILABLE, results.single().second)
        assertTrue(shadowOf(manager).getLocationRequests(LocationManager.GPS_PROVIDER).isEmpty())
    }

    @Test
    @Config(sdk = [34])
    fun `a null island reading is not a fix`() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        enable(LocationManager.GPS_PROVIDER)
        val results = mutableListOf<Pair<LocationFix?, LocationCaptureState>>()

        LocationFixer(app).start(20_000) { fix, state -> results += fix to state }
        shadowOf(manager).simulateLocation(reading(LocationManager.GPS_PROVIDER, 0.0, 0.0, 5f))
        idle()
        assertTrue(results.isEmpty())

        shadowOf(manager).simulateLocation(reading(LocationManager.GPS_PROVIDER, 6.4281, 3.4219, 20f))
        idle()
        assertEquals(LocationCaptureState.READY, results.single().second)
    }
}
