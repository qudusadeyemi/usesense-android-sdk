package com.usesense.sdk.flows

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.usesense.sdk.door.DoorScanAvailability
import com.usesense.sdk.door.DoorScanResult
import com.usesense.sdk.ui.compose.screens.DoorScanScreenState
import com.usesense.sdk.ui.compose.screens.DoorScreenState
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The door scan in the real runner Activity, against a mock server, with a
 * fake sdk-ar module (contract sections 2 to 7): when the scan is offered,
 * what a finished scan sends, how each answer is handled, and that without
 * the module or a scan block the Phase 1 photo screens are untouched.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FlowsActivityDoorScanTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer
    private val requests = CopyOnWriteArrayList<Triple<String, String, String>>()
    private val documentCount = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile private var currentView: String = ""
    @Volatile private var onAdvance: () -> MockResponse = { ok(view("step_e", """{"kind":"capture","capture":"form","fields":["x"]}""")) }

    private fun ok(body: String) = MockResponse().setResponseCode(200).setBody(body)

    private fun view(stepId: String, action: String, extra: String = "") = """
        {"flowRun":{"id":"fr_1","state":"in_progress","outcome":null,"cursorStepId":"$stepId",
          "environment":"sandbox","pendingAction":$action},"branding":null$extra}
    """.trimIndent()

    private val scanBlock = """"scan":{"min_path_m":5,"max_path_m":150,"min_duration_s":15,"max_duration_s":120,"retries_left":2}"""
    private val doorWithScan = """{"kind":"capture","capture":"door","toolId":"residency_digital","min_photos":1,"max_photos":3,$scanBlock}"""
    private val doorPhase1 = """{"kind":"capture","capture":"door","toolId":"residency_digital"}"""

    @Before
    fun setUp() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(java.time.Duration.ofMillis(16))
        DoorScan.providerOverride = DoorScanTest.FakeProvider(DoorScanAvailability.READY, depth = true)
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    requests += Triple(request.method.orEmpty(), path, request.body.readUtf8())
                    val bare = path.substringBefore('?')
                    return when {
                        bare.endsWith("/advance") -> onAdvance()
                        bare.endsWith("/documents") -> ok("""{"document_id":"doc_${documentCount.incrementAndGet()}","status":"stored"}""")
                        bare.endsWith("/address/consents") -> MockResponse().setResponseCode(204)
                        else -> ok(currentView)
                    }
                }
            }
            start()
        }
    }

    @After
    fun tearDown() {
        DoorScan.providerOverride = null
        DoorScan.forceAbsent = false
        UseSenseFlows.pendingOptions = null
        UseSenseFlows.pendingCallback = null
        server.shutdown()
    }

    private fun launch(): FlowsActivity {
        registerAddressModule()
        UseSenseFlows.pendingOptions = RunFlowOptions("fr_1", "tok", server.url("/").toString().trimEnd('/'))
        UseSenseFlows.pendingCallback = object : FlowsCallback {
            override fun onResult(result: FlowRunResult) = Unit
            override fun onError(error: FlowError) = Unit
        }
        return Robolectric.buildActivity(FlowsActivity::class.java).setup().get()
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16))

    private fun waitFor(what: String, done: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!done()) {
            settle()
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for $what; requests=$requests")
            Thread.sleep(10)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> FlowsActivity.read(name: String): T =
        readRunner(name)

    private fun FlowsActivity.door(): DoorScreenState? = read("doorState")

    /** What sdk-ar's screen hands back: a recording and three keyframe JPEGs. */
    private fun scanResult(): Intent {
        val dir = File(app.cacheDir, "scan-test-${System.nanoTime()}").apply { mkdirs() }
        fun jpeg(name: String) = File(dir, name).apply {
            val bmp = android.graphics.Bitmap.createBitmap(960, 720, android.graphics.Bitmap.Config.ARGB_8888)
            outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, it) }
        }
        return Intent()
            .putExtra(DoorScanResult.EXTRA_RECORDING, File(dir, "recording.json").apply { writeText("{}") }.path)
            .putExtra(DoorScanResult.EXTRA_KEYFRAME_START, jpeg("start.jpg").path)
            .putExtra(DoorScanResult.EXTRA_KEYFRAME_MID, jpeg("mid.jpg").path)
            .putExtra(DoorScanResult.EXTRA_KEYFRAME_DOOR, jpeg("door.jpg").path)
            .putExtra(DoorScanResult.EXTRA_CAPABILITY, "scan_depth")
    }

    private fun FlowsActivity.deliver(code: Int, data: Intent?) {
        AddressFlowSession::class.java.getDeclaredMethod("onScanResult", Int::class.javaPrimitiveType, Intent::class.java)
            .apply { isAccessible = true }.invoke(addressSession(), code, data)
    }

    private fun offered(activity: FlowsActivity): DoorScanScreenState {
        waitFor("the door surface") { activity.door() != null }
        waitFor("the scan offer") { activity.door()?.scan?.stage == DoorScanScreenState.Stage.INTRO }
        return activity.door()!!.scan!!
    }

    // ── When the scan is offered ─────────────────────────────────────────────

    @Test
    fun `with the module, a scan block and a phone that can scan, the scan is offered first`() {
        currentView = view("step_d", doorWithScan)
        val activity = launch()
        val scan = offered(activity)
        assertTrue(scan.showing)
        assertFalse(scan.needsDownload)
        assertEquals("the capability is stored (DR-5)", "scan_depth", DoorScan.storedCapability(app))
    }

    @Test
    fun `without the module the door step is Phase 1 photos, even with a scan block`() {
        DoorScan.forceAbsent = true
        currentView = view("step_d", doorWithScan)
        val activity = launch()
        waitFor("the door surface") { activity.door() != null }
        repeat(20) { settle() }
        assertNull(activity.door()!!.scan)
        assertEquals(DoorScreenState.Stage.INTRO, activity.door()!!.stage)
        assertFalse("not announced", requests.any { it.second.contains(DoorScan.CAPABILITY) })
    }

    @Test
    fun `without a scan block the photo screens are untouched, even with the module`() {
        currentView = view("step_d", doorPhase1)
        val activity = launch()
        waitFor("the door surface") { activity.door() != null }
        repeat(20) { settle() }
        assertNull(activity.door()!!.scan)
    }

    @Test
    fun `retries_left 0 means photos only`() {
        currentView = view("step_d", doorWithScan.replace("\"retries_left\":2", "\"retries_left\":0"))
        val activity = launch()
        waitFor("the door surface") { activity.door() != null }
        repeat(20) { settle() }
        assertNull(activity.door()!!.scan)
    }

    @Test
    fun `an unsupported phone gets photos`() {
        DoorScan.providerOverride = DoorScanTest.FakeProvider(DoorScanAvailability.UNSUPPORTED)
        currentView = view("step_d", doorWithScan)
        val activity = launch()
        waitFor("the door surface") { activity.door() != null }
        waitFor("the check to settle") { activity.door()?.scan == null }
        assertEquals("photo", DoorScan.storedCapability(app))
    }

    // ── A finished scan ──────────────────────────────────────────────────────

    @Test
    fun `a finished scan stores three scan_keyframe frontage documents, then advances with exactly capability and scan`() {
        currentView = view("step_d", doorWithScan)
        onAdvance = { ok(view("step_e", """{"kind":"capture","capture":"form","fields":["x"]}""", ""","door":{"outcome":"accepted","checks":{"at_place":"pass"},"message_key":null,"rescan_allowed":false,"retries_left":1}""")) }
        val activity = launch()
        val scan = offered(activity)
        activity.deliver(Activity.RESULT_OK, scanResult())
        waitFor("the answer") { scan.stage == DoorScanScreenState.Stage.RESULT }

        val uploads = requests.filter { it.second.substringBefore('?').endsWith("/documents") }.map { JSONObject(it.third) }
        assertEquals(3, uploads.size)
        uploads.forEach {
            assertEquals("frontage", it.getString("documentType"))
            assertEquals("scan_keyframe", it.getString("captureMethod"))
            assertEquals("image/jpeg", it.getString("mimeType"))
        }
        val inputs = JSONObject(requests.single { it.second.endsWith("/advance") }.third).getJSONObject("inputs")
        assertEquals("no device key registered: no scan_attestation", setOf("capability", "scan"), inputs.keys().asSequence().toSet())
        assertEquals("scan_depth", inputs.getString("capability"))
        val text = JSONObject(inputs.getString("scan"))
        assertEquals(0, text.getInt("retry"))
        assertEquals(listOf("doc_1", "doc_2", "doc_3"), (0 until 3).map { text.getJSONArray("keyframes").getString(it) })
        assertTrue(scan.resultGood)
        assertEquals(DoorScan.ACCEPTED_TEXT, scan.resultText)
        assertFalse(scan.canScanAgain)
    }

    @Test
    fun `a rescan with retries left offers another scan, and the next scan says retry 1`() {
        currentView = view("step_d", doorWithScan)
        onAdvance = { ok(view("step_d", doorWithScan.replace("\"retries_left\":2", "\"retries_left\":1"), ""","door":{"outcome":"rescan","checks":{"tracking_quality":"fail"},"message_key":"door.scan_retry.tracking_quality","rescan_allowed":true,"retries_left":1}""")) }
        val activity = launch()
        val scan = offered(activity)
        activity.deliver(Activity.RESULT_OK, scanResult())
        waitFor("the answer") { scan.stage == DoorScanScreenState.Stage.RESULT }
        assertTrue(scan.canScanAgain)
        assertFalse(scan.photosNext)

        activity.deliver(Activity.RESULT_OK, scanResult())
        waitFor("the second advance") { requests.count { it.second.endsWith("/advance") } == 2 }
        val second = JSONObject(JSONObject(requests.filter { it.second.endsWith("/advance") }[1].third).getJSONObject("inputs").getString("scan"))
        assertEquals(1, second.getInt("retry"))
        val first = JSONObject(JSONObject(requests.filter { it.second.endsWith("/advance") }[0].third).getJSONObject("inputs").getString("scan"))
        assertFalse("a fresh scan_id per scan", first.getString("scan_id") == second.getString("scan_id"))
    }

    @Test
    fun `photos_only goes to the photo screens`() {
        currentView = view("step_d", doorWithScan)
        onAdvance = { ok(view("step_d", doorPhase1, ""","door":{"outcome":"photos_only","checks":{},"rescan_allowed":false,"retries_left":0}""")) }
        val activity = launch()
        val scan = offered(activity)
        activity.deliver(Activity.RESULT_OK, scanResult())
        waitFor("the answer") { scan.stage == DoorScanScreenState.Stage.RESULT }
        assertTrue(scan.photosNext)
        assertFalse(scan.canScanAgain)
    }

    @Test
    fun `409 scan_not_offered falls back to photos`() {
        currentView = view("step_d", doorWithScan)
        onAdvance = { MockResponse().setResponseCode(409).setBody("""{"error":"not offered","code":"scan_not_offered"}""") }
        val activity = launch()
        offered(activity)
        activity.deliver(Activity.RESULT_OK, scanResult())
        waitFor("photos") { activity.door()?.scan == null }
        assertEquals(DoorScreenState.Stage.INTRO, activity.door()!!.stage)
        assertNotNull(activity.door()!!.notice)
    }

    @Test
    fun `a lost response is sent again with the same scan_id and text, without uploading again`() {
        currentView = view("step_d", doorWithScan)
        // OkHttp retries a dropped connection itself, so every try fails until the test says otherwise.
        val fail = java.util.concurrent.atomic.AtomicBoolean(true)
        onAdvance = {
            if (fail.get()) {
                MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            } else {
                ok(view("step_e", """{"kind":"capture","capture":"form","fields":["x"]}""", ""","door":{"outcome":"accepted","checks":{},"rescan_allowed":false,"retries_left":1}"""))
            }
        }
        val activity = launch()
        val scan = offered(activity)
        activity.deliver(Activity.RESULT_OK, scanResult())
        waitFor("send failed") { scan.stage == DoorScanScreenState.Stage.SEND_FAILED }
        fail.set(false)
        val pending: DoorScan.Finished = activity.read("doorScanPending")
        AddressFlowSession::class.java.getDeclaredMethod("sendScan", DoorScreenState::class.java, DoorScan.Finished::class.java)
            .apply { isAccessible = true }.invoke(activity.addressSession(), activity.door(), pending)
        waitFor("the answer") { scan.stage == DoorScanScreenState.Stage.RESULT }
        val advances = requests.filter { it.second.endsWith("/advance") }
        // The first attempt may not have reached the server's log; the resend carries the same text.
        val sent = JSONObject(advances.last().third).getJSONObject("inputs").getString("scan")
        assertEquals(pending.text, sent)
        assertEquals(pending.scanId, JSONObject(sent).getString("scan_id"))
        assertEquals(3, requests.count { it.second.substringBefore('?').endsWith("/documents") })
    }

    @Test
    fun `back from the AR screen shows the choice again, and a fallback reason goes to photos`() {
        currentView = view("step_d", doorWithScan)
        val activity = launch()
        val scan = offered(activity)
        scan.stage = DoorScanScreenState.Stage.SCANNING
        activity.deliver(Activity.RESULT_CANCELED, null)
        assertEquals(DoorScanScreenState.Stage.INTRO, scan.stage)
        activity.deliver(Activity.RESULT_CANCELED, Intent().putExtra(DoorScanResult.EXTRA_FALLBACK, DoorScanResult.FALLBACK_LIMITS))
        assertNull(activity.door()!!.scan)
        assertEquals(DoorScan.fallbackText(DoorScanResult.FALLBACK_LIMITS), activity.door()!!.notice)
        assertFalse("nothing was sent", requests.any { it.second.endsWith("/advance") })
    }

    @Test
    fun `retry counts the scans this phone sent for the claim, once per scan_id, held to 2`() {
        assertEquals(0, DoorScan.scansSent(app, "window:w1"))
        DoorScan.markSent(app, "window:w1", "scan-a")
        DoorScan.markSent(app, "window:w1", "scan-a")
        assertEquals("a resend of the same scan is not counted again", 1, DoorScan.scansSent(app, "window:w1"))
        DoorScan.markSent(app, "window:w1", "scan-b")
        DoorScan.markSent(app, "window:w1", "scan-c")
        assertEquals(2, DoorScan.scansSent(app, "window:w1"))
        assertEquals("another claim starts at 0", 0, DoorScan.scansSent(app, "run:fr_9"))
    }

    @Test
    fun `out of a run the door capture carries the progress scan block, and without it photos only`() {
        val withScan = com.usesense.sdk.address.AddressDoorActivity.intent(app, "w1", DoorScanBlock(6.0, 100.0, 20, 90, 1))
        assertTrue(withScan.getBooleanExtra(com.usesense.sdk.address.AddressDoorActivity.EXTRA_SCAN, false))
        assertEquals(1, withScan.getIntExtra(com.usesense.sdk.address.AddressDoorActivity.EXTRA_RETRIES_LEFT, 0))
        assertEquals(com.usesense.sdk.door.DoorScanRequest(6.0, 100.0, 20, 90, false), com.usesense.sdk.door.DoorScanRequest.fromIntent(withScan))
        assertFalse(com.usesense.sdk.address.AddressDoorActivity.intent(app, "w1", null).hasExtra(com.usesense.sdk.address.AddressDoorActivity.EXTRA_SCAN))
    }

    @Test
    fun `the scan consent is the door consent, recorded before the camera prompt`() {
        currentView = view("step_d", doorWithScan)
        val activity = launch()
        offered(activity)
        AddressFlowSession::class.java.getDeclaredMethod("startScan").apply { isAccessible = true }.invoke(activity.addressSession())
        waitFor("the consent") { requests.any { it.second.endsWith("/address/consents") } }
        val consent = JSONObject(requests.first { it.second.endsWith("/address/consents") }.third)
        assertEquals("address.door_capture", consent.getString("purpose"))
        assertEquals(DoorScan.COPY_VERSION, consent.getString("text_version"))
        assertEquals("door_capture.intro", consent.getString("screen_id"))
    }
}
