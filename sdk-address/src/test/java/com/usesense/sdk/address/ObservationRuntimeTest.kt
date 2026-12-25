package com.usesense.sdk.address

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import com.usesense.sdk.flows.HaaBurst
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.zip.GZIPInputStream

private class ReverseBox : SecretBox {
    override fun seal(plain: ByteArray) = plain.reversedArray()
    override fun open(sealed: ByteArray) = sealed.reversedArray()
}

/** Records every registration, so a stop can be shown to leave none. */
internal class FakePlatform : ObservationPlatform {
    val geofences = LinkedHashMap<String, ObservationGeofence>()
    var updatesInterval: Int? = null
    var activityRegistered = false
    var fixes: List<ObsFix> = emptyList()
    var wifi: List<ObsWifi>? = listOf(ObsWifi("00:11:22:33:44:55", -50), ObsWifi("02:11:22:33:44:55", -40))
    var cells: List<ObsCell>? = listOf(ObsCell("lte", "621", "30", 12345, 67890123, -90, true))
    var pressure: Float? = 1009.74f
    var scans = 0
    var fixCalls = 0
    var highAccuracy: Boolean? = null
    var permissions: (() -> JSONObject)? = null

    var geofenceSucceeds = true
    var geofenceCalls = 0
    var locationOn = true

    override fun registerGeofence(windowId: String, g: ObservationGeofence, expiresAtMs: Long, onResult: (Boolean) -> Unit) {
        geofenceCalls++
        note("registerGeofence")
        if (geofenceSucceeds) geofences[windowId] = g
        onResult(geofenceSucceeds)
    }

    override fun locationEnabled() = locationOn

    /** Calls made on the main thread (they must not be: Keystore, SQLite and Play services work, minor 8). */
    val onMain = java.util.concurrent.CopyOnWriteArrayList<String>()
    private fun note(call: String) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) onMain += call
    }

    override fun removeGeofences(windowId: String) {
        note("removeGeofences")
        geofences.remove(windowId)
    }

    override fun requestLocationUpdates(intervalSeconds: Int): Boolean {
        updatesInterval = intervalSeconds
        return true
    }

    override fun removeLocationUpdates() {
        updatesInterval = null
    }

    override fun registerActivityTransitions(): Boolean {
        activityRegistered = true
        return true
    }

    override fun removeActivityTransitions() {
        activityRegistered = false
    }

    override suspend fun fixes(maxFixes: Int, maxMs: Long, highAccuracy: Boolean): List<ObsFix> {
        fixCalls++
        this.highAccuracy = highAccuracy
        return fixes.take(maxFixes)
    }

    override fun wifiScanResults() = wifi
    override fun connectedBssid() = "00:11:22:33:44:55"
    override fun requestWifiScan(): Boolean {
        scans++
        return true
    }

    override fun cells() = cells
    override suspend fun pressureHpa(timeoutMs: Long) = pressure

    override fun facts(asked: Set<String>, permanentlyDenied: Set<String>) = DeviceFacts(
        permissions = permissions?.invoke() ?: JSONObject().put("location", "granted").put("precision", "precise").put("background_location", "granted").put("activity", "granted").put("notifications", "granted"),
        power = JSONObject().put("battery_pct", 41).put("charging", false).put("power_save", false).put("ignoring_optimizations", false),
        locationServicesOn = true,
        doze = false,
        sim = JSONObject().put("operator", "62130").put("carrier_id", 1894).put("country", "ng").put("state", "ready").put("slots", 2),
        bootAtMs = 1_764_400_000_000L,
    )

    fun nothingRegistered(windowId: String) = windowId !in geofences && updatesInterval == null && !activityRegistered
}

internal class FakeScheduler : ObservationScheduler {
    val periodic = LinkedHashSet<String>()
    val bursts = ArrayList<Pair<String, String>>()
    val uploads = ArrayList<Pair<String, Long>>()
    val heartbeats = ArrayList<Pair<String, String>>()
    val cancelled = ArrayList<String>()

    override fun schedulePeriodic(windowId: String) {
        periodic += windowId
    }

    override fun enqueueBurst(windowId: String, trigger: String) {
        bursts += windowId to trigger
    }

    override fun enqueueUpload(windowId: String, delayMs: Long) {
        uploads += windowId to delayMs
    }

    override fun enqueueHeartbeat(windowId: String, reason: String) {
        heartbeats += windowId to reason
    }

    override fun cancelAll(windowId: String) {
        cancelled += windowId
        periodic -= windowId
        bursts.removeAll { it.first == windowId }
        uploads.removeAll { it.first == windowId }
        heartbeats.removeAll { it.first == windowId }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ObservationRuntimeTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer
    private lateinit var platform: FakePlatform
    private lateinit var scheduler: FakeScheduler
    private var now = java.time.ZonedDateTime.of(2026, 12, 2, 23, 0, 0, 0, java.time.ZoneId.of("Africa/Lagos")).toInstant().toEpochMilli()
    private var nowNanos = 9_000_000_000_000L
    private val keyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val W = "c0000000-0000-4000-8000-000000000001"

    @Before
    fun setUp() {
        AddressStore.boxOverride = ReverseBox()
        ObservationQueue.queueBoxOverride = ReverseBox()
        ObservationQueue.resetShared()
        app.deleteDatabase(ObservationQueue.DB_NAME)
        app.getSharedPreferences(AddressStore.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        ObservationStore(app).clearAll()
        server = MockWebServer().apply { start() }
        platform = FakePlatform()
        // Seen 30 s before the burst (ScanResult.timestamp, elapsedRealtime micros).
        platform.wifi = listOf(ObsWifi("00:11:22:33:44:55", -50, nowNanos / 1000 - 30_000_000L), ObsWifi("02:11:22:33:44:55", -40, nowNanos / 1000 - 30_000_000L))
        scheduler = FakeScheduler()
        AddressObservation.platformFactory = { platform }
        AddressObservation.schedulerFactory = { scheduler }
        AddressObservation.apiFactory = { ObservationApi(it) }
        AddressObservation.clock = { now }
        AddressObservation.elapsedNanos = { nowNanos }
        AddressObservation.signer = { _, _, text ->
            val sig = Signature.getInstance("SHA256withECDSA").apply { initSign(keyPair.private); update(text.toByteArray()) }.sign()
            AddressDeviceKey.Signed("kid-1", java.util.Base64.getEncoder().encodeToString(sig))
        }
        AddressObservation.deviceKeyId = { _, _ -> "kid-1" }
        AddressObservation.integrityToken = { _, _ -> "pi-token" }
        OffMain.enabled = false
        AddressStore(app).saveToken(AddressToken("obs_secret", W, null, 0L, server.url("/").toString().trimEnd('/'), AddressToken.OBSERVATION))
    }

    @After
    fun tearDown() {
        server.shutdown()
        AddressStore.boxOverride = null
        ObservationQueue.resetShared()
        ObservationQueue.queueBoxOverride = null
        AddressObservation.platformFactory = { AndroidObservationPlatform(it) }
        AddressObservation.schedulerFactory = { WorkObservationScheduler(it) }
        AddressObservation.clock = { System.currentTimeMillis() }
        OffMain.enabled = true
    }

    private fun window(collecting: Boolean = true, activity: Boolean = true, from: Long = now - 3_600_000L, until: Long = now + 3 * 86_400_000L) = ObservationWindow(
        W, server.url("/").toString().trimEnd('/'), "passive", "observing", from, until, until,
        DailyPeriod(21 * 60, 6 * 60, "Africa/Lagos"), ObservationGeofence(6.6, 3.3, 150f, 500f),
        Cadence(), "sense-pepper-v1", 1, radioWifi = true, radioCell = true, activityConsent = activity, upload = UploadLimits(), walkthrough = null, collecting = collecting,
    )

    private fun fix(ageMs: Long, mock: Boolean = false) = ObsFix(6.600001, 3.300001, 9f, now - ageMs, nowNanos - ageMs * 1_000_000L, mock, "fused")

    private fun envelope(extra: JSONObject.() -> Unit = {}) = MockResponse().setResponseCode(200).setBody(
        JSONObject().put("ack", JSONObject.NULL).put("command", "continue").put("health", "working").put("route", "passive").apply(extra).toString(),
    )

    private fun body(r: RecordedRequest): JSONObject {
        val bytes = r.body.readByteArray()
        val plain = if (r.getHeader("Content-Encoding") == "gzip") GZIPInputStream(bytes.inputStream()).readBytes() else bytes
        return JSONObject(String(plain))
    }

    private fun rawBody(r: RecordedRequest): ByteArray = GZIPInputStream(r.body.clone().readByteArray().inputStream()).readBytes()

    // ── Registration and the gates ───────────────────────────────────────────

    @Test
    fun `begin registers the geofence, updates in the period, activity, the floor and the setup test`() {
        AddressObservation.begin(app, window(), setupTest = true)
        assertNotNull(platform.geofences[W])
        assertEquals("still or unknown: the still cadence", 900, platform.updatesInterval)
        assertTrue(platform.activityRegistered)
        assertTrue(W in scheduler.periodic)
        assertEquals(listOf(W to "setup_test"), scheduler.bursts)
    }

    @Test
    fun `the server's nightly wake takes a periodic burst inside the period, and only a heartbeat outside it`() {
        AddressObservation.begin(app, window(), setupTest = false)
        scheduler.bursts.clear()
        val wake = mapOf("usesense_kind" to "observation_wake", "usesense_window_id" to W)
        assertTrue(AddressCheck.isAddressPush(wake))
        assertTrue("shows nothing, but is Sense's", AddressCheck.showPush(app, wake, null, null))
        assertEquals(listOf(W to "periodic"), scheduler.bursts)
        assertEquals(W to "periodic", scheduler.heartbeats.last())
        scheduler.bursts.clear()
        now = java.time.ZonedDateTime.of(2026, 12, 2, 13, 0, 0, 0, java.time.ZoneId.of("Africa/Lagos")).toInstant().toEpochMilli()
        AddressCheck.showPush(app, wake, null, null)
        assertTrue("midday: no burst", scheduler.bursts.isEmpty())
        // Another check's wake does nothing here.
        AddressCheck.showPush(app, wake + ("usesense_window_id" to "other"), null, null)
        assertTrue(scheduler.bursts.isEmpty())
    }

    @Test
    fun `no activity transitions without the activity consent`() {
        AddressObservation.begin(app, window(activity = false), setupTest = false)
        assertFalse(platform.activityRegistered)
        assertEquals("setup's own readings, setup test or not", listOf(W to "foreground"), scheduler.bursts)
    }

    @Test
    fun `outside the daily period only the geofence is held, and no periodic burst is taken`() = runBlocking {
        now = java.time.ZonedDateTime.of(2026, 12, 2, 13, 0, 0, 0, java.time.ZoneId.of("Africa/Lagos")).toInstant().toEpochMilli()
        AddressObservation.begin(app, window(), setupTest = false)
        scheduler.bursts.clear() // setup's own readings
        assertNotNull(platform.geofences[W])
        assertNull(platform.updatesInterval)
        assertFalse(platform.activityRegistered)
        AddressObservation.onPeriodic(app, W)
        assertEquals(0, platform.fixCalls)
        // An arrival is taken at any hour (SDK-19).
        AddressObservation.onGeofence(app, W, enter = true, inner = true)
        assertEquals(listOf(W to "geofence_enter"), scheduler.bursts)
        AddressObservation.onGeofence(app, W, enter = false, inner = true)
        assertEquals("a departure outside the period is not", 1, scheduler.bursts.size)
    }

    @Test
    fun `before collect_from nothing is registered, and past collect_until the floor stops everything`() = runBlocking {
        AddressObservation.begin(app, window(from = now + 3_600_000L), setupTest = true)
        assertTrue(platform.nothingRegistered(W))
        AddressObservation.takeBurst(app, W, "periodic")
        assertEquals(0, platform.fixCalls)
        AddressObservation.takeBurst(app, W, "setup_test")
        assertEquals("the setup test is taken whatever collect_from says", 1, platform.fixCalls)
        val w = window(until = now + 60_000L)
        AddressObservation.begin(app, w, setupTest = false)
        assertNotNull(platform.geofences[W])
        now += 120_000L
        AddressObservation.onPeriodic(app, W)
        assertTrue("bug 6: in the grace past collect_until", ObservationStore(app).window(W)!!.collecting)
        now += ObservationGate.GRACE_MS
        AddressObservation.onPeriodic(app, W)
        assertTrue(platform.nothingRegistered(W))
        assertFalse(ObservationStore(app).window(W)!!.collecting)
        assertTrue(W !in scheduler.periodic)
    }

    @Test
    fun `bug 6 - readings in the grace are held, released by an extension, and otherwise deleted unsent`() = runBlocking {
        AddressObservation.begin(app, window(until = now + 60_000L), setupTest = false)
        now += 120_000L
        platform.fixes = listOf(fix(1_000))
        AddressObservation.takeBurst(app, W, "periodic")
        assertTrue(ObservationQueue.shared(app).depth(W) > 0)
        AddressObservation.upload(app, W)
        assertEquals("held: nothing sent", 0, server.requestCount)
        // No extension came: at the grace's end the held readings go, unsent.
        now += ObservationGate.GRACE_MS
        AddressObservation.onPeriodic(app, W)
        assertFalse(ObservationStore(app).window(W)!!.collecting)
        assertEquals(0, ObservationQueue.shared(app).depth(W))
        AddressObservation.upload(app, W)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `bug 6 - an extension releases the held readings`() = runBlocking {
        AddressObservation.begin(app, window(until = now + 60_000L), setupTest = false)
        now += 120_000L
        platform.fixes = listOf(fix(1_000))
        AddressObservation.takeBurst(app, W, "periodic")
        ObservationStore(app).update(W) { it.copy(collectUntilMs = now + 3 * 86_400_000L) }
        server.enqueue(envelope())
        AddressObservation.upload(app, W)
        assertEquals("/v1/address/ingest/batches", server.takeRequest().path)
    }

    @Test
    fun `bug 10 - a newer check of the same kind replaces the older one, and the server hears it once`() = runBlocking {
        val old = "c0000000-0000-4000-8000-000000000009"
        AddressStore(app).saveToken(AddressToken("obs_old", old, null, 0L, server.url("/").toString().trimEnd('/'), AddressToken.OBSERVATION))
        AddressObservation.begin(app, window().copy(windowId = old), setupTest = false)
        AddressObservation.begin(app, window(), setupTest = false)
        val o = ObservationStore(app).window(old)!!
        assertFalse(o.collecting)
        assertEquals("replaced", o.stopReason)
        assertEquals(W, o.replacedBy)
        assertTrue(ObservationStore(app).window(W)!!.collecting)
        assertTrue(scheduler.heartbeats.contains(old to "replaced"))
        server.enqueue(envelope { put("command", "stop") })
        assertTrue(AddressObservation.heartbeat(app, old, "replaced"))
        val r = server.takeRequest()
        assertEquals("Bearer obs_old", r.getHeader("Authorization"))
        val b = body(r)
        assertEquals(old, b.getString("window_id"))
        assertEquals(W, b.getString("replaced_by"))
        assertNull("heard: not sent again", ObservationStore(app).window(old)!!.replacedBy)
    }

    @Test
    fun `bug 10 - a newer check of another place leaves the older one running`() {
        val old = "c0000000-0000-4000-8000-000000000009"
        AddressObservation.begin(app, window().copy(windowId = old, geofence = ObservationGeofence(6.7, 3.3, 150f, 500f)), setupTest = false)
        AddressObservation.begin(app, window(), setupTest = false)
        val o = ObservationStore(app).window(old)!!
        assertTrue(o.collecting)
        assertNull(o.replacedBy)
    }

    @Test
    fun `HS-5a - while the SDK runs, the shutdown is listened for at run time (Android 9 and later)`() {
        // Robolectric lists the manifest's receiver too; the run-time one comes on top, once.
        fun listening() = org.robolectric.Shadows.shadowOf(app).registeredReceivers.count { it.intentFilter.hasAction(Intent.ACTION_SHUTDOWN) }
        val before = listening()
        AddressObservation.begin(app, window(), setupTest = false)
        AddressObservation.restoreAll(app, reason = "launch")
        assertEquals(before + 1, listening())
    }

    @Test
    fun `HS-5a - the heartbeat carries the clean shutdown before this boot, and only that`() {
        AddressObservation.begin(app, window(), setupTest = false)
        val boot = 1_764_400_000_000L
        ObservationStore(app).putLongNow(ObservationStore.LAST_SHUTDOWN, boot - 3_600_000L)
        assertEquals(HaaBurst.isoTime(boot - 3_600_000L), AddressObservation.heartbeatJson(app, W).getString("shutdown_at"))
        ObservationStore(app).putLongNow(ObservationStore.LAST_SHUTDOWN, boot + 60_000L)
        assertFalse(AddressObservation.heartbeatJson(app, W).has("shutdown_at"))
    }

    @Test
    fun `moving switches updates to the moving cadence and bursts with high accuracy`() = runBlocking {
        AddressObservation.begin(app, window(), setupTest = false)
        scheduler.bursts.clear() // setup's own readings
        AddressObservation.onActivity(app, "walking", entered = true)
        assertEquals(300, platform.updatesInterval)
        assertEquals(listOf(W to "activity_change"), scheduler.bursts)
        platform.fixes = listOf(fix(1_000))
        AddressObservation.takeBurst(app, W, "activity_change")
        assertEquals(true, platform.highAccuracy)
        AddressObservation.onActivity(app, "still", entered = true)
        assertEquals(900, platform.updatesInterval)
        assertTrue(ObservationStore(app).long(ObservationStore.STILL_SINCE) > 0)
    }

    // ── Stop (section 9, SDK-30) ─────────────────────────────────────────────

    @Test
    fun `no registration survives a stop, and its notifications go, but the token and queue stay`() = runBlocking {
        AddressObservation.begin(app, window(), setupTest = true)
        AddressNotifications.schedule(app, AddressStore(app), listOf(LocalPrompt("n1", "NT-X", "Title", "Body", now + 3_600_000L, 0L, null, W)), now)
        platform.fixes = listOf(fix(1_000))
        AddressObservation.takeBurst(app, W, "periodic")
        AddressObservation.stop(app, W, "customer", uploadAfter = true)
        assertTrue(platform.nothingRegistered(W))
        assertTrue(scheduler.periodic.isEmpty())
        assertTrue(scheduler.bursts.isEmpty())
        assertEquals("only the final upload is left", listOf(W to 0L), scheduler.uploads)
        assertTrue(AddressStore(app).scheduled().none { it.windowId == W })
        val alarms = org.robolectric.Shadows.shadowOf(app.getSystemService(android.app.AlarmManager::class.java)).scheduledAlarms
        assertTrue("the reminder's alarm is cancelled", alarms.isEmpty())
        assertNotNull(AddressStore(app).tokenFor(W))
        assertEquals(1, ObservationQueue.shared(app).depth(W))
        // A wake-up after the stop does nothing.
        AddressObservation.onGeofence(app, W, enter = true, inner = true)
        AddressObservation.onLocations(app, listOf(fix(0)))
        AddressObservation.onPeriodic(app, W)
        assertTrue(platform.nothingRegistered(W))
        assertTrue(scheduler.bursts.isEmpty())
    }

    @Test
    fun `no WorkManager job of the window survives a stop`() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        AddressObservation.schedulerFactory = { WorkObservationScheduler(it) }
        AddressObservation.begin(app, window(), setupTest = false)
        val real = WorkObservationScheduler(app)
        real.enqueueUpload(W, 3_600_000L)
        real.enqueueHeartbeat(W, "periodic")
        val wm = WorkManager.getInstance(app)
        assertTrue(wm.getWorkInfosByTag(WorkObservationScheduler.tag(W)).get().any { it.state == WorkInfo.State.ENQUEUED })
        AddressObservation.stop(app, W, "customer", uploadAfter = false)
        val left = wm.getWorkInfosByTag(WorkObservationScheduler.tag(W)).get().filter { !it.state.isFinished }
        assertTrue("left: $left", left.isEmpty())
        assertTrue(platform.nothingRegistered(W))
    }

    @Test
    fun `BOOT_COMPLETED registers everything again and schedules the floor`() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        AddressObservation.begin(app, window(), setupTest = false)
        // A reboot drops every registration.
        platform.geofences.clear()
        platform.updatesInterval = null
        platform.activityRegistered = false
        scheduler.periodic.clear()
        ObservationBootReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertNotNull(platform.geofences[W])
        assertEquals(900, platform.updatesInterval)
        assertTrue(platform.activityRegistered)
        assertTrue(W in scheduler.periodic)
        assertEquals("a launch heartbeat", listOf(W to "boot"), scheduler.heartbeats)
        // A stopped window is not brought back.
        AddressObservation.stop(app, W, "customer", uploadAfter = false)
        ObservationBootReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertTrue(platform.nothingRegistered(W))
    }

    @Test
    fun `the boot receiver does nothing in an app that does not observe`() {
        var touched = 0
        AddressObservation.platformFactory = { touched++; platform }
        AddressObservation.schedulerFactory = { touched++; scheduler }
        app.deleteDatabase(ObservationQueue.DB_NAME)
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, ObservationBootReceiver.ACTION_QUICKBOOT)) {
            ObservationBootReceiver().onReceive(app, Intent(action))
        }
        assertEquals("no platform or scheduler call without a kept window", 0, touched)
        assertFalse("the queue file is not even opened", app.getDatabasePath(ObservationQueue.DB_NAME).exists())
        assertTrue(scheduler.heartbeats.isEmpty())
    }

    @Test
    fun `a geofence Play services refuses is not stamped, and the next periodic job registers it again`() = runBlocking {
        platform.geofenceSucceeds = false
        AddressObservation.begin(app, window(), setupTest = false)
        assertEquals("not stamped on failure", 0L, ObservationStore(app).long(ObservationStore.GEOFENCE_AT, W))
        assertEquals(1, platform.geofenceCalls)
        now += 15 * 60_000L
        AddressObservation.onPeriodic(app, W)
        assertEquals("the floor tries again", 2, platform.geofenceCalls)
        platform.geofenceSucceeds = true
        now += 15 * 60_000L
        AddressObservation.onPeriodic(app, W)
        assertEquals(3, platform.geofenceCalls)
        assertEquals("stamped only once it succeeded", now, ObservationStore(app).long(ObservationStore.GEOFENCE_AT, W))
        now += 15 * 60_000L
        AddressObservation.onPeriodic(app, W)
        assertEquals("a fresh stamp is not registered again", 3, platform.geofenceCalls)
        // A forced registration that fails clears the stamp, so the floor does not wait 6 hours to retry.
        platform.geofenceSucceeds = false
        AddressObservation.applyEnvelope(app, W, ObservationEnvelope.decode(JSONObject().put("command", "retune").put("retune", JSONObject().put("geofence", JSONObject().put("centre", JSONObject().put("lat", 6.7).put("lng", 3.4)).put("radius_m", 150).put("outer_radius_m", 500)))))
        assertEquals(0L, ObservationStore(app).long(ObservationStore.GEOFENCE_AT, W))
    }

    @Test
    fun `location coming back on registers the geofence again at once`() {
        AddressObservation.begin(app, window(), setupTest = false)
        assertEquals(1, platform.geofenceCalls)
        platform.locationOn = false
        ObservationBootReceiver().onReceive(app, Intent(android.location.LocationManager.PROVIDERS_CHANGED_ACTION))
        assertEquals("location off: nothing to register", 1, platform.geofenceCalls)
        platform.locationOn = true
        ObservationBootReceiver().onReceive(app, Intent(android.location.LocationManager.PROVIDERS_CHANGED_ACTION))
        assertEquals("location back: registered again although the stamp is fresh", 2, platform.geofenceCalls)
        assertNotNull(platform.geofences[W])
    }

    @Test
    fun `a Play services wake-up is handled off the main thread`() {
        AddressObservation.begin(app, window(), setupTest = false)
        val ran = java.util.concurrent.CountDownLatch(1)
        var onMainThread: Boolean? = null
        AddressObservation.schedulerFactory = {
            onMainThread = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
            ran.countDown()
            scheduler
        }
        OffMain.enabled = true
        // An empty fused delivery: the receiver still checks whether a burst is due (it is: none was taken).
        app.sendBroadcast(Intent(app, ObservationReceiver::class.java).setAction(ObservationReceiver.ACTION_LOCATION))
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue("the wake-up ran", ran.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(false, onMainThread)
    }

    @Test
    fun `AddressCheck stop does its Keystore, SQLite and Play services work off the main thread`() {
        AddressObservation.begin(app, window(), setupTest = false)
        platform.onMain.clear()
        server.enqueue(MockResponse().setResponseCode(204))
        AddressCheck.stop(app)
        val until = System.currentTimeMillis() + 5_000
        while (W in platform.geofences && System.currentTimeMillis() < until) Thread.sleep(10)
        assertTrue("stopped", platform.nothingRegistered(W))
        assertTrue("on main: ${platform.onMain}", platform.onMain.isEmpty())
        assertEquals("/v1/address/windows/$W/stop", server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)?.path)
    }

    // ── Bursts and the queue ─────────────────────────────────────────────────

    @Test
    fun `a burst carries fresh readings, hashed radio, pressure and activity, stale ones go`() = runBlocking {
        AddressObservation.begin(app, window(), setupTest = false)
        AddressObservation.onActivity(app, "still", entered = true)
        platform.fixes = listOf(fix(90_000), fix(2_000), fix(1_000, mock = true))
        AddressObservation.takeBurst(app, W, "setup_test")
        assertEquals("a Wi-Fi scan asked for once", 1, platform.scans)
        server.enqueue(envelope { put("ack", "x") })
        AddressObservation.upload(app, W)
        val req = server.takeRequest()
        val b = body(req).getJSONArray("bursts").getJSONObject(0)
        assertEquals("setup_test", b.getString("trigger"))
        val readings = b.getJSONArray("readings")
        assertEquals(2, readings.length())
        assertTrue(readings.getJSONObject(0).has("lat"))
        assertFalse("mock: no position", readings.getJSONObject(1).has("lat"))
        assertEquals(1, b.getJSONArray("wifi").length())
        assertEquals(RadioHash.h("sense-pepper-v1", "wifi|00:11:22:33:44:55"), b.getJSONArray("wifi").getJSONObject(0).getString("h"))
        assertEquals(RadioHash.h("sense-pepper-v1", "cell|lte|621|30|12345|67890123"), b.getJSONArray("cell").getJSONObject(0).getString("h"))
        assertEquals(1009.7, b.getDouble("pressure_hpa"), 0.0)
        assertEquals("still", b.getJSONObject("activity").getString("type"))
        // A second burst inside wifi_scan_min_seconds does not ask for another scan.
        AddressObservation.takeBurst(app, W, "periodic")
        assertEquals(1, platform.scans)
    }

    @Test
    fun `a burst attaches no stale Wi-Fi scan results`() = runBlocking {
        AddressObservation.begin(app, window(), setupTest = false)
        platform.fixes = listOf(fix(1_000))
        platform.wifi = listOf(
            ObsWifi("00:11:22:33:44:66", -60, nowNanos / 1000 - 30_000_000L),
            // Two hours old: the last scan the phone happened to run, long before this burst.
            ObsWifi("00:11:22:33:44:77", -30, nowNanos / 1000 - 7_200_000_000L),
        )
        AddressObservation.takeBurst(app, W, "periodic")
        val batch = ObservationQueue.shared(app).makeBatch(W, UploadLimits(), now) { id, seq, b, d, ds -> AddressObservation.batchBody(app, id, W, seq, 1, b, d, ds) }!!
        val wifi = JSONObject(String(batch.body)).getJSONArray("bursts").getJSONObject(0).getJSONArray("wifi")
        assertEquals(1, wifi.length())
        assertEquals(RadioHash.h("sense-pepper-v1", "wifi|00:11:22:33:44:66"), wifi.getJSONObject(0).getString("h"))
    }

    @Test
    fun `last_fix_at comes only from fresh fixes that are not mocked`() = runBlocking {
        AddressObservation.begin(app, window(), setupTest = false)
        // A system-batched delivery of a fix five minutes old says nothing about now.
        AddressObservation.onLocations(app, listOf(fix(300_000)))
        assertEquals(0L, ObservationStore(app).long(ObservationStore.LAST_FIX))
        AddressObservation.onLocations(app, listOf(fix(0, mock = true)))
        assertEquals(0L, ObservationStore(app).long(ObservationStore.LAST_FIX))
        // A burst with a real fix and a newer mocked one: the real one's time.
        platform.fixes = listOf(fix(10_000), fix(0, mock = true))
        AddressObservation.takeBurst(app, W, "periodic")
        assertEquals(now - 10_000, ObservationStore(app).long(ObservationStore.LAST_FIX))
    }

    @Test
    fun `without the activity consent no activity block is sent`() = runBlocking {
        AddressObservation.begin(app, window(activity = false), setupTest = false)
        AddressObservation.onActivity(app, "still", entered = true)
        platform.fixes = listOf(fix(1_000))
        AddressObservation.takeBurst(app, W, "periodic")
        server.enqueue(envelope())
        AddressObservation.upload(app, W)
        val b = body(server.takeRequest())
        assertFalse(b.getJSONArray("bursts").getJSONObject(0).has("activity"))
        assertFalse(b.getJSONObject("heartbeat").has("still_since"))
    }

    @Test
    fun `the queue caps at 5000 readings and 7 days, oldest first, and counts the drops`() {
        val q = ObservationQueue.shared(app)
        val burst = { id: Int -> JSONObject().put("burst_id", "b$id").put("readings", org.json.JSONArray().apply { repeat(5) { put(JSONObject().put("mock", true)) } }) }
        q.addBurst(W, burst(0), now - 8 * 86_400_000L)
        q.enforceCaps(now)
        assertEquals(0, q.depth(W))
        assertEquals(5 to (now), q.dropped(W))
        for (i in 1..1001) q.addBurst(W, burst(i), now + i)
        assertEquals(1000, q.depth(W))
        assertEquals(5_000, q.readings(W))
        assertEquals(10, q.dropped(W).first)
        val batch = q.makeBatch(W, UploadLimits(), now + 2_000) { id, seq, bursts, dropped, since ->
            JSONObject().put("batch_id", id).put("seq", seq).put("bursts", bursts).put("dropped", JSONObject().put("readings", dropped))
        }!!
        val json = JSONObject(String(batch.body))
        assertEquals("200 readings per batch", 40, json.getJSONArray("bursts").length())
        assertEquals("b2", json.getJSONArray("bursts").getJSONObject(0).getString("burst_id"))
        assertEquals(10, json.getJSONObject("dropped").getInt("readings"))
        assertEquals("the drops moved into the batch", 0, q.dropped(W).first)
        assertEquals(1L, batch.seq)
    }

    @Test
    fun `values in the queue file are sealed, never in the clear`() {
        ObservationQueue.resetShared()
        val q = ObservationQueue.shared(app)
        q.addBurst(W, JSONObject().put("burst_id", "secret-burst").put("readings", org.json.JSONArray()), now)
        q.close()
        val dir = app.getDatabasePath(ObservationQueue.DB_NAME).parentFile!!
        val files = dir.listFiles().orEmpty().filter { it.name.startsWith(ObservationQueue.DB_NAME) }
        assertTrue(files.isNotEmpty())
        for (f in files) assertFalse(f.name, String(f.readBytes(), Charsets.ISO_8859_1).contains("secret-burst"))
        ObservationQueue.resetShared()
    }

    // ── Batches (section 4) and attestation (section 6) ──────────────────────

    @Test
    fun `a batch is gzipped JSON in the contract's shape, signed over B with the device key`() = runBlocking {
        AddressObservation.begin(app, window(), setupTest = false)
        platform.fixes = listOf(fix(1_000))
        AddressObservation.takeBurst(app, W, "geofence_enter")
        server.enqueue(envelope())
        AddressObservation.upload(app, W)
        val req = server.takeRequest()
        assertEquals("/v1/address/ingest/batches", req.path)
        assertEquals("Bearer obs_secret", req.getHeader("Authorization"))
        assertEquals("gzip", req.getHeader("Content-Encoding"))
        assertEquals(app.packageName, req.getHeader("X-UseSense-App-Id"))
        val raw = rawBody(req)
        val b = JSONObject(String(raw))
        assertEquals(W, b.getString("window_id"))
        assertEquals(1, b.getLong("seq"))
        assertTrue(java.util.UUID.fromString(b.getString("batch_id")).version() == 4)
        assertEquals("android", b.getJSONObject("sdk").getString("platform"))
        assertEquals("address-1", b.getJSONObject("sdk").getString("module"))
        assertEquals(1, b.getInt("pepper_version"))
        assertEquals(0, b.getJSONObject("dropped").getInt("readings"))
        val hb = b.getJSONObject("heartbeat")
        for (k in listOf("at", "boot_at", "permissions", "power", "location_services_on", "last_fix_at", "last_background_wake_at", "queue_depth", "doze", "sim")) assertTrue(k, hb.has(k))
        val sim = hb.getJSONObject("sim")
        assertEquals(setOf("operator", "carrier_id", "country", "state", "slots"), sim.keys().asSequence().toSet())
        // Section 6: the header verifies over B with the device key.
        val header = JSONObject(String(java.util.Base64.getDecoder().decode(req.getHeader("X-UseSense-Batch-Attestation"))))
        assertEquals("device_key", header.getString("kind"))
        assertEquals("kid-1", header.getString("key_id"))
        val bText = "usesense-batch-v1|${b.getString("batch_id")}|$W|1|${BatchAttestation.sha256Hex(raw)}"
        val ok = Signature.getInstance("SHA256withECDSA").apply { initVerify(keyPair.public); update(bText.toByteArray()) }.verify(java.util.Base64.getDecoder().decode(header.getString("signature")))
        assertTrue("signature over B", ok)
        assertEquals("acknowledged: the batch goes", 0, ObservationQueue.shared(app).depth(W))
    }

    @Test
    fun `a retry sends the same batch id and bytes, the next new batch takes the next seq`() = runBlocking {
        AddressObservation.begin(app, window(), setupTest = false)
        platform.fixes = listOf(fix(1_000))
        AddressObservation.takeBurst(app, W, "periodic")
        server.enqueue(MockResponse().setResponseCode(503))
        AddressObservation.upload(app, W)
        val first = rawBody(server.takeRequest())
        assertEquals("backoff starts at a minute", W to 60_000L, scheduler.uploads.last())
        now += 61_000L
        server.enqueue(envelope())
        AddressObservation.upload(app, W)
        val second = rawBody(server.takeRequest())
        assertTrue(first.contentEquals(second))
        now += 61_000L
        AddressObservation.takeBurst(app, W, "periodic")
        server.enqueue(envelope())
        AddressObservation.upload(app, W)
        assertEquals(2, JSONObject(String(rawBody(server.takeRequest()))).getLong("seq"))
    }

    @Test
    fun `an upload enqueued while one waits never cancels it (no REPLACE of a running upload)`() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val real = WorkObservationScheduler(app)
        val wm = WorkManager.getInstance(app)
        real.enqueueUpload(W, 3_600_000L)
        val first = wm.getWorkInfosForUniqueWork(WorkObservationScheduler.name(W, "upload")).get().single().id
        real.enqueueUpload(W, 0L)
        assertEquals("the waiting upload is not cancelled", WorkInfo.State.ENQUEUED, wm.getWorkInfoById(first).get()!!.state)
        val infos = wm.getWorkInfosForUniqueWork(WorkObservationScheduler.name(W, "upload")).get()
        assertEquals("one upload waits", 1, infos.count { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED })
    }

    @Test
    fun `a batch whose signing was cancelled is never posted, unsigned or otherwise`() = runBlocking {
        AddressObservation.begin(app, window(), setupTest = false)
        platform.fixes = listOf(fix(1_000))
        AddressObservation.takeBurst(app, W, "periodic")
        val signing = kotlinx.coroutines.CompletableDeferred<Unit>()
        AddressObservation.signer = { _, _, _ ->
            signing.complete(Unit)
            kotlinx.coroutines.awaitCancellation()
        }
        server.enqueue(envelope())
        val job = launch(kotlinx.coroutines.Dispatchers.IO) { AddressObservation.upload(app, W) }
        signing.await()
        job.cancel()
        job.join()
        assertEquals("nothing posted", 0, server.requestCount)
        assertEquals("the batch waits for the next upload", 1, ObservationQueue.shared(app).depth(W))
    }

    @Test
    fun `two uploads at once send the waiting batch once`() = runBlocking {
        AddressObservation.begin(app, window(), setupTest = false)
        platform.fixes = listOf(fix(1_000))
        AddressObservation.takeBurst(app, W, "periodic")
        server.enqueue(envelope().setBodyDelay(300, java.util.concurrent.TimeUnit.MILLISECONDS))
        server.enqueue(envelope())
        val a = launch(kotlinx.coroutines.Dispatchers.IO) { AddressObservation.upload(app, W) }
        val b = launch(kotlinx.coroutines.Dispatchers.IO) { AddressObservation.upload(app, W) }
        a.join()
        b.join()
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `without a registered device key the batch still goes, unsigned`() = runBlocking {
        AddressObservation.signer = { _, _, _ -> null }
        AddressObservation.begin(app, window(), setupTest = false)
        platform.fixes = listOf(fix(1_000))
        AddressObservation.takeBurst(app, W, "periodic")
        server.enqueue(envelope())
        AddressObservation.upload(app, W)
        assertNull(server.takeRequest().getHeader("X-UseSense-Batch-Attestation"))
    }

    // ── Errors (section 4) ───────────────────────────────────────────────────

    private suspend fun queuedAndUpload(response: MockResponse) {
        AddressObservation.begin(app, window(), setupTest = false)
        platform.fixes = listOf(fix(1_000))
        AddressObservation.takeBurst(app, W, "periodic")
        server.enqueue(response)
        AddressObservation.upload(app, W)
        server.takeRequest()
    }

    @Test
    fun `401 keeps the queue and holds uploads until a new token`() = runBlocking {
        queuedAndUpload(MockResponse().setResponseCode(401).setBody("""{"error":"x","code":"token_expired"}"""))
        assertEquals(1, ObservationQueue.shared(app).depth(W))
        now += 60_000L
        AddressObservation.upload(app, W)
        assertEquals("no request with the refused token", 1, server.requestCount)
        AddressStore(app).saveToken(AddressToken("obs_new", W, null, 0L, server.url("/").toString().trimEnd('/')))
        server.enqueue(envelope())
        AddressObservation.upload(app, W)
        assertEquals("Bearer obs_new", server.takeRequest().getHeader("Authorization"))
        assertEquals(0, ObservationQueue.shared(app).depth(W))
    }

    private fun unauthorized() = MockResponse().setResponseCode(401).setBody("""{"error":"x","code":"token_invalid"}""")

    @Test
    fun `a 401 is not final - the same token is tried after 15 min, 1 h, 6 h, then daily, with the queue kept`() = runBlocking {
        queuedAndUpload(unauthorized())
        val obs = ObservationStore(app)
        val haltedAt = now
        assertEquals(1, obs.int(ObservationStore.AUTH_REFUSALS, W))
        assertEquals(haltedAt, obs.long(ObservationStore.AUTH_HALTED_AT, W))
        assertEquals("the retry is scheduled through WorkManager", W to 15 * 60_000L, scheduler.uploads.last())
        for ((i, wait) in listOf(3_600_000L, 6 * 3_600_000L, 24 * 3_600_000L, 24 * 3_600_000L).withIndex()) {
            now += 60_000L
            AddressObservation.upload(app, W)
            assertEquals("nothing is sent before the retry is due", i + 1, server.requestCount)
            now = obs.long(ObservationStore.AUTH_RETRY_AT, W)
            server.enqueue(unauthorized())
            AddressObservation.upload(app, W)
            assertEquals("Bearer obs_secret", server.takeRequest().getHeader("Authorization"))
            assertEquals(i + 2, obs.int(ObservationStore.AUTH_REFUSALS, W))
            assertEquals(W to wait, scheduler.uploads.last())
        }
        assertEquals("halted_at stays the first refusal", haltedAt, obs.long(ObservationStore.AUTH_HALTED_AT, W))
        assertEquals("the readings stay queued throughout", 1, ObservationQueue.shared(app).depth(W))
    }

    @Test
    fun `a retry that succeeds clears the hold and token_refused, and uploads the queue`() = runBlocking {
        queuedAndUpload(unauthorized())
        assertEquals("token_refused", AddressCheck.status(app)!!.notWorkingReason)
        now = ObservationStore(app).long(ObservationStore.AUTH_RETRY_AT, W)
        server.enqueue(envelope())
        AddressObservation.upload(app, W)
        assertEquals("Bearer obs_secret", server.takeRequest().getHeader("Authorization"))
        assertEquals(0, ObservationQueue.shared(app).depth(W))
        assertNull(AddressCheck.status(app)!!.notWorkingReason)
        val obs = ObservationStore(app)
        assertEquals(0, obs.int(ObservationStore.AUTH_REFUSALS, W))
        assertEquals(0L, obs.long(ObservationStore.AUTH_HALTED_AT, W))
        assertNull(obs.string(ObservationStore.UPLOAD_BLOCKED, W))
    }

    @Test
    fun `every app start tries a refused token once at once`() = runBlocking {
        queuedAndUpload(unauthorized())
        now += 2 * 60_000L
        scheduler.uploads.clear()
        AddressObservation.restoreAll(app, "launch")
        assertEquals(0L, ObservationStore(app).long(ObservationStore.AUTH_RETRY_AT, W))
        assertTrue(W to 0L in scheduler.uploads)
        assertTrue(W to "launch" in scheduler.heartbeats)
        server.enqueue(envelope())
        AddressObservation.upload(app, W)
        assertEquals(2, server.requestCount)
        assertEquals(0, ObservationQueue.shared(app).depth(W))
        assertNull(AddressObservation.notWorkingReason(app, W))
    }

    @Test
    fun `a heartbeat 401 holds too, and the periodic heartbeat retries once due and clears it`() = runBlocking {
        AddressObservation.begin(app, window(), setupTest = false)
        server.enqueue(unauthorized())
        assertTrue(AddressObservation.heartbeat(app, W, "launch"))
        assertEquals("token_refused", AddressObservation.notWorkingReason(app, W))
        now += 2 * 60_000L
        assertTrue(AddressObservation.heartbeat(app, W, "periodic"))
        assertEquals("held: nothing sent", 1, server.requestCount)
        now = ObservationStore(app).long(ObservationStore.AUTH_RETRY_AT, W)
        server.enqueue(envelope())
        assertTrue(AddressObservation.heartbeat(app, W, "periodic"))
        assertEquals(2, server.requestCount)
        assertNull(AddressObservation.notWorkingReason(app, W))
    }

    @Test
    fun `no retry is scheduled past the token's expiry, and the queue stays for a new token`() = runBlocking {
        now = System.currentTimeMillis()
        nowNanos = 9_000_000_000_000L
        AddressStore(app).saveToken(AddressToken("obs_secret", W, null, now + 10 * 60_000L, server.url("/").toString().trimEnd('/'), AddressToken.OBSERVATION))
        queuedAndUpload(unauthorized())
        assertTrue("the 15 minute retry would be after expiry", scheduler.uploads.none { it.second == 15 * 60_000L })
        now += 20 * 60_000L
        AddressObservation.upload(app, W)
        assertEquals(1, server.requestCount)
        assertEquals(1, ObservationQueue.shared(app).depth(W))
    }

    @Test
    fun `the retry waits follow the schedule`() {
        assertEquals(15 * 60_000L, AddressObservation.authRetryMs(1))
        assertEquals(3_600_000L, AddressObservation.authRetryMs(2))
        assertEquals(6 * 3_600_000L, AddressObservation.authRetryMs(3))
        assertEquals(24 * 3_600_000L, AddressObservation.authRetryMs(4))
        assertEquals(24 * 3_600_000L, AddressObservation.authRetryMs(40))
    }

    @Test
    fun `410 stops the window and deletes its queue without uploading`() = runBlocking {
        queuedAndUpload(MockResponse().setResponseCode(410).setBody("""{"error":"x","code":"window_ended"}"""))
        assertEquals(0, ObservationQueue.shared(app).depth(W))
        assertTrue(platform.nothingRegistered(W))
        assertTrue("no final upload after a 410", scheduler.uploads.none { it.first == W })
        assertTrue(W in AddressStore(app).endedWindows())
    }

    @Test
    fun `400 drops the batch and reports its readings in the next dropped`() = runBlocking {
        queuedAndUpload(MockResponse().setResponseCode(400).setBody("""{"error":"x","code":"invalid_request","field":"bursts.0"}"""))
        assertEquals(0, ObservationQueue.shared(app).depth(W))
        now += 61_000L
        platform.fixes = listOf(fix(1_000))
        AddressObservation.takeBurst(app, W, "periodic")
        server.enqueue(envelope())
        AddressObservation.upload(app, W)
        val dropped = body(server.takeRequest()).getJSONObject("dropped")
        assertEquals(1, dropped.getInt("readings"))
        assertFalse(dropped.isNull("since"))
    }

    @Test
    fun `413 returns the bursts to the queue for smaller batches, 429 waits retry_after`() = runBlocking {
        queuedAndUpload(MockResponse().setResponseCode(413).setBody("""{"error":"x","code":"payload_too_large"}"""))
        assertEquals(1, ObservationQueue.shared(app).depth(W))
        assertNull(ObservationQueue.shared(app).pendingBatch(W))
        now += 61_000L
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":"x","code":"rate_limited","retry_after":42}"""))
        AddressObservation.upload(app, W)
        server.takeRequest()
        assertEquals(W to 42_000L, scheduler.uploads.last())
        assertEquals(1, ObservationQueue.shared(app).depth(W))
    }

    @Test
    fun `an upload leaves out readings from long before collect_from and counts them in dropped`() = runBlocking {
        AddressObservation.begin(app, window(), setupTest = false)
        val from = ObservationStore(app).window(W)!!.collectFromMs
        fun r(at: Long) = JSONObject().put("lat", 6.6).put("lng", 3.3).put("accuracy_m", 5.0).put("captured_at", com.usesense.sdk.flows.HaaBurst.isoTime(at)).put("mock", false)
        val early = JSONObject().put("burst_id", "b-early").put("trigger", "periodic").put("readings", org.json.JSONArray().put(r(from - 20 * 60_000L)))
        val mixed = JSONObject().put("burst_id", "b-mixed").put("trigger", "periodic").put("readings", org.json.JSONArray().put(r(from - 30 * 60_000L)).put(r(now - 1_000L)))
        ObservationQueue.shared(app).addBurst(W, early, now - 2_000L)
        ObservationQueue.shared(app).addBurst(W, mixed, now - 1_000L)
        server.enqueue(envelope())
        AddressObservation.upload(app, W)
        val b = body(server.takeRequest())
        val bursts = b.getJSONArray("bursts")
        assertEquals("the burst with nothing left is not sent", 1, bursts.length())
        assertEquals("b-mixed", bursts.getJSONObject(0).getString("burst_id"))
        assertEquals(1, bursts.getJSONObject(0).getJSONArray("readings").length())
        assertEquals(2, b.getJSONObject("dropped").getInt("readings"))
    }

    @Test
    fun `a 413 unbatch keeps each burst's queue id, order and created time`() {
        val q = ObservationQueue.shared(app)
        val t0 = now
        fun burst(i: Int) = JSONObject().put("burst_id", "b$i").put("trigger", "periodic")
            .put("readings", org.json.JSONArray().put(JSONObject().put("captured_at", com.usesense.sdk.flows.HaaBurst.isoTime(t0)).put("accuracy_m", JSONObject.NULL).put("mock", true)))
        fun ids(b: ObservationQueue.Batch): List<String> = JSONObject(String(b.body)).getJSONArray("bursts").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("burst_id") } }
        val build: (String, Long, org.json.JSONArray, Int, Long?) -> JSONObject = { _, _, arr, _, _ -> JSONObject().put("bursts", arr) }
        (1..3).forEach { q.addBurst(W, burst(it), t0 + it * 1_000L) }
        val sent = q.makeBatch(W, UploadLimits(maxReadings = 3), t0 + 4_000L, build = build)!!
        assertEquals(listOf("b1", "b2", "b3"), ids(sent))
        q.addBurst(W, burst(4), t0 + 5_000L)
        q.unbatch(sent, t0 + 6_000L)
        val again = q.makeBatch(W, UploadLimits(maxReadings = 3), t0 + 7_000L, build = build)!!
        assertEquals("the returned bursts go first, in their order", listOf("b1", "b2", "b3"), ids(again))
        q.unbatch(again, t0 + 8_000L)
        // Ages count from when each burst was queued, not from the unbatch: b1 (t0 + 1 s) passes 7 days first.
        q.enforceCaps(t0 + ObservationQueue.MAX_AGE_MS + 1_500L)
        assertEquals(1, q.dropped(W).first)
        assertEquals(3, q.depth(W))
    }

    @Test
    fun `409 idempotency_conflict drops that batch, its readings counted in the next dropped`() = runBlocking {
        queuedAndUpload(MockResponse().setResponseCode(409).setBody("""{"error":"x","code":"idempotency_conflict"}"""))
        assertNull(ObservationQueue.shared(app).pendingBatch(W))
        assertEquals("not resent", 0, ObservationQueue.shared(app).depth(W))
        now += 11_000L
        platform.fixes = listOf(fix(1_000))
        AddressObservation.takeBurst(app, W, "periodic")
        server.enqueue(envelope())
        AddressObservation.upload(app, W)
        val next = body(server.takeRequest())
        assertEquals(1, next.getJSONArray("bursts").length())
        assertEquals(1, next.getJSONObject("dropped").getInt("readings"))
    }

    @Test
    fun `400 on a burst_id drops the batch like any 400`() = runBlocking {
        queuedAndUpload(MockResponse().setResponseCode(400).setBody("""{"error":"x","code":"invalid_request","field":"bursts[0].burst_id"}"""))
        assertEquals(0, ObservationQueue.shared(app).depth(W))
        assertNull(ObservationQueue.shared(app).pendingBatch(W))
    }

    @Test
    fun `503 unavailable retries the same batch after retry_after, not the backoff, and collection goes on`() = runBlocking {
        queuedAndUpload(MockResponse().setResponseCode(503).setBody("""{"error":"x","code":"unavailable","retry_after":30}"""))
        val first = ObservationQueue.shared(app).pendingBatch(W)!!
        assertEquals(W to 30_000L, scheduler.uploads.last())
        assertEquals("not counted as a failure", 0, ObservationStore(app).int(ObservationStore.UPLOAD_FAILURES, W))
        assertTrue(ObservationStore(app).window(W)!!.collecting)
        now += 31_000L
        server.enqueue(envelope())
        AddressObservation.upload(app, W)
        assertEquals("the same batch_id", first.batchId, body(server.takeRequest()).getString("batch_id"))
    }

    @Test
    fun `429 honours the Retry-After header`() = runBlocking {
        queuedAndUpload(MockResponse().setResponseCode(429).setHeader("Retry-After", "17").setBody("""{"error":"x","code":"rate_limited"}"""))
        assertEquals(W to 17_000L, scheduler.uploads.last())
    }

    @Test
    fun `a batch does not count as a heartbeat alone`() = runBlocking {
        queuedAndUpload(envelope())
        server.enqueue(envelope())
        assertTrue(AddressObservation.heartbeat(app, W, "launch"))
        assertEquals("/v1/address/ingest/heartbeats", server.takeRequest().path)
    }

    // ── The envelope (section 7) ─────────────────────────────────────────────

    private suspend fun envelopeAfterUpload(extra: JSONObject.() -> Unit) {
        AddressObservation.begin(app, window(), setupTest = false)
        platform.fixes = listOf(fix(1_000))
        AddressObservation.takeBurst(app, W, "periodic")
        server.enqueue(envelope(extra))
        AddressObservation.upload(app, W)
        server.takeRequest()
    }

    @Test
    fun `command stop stops collection and keeps the token`() = runBlocking {
        envelopeAfterUpload { put("command", "stop").put("stop_reason", "customer") }
        assertTrue(platform.nothingRegistered(W))
        assertEquals("customer", ObservationStore(app).window(W)!!.stopReason)
        assertNotNull(AddressStore(app).tokenFor(W))
    }

    @Test
    fun `route check_in stops background collection but keeps the token, queue and check-ins`() = runBlocking {
        envelopeAfterUpload { put("route", "check_in") }
        assertTrue(platform.nothingRegistered(W))
        val w = ObservationStore(app).window(W)!!
        assertEquals("check_in", w.route)
        assertFalse(w.collecting)
        assertNotNull(AddressStore(app).tokenFor(W))
    }

    @Test
    fun `retune applies cadence, geofence, collect_until, daily period and radio`() = runBlocking {
        envelopeAfterUpload {
            put("command", "retune").put(
                "retune",
                JSONObject("""{"cadence":{"still_seconds":1200},"geofence":{"centre":{"lat":6.61,"lng":3.31},"radius_m":150,"outer_radius_m":500},"radio":{"cell":false},"daily_period":{"start":"20:00","end":"07:00"}}"""),
            )
        }
        assertEquals(6.61, platform.geofences[W]!!.lat, 0.0)
        assertEquals(1200, platform.updatesInterval)
        val w = ObservationStore(app).window(W)!!
        assertFalse(w.radioCell)
        assertEquals(20 * 60, w.dailyPeriod!!.startMin)
    }

    @Test
    fun `a retune of collect_until into the past stops collection`() = runBlocking {
        envelopeAfterUpload { put("command", "retune").put("retune", JSONObject().put("collect_until", com.usesense.sdk.flows.HaaBurst.isoTime(now - 1_000))) }
        assertTrue(platform.nothingRegistered(W))
    }

    @Test
    fun `prompts are scheduled through the Phase 1 prompt code, by id`() = runBlocking {
        envelopeAfterUpload {
            put("command", "prompt").put("prompts", org.json.JSONArray().put(JSONObject().put("notification_id", "n9").put("template", "NT-X").put("title", "Your check").put("body", "b").put("due_at", com.usesense.sdk.flows.HaaBurst.isoTime(now + 3_600_000L))))
        }
        assertEquals(listOf("n9"), AddressStore(app).scheduled().map { it.id })
        assertEquals(W, AddressStore(app).scheduled().single().windowId)
    }

    @Test
    fun `integrity_nonce sends the next heartbeat alone with the Play Integrity attestation`() = runBlocking {
        var data: String? = null
        AddressObservation.integrityToken = { _, d -> data = d; "pi-token" }
        envelopeAfterUpload { put("integrity_nonce", JSONObject().put("nonce", "an_1").put("expires_at", com.usesense.sdk.flows.HaaBurst.isoTime(now + 600_000L))) }
        assertEquals(W to "integrity", scheduler.heartbeats.last())
        server.enqueue(envelope())
        assertTrue(AddressObservation.heartbeat(app, W, "integrity"))
        val req = server.takeRequest()
        assertEquals("/v1/address/ingest/heartbeats", req.path)
        val b = body(req)
        assertEquals(W, b.getString("window_id"))
        val att = b.getJSONObject("attestation")
        assertEquals("play_integrity", att.getString("kind"))
        assertEquals("an_1", att.getString("nonce"))
        assertEquals("pi-token", att.getString("token"))
        assertEquals("kid-1", att.getString("device_key_id"))
        assertEquals("an_1|$W|kid-1", data)
        assertNull("single use", ObservationStore(app).window(W)!!.integrityNonce)
    }

    @Test
    fun `with an integrity nonce pending, an upload sends the refresh heartbeat before any batch`() = runBlocking {
        envelopeAfterUpload { put("integrity_nonce", JSONObject().put("nonce", "an_2").put("expires_at", com.usesense.sdk.flows.HaaBurst.isoTime(now + 600_000L))) }
        // The backlog after a long time offline: the refresh goes first so these batches can be raised (contract 6).
        platform.fixes = listOf(fix(1_000))
        AddressObservation.takeBurst(app, W, "periodic")
        now += 61_000L
        server.enqueue(envelope())
        server.enqueue(envelope())
        AddressObservation.upload(app, W)
        val first = server.takeRequest()
        assertEquals("/v1/address/ingest/heartbeats", first.path)
        assertEquals("an_2", body(first).getJSONObject("attestation").getString("nonce"))
        assertEquals("/v1/address/ingest/batches", server.takeRequest().path)
    }

    @Test
    fun `the integrity refresh carries device_signature over the nonce with the device key (contract change a)`() = runBlocking {
        envelopeAfterUpload { put("integrity_nonce", JSONObject().put("nonce", "an_3").put("expires_at", com.usesense.sdk.flows.HaaBurst.isoTime(now + 600_000L))) }
        server.enqueue(envelope())
        assertTrue(AddressObservation.heartbeat(app, W, "integrity"))
        val att = body(server.takeRequest()).getJSONObject("attestation")
        assertEquals("kid-1", att.getString("device_key_id"))
        val sig = java.util.Base64.getDecoder().decode(att.getString("device_signature"))
        val ok = Signature.getInstance("SHA256withECDSA").apply { initVerify(keyPair.public); update("an_3".toByteArray(Charsets.UTF_8)) }.verify(sig)
        assertTrue("DER SHA256withECDSA over the UTF-8 nonce", ok)
    }

    @Test
    fun `no device_signature when the signing key is not the one named, and the refresh still goes`() = runBlocking {
        AddressObservation.signer = { _, _, _ -> AddressDeviceKey.Signed("kid-other", "c2ln") }
        envelopeAfterUpload { put("integrity_nonce", JSONObject().put("nonce", "an_4").put("expires_at", com.usesense.sdk.flows.HaaBurst.isoTime(now + 600_000L))) }
        server.enqueue(envelope())
        assertTrue(AddressObservation.heartbeat(app, W, "integrity"))
        val att = body(server.takeRequest()).getJSONObject("attestation")
        assertEquals("an_4", att.getString("nonce"))
        assertFalse(att.has("device_signature"))
    }

    @Test
    fun `heartbeats alone are at most one a minute, and every heartbeat_seconds from the floor`() = runBlocking {
        AddressObservation.begin(app, window(), setupTest = false)
        server.enqueue(envelope())
        assertTrue(AddressObservation.heartbeat(app, W, "launch"))
        assertTrue(AddressObservation.heartbeat(app, W, "launch"))
        assertEquals(1, server.requestCount)
        now = java.time.ZonedDateTime.of(2026, 12, 3, 13, 0, 0, 0, java.time.ZoneId.of("Africa/Lagos")).toInstant().toEpochMilli()
        AddressObservation.onPeriodic(app, W)
        assertEquals(W to "periodic", scheduler.heartbeats.last())
    }
}
