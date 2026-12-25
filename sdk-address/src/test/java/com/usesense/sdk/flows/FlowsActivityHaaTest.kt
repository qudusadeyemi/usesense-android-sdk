package com.usesense.sdk.flows

import android.Manifest
import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.util.concurrent.CopyOnWriteArrayList
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import kotlin.reflect.full.callSuspend
import kotlin.reflect.jvm.isAccessible

/**
 * The address, check-in and door kinds in the real runner Activity, against
 * a mock server: what is announced, what is read and sent, and that no system
 * prompt comes before our own screen (PR-3).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FlowsActivityHaaTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer
    private val requests = CopyOnWriteArrayList<Triple<String, String, String>>()

    @Volatile private var onAdvance: () -> MockResponse = { ok(view("step_b", """{"kind":"capture","capture":"form","fields":["x"]}""")) }
    @Volatile private var currentView: String = ""
    @Volatile private var consentStatus: Int = 204

    /** A slow run read (GET), to test deadlines. */
    @Volatile private var runReadDelayMs: Long = 0
    private val documentCount = java.util.concurrent.atomic.AtomicInteger(0)

    private fun ok(body: String) = MockResponse().setResponseCode(200).setBody(body)

    private fun view(stepId: String, action: String) = """
        {"flowRun":{"id":"fr_1","state":"in_progress","outcome":null,"cursorStepId":"$stepId",
          "environment":"sandbox","pendingAction":$action},"branding":null}
    """.trimIndent()

    private val addressAction = """{"kind":"capture","capture":"address","toolId":"address_capture",
        "addressConfig":{"place_type":"home","countries":["NG"],"entry_modes":["map","typed"],"here_now":"offer"}}"""

    @Before
    fun setUp() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(java.time.Duration.ofMillis(16))
        currentView = view("step_a", addressAction)
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    requests += Triple(request.method.orEmpty(), path, request.body.readUtf8())
                    val bare = path.substringBefore('?')
                    return when {
                        bare.endsWith("/advance") -> onAdvance()
                        bare.endsWith("/documents") -> ok("""{"document_id":"doc_${documentCount.incrementAndGet()}","status":"stored"}""")
                        bare.endsWith("/address/consents") -> MockResponse().setResponseCode(consentStatus)
                        bare.endsWith("/address/profiles/NG") -> ok(
                            """{"country":"NG","profile":{"country":"NG","levels":[{"level":1,"label":"State","input":"picked"},
                               {"level":2,"label":"LGA","input":"picked"}],"fields":["street","area","directions"],"postcode":null,
                               "sanity_rules":{},"attributions":[{"text":"geoBoundaries"}]}}""",
                        )
                        bare.endsWith("/address/regions") && path.contains("parent=") ->
                            ok("""{"regions":[{"id":"NG-LA-ikeja","name":"Ikeja","level":2,"parent":"NG-LA","has_children":false}]}""")
                        bare.endsWith("/address/regions") ->
                            ok("""{"regions":[{"id":"NG-LA","name":"Lagos","level":1,"parent":null,"has_children":true}]}""")
                        else -> ok(currentView).apply { if (runReadDelayMs > 0) setHeadersDelay(runReadDelayMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
                    }
                }
            }
            start()
        }
    }

    @After
    fun tearDown() {
        UseSenseFlows.pendingOptions = null
        UseSenseFlows.pendingCallback = null
        server.shutdown()
    }

    private class Recorder : FlowsCallback {
        val events = CopyOnWriteArrayList<String>()
        override fun onResult(result: FlowRunResult) { events += "result:${result.state.wire}" }
        override fun onError(error: FlowError) { events += "error:${error.code}" }
    }

    private val recorder = Recorder()

    private fun declare(vararg permissions: String) {
        shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).requestedPermissions = arrayOf(*permissions)
    }

    private fun launch(): ActivityController<FlowsActivity> {
        registerAddressModule()
        UseSenseFlows.pendingOptions = RunFlowOptions("fr_1", "tok", server.url("/").toString().trimEnd('/'))
        UseSenseFlows.pendingCallback = recorder
        return Robolectric.buildActivity(FlowsActivity::class.java).setup()
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16))

    private fun waitFor(what: String, done: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!done()) {
            settle()
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for $what; requests=$requests events=${recorder.events}")
            Thread.sleep(10)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> FlowsActivity.read(name: String): T =
        readRunner(name)

    private fun FlowsActivity.address(): AddressCaptureController? = read("addressController")

    // ── Address ──────────────────────────────────────────────────────────────

    @Test
    fun `an address step is drawn, reads the reference data under the run, and submits the server's payload`() {
        val controller = launch()
        val activity = controller.get()
        waitFor("the address surface") { activity.address() != null }
        val caps = requests.first().second.substringAfter("caps=")
        assertTrue(caps, caps.contains("address_capture_v1"))

        val c = activity.address()!!
        c.next() // intro: the address.claim grant
        waitFor("the profile and the states") { c.state.options[0] != null }
        assertEquals(AddressCaptureState.Stage.REGIONS, c.state.stage)
        val consent = JSONObject(requests.single { it.second.endsWith("/address/consents") }.third)
        assertEquals("address.claim", consent.getString("purpose"))
        assertEquals("address_capture.intro", consent.getString("screen_id"))

        c.pick(0, c.state.options[0]!!.single())
        waitFor("the LGAs") { c.state.options[1] != null }
        assertTrue(requests.any { it.second.contains("/address/regions?country=NG&parent=NG-LA") })
        c.pick(1, c.state.options[1]!!.single())
        c.next()
        c.state.typed["street"] = "Allen Avenue"
        c.state.typed["directions"] = "Blue gate after the pharmacy"
        c.next()
        // No location permission declared: "Are you there now?" is not asked.
        assertEquals(AddressCaptureState.Stage.CONFIRM, c.state.stage)
        c.next()
        waitFor("the next step") { activity.address() == null }

        val inputs = JSONObject(requests.single { it.second.endsWith("/advance") }.third).getJSONObject("inputs")
        assertEquals("NG", inputs.getString("country"))
        assertEquals("NG-LA-ikeja", inputs.getJSONArray("region_ids").getString(1))
        assertEquals("typed", inputs.getString("entry_mode"))
        assertFalse("a fixed place type is not sent", inputs.has("place_type"))
        assertFalse("here_now offered but not asked is no", inputs.getBoolean("here_now"))
        assertEquals(emptyList<String>(), recorder.events.toList())
    }

    @Test
    fun `system back on an address screen goes one screen back and keeps the run (A6)`() {
        val controller = launch()
        val activity = controller.get()
        waitFor("the address surface") { activity.address() != null }
        val c = activity.address()!!
        c.next()
        waitFor("the states") { c.state.options[0] != null }
        c.pick(0, c.state.options[0]!!.single())
        waitFor("the LGAs") { c.state.options[1] != null }
        c.pick(1, c.state.options[1]!!.single())
        c.next()
        assertEquals(AddressCaptureState.Stage.TYPED, c.state.stage)
        val back = activity.onBackPressedDispatcher
        back.onBackPressed()
        assertEquals(AddressCaptureState.Stage.REGIONS, c.state.stage)
        back.onBackPressed()
        assertEquals(AddressCaptureState.Stage.INTRO, c.state.stage)
        assertFalse(activity.isFinishing)
        assertNotNull("still on the address step", activity.address())
        assertEquals("the run is not ended", emptyList<String>(), recorder.events.toList())
    }

    @Test
    fun `a map-only address step asks the server for its form fallback and draws that form (A7)`() {
        currentView = view("step_a", addressAction.replace(""""entry_modes":["map","typed"]""", """"entry_modes":["map"]"""))
        // inputs.ts fallbackForm: the first fallback screen, a region list for a fixed country and place type.
        onAdvance = {
            ok(view("step_a", """{"kind":"capture","capture":"form","toolId":"address_capture","fields":[
                {"key":"addr_region_1","type":"select","label":"State","options":[{"value":"NG-LA","label":"Lagos"}]}]}"""))
        }
        val activity = launch().get()
        waitFor("the form fallback") { requests.any { it.second.endsWith("/advance") } && activity.read<Any?>("formState") != null }
        val sent = JSONObject(requests.single { it.second.endsWith("/advance") }.third).getJSONObject("inputs")
        assertEquals("the contract's marker, exactly", """{"addr_entry_mode":"form_fallback"}""", sent.toString())
        assertNull(activity.address())
        assertEquals("no dead end, no retry screen", emptyList<String>(), recorder.events.toList())
        assertNull(activity.read<Any?>("pendingUnsupportedError"))
    }

    @Test
    fun `the marker is sent again whenever the run shows the address step again, and an address answer to it shows retry`() {
        val mapOnly = addressAction.replace(""""entry_modes":["map","typed"]""", """"entry_modes":["map"]""")
        currentView = view("step_a", mapOnly)
        // The server answers the marker with the address step itself: no loop, the retry screen.
        onAdvance = { ok(view("step_a", mapOnly)) }
        val activity = launch().get()
        waitFor("the retry screen") { activity.read<Any?>("pendingUnsupportedError") != null }
        assertEquals(1, requests.count { it.second.endsWith("/advance") })
        // Retry re-reads the run, which shows the address step again: the marker goes again.
        onAdvance = {
            ok(view("step_a", """{"kind":"capture","capture":"form","toolId":"address_capture","fields":[
                {"key":"addr_street","type":"text","label":"Street","required":false}]}"""))
        }
        val load = FlowsActivity::class.members.first { it.name == "load" }.apply { isAccessible = true }
        activity.lifecycleScope.launch { load.callSuspend(activity) }
        waitFor("a second marker") { requests.count { it.second.endsWith("/advance") } == 2 }
        waitFor("the form") { activity.read<Any?>("formState") != null }
        val second = JSONObject(requests.filter { it.second.endsWith("/advance") }[1].third).getJSONObject("inputs")
        assertEquals("""{"addr_entry_mode":"form_fallback"}""", second.toString())
    }

    @Test
    fun `a server validation error takes the person back to the field, keeping what they typed`() {
        onAdvance = {
            MockResponse().setResponseCode(422).setBody(
                """{"error":"Invalid input","code":"invalid_input","details":{"errors":[{"field_key":"directions","message":"Tell us how someone would find you."}]}}""",
            )
        }
        val controller = launch()
        val activity = controller.get()
        waitFor("the address surface") { activity.address() != null }
        val c = activity.address()!!
        c.next()
        waitFor("the states") { c.state.options[0] != null }
        c.pick(0, c.state.options[0]!!.single())
        waitFor("the LGAs") { c.state.options[1] != null }
        c.pick(1, c.state.options[1]!!.single())
        c.next()
        c.state.typed["directions"] = "Blue gate after the pharmacy"
        c.next()
        c.next()
        waitFor("the error") { c.state.errors["directions"] != null }

        assertEquals(AddressCaptureState.Stage.TYPED, c.state.stage)
        assertEquals("Blue gate after the pharmacy", c.state.typed["directions"])
        assertFalse(c.state.isBusy)
        assertEquals("the run is not ended", emptyList<String>(), recorder.events.toList())
    }

    @Test
    fun `an address step answered by a location step hands over to the location surface`() {
        declare(Manifest.permission.ACCESS_COARSE_LOCATION)
        onAdvance = {
            ok(view("step_a", """{"kind":"capture","capture":"location","toolId":"address_capture","requireAttestation":true}"""))
        }
        val controller = launch()
        val activity = controller.get()
        waitFor("the address surface") { activity.address() != null }
        val c = activity.address()!!
        assertTrue("with location declared, here-now is asked", c.state.asksHereNow)
        c.next()
        waitFor("the states") { c.state.options[0] != null }
        c.pick(0, c.state.options[0]!!.single())
        waitFor("the LGAs") { c.state.options[1] != null }
        c.pick(1, c.state.options[1]!!.single())
        c.next()
        c.state.typed["directions"] = "Blue gate after the pharmacy"
        c.next()
        assertEquals(AddressCaptureState.Stage.HERE_NOW, c.state.stage)
        c.state.hereNow = true
        c.next()
        c.next()
        waitFor("the location surface") { activity.read<Any?>("locationSpec") != null }
        assertNull(activity.address())
        assertTrue(JSONObject(requests.single { it.second.endsWith("/advance") }.third).getJSONObject("inputs").getBoolean("here_now"))
    }

    // ── Check-in and door: our screen before any system prompt (PR-3) ────────

    @Test
    fun `a check-in shows our screen first and asks for location only after Start`() {
        declare(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        currentView = view("step_c", """{"kind":"capture","capture":"check_in","toolId":"residency_digital"}""")
        val controller = launch()
        val activity = controller.get()
        waitFor("the check-in surface") { activity.read<Any?>("checkInState") != null }
        assertNull("no prompt before our screen", shadowOf(activity).lastRequestedPermission)

        AddressFlowSession::class.java.getDeclaredMethod("startCheckIn", String::class.java).apply { isAccessible = true }.invoke(activity.addressSession(), "residency_digital")
        waitFor("the consent") { requests.any { it.second.endsWith("/address/consents") } }
        // The prompt follows the consent's answer on the main thread: wait for it, not just the request.
        waitFor("the location prompt") { shadowOf(activity).lastRequestedPermission != null }
        val asked = shadowOf(activity).lastRequestedPermission
        assertNotNull(asked)
        assertTrue(asked!!.requestedPermissions.contains(Manifest.permission.ACCESS_FINE_LOCATION))
        assertEquals("address.check_in", JSONObject(requests.single { it.second.endsWith("/address/consents") }.third).getString("purpose"))
    }

    @Test
    fun `a check-in whose location is refused still goes on to the selfie`() {
        currentView = view("step_c", """{"kind":"capture","capture":"check_in","toolId":"residency_digital"}""")
        val controller = launch()
        val activity = controller.get()
        waitFor("the check-in surface") { activity.read<Any?>("checkInState") != null }
        AddressFlowSession::class.java.getDeclaredMethod("startCheckIn", String::class.java).apply { isAccessible = true }.invoke(activity.addressSession(), "residency_digital")
        waitFor("the selfie primer") { activity.read<Any?>("facePrimerView") != null }
        assertEquals(emptyList<String>(), recorder.events.toList())
    }

    @Test
    fun `door photos ask for the camera only after our screen, and record the door consent`() {
        currentView = view("step_d", """{"kind":"capture","capture":"door","toolId":"residency_digital"}""")
        val controller = launch()
        val activity = controller.get()
        waitFor("the door surface") { activity.read<Any?>("doorState") != null }
        assertNull("no prompt before our screen", shadowOf(activity).lastRequestedPermission)

        AddressFlowSession::class.java.getDeclaredMethod("startDoor").apply { isAccessible = true }.invoke(activity.addressSession())
        waitFor("the camera prompt, once the consent is on file") { shadowOf(activity).lastRequestedPermission != null }
        assertTrue(requests.any { it.second.endsWith("/address/consents") })
        assertTrue(shadowOf(activity).lastRequestedPermission!!.requestedPermissions.contains(Manifest.permission.CAMERA))
        assertEquals("address.door_capture", JSONObject(requests.single { it.second.endsWith("/address/consents") }.third).getString("purpose"))
    }

    @Test
    fun `the door screen makes no blurring claim, and its consent names the copy without one (A14, R13)`() {
        currentView = view("step_d", doorAction)
        val activity = launch().get()
        waitFor("the door surface") { activity.read<Any?>("doorState") != null }
        waitFor("the door copy on screen") {
            com.usesense.sdk.testing.ComposeSemantics.texts(activity.window.decorView).any { it.startsWith("Take one to three photos") }
        }
        val shown = com.usesense.sdk.testing.ComposeSemantics.texts(activity.window.decorView)
        assertTrue(shown.toString(), shown.none { it.contains("blur", ignoreCase = true) })
        assertTrue(DoorPhotoCapture.INTRO_TEXT.none { it.contains("blur", ignoreCase = true) })

        AddressFlowSession::class.java.getDeclaredMethod("startDoor").apply { isAccessible = true }.invoke(activity.addressSession())
        waitFor("the consent") { requests.any { it.second.endsWith("/address/consents") } }
        val consent = JSONObject(requests.single { it.second.endsWith("/address/consents") }.third)
        assertEquals("door_capture.v2", consent.getString("text_version"))
    }

    // ── Door photos: stored as frontage documents, then one advance ─────────

    private val doorAction = """{"kind":"capture","capture":"door","toolId":"residency_digital"}"""

    /** A door surface holding [count] real JPEGs taken "at the shutter", each with its burst. */
    private fun doorWithPhotos(activity: FlowsActivity, count: Int): com.usesense.sdk.ui.compose.screens.DoorScreenState {
        waitFor("the door surface") { activity.read<Any?>("doorState") != null }
        val state: com.usesense.sdk.ui.compose.screens.DoorScreenState = activity.read("doorState")
        val bursts: java.util.concurrent.ConcurrentHashMap<String, JSONObject> = activity.read("doorBursts")
        repeat(count) { i ->
            val file = FrontagePhoto.newCaptureFile(activity, "door")
            val bmp = android.graphics.Bitmap.createBitmap(2000, 1500, android.graphics.Bitmap.Config.ARGB_8888)
            file.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, it) }
            state.photos.add(com.usesense.sdk.ui.compose.screens.HeldPhoto(file, 1_764_000_000_000L + i * 5_000L))
            bursts[file.path] = HaaBurst.encode("burst_${i + 1}", listOf(LocationReading(6.5, 3.3, accuracyM = 9f, capturedAtMs = 1_764_000_000_200L)), endedAtMs = 1_764_000_010_000L)
        }
        state.stage = com.usesense.sdk.ui.compose.screens.DoorScreenState.Stage.REVIEW
        return state
    }

    private fun send(activity: FlowsActivity, state: com.usesense.sdk.ui.compose.screens.DoorScreenState) {
        AddressFlowSession::class.java.getDeclaredMethod("sendDoorPhotos", com.usesense.sdk.ui.compose.screens.DoorScreenState::class.java)
            .apply { isAccessible = true }.invoke(activity.addressSession(), state)
    }

    @Test
    fun `door photos are stored as frontage documents, then the step advances with their ids and bursts`() {
        currentView = view("step_d", doorAction)
        val activity = launch().get()
        val state = doorWithPhotos(activity, 2)
        val files = state.photos.map { it.file }
        send(activity, state)
        waitFor("the advance") { requests.any { it.second.endsWith("/advance") } }

        val uploads = requests.filter { it.second.substringBefore('?').endsWith("/documents") }
        assertEquals(2, uploads.size)
        uploads.forEach { (method, _, body) ->
            assertEquals("POST", method)
            val b = JSONObject(body)
            assertEquals("frontage", b.getString("documentType"))
            assertEquals("camera", b.getString("captureMethod"))
            assertEquals("single", b.getString("side"))
            assertEquals("image/jpeg", b.getString("mimeType"))
            val bytes = android.util.Base64.decode(b.getString("data"), android.util.Base64.DEFAULT)
            val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
            assertEquals("DR-17: 960 px on the long edge", 960, maxOf(o.outWidth, o.outHeight))
        }
        assertFalse("no multipart door route", requests.any { it.second.contains("door-captures") })
        assertTrue("local copies deleted after upload", files.none { it.exists() })

        val inputs = JSONObject(requests.single { it.second.endsWith("/advance") }.third).getJSONObject("inputs")
        assertEquals(setOf("capability", "photos"), inputs.keys().asSequence().toSet())
        assertEquals("photo", inputs.getString("capability"))
        val photos = inputs.getJSONArray("photos")
        // Two photos send at once (UPLOAD-v1), so which one the server numbered first can vary.
        assertEquals(setOf("doc_1", "doc_2"), (0 until photos.length()).map { photos.getJSONObject(it).getString("document_id") }.toSet())
        assertEquals("2025-11-24T16:00:05.000Z", photos.getJSONObject(1).getString("captured_at"))
        assertEquals("burst_1", photos.getJSONObject(0).getJSONObject("burst").getString("burst_id"))
        assertEquals(1, photos.getJSONObject(0).getJSONObject("burst").getJSONArray("readings").length())

        // The default advance returns the next step with no door checks: nothing is shown, the run moves on.
        waitFor("the door surface to go") { activity.read<Any?>("doorState") == null }
        assertEquals(emptyList<String>(), recorder.events.toList())
    }

    @Test
    fun `vision checks in the advance response are shown, and a retake is offered only while the step waits`() {
        currentView = view("step_d", doorAction)
        onAdvance = {
            ok(
                view("step_d", doorAction).trimEnd().removeSuffix("}") +
                    ""","door":{"outcome":"rejected","checks":{"frontage_vision":"fail"},"rescan_allowed":true}}""",
            )
        }
        val activity = launch().get()
        val state = doorWithPhotos(activity, 1)
        send(activity, state)
        waitFor("the result") { state.stage == com.usesense.sdk.ui.compose.screens.DoorScreenState.Stage.RESULT }
        assertTrue(state.resultText!!.contains("outside"))
        assertTrue(state.canRetake)
    }

    @Test
    fun `a failed upload keeps the photos for another try and never advances`() {
        currentView = view("step_d", doorAction)
        val activity = launch().get()
        server.dispatcher.let { inner ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.path.orEmpty().substringBefore('?').endsWith("/documents")) {
                        requests += Triple(request.method.orEmpty(), request.path.orEmpty(), "")
                        MockResponse().setResponseCode(500).setBody("""{"error":"boom"}""")
                    } else inner.dispatch(request)
            }
        }
        val state = doorWithPhotos(activity, 1)
        val file = state.photos.single().file
        send(activity, state)
        waitFor("the review again") { state.stage == com.usesense.sdk.ui.compose.screens.DoorScreenState.Stage.REVIEW && state.notice != null }
        assertTrue("the photo is kept for the retry", file.exists())
        assertFalse(requests.any { it.second.endsWith("/advance") })
    }

    @Test
    fun `with the camera refused the step goes on with no photo and camera_error`() {
        currentView = view("step_d", doorAction)
        val activity = launch().get()
        waitFor("the door surface") { activity.read<Any?>("doorState") != null }
        val state: com.usesense.sdk.ui.compose.screens.DoorScreenState = activity.read("doorState")
        AddressFlowSession::class.java.getDeclaredMethod("afterDoorPermissions").apply { isAccessible = true }.invoke(activity.addressSession())
        assertEquals("denied", state.cameraError)
        AddressFlowSession::class.java.getDeclaredMethod("continueDoorWithoutCamera", com.usesense.sdk.ui.compose.screens.DoorScreenState::class.java)
            .apply { isAccessible = true }.invoke(activity.addressSession(), state)
        waitFor("the advance") { requests.any { it.second.endsWith("/advance") } }
        val inputs = JSONObject(requests.single { it.second.endsWith("/advance") }.third).getJSONObject("inputs")
        assertEquals("""{"capability":"photo","photos":[],"camera_error":"denied"}""", inputs.toString())
        assertFalse(requests.any { it.second.endsWith("/documents") })
    }

    // ── Check-in in a run: exactly {burst, session_id}, result from check_in ─

    private val checkInAction = """{"kind":"capture","capture":"check_in","toolId":"residency_digital","window_id":"win_1"}"""

    private fun submitCheckIn(activity: FlowsActivity, burst: JSONObject) {
        waitFor("the check-in surface") { activity.read<Any?>("checkInState") != null }
        val state: com.usesense.sdk.ui.compose.screens.CheckInScreenState = activity.read("checkInState")
        AddressFlowSession::class.java.getDeclaredMethod(
            "submitCheckIn",
            com.usesense.sdk.ui.compose.screens.CheckInScreenState::class.java,
            JSONObject::class.java,
            com.usesense.sdk.UseSenseResult::class.java,
        ).apply { isAccessible = true }.invoke(activity.addressSession(), state, burst, com.usesense.sdk.UseSenseResult("ses_9", "enrollment", "idn_1", "APPROVE", "t"))
    }

    @Test
    fun `an in-run check-in advances with exactly the burst and session, and shows the server's check_in result`() {
        currentView = view("step_c", checkInAction)
        onAdvance = {
            ok(
                view("step_n", """{"kind":"capture","capture":"form","fields":["x"]}""").trimEnd().removeSuffix("}") +
                    ""","check_in":{"result":"counted","unit_date":"2026-12-01","message_key":"check_in.counted"}}""",
            )
        }
        val activity = launch().get()
        val burst = HaaBurst.encode("b_1", emptyList())
        submitCheckIn(activity, burst)
        val state: com.usesense.sdk.ui.compose.screens.CheckInScreenState = activity.read("checkInState")
        waitFor("the result") { state.stage == com.usesense.sdk.ui.compose.screens.CheckInScreenState.Stage.RESULT }
        assertEquals("Thanks. Your check-in counted.", state.resultText)
        assertTrue(state.resultGood)
        val inputs = JSONObject(requests.single { it.second.endsWith("/advance") }.third).getJSONObject("inputs")
        assertEquals("""{"burst":{"burst_id":"b_1","readings":[]},"session_id":"ses_9"}""", inputs.toString())
    }

    @Test
    fun `an in-run check-in with no check_in in the response moves straight on`() {
        currentView = view("step_c", checkInAction)
        val activity = launch().get()
        submitCheckIn(activity, HaaBurst.encode("b_1", emptyList()))
        waitFor("the check-in surface to go") { activity.read<Any?>("checkInState") == null }
        assertEquals(emptyList<String>(), recorder.events.toList())
    }

    @Test
    fun `an in-run check-in attaches a Play Integrity attestation over the run's nonce, burst and session (D1)`() {
        val nonce = "an_" + "B".repeat(43)
        val far = "2099-01-01T00:00:00Z"
        currentView = view("step_c", checkInAction.trimEnd().removeSuffix("}") + ""","checkInConfig":{"attestation_nonce":"$nonce","attestation_nonce_expires_at":"$far"}}""")
        val before = CheckInAttestation.tokenSource
        val asked = CopyOnWriteArrayList<String>()
        CheckInAttestation.tokenSource = { _, data -> asked += data; "pi.token" }
        try {
            val activity = launch().get()
            submitCheckIn(activity, HaaBurst.encode("b_1", emptyList()))
            waitFor("the advance") { requests.any { it.second.endsWith("/advance") } }
            val inputs = JSONObject(requests.single { it.second.endsWith("/advance") }.third).getJSONObject("inputs")
            assertEquals(setOf("burst", "session_id", "attestation"), inputs.keys().asSequence().toSet())
            assertEquals(
                """{"kind":"play_integrity","nonce":"$nonce","token":"pi.token","package_name":"${app.packageName}"}""",
                inputs.getJSONObject("attestation").toString(),
            )
            assertEquals(listOf("$nonce|b_1|ses_9|e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"), asked.toList())
        } finally {
            CheckInAttestation.tokenSource = before
        }
    }

    @Test
    fun `an expired in-run nonce is replaced by the newest one from the run, and no token still sends the check-in`() {
        val old = "an_" + "C".repeat(43)
        val fresh = "an_" + "D".repeat(43)
        currentView = view("step_c", checkInAction.trimEnd().removeSuffix("}") + ""","checkInConfig":{"attestation_nonce":"$old","attestation_nonce_expires_at":"2020-01-01T00:00:00Z"}}""")
        val before = CheckInAttestation.tokenSource
        val asked = CopyOnWriteArrayList<String>()
        CheckInAttestation.tokenSource = { _, data -> asked += data; "pi.token" }
        try {
            val activity = launch().get()
            waitFor("the check-in surface") { activity.read<Any?>("checkInState") != null }
            currentView = view("step_c", checkInAction.trimEnd().removeSuffix("}") + ""","checkInConfig":{"attestation_nonce":"$fresh","attestation_nonce_expires_at":"2099-01-01T00:00:00Z"}}""")
            submitCheckIn(activity, HaaBurst.encode("b_1", emptyList()))
            waitFor("the advance") { requests.any { it.second.endsWith("/advance") } }
            assertEquals(listOf("$fresh|b_1|ses_9|e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"), asked.toList())
            assertEquals(fresh, JSONObject(requests.single { it.second.endsWith("/advance") }.third).getJSONObject("inputs").getJSONObject("attestation").getString("nonce"))
        } finally {
            CheckInAttestation.tokenSource = before
        }
        // No token at all: the check-in goes without an attestation.
        requests.clear()
        CheckInAttestation.tokenSource = { _, _ -> null }
        try {
            currentView = view("step_c2", checkInAction.trimEnd().removeSuffix("}") + ""","checkInConfig":{"attestation_nonce":"$fresh","attestation_nonce_expires_at":"2099-01-01T00:00:00Z"}}""")
            val activity = launch().get()
            submitCheckIn(activity, HaaBurst.encode("b_2", emptyList()))
            waitFor("the advance") { requests.any { it.second.endsWith("/advance") } }
            val inputs = JSONObject(requests.single { it.second.endsWith("/advance") }.third).getJSONObject("inputs")
            assertEquals(setOf("burst", "session_id"), inputs.keys().asSequence().toSet())
        } finally {
            CheckInAttestation.tokenSource = before
        }
    }

    @Test
    fun `the in-run check-in screen says whose address and who asked, and nothing when neither is sent (R12)`() {
        currentView = view("step_c", checkInAction.trimEnd().removeSuffix("}") + ""","subject_address":{"area":"Ikeja","region":"Lagos"},"operator_name":"Acme Bank"}""")
        val activity = launch().get()
        waitFor("the check-in screen") { activity.read<Any?>("checkInState") != null }
        waitFor("the explanation") { com.usesense.sdk.testing.ComposeSemantics.texts(activity.window.decorView).any { it.startsWith("A check-in takes") } }
        val shown = com.usesense.sdk.testing.ComposeSemantics.texts(activity.window.decorView)
        assertTrue(shown.toString(), shown.contains("Address: Ikeja, Lagos") && shown.contains("Checked for: Acme Bank"))
    }

    @Test
    fun `the in-run check-in screen has no whose-address line when the server sends none`() {
        currentView = view("step_c", checkInAction.trimEnd().removeSuffix("}") + ""","subject_address":null,"operator_name":null}""")
        val activity = launch().get()
        waitFor("the check-in screen") { activity.read<Any?>("checkInState") != null }
        waitFor("the explanation") { com.usesense.sdk.testing.ComposeSemantics.texts(activity.window.decorView).any { it.startsWith("A check-in takes") } }
        val shown = com.usesense.sdk.testing.ComposeSemantics.texts(activity.window.decorView)
        assertTrue(shown.toString(), shown.none { it.startsWith("Address:") || it.startsWith("Checked for:") })
    }

    @Test
    fun `re-reading an expired nonce counts against the attestation deadline, and a slow read never holds the check-in (FS6)`() {
        val old = "an_" + "F".repeat(43)
        currentView = view("step_c", checkInAction.trimEnd().removeSuffix("}") + ""","checkInConfig":{"attestation_nonce":"$old","attestation_nonce_expires_at":"2020-01-01T00:00:00Z"}}""")
        val beforeSource = CheckInAttestation.tokenSource
        val beforeWait = CheckInAttestation.totalWaitMs
        CheckInAttestation.tokenSource = { _, _ -> "pi.token" }
        CheckInAttestation.totalWaitMs = 1_500L
        try {
            val activity = launch().get()
            waitFor("the check-in surface") { activity.read<Any?>("checkInState") != null }
            runReadDelayMs = 4_000L
            val started = System.currentTimeMillis()
            submitCheckIn(activity, HaaBurst.encode("b_1", emptyList()))
            waitFor("the advance") { requests.any { it.second.endsWith("/advance") } }
            assertTrue("held ${System.currentTimeMillis() - started} ms", System.currentTimeMillis() - started < 3_000L)
            val inputs = JSONObject(requests.single { it.second.endsWith("/advance") }.third).getJSONObject("inputs")
            assertEquals("no newer nonce in time: sent without an attestation", setOf("burst", "session_id"), inputs.keys().asSequence().toSet())
            // Let the slow read finish before the server shuts down.
            Thread.sleep(3_000L)
        } finally {
            runReadDelayMs = 0
            CheckInAttestation.tokenSource = beforeSource
            CheckInAttestation.totalWaitMs = beforeWait
        }
    }

    // ── FS2: the grant awaited, and refusals of one try ─────────────────────

    private fun startCheckInNow(activity: FlowsActivity) =
        AddressFlowSession::class.java.getDeclaredMethod("startCheckIn", String::class.java).apply { isAccessible = true }.invoke(activity.addressSession(), "residency_digital")

    @Test
    fun `a check-in waits for its consent to be on file, retries once, then says so and stays (FS2)`() {
        declare(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        consentStatus = 500
        currentView = view("step_c", checkInAction)
        val activity = launch().get()
        waitFor("the check-in surface") { activity.read<Any?>("checkInState") != null }
        val state: com.usesense.sdk.ui.compose.screens.CheckInScreenState = activity.read("checkInState")
        startCheckInNow(activity)
        waitFor("the notice") { state.notice != null }
        assertEquals(HaaRefusal.CONSENT_FAILED, state.notice)
        assertEquals("one try and one retry", 2, requests.count { it.second.endsWith("/address/consents") })
        assertNull("no system prompt without the grant", shadowOf(activity).lastRequestedPermission)
        assertEquals(com.usesense.sdk.ui.compose.screens.CheckInScreenState.Stage.INTRO, state.stage)
        assertFalse(state.busy)
        assertEquals(emptyList<String>(), recorder.events.toList())

        consentStatus = 204
        startCheckInNow(activity)
        waitFor("the location prompt after the grant") { shadowOf(activity).lastRequestedPermission != null }
    }

    @Test
    fun `a check-in refused for this try re-reads the run and stays on the step with the reason (FS2)`() {
        for ((status, code) in listOf(403 to "consent_required", 422 to "session_invalid", 409 to "session_used")) {
            requests.clear()
            recorder.events.clear()
            currentView = view("step_c", checkInAction)
            onAdvance = { MockResponse().setResponseCode(status).setBody("""{"error":"refused","code":"$code"}""") }
            val activity = launch().get()
            submitCheckIn(activity, HaaBurst.encode("b_1", emptyList()))
            val state: com.usesense.sdk.ui.compose.screens.CheckInScreenState = activity.read("checkInState")
            waitFor("the notice for $code") { state.notice != null }
            assertEquals(code, HaaRefusal.checkInText(code), state.notice)
            assertEquals(com.usesense.sdk.ui.compose.screens.CheckInScreenState.Stage.INTRO, state.stage)
            assertTrue("the run was read again", requests.count { it.first == "GET" && it.second.contains("/flow-runs/fr_1") && !it.second.contains("/address/") } >= 2)
            assertEquals("the run is not ended for $code", emptyList<String>(), recorder.events.toList())
            assertFalse(activity.isFinishing)
        }
    }

    @Test
    fun `door photos refused for this try stay on the step with the reason, keeping the photos (FS2)`() {
        currentView = view("step_d", doorAction)
        onAdvance = { MockResponse().setResponseCode(403).setBody("""{"error":"no grant","code":"consent_required"}""") }
        val activity = launch().get()
        val state = doorWithPhotos(activity, 1)
        send(activity, state)
        waitFor("the notice") { state.notice != null }
        assertEquals(HaaRefusal.doorText("consent_required"), state.notice)
        assertEquals(com.usesense.sdk.ui.compose.screens.DoorScreenState.Stage.REVIEW, state.stage)
        assertEquals(1, state.photos.size)
        assertEquals(emptyList<String>(), recorder.events.toList())
    }

    // ── SDK-35: an unannounced check-in in a run ─────────────────────────────

    @Test
    fun `an unannounced check-in shows a 20-minute countdown from first showing and starts nothing after it (SDK-35)`() {
        com.usesense.sdk.address.ObservationStore(app).clearAll()
        val t0 = java.time.Instant.parse("2026-12-02T18:00:00Z").toEpochMilli()
        var now = t0
        com.usesense.sdk.address.UnannouncedCheckIn.clock = { now }
        try {
            currentView = view(
                "step_u",
                """{"kind":"capture","capture":"check_in","toolId":"residency_digital","window_id":"win_u",
                   "checkInConfig":{"unannounced":true,"expires_at":"2026-12-02T18:10:00Z"}}""",
            )
            val activity = launch().get()
            waitFor("the check-in surface") { activity.read<Any?>("checkInState") != null }
            val state: com.usesense.sdk.ui.compose.screens.CheckInScreenState = activity.read("checkInState")
            // Opened 10 minutes before the check-in expires: the countdown stops at the expiry.
            assertEquals(t0 + 10 * 60_000L, state.countdownDeadlineMs)
            waitFor("the countdown") { com.usesense.sdk.testing.ComposeSemantics.texts(activity.window.decorView).contains("You have 10:00 to check in.") }

            now = t0 + 10 * 60_000L
            startCheckInNow(activity)
            assertEquals(com.usesense.sdk.address.UnannouncedCheckIn.EXPIRED_TEXT, state.notice)
            assertFalse(state.busy)
            assertTrue("no consent after the countdown", requests.none { it.second.endsWith("/address/consents") })

            now = t0 + 9 * 60_000L
            startCheckInNow(activity)
            waitFor("the consent inside the countdown") { requests.any { it.second.endsWith("/address/consents") } }
        } finally {
            com.usesense.sdk.address.UnannouncedCheckIn.clock = { System.currentTimeMillis() }
        }
    }

    @Test
    fun `a check-in that is not unannounced has no countdown`() {
        currentView = view("step_c", """{"kind":"capture","capture":"check_in","toolId":"residency_digital","checkInConfig":{"unannounced":false}}""")
        val activity = launch().get()
        waitFor("the check-in surface") { activity.read<Any?>("checkInState") != null }
        assertNull(activity.read<com.usesense.sdk.ui.compose.screens.CheckInScreenState>("checkInState").countdownDeadlineMs)
    }
}
