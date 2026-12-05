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
        fixer.start(20_000, null) { fix, state -> results += fix to state }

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

        LocationFixer(app).start(20_000, null) { fix, state -> results += fix to state }
        shadowOf(manager).simulateLocation(reading(LocationManager.GPS_PROVIDER, 6.4281, 3.4219, 12f))
        idle()

        val (fix, state) = results.last()
        assertEquals(LocationCaptureState.READY, state)
        assertEquals(6.4281, fix!!.latitude, 0.0)
        assertTrue(!fix.mocked)
    }

    @Test
    @Config(sdk = [34])
    fun `a kept reading carries the fix's monotonic time, so a burst ages it on one clock (A5)`() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        enable(LocationManager.GPS_PROVIDER)
        val fixer = LocationFixer(app)
        fixer.start(20_000, null) { _, _ -> }
        // The provider's wall time is two minutes behind the phone's clock; the fix itself is fresh.
        val fix = reading(LocationManager.GPS_PROVIDER, 6.4281, 3.4219, 12f).apply { time = System.currentTimeMillis() - 120_000L }
        shadowOf(manager).simulateLocation(fix)
        idle()
        val kept = fixer.keptReadings.single()
        assertEquals(fix.elapsedRealtimeNanos, kept.realtimeNanos)
        assertEquals(1, HaaBurst.encode("b", fixer.keptReadings).getJSONArray("readings").length())
    }

    @Test
    @Config(sdk = [34])
    fun `no permission is reported as denied without touching a provider`() {
        enable(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        val results = mutableListOf<Pair<LocationFix?, LocationCaptureState>>()

        LocationFixer(app).start(20_000, null) { fix, state -> results += fix to state }
        idle()

        assertEquals(listOf<Pair<LocationFix?, LocationCaptureState>>(null to LocationCaptureState.DENIED), results)
    }

    @Test
    @Config(sdk = [34])
    fun `location switched off is unavailable, not denied`() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        enable()
        val results = mutableListOf<Pair<LocationFix?, LocationCaptureState>>()

        LocationFixer(app).start(20_000, null) { fix, state -> results += fix to state }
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

        LocationFixer(app).start(5_000, null) { fix, state -> results += fix to state }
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

        LocationFixer(app).start(20_000, null) { fix, state -> results += fix to state }
        shadowOf(manager).simulateLocation(reading(LocationManager.GPS_PROVIDER, 0.0, 0.0, 5f))
        idle()
        assertTrue(results.isEmpty())

        shadowOf(manager).simulateLocation(reading(LocationManager.GPS_PROVIDER, 6.4281, 3.4219, 20f))
        idle()
        assertEquals(LocationCaptureState.READY, results.single().second)
    }

    // ── The burst ────────────────────────────────────────────────────────────

    private fun startPrecise(
        accuracyTargetM: Double? = null,
        maxWaitMs: Int = 20_000,
    ): MutableList<Pair<LocationFix?, LocationCaptureState>> {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        enable(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        val results = mutableListOf<Pair<LocationFix?, LocationCaptureState>>()
        LocationFixer(app).start(maxWaitMs, accuracyTargetM) { fix, state -> results += fix to state }
        return results
    }

    private fun gps(accuracy: Float, lat: Double = 6.4281) {
        shadowOf(manager).simulateLocation(reading(LocationManager.GPS_PROVIDER, lat, 3.4219, accuracy))
        idle()
    }

    private val listeningToGps: Boolean
        get() = shadowOf(manager).getLocationRequests(LocationManager.GPS_PROVIDER).isNotEmpty()

    @Test
    @Config(sdk = [34])
    fun `the burst keeps the best of its readings and stops at five`() {
        val results = startPrecise()

        gps(60f)
        gps(25f, lat = 6.4282)
        gps(40f)
        gps(90f)
        assertTrue(listeningToGps)
        gps(30f)

        assertEquals(5, results.size)
        assertEquals(25f, results.last().first!!.accuracyM)
        assertEquals(6.4282, results.last().first!!.latitude, 0.0)
        assertTrue("stops listening after five readings", !listeningToGps)

        gps(3f)
        assertEquals("a sixth reading is not part of the burst", 5, results.size)
    }

    @Test
    @Config(sdk = [34])
    fun `the burst ends early once the accuracy target is met`() {
        val results = startPrecise(accuracyTargetM = 50.0)

        gps(120f)
        assertTrue(listeningToGps)
        gps(35f)

        assertEquals(35f, results.last().first!!.accuracyM)
        assertTrue(!listeningToGps)
    }

    @Test
    @Config(sdk = [34])
    fun `a target that is never met still yields the best fix when the wait ends`() {
        // The target is advisory. Missing it must never fail the step.
        val results = startPrecise(accuracyTargetM = 10.0, maxWaitMs = 5_000)

        gps(180f)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(5_000))

        assertEquals(1, results.size)
        assertEquals(LocationCaptureState.READY, results.single().second)
        assertEquals(180f, results.single().first!!.accuracyM)
        assertTrue(!listeningToGps)
    }

    @Test
    @Config(sdk = [34])
    fun `a stale reading is dropped`() {
        val results = startPrecise()
        val stale = reading(LocationManager.GPS_PROVIDER, 6.4281, 3.4219, 5f).apply {
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() - 61_000L * 1_000_000L
        }

        shadowOf(manager).simulateLocation(stale)
        idle()

        assertTrue(results.isEmpty())
    }

    @Test
    @Config(sdk = [34])
    fun `a mocked reading leaves the burst with no position to submit`() {
        val results = startPrecise()
        val mocked = reading(LocationManager.GPS_PROVIDER, 6.4281, 3.4219, 8f).apply { isMock = true }

        shadowOf(manager).simulateLocation(mocked)
        idle()

        val (fix, state) = results.single()
        assertEquals(LocationCaptureState.UNCONFIRMED, state)
        assertTrue(fix!!.mocked)
        val inputs = LocationCapture.buildInputs(fix, emptyMap(), null)
        assertTrue(!inputs.containsKey("latitude"))
        assertEquals("spoken_description", inputs["rung"])

        // A clean reading afterwards does not launder the burst.
        gps(5f)
        assertEquals(LocationCaptureState.UNCONFIRMED, results.last().second)
        assertTrue(results.last().first!!.mocked)
    }

    @Test
    @Config(sdk = [30])
    fun `below Android 12 the mock flag is read from isFromMockProvider`() {
        // Location.isMock does not exist before API 31.
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        enable(LocationManager.GPS_PROVIDER)
        val results = mutableListOf<Pair<LocationFix?, LocationCaptureState>>()
        LocationFixer(app).start(20_000, null) { fix, state -> results += fix to state }
        val mocked = reading(LocationManager.GPS_PROVIDER, 6.4281, 3.4219, 8f)
        Location::class.java.getMethod("setIsFromMockProvider", Boolean::class.javaPrimitiveType).invoke(mocked, true)
        @Suppress("DEPRECATION")
        assertTrue(mocked.isFromMockProvider)

        shadowOf(manager).simulateLocation(mocked)
        idle()

        assertEquals(LocationCaptureState.UNCONFIRMED, results.single().second)
        assertTrue(results.single().first!!.mocked)
    }

    @Test
    @Config(sdk = [30])
    fun `below Android 12 a clean reading is not flagged`() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        enable(LocationManager.GPS_PROVIDER)
        val results = mutableListOf<Pair<LocationFix?, LocationCaptureState>>()
        LocationFixer(app).start(20_000, null) { fix, state -> results += fix to state }

        gps(8f)

        assertEquals(LocationCaptureState.READY, results.single().second)
        assertTrue(!results.single().first!!.mocked)
    }

    @Test
    @Config(sdk = [31])
    fun `from Android 12 an approximate grant listens to network, fused and GPS`() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        enable(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        shadowOf(manager).setProviderEnabled(LocationManager.FUSED_PROVIDER, true)
        val results = mutableListOf<Pair<LocationFix?, LocationCaptureState>>()

        LocationFixer(app).start(20_000, null) { fix, state -> results += fix to state }

        for (provider in listOf(LocationManager.NETWORK_PROVIDER, LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER)) {
            assertEquals(provider, 1, shadowOf(manager).getLocationRequests(provider).size)
        }
        shadowOf(manager).simulateLocation(reading(LocationManager.FUSED_PROVIDER, 6.43, 3.42, 2000f))
        idle()
        assertEquals(LocationCaptureState.APPROXIMATE, results.single().second)
    }

    @Test
    @Config(sdk = [34])
    fun `with a target unmet, five readings do not end the burst`() {
        // The contract: keep sampling until the target or the wait budget.
        val results = startPrecise(accuracyTargetM = 10.0, maxWaitMs = 20_000)

        for (accuracy in listOf(90f, 60f, 70f, 40f, 80f, 50f, 30f)) gps(accuracy)

        assertTrue("still sampling after seven readings", listeningToGps)
        assertEquals(7, results.size)
        assertEquals(30f, results.last().first!!.accuracyM)

        gps(9f)
        assertTrue("the target ends it", !listeningToGps)
        assertEquals(9f, results.last().first!!.accuracyM)
    }

    @Test
    @Config(sdk = [34])
    fun `with a target unmet the clock ends the burst with the best fix`() {
        val results = startPrecise(accuracyTargetM = 10.0, maxWaitMs = 5_000)

        for (accuracy in listOf(90f, 60f, 70f, 40f, 80f, 50f)) gps(accuracy)
        assertTrue(listeningToGps)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(5_000))

        assertTrue(!listeningToGps)
        assertEquals(40f, results.last().first!!.accuracyM)
        assertEquals(LocationCaptureState.READY, results.last().second)
    }

    // ── What the host app declares ───────────────────────────────────────────

    private fun declare(vararg permissions: String) {
        shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).requestedPermissions =
            arrayOf(*permissions)
    }

    @Test
    @Config(sdk = [34])
    fun `the SDK manifest declares no location permission`() {
        // Product decision: the host app declares them if it wants location
        // steps. An app that does not is unaffected: no capability, no step.
        assertEquals(false to false, LocationFixer.declared(app))
        assertTrue(!LocationFixer.supported(app))
        assertTrue(LocationFixer.requestable(app).isEmpty())
        assertEquals(listOf("device_signals_v1"), LocationCapture.runnerCapabilities(LocationFixer.supported(app)))
    }

    @Test
    @Config(sdk = [34])
    fun `an app that declares both is asked for both and gets the capability`() {
        declare(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        assertTrue(LocationFixer.supported(app))
        assertEquals(
            listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            LocationFixer.requestable(app).toList(),
        )
        assertEquals(
            listOf("device_signals_v1", "location_v1"),
            LocationCapture.runnerCapabilities(LocationFixer.supported(app)),
        )
    }

    @Test
    @Config(sdk = [34])
    fun `an app that declares only coarse is asked only for coarse`() {
        declare(Manifest.permission.ACCESS_COARSE_LOCATION)
        assertTrue(LocationFixer.supported(app))
        assertEquals(listOf(Manifest.permission.ACCESS_COARSE_LOCATION), LocationFixer.requestable(app).toList())
    }

    @Test
    @Config(sdk = [34])
    fun `an app that declares only fine on Android 12 or later is not offered the step`() {
        declare(Manifest.permission.ACCESS_FINE_LOCATION)
        assertTrue(!LocationFixer.supported(app))
        // Unless it already holds the grant and needs no prompt.
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        assertTrue(LocationFixer.supported(app))
    }

    // ── Surviving a recreated runner ─────────────────────────────────────────

    @Test
    @Config(sdk = [34])
    fun `a form snapshot round-trips through the instance state`() {
        val snapshot = LocationFormSnapshot(
            FormSnapshot(
                key = FormSurface.key("location", "step_2"),
                values = mapOf("street_name" to "Adeola Odeku Street", "locality" to "Victoria Island"),
                booleans = mapOf("is_owner" to true),
            ),
            LocationSnapshot(
                fix = LocationFix(6.4281, 3.4219, 24f, mocked = false),
                fixHeldAtMs = 123_456L,
                frontageDocumentId = "doc_1",
                preciseUpgradeOffered = true,
            ),
        )
        val parcel = android.os.Parcel.obtain()
        snapshot.toBundle().writeToParcel(parcel, 0)
        parcel.setDataPosition(0)
        val restored = LocationFormSnapshot.fromBundle(android.os.Bundle.CREATOR.createFromParcel(parcel))
        parcel.recycle()

        assertEquals(snapshot, restored)
    }

    @Test
    @Config(sdk = [34])
    fun `a snapshot with no fix and a plain form snapshot round-trip`() {
        val noFix = LocationFormSnapshot(FormSnapshot("location:s", emptyMap(), emptyMap()), LocationSnapshot(null, 0L, null, false))
        assertEquals(noFix, LocationFormSnapshot.fromBundle(noFix.toBundle()))
        val noAccuracy = noFix.copy(location = LocationSnapshot(LocationFix(6.4, 3.4, null, mocked = true), 5L, null, false))
        assertEquals(noAccuracy, LocationFormSnapshot.fromBundle(noAccuracy.toBundle()))
        val form = FormSnapshot("form:s", mapOf("email" to "a@b.c"), emptyMap())
        assertEquals(form, FormSnapshot.fromBundle(form.toBundle()))
        assertNull(FormSnapshot.fromBundle(null))
        assertNull(FormSnapshot.fromBundle(android.os.Bundle()))
        assertNull(LocationFormSnapshot.fromBundle(null))
        assertNull(LocationFormSnapshot.fromBundle(android.os.Bundle()))
    }

    @Test
    @Config(sdk = [34])
    fun `cancel stops listening and reports nothing`() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        enable(LocationManager.GPS_PROVIDER)
        val results = mutableListOf<Pair<LocationFix?, LocationCaptureState>>()
        val fixer = LocationFixer(app)
        fixer.start(20_000, null) { fix, state -> results += fix to state }

        fixer.cancel()
        idle()

        assertTrue(results.isEmpty())
        assertTrue(!listeningToGps)
    }
}
