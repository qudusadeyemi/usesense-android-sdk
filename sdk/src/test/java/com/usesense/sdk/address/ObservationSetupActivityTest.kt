package com.usesense.sdk.address

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.Looper
import androidx.activity.result.ActivityResultLauncher
import androidx.test.core.app.ApplicationProvider
import com.usesense.sdk.flows.FlowsClient
import com.usesense.sdk.flows.ObservationActionConfig
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The setup screen in a real Activity against a mock server: the consent is
 * on file (its 204 awaited) before any system prompt, each prompt is our
 * screen's, a refused "all the time" never loops and ends on the check_in
 * route, and the setup call carries what the contract says.
 */
@RunWith(RobolectricTestRunner::class)
class ObservationSetupActivityTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer
    private val requests = CopyOnWriteArrayList<Triple<String, String, String>>()
    private lateinit var platform: FakePlatform
    private lateinit var scheduler: FakeScheduler
    @Volatile private var route = "passive"
    @Volatile private var keyStatus = 200

    /** A software EC P-256 key standing in for the Keystore one. */
    private class SoftwareKey : DeviceKeyBackend {
        private var pair: java.security.KeyPair? = null
        override fun publicKey() = pair?.public
        override fun getOrCreate(): java.security.PublicKey = pair?.public
            ?: java.security.KeyPairGenerator.getInstance("EC").apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }.generateKeyPair().also { pair = it }.public
        override fun certificateChain() = listOf("leaf-der".toByteArray(), "root-der".toByteArray())
        override fun sign(data: ByteArray): ByteArray = java.security.Signature.getInstance("SHA256withECDSA").run { initSign(pair!!.private); update(data); sign() }
    }

    private fun setupAnswer() = JSONObject("""
        {"window_id":"c0000000-0000-4000-8000-000000000001","observation_token":"obs_new","token_expires_at":"2027-01-01T00:00:00Z",
         "route":"$route","state":"waiting_for_setup","collect_from":"2026-01-01T00:00:00Z","collect_until":"2030-01-01T00:00:00Z",
         "ends_at":"2030-01-01T00:00:00Z","daily_period":{"start":"21:00","end":"06:00"},"time_zone":"Africa/Lagos","check_in_slots":null,
         "geofence":{"centre":{"lat":6.6,"lng":3.3},"radius_m":150,"outer_radius_m":500},
         "cadence":{"moving_seconds":300,"still_seconds":900,"heartbeat_seconds":21600,"wifi_scan_min_seconds":1800,"period_margin_minutes":60},
         "pepper":"sense-pepper-v1","pepper_version":1,"radio":{"wifi":true,"cell":true},"notifications":[],"walkthrough":null,
         "upload":{"max_readings":200,"max_compressed_bytes":65536,"min_interval_seconds":10}}
    """.trimIndent()).toString()

    @Before
    fun setUp() {
        AddressStore.boxOverride = object : SecretBox {
            override fun seal(plain: ByteArray) = plain.reversedArray()
            override fun open(sealed: ByteArray) = sealed.reversedArray()
        }
        app.getSharedPreferences(AddressStore.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        ObservationStore(app).clearAll()
        AndroidObservationPlatform.playServicesOverride = true
        AddressDeviceKey.backendOverride = SoftwareKey()
        platform = FakePlatform().apply { permissions = { PermissionStates.json(PermissionStates.read(app, emptySet(), emptySet())) } }
        scheduler = FakeScheduler()
        AddressObservation.platformFactory = { platform }
        AddressObservation.schedulerFactory = { scheduler }
        // 23:00 at the Place: inside the daily period.
        AddressObservation.clock = { java.time.ZonedDateTime.of(2026, 12, 2, 23, 0, 0, 0, java.time.ZoneId.of("Africa/Lagos")).toInstant().toEpochMilli() }
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    requests += Triple(path, request.body.readUtf8(), request.getHeader("X-UseSense-App-Id").orEmpty())
                    return when {
                        path.endsWith("/address/consents") -> MockResponse().setResponseCode(204)
                        path.endsWith("/observation/setup") -> MockResponse().setResponseCode(200).setBody(setupAnswer())
                        path.endsWith("/address/attestation/android-device-key") -> MockResponse().setResponseCode(keyStatus)
                            .setBody(if (keyStatus == 200) "{}" else """{"error":"x","code":"app_mismatch"}""")
                        else -> MockResponse().setResponseCode(200).setBody("{}")
                    }
                }
            }
            start()
        }
        shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).requestedPermissions = arrayOf(
            PermissionStates.FINE, PermissionStates.COARSE, PermissionStates.BACKGROUND, PermissionStates.ACTIVITY,
            PermissionStates.NOTIFICATIONS, "android.permission.ACCESS_WIFI_STATE",
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
        AndroidObservationPlatform.playServicesOverride = null
        AddressDeviceKey.backendOverride = null
        AddressStore.boxOverride = null
        ObservationSetupActivity.current = null
        AddressObservation.platformFactory = { AndroidObservationPlatform(it) }
        AddressObservation.schedulerFactory = { WorkObservationScheduler(it) }
        AddressObservation.clock = { System.currentTimeMillis() }
    }

    private fun launch(unannounced: String = "false", token: String = "tok"): ActivityController<ObservationSetupActivity> {
        val config = ObservationActionConfig.decode(JSONObject("""
            {"profile":"home","routes":["passive","check_in"],"background_ready":true,
             "consent_texts":{"background_location":{"text_version":"bg.v3","screen_id":"obs.s1"},"physical_activity":{"text_version":"act.v1","screen_id":"obs.s4"}},
             "explain":{"headline_key":"h","body_key":"b","stop_key":"s"},"unannounced_check_in":$unannounced}
        """.trimIndent()))
        val base = server.url("/").toString().trimEnd('/')
        ObservationSetupActivity.current = ObservationSetupActivity.Pending(FlowsClient("fr_1", token, base), base, null, config)
        return Robolectric.buildActivity(ObservationSetupActivity::class.java).setup()
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun waitFor(what: String, done: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!done()) {
            settle()
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for $what; requests=$requests")
            Thread.sleep(10)
        }
    }

    private fun ObservationSetupActivity.stage(): SetupStage {
        val ui = ObservationSetupActivity::class.java.getDeclaredField("ui").apply { isAccessible = true }.get(this)
        return ui.javaClass.getDeclaredMethod("getStage").apply { isAccessible = true }.invoke(ui) as SetupStage
    }

    private fun ObservationSetupActivity.call(name: String) {
        ObservationSetupActivity::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(this)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> ObservationSetupActivity.launcher(name: String): ActivityResultLauncher<T> =
        ObservationSetupActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this) as ActivityResultLauncher<T>

    /** Answers the last permission request as the person would. */
    private fun answer(a: ObservationSetupActivity, granted: Set<String>) {
        val req = shadowOf(a).lastRequestedPermission ?: throw AssertionError("no permission was asked")
        shadowOf(app).grantPermissions(*granted.toTypedArray())
        // The framework's own end of a request (dispatchRequestPermissionsResult) clears this; a request
        // made while it is set is answered at once with nothing.
        android.app.Activity::class.java.getDeclaredField("mHasCurrentPermissionsRequest").apply { isAccessible = true }.setBoolean(a, false)
        a.onRequestPermissionsResult(
            req.requestCode,
            req.requestedPermissions,
            req.requestedPermissions.map { if (it in granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED }.toIntArray(),
        )
        settle()
    }

    @Test
    @Config(sdk = [30])
    fun `Android 11 - the consent is on file before any prompt, all the time refused ends on check-ins without a loop`() {
        route = "check_in"
        val a = launch().get()
        assertEquals(SetupStage.EXPLAIN, a.stage())
        assertTrue("nothing asked before our screen", shadowOf(a).lastRequestedPermission == null)
        a.call("agreeBackground")
        waitFor("the consent") { a.stage() == SetupStage.LOCATION }
        val consent = JSONObject(requests.single { it.first.endsWith("/address/consents") }.second)
        assertEquals("address.background_location", consent.getString("purpose"))
        assertEquals("bg.v3", consent.getString("text_version"))
        assertEquals("obs.s1", consent.getString("screen_id"))
        assertTrue("still no prompt: our location screen comes first", shadowOf(a).lastRequestedPermission == null)

        a.launcher<Array<String>>("askLocation").launch(arrayOf(PermissionStates.FINE, PermissionStates.COARSE))
        answer(a, setOf(PermissionStates.FINE, PermissionStates.COARSE))
        assertEquals(SetupStage.BACKGROUND, a.stage())

        a.launcher<String>("askBackground").launch(PermissionStates.BACKGROUND)
        assertEquals(listOf(PermissionStates.BACKGROUND), shadowOf(a).lastRequestedPermission.requestedPermissions.toList())
        answer(a, setOf(PermissionStates.FINE, PermissionStates.COARSE))
        waitFor("the setup call") { a.stage() == SetupStage.CHECK_IN_ROUTE }

        val (_, raw, appId) = requests.single { it.first.endsWith("/observation/setup") }
        assertEquals(app.packageName, appId)
        val body = JSONObject(raw)
        assertEquals("address.background_location", body.getJSONArray("consents").getJSONObject(0).getString("purpose"))
        assertEquals("while_in_use", body.getJSONObject("permissions").getString("background_location"))
        assertEquals("precise", body.getJSONObject("permissions").getString("precision"))
        assertEquals("unavailable", body.getString("setup_test"))
        assertEquals("android", body.getJSONObject("device").getString("platform"))
        assertTrue(body.getJSONArray("capabilities").toString().contains("residency_observation_v1"))
        assertNotNull(body.getJSONObject("power"))
        // The token is kept even on the check_in route; nothing is registered.
        assertEquals("obs_new", AddressStore(app).tokenFor("c0000000-0000-4000-8000-000000000001")!!.token)
        assertTrue(platform.geofences.isEmpty())
        assertTrue(scheduler.bursts.isEmpty())

        a.call("advance")
        assertTrue(a.isFinishing)
        assertEquals(Activity.RESULT_OK, shadowOf(a).resultCode)
    }

    @Test
    @Config(sdk = [29])
    fun `Android 10 - all the time is its own prompt after while in use, then activity with its consent, then setup and the test`() {
        route = "passive"
        val a = launch().get()
        a.call("agreeBackground")
        waitFor("the consent") { a.stage() == SetupStage.LOCATION }
        a.launcher<Array<String>>("askLocation").launch(arrayOf(PermissionStates.FINE, PermissionStates.COARSE))
        answer(a, setOf(PermissionStates.FINE, PermissionStates.COARSE))
        assertEquals(SetupStage.BACKGROUND, a.stage())
        a.launcher<String>("askBackground").launch(PermissionStates.BACKGROUND)
        answer(a, setOf(PermissionStates.FINE, PermissionStates.COARSE, PermissionStates.BACKGROUND))
        assertEquals(SetupStage.ACTIVITY, a.stage())
        val before = requests.size
        a.call("agreeActivity")
        waitFor("the activity prompt") { shadowOf(a).lastRequestedPermission?.requestedPermissions?.contains(PermissionStates.ACTIVITY) == true }
        assertEquals("the activity consent was recorded before its prompt", "address.physical_activity", JSONObject(requests[before].second).getString("purpose"))
        answer(a, setOf(PermissionStates.FINE, PermissionStates.COARSE, PermissionStates.BACKGROUND, PermissionStates.ACTIVITY))
        waitFor("the setup call") { a.stage() == SetupStage.TEST }
        val body = JSONObject(requests.single { it.first.endsWith("/observation/setup") }.second)
        assertEquals("scheduled", body.getString("setup_test"))
        assertEquals(2, body.getJSONArray("consents").length())
        val w = ObservationStore(app).window("c0000000-0000-4000-8000-000000000001")!!
        assertTrue(w.collecting)
        assertTrue(w.activityConsent)
        assertNotNull(platform.geofences[w.windowId])
        assertTrue(platform.activityRegistered)
        assertTrue("the setup answer is applied off the main thread: ${platform.onMain}", platform.onMain.isEmpty())
        assertEquals(listOf(w.windowId to "setup_test"), scheduler.bursts)
        a.call("advance")
        assertEquals(Activity.RESULT_OK, shadowOf(a).resultCode)
    }

    @Test
    @Config(sdk = [34])
    fun `declining background collection asks for no location and sends no background consent`() {
        route = "check_in"
        val a = launch().get()
        a.call("advance")
        assertEquals(SetupStage.NOTIFICATIONS, a.stage())
        a.call("advance")
        waitFor("the setup call") { a.stage() == SetupStage.CHECK_IN_ROUTE }
        assertTrue(shadowOf(a).lastRequestedPermission == null)
        assertTrue(requests.none { it.first.endsWith("/address/consents") })
        assertEquals(0, JSONObject(requests.single { it.first.endsWith("/observation/setup") }.second).getJSONArray("consents").length())
        assertFalse(ObservationStore(app).window("c0000000-0000-4000-8000-000000000001")!!.collecting)
    }

    @Test
    @Config(sdk = [34])
    fun `an unannounced check-in's slot is picked before the setup call, sent, and reminded at its start each remaining day (RE-24)`() {
        route = "check_in"
        val a = launch("""{"slot_hours":3,"check_in_slots":[{"start":"18:00","end":"23:00"},{"start":"05:00","end":"08:00"}]}""").get()
        a.call("advance")
        assertEquals(SetupStage.NOTIFICATIONS, a.stage())
        a.call("advance")
        assertEquals("the slot comes before the setup call", SetupStage.SLOT, a.stage())
        assertTrue("nothing sent yet", requests.none { it.first.endsWith("/observation/setup") })
        assertEquals(listOf(5 * 60, 18 * 60, 19 * 60, 20 * 60), a.callResult<List<Int>>("slotOptions"))
        val ui = ObservationSetupActivity::class.java.getDeclaredField("ui").apply { isAccessible = true }.get(a)
        ui.javaClass.getDeclaredMethod("setSlot", Int::class.javaObjectType).apply { isAccessible = true }.invoke(ui, 19 * 60)
        a.call("confirmSlot")
        waitFor("the setup call") { a.stage() == SetupStage.CHECK_IN_ROUTE }
        val body = JSONObject(requests.single { it.first.endsWith("/observation/setup") }.second)
        assertEquals("19:00", body.getString("unannounced_slot_start"))
        val w = ObservationStore(app).window("c0000000-0000-4000-8000-000000000001")!!
        assertEquals("19:00", w.unannouncedSlotStart)
        assertEquals("Africa/Lagos", w.timeZone)
        // Set up at 23:00 on 2 December, Lagos: the first reminder is 19:00 on the 3rd, Place time; inexact alarms only.
        val reminders = AddressStore(app).scheduled().filter { it.template == UnannouncedCheckIn.REMINDER_TEMPLATE }.sortedBy { it.dueAtMs }
        assertEquals(java.time.ZonedDateTime.of(2026, 12, 3, 19, 0, 0, 0, java.time.ZoneId.of("Africa/Lagos")).toInstant().toEpochMilli(), reminders.first().dueAtMs)
        assertEquals(UnannouncedCheckIn.MAX_REMINDER_DAYS, reminders.size)
        val alarms = shadowOf(app.getSystemService(android.app.AlarmManager::class.java)).scheduledAlarms
        assertTrue(alarms.isNotEmpty())
    }

    @Test
    @Config(sdk = [34])
    fun `without an unannounced check-in there is no slot stage and no slot is sent`() {
        route = "check_in"
        val a = launch().get()
        a.call("advance")
        a.call("advance")
        waitFor("the setup call") { a.stage() == SetupStage.CHECK_IN_ROUTE }
        assertFalse(JSONObject(requests.single { it.first.endsWith("/observation/setup") }.second).has("unannounced_slot_start"))
        assertTrue(AddressStore(app).scheduled().none { it.template == UnannouncedCheckIn.REMINDER_TEMPLATE })
    }

    // ── Contract section 2: the run's attested app before the setup call ────

    @Test
    @Config(sdk = [34])
    fun `the device key is registered under the run token before the setup call, which waits for it`() {
        route = "check_in"
        val a = launch().get()
        a.call("advance")
        a.call("advance")
        waitFor("the setup call") { a.stage() == SetupStage.CHECK_IN_ROUTE }
        val paths = requests.map { it.first }
        val key = paths.indexOfFirst { it == "/v1/sdk/flow-runs/fr_1/address/attestation/android-device-key" }
        val setup = paths.indexOfFirst { it.endsWith("/observation/setup") }
        assertTrue("registered under the run: $paths", key >= 0)
        assertTrue("before the setup call: $paths", key < setup)
        assertTrue(JSONObject(requests[key].second).has("certificate_chain") || requests[key].second.isNotEmpty())
    }

    @Test
    @Config(sdk = [34])
    fun `a refused run key registration does not stop setup`() {
        route = "check_in"
        keyStatus = 422
        val a = launch().get()
        a.call("advance")
        a.call("advance")
        waitFor("the setup call") { a.stage() == SetupStage.CHECK_IN_ROUTE }
        assertTrue(requests.any { it.first.endsWith("/address/attestation/android-device-key") })
        assertEquals(1, requests.count { it.first.endsWith("/observation/setup") })
    }

    // ── M3: process death during setup ──────────────────────────────────────

    @Test
    @Config(sdk = [34])
    fun `a setup recreated after process death resumes from its saved state and finishes the setup call`() {
        route = "check_in"
        val slots = """{"slot_hours":3,"check_in_slots":[{"start":"18:00","end":"23:00"},{"start":"05:00","end":"08:00"}]}"""
        val controller = launch(slots, token = "tok_run_secret")
        val first = controller.get()
        first.call("advance")
        assertEquals(SetupStage.NOTIFICATIONS, first.stage())
        val options = first.callResult<List<Int>>("slotOptions")
        val saved = android.os.Bundle()
        controller.saveInstanceState(saved)
        // The run token never rides in the saved state (the system may write it to disk).
        val flat = saved.keySet().joinToString("|") { "$it=${saved.get(it)}" }
        assertFalse(flat, flat.contains("tok_run_secret"))
        // Process death: the runner's in-memory hand-over is gone.
        ObservationSetupActivity.current = null
        settle()
        val again = Robolectric.buildActivity(ObservationSetupActivity::class.java).setup(saved).get()
        assertFalse("resumed, not cancelled", again.isFinishing)
        assertEquals(SetupStage.NOTIFICATIONS, again.stage())
        assertEquals("the action's config came back", options, again.callResult<List<Int>>("slotOptions"))
        again.call("advance")
        assertEquals(SetupStage.SLOT, again.stage())
        again.call("confirmSlot")
        waitFor("the setup call") { again.stage() == SetupStage.CHECK_IN_ROUTE }
        val call = requests.single { it.first.endsWith("/observation/setup") }
        assertTrue("the run id came back", call.first.contains("/fr_1/"))
        again.call("advance")
        assertEquals(Activity.RESULT_OK, shadowOf(again).resultCode)
    }

    @Test
    @Config(sdk = [34])
    fun `a setup whose hand-over is truly lost asks the runner to read the run again, never cancels it`() {
        ObservationSetupActivity.current = null
        val a = Robolectric.buildActivity(ObservationSetupActivity::class.java).setup().get()
        assertTrue(a.isFinishing)
        assertEquals(ObservationSetupActivity.RESULT_RELOAD, shadowOf(a).resultCode)
        // Saved state survives but the sealed run token does not (cleared data): reload too.
        val saved = android.os.Bundle()
        launch().saveInstanceState(saved)
        ObservationSetupActivity.current = null
        app.getSharedPreferences(AddressStore.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        val b = Robolectric.buildActivity(ObservationSetupActivity::class.java).setup(saved).get()
        assertTrue(b.isFinishing)
        assertEquals(ObservationSetupActivity.RESULT_RELOAD, shadowOf(b).resultCode)
    }

    @Test
    fun `the observation config survives a round trip through JSON`() {
        for (raw in listOf(
            """{"profile":"shop","routes":["passive","check_in"],"background_ready":true,"consent_texts":{"background_location":{"text_version":"bg.v3","screen_id":"obs.s1"},"physical_activity":{"text_version":"act.v1","screen_id":"obs.s4"}},"explain":{"headline_key":"h","body_key":"b","stop_key":"s"},"unannounced_check_in":{"slot_hours":4,"check_in_slots":[{"start":"18:00","end":"23:00"}]}}""",
            """{"profile":"home","routes":["check_in"],"background_ready":false,"unannounced_check_in":false,"check_in_slots":[{"start":"05:00","end":"08:00"}]}""",
            "{}",
        )) {
            val c = ObservationActionConfig.decode(JSONObject(raw))
            assertEquals(raw, c, ObservationActionConfig.decode(c.toJson()))
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> ObservationSetupActivity.callResult(name: String): T =
        ObservationSetupActivity::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(this) as T
}
