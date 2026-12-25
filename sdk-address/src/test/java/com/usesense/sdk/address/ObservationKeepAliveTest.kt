package com.usesense.sdk.address

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ObservationKeepAliveTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var scheduler: FakeScheduler
    private var now = java.time.ZonedDateTime.of(2026, 12, 2, 23, 0, 0, 0, java.time.ZoneId.of("Africa/Lagos")).toInstant().toEpochMilli()
    private val W = "c0000000-0000-4000-8000-000000000002"
    private val calls = ArrayList<Boolean>()

    @Before
    fun setUp() {
        AddressStore.boxOverride = KeepAliveBox()
        ObservationQueue.queueBoxOverride = KeepAliveBox()
        ObservationQueue.resetShared()
        app.deleteDatabase(ObservationQueue.DB_NAME)
        app.getSharedPreferences(AddressStore.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        ObservationStore(app).clearAll()
        scheduler = FakeScheduler()
        AddressObservation.platformFactory = { FakePlatform() }
        AddressObservation.schedulerFactory = { scheduler }
        AddressObservation.clock = { now }
        OffMain.enabled = false
        ObservationKeepAlive.running = false
        ObservationKeepAlive.available = { true }
        ObservationKeepAlive.controller = { _, run -> calls += run; ObservationKeepAlive.running = run }
    }

    @After
    fun tearDown() {
        AddressStore.boxOverride = null
        ObservationQueue.resetShared()
        ObservationQueue.queueBoxOverride = null
        AddressObservation.platformFactory = { AndroidObservationPlatform(it) }
        AddressObservation.schedulerFactory = { WorkObservationScheduler(it) }
        AddressObservation.clock = { System.currentTimeMillis() }
        OffMain.enabled = true
        ObservationKeepAlive.available = { ObservationKeepAlive.permitted(it) }
        ObservationKeepAlive.controller = { _, _ -> }
        ObservationKeepAlive.running = false
    }

    private fun window(route: String = "passive", until: Long = now + 3 * 86_400_000L) = ObservationWindow(
        W, "https://api.test", route, "observing", now - 3_600_000L, until, until,
        DailyPeriod(21 * 60, 6 * 60, "Africa/Lagos"), ObservationGeofence(6.6, 3.3, 150f, 500f),
        Cadence(), "sense-pepper-v1", 1, radioWifi = false, radioCell = false, activityConsent = false, upload = UploadLimits(), walkthrough = null, collecting = true,
    )

    @Test
    fun `a passive check starts the service and stopping it stops the service`() {
        AddressObservation.begin(app, window(), setupTest = false)
        assertEquals(listOf(true), calls)
        AddressObservation.stop(app, W, "user_stopped", uploadAfter = false)
        assertEquals(listOf(true, false), calls)
    }

    @Test
    fun `not opted in or check-in route starts nothing`() {
        ObservationKeepAlive.available = { false }
        AddressObservation.begin(app, window(), setupTest = false)
        assertTrue(calls.isEmpty())
        ObservationKeepAlive.available = { true }
        ObservationStore(app).clearAll()
        AddressObservation.begin(app, window(route = "check_in"), setupTest = false)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `the wake push starts the service again when it was stopped`() {
        AddressObservation.begin(app, window(), setupTest = false)
        ObservationKeepAlive.running = false
        AddressObservation.onWake(app, null)
        assertEquals(listOf(true, true), calls)
    }

    @Test
    fun `a tick takes a burst only inside the night and stops past collect_until`() {
        AddressObservation.begin(app, window(until = now + 86_400_000L), setupTest = false)
        scheduler.bursts.clear()
        now += 15 * 3_600_000L // 14:00 Lagos
        ObservationKeepAlive.tick(app, now)
        assertTrue(scheduler.bursts.isEmpty())
        now += 12 * 3_600_000L // 02:00 Lagos
        ObservationKeepAlive.tick(app, now)
        assertEquals(listOf(W to "periodic"), scheduler.bursts)
        assertTrue(ObservationKeepAlive.running)
        now += 86_400_000L
        ObservationKeepAlive.tick(app, now)
        assertFalse(ObservationKeepAlive.running)
    }

    @Test
    fun `the service posts a silent ongoing notification`() {
        val service = Robolectric.buildService(ObservationKeepAliveService::class.java, Intent()).create().startCommand(0, 1).get()
        val n = shadowOf(service).lastForegroundNotification
        assertEquals(ObservationKeepAlive.CHANNEL, n.channelId)
        assertTrue(ObservationKeepAlive.running)
        service.onDestroy()
        assertFalse(ObservationKeepAlive.running)
    }
}

private class KeepAliveBox : SecretBox {
    override fun seal(plain: ByteArray) = plain.reversedArray()
    override fun open(sealed: ByteArray) = sealed.reversedArray()
}
