package com.usesense.sdk.flows

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import com.usesense.sdk.ui.compose.screens.FormState
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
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
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The location step in the real runner Activity, against a mock server:
 * what survives a recreated runner, what does not carry from one step to the
 * next, and what the person is shown when something cannot work.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FlowsActivityLocationTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer
    private val requests = CopyOnWriteArrayList<Pair<String, String>>()

    /** What the next POST /advance answers with. */
    @Volatile private var onAdvance: () -> MockResponse = { ok(locationView("step_a")) }

    /** What GET returns. */
    @Volatile private var currentView: String = ""

    private fun ok(body: String) = MockResponse().setResponseCode(200).setBody(body)

    private fun locationView(stepId: String, photo: Boolean = true) = """
        {"flowRun":{"id":"fr_1","state":"in_progress","outcome":null,"cursorStepId":"$stepId",
          "environment":"sandbox","pendingAction":{"kind":"capture","capture":"location",
            "toolId":"address_capture","locationRung":"at_the_door","requireFrontagePhoto":$photo,
            "descriptorFields":[{"key":"street_name","type":"text","label":"Street","required":false}]}},
         "branding":null}
    """.trimIndent()

    private fun formView(stepId: String) = """
        {"flowRun":{"id":"fr_1","state":"in_progress","outcome":null,"cursorStepId":"$stepId",
          "environment":"sandbox","pendingAction":{"kind":"capture","capture":"form",
            "fields":[{"key":"street_name","type":"text","label":"Street","required":false}]}},
         "branding":null}
    """.trimIndent()

    @Before
    fun setUp() {
        // The runner's loading screen animates forever. With frames running
        // freely, idling the main looper would never return, so frames are
        // paused and stepped one at a time by settle(). They cannot simply
        // stay paused: a view traversal that never runs leaves its sync
        // barrier on the main queue, and ordinary Handler messages (location
        // callbacks among them) would never be delivered.
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(java.time.Duration.ofMillis(16))
        (FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }.get(null) as MutableMap<*, *>).clear()
        currentView = locationView("step_a")
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty().substringBefore('?')
                    requests += path to request.body.readUtf8()
                    return when {
                        path.endsWith("/advance") -> onAdvance()
                        path.endsWith("/documents") ->
                            ok("""{"document_id":"doc_front","status":"uploaded"}""")
                        else -> ok(currentView)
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
        shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).requestedPermissions =
            arrayOf(*permissions)
    }

    private fun launch(): ActivityController<FlowsActivity> {
        registerAddressModule()
        UseSenseFlows.pendingOptions = RunFlowOptions("fr_1", "tok", server.url("/").toString().trimEnd('/'))
        UseSenseFlows.pendingCallback = recorder
        return Robolectric.buildActivity(FlowsActivity::class.java).setup()
    }

    /**
     * What the system does when it recreates the runner: save its state,
     * destroy it without finishing it, and build a new instance from the state.
     */
    private fun recreate(controller: ActivityController<FlowsActivity>): ActivityController<FlowsActivity> {
        val state = android.os.Bundle()
        controller.pause().stop().saveInstanceState(state).destroy()
        assertFalse(controller.get().isFinishing)
        return Robolectric.buildActivity(FlowsActivity::class.java).setup(state)
    }

    /** Runs what is due on the main looper, including one frame. */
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

    private fun FlowsActivity.write(name: String, value: Any?) =
        writeRunner(name, value)

    /** A method of the address session (the location step), else of the runner (the core form). */
    private fun FlowsActivity.call(name: String) {
        val inSession = AddressFlowSession::class.java.declaredMethods.firstOrNull { it.name == name && it.parameterCount == 0 }
        if (inSession != null) {
            inSession.apply { isAccessible = true }.invoke(addressSession())
        } else {
            FlowsActivity::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(this)
        }
    }

    private fun FlowsActivity.form(): FormState? = read("formState")
    private fun FlowsActivity.formKey(): String? = read("formKey")

    private fun ActivityController<FlowsActivity>.awaitSurface(key: String): FlowsActivity {
        waitFor("the surface $key") { get().form() != null && get().formKey() == key }
        return get()
    }

    // ── Recreation ───────────────────────────────────────────────────────────

    @Test
    fun `typed values, the held fix and the uploaded photo survive a recreated runner`() {
        declare(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val controller = launch()
        val first = controller.awaitSurface("location:step_a")
        first.form()!!.values["street_name"] = "Adeola Odeku Street"
        val fix = LocationFix(6.4281, 3.4219, 24f)
        first.write("locationFix", fix)
        first.write("locationFixHeldAtMs", SystemClock.elapsedRealtime())
        first.write("frontageDocumentId", "doc_1")

        val second = recreate(controller).awaitSurface("location:step_a")

        assertNotSame(first, second)
        assertEquals("Adeola Odeku Street", second.form()!!.values["street_name"])
        assertEquals(fix, second.read<LocationFix?>("locationFix"))
        assertEquals("doc_1", second.read<String?>("frontageDocumentId"))
        assertEquals("Photo added", second.form()!!.secondaryAction!!.title)
        assertTrue(second.form()!!.statusLine!!.startsWith("Location found"))
        assertEquals("a recreation reports nothing to the host", emptyList<String>(), recorder.events.toList())
    }

    @Test
    fun `a photo taken while the runner was recreated is uploaded when the surface is back`() {
        val controller = launch()
        val first = controller.awaitSurface("location:step_a")

        // The person opens the camera app.
        first.call("launchFrontageCamera")
        val started = shadowOf(first).nextStartedActivityForResult
        assertNotNull("the camera app was launched", started)
        val file: File = first.read("frontageCaptureFile")
        // The camera app writes the photo, and meanwhile the runner is recreated.
        val frame = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        file.outputStream().use { frame.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        val second = recreate(controller).get()
        assertNotSame(first, second)
        assertEquals("the capture path is restored", file.path, second.read<File?>("frontageCaptureFile")?.path)

        // The result arrives before the run has been read again: no surface yet.
        second.activityResultRegistry.dispatchResult(started.requestCode, Activity.RESULT_OK, Intent())
        assertTrue("the photo is held, not dropped", file.exists())

        waitFor("the photo upload") { second.read<String?>("frontageDocumentId") == "doc_front" }
        val upload = JSONObject(requests.single { it.first.endsWith("/documents") }.second)
        assertEquals("frontage", upload.getString("documentType"))
        assertEquals("camera", upload.getString("captureMethod"))
        assertEquals("single", upload.getString("side"))
        assertEquals("image/jpeg", upload.getString("mimeType"))
        // UPLOAD-v1: the inline card shows the photo, finished, in place of the row.
        val card = second.form()!!.upload!!
        assertEquals(com.usesense.sdk.upload.UploadState.Done, card.item!!.state.value)
        assertFalse("its file is removed once uploaded", file.exists())
        assertNull(second.read<Any?>("pendingFrontage"))
    }

    @Test
    fun `backing out of the camera removes only that capture file`() {
        val controller = launch()
        val activity = controller.awaitSurface("location:step_a")
        activity.call("launchFrontageCamera")
        val started = shadowOf(activity).nextStartedActivityForResult
        val file: File = activity.read("frontageCaptureFile")
        val other = File(file.parentFile, "frontage-other.jpg").apply { writeBytes(byteArrayOf(1)) }

        activity.activityResultRegistry.dispatchResult(started.requestCode, Activity.RESULT_CANCELED, null)
        settle()

        assertFalse(file.exists())
        assertTrue(other.exists())
        assertEquals("Add a photo of the building", activity.form()!!.secondaryAction!!.title)
        assertTrue(requests.none { it.first.endsWith("/documents") })
    }

    // ── One surface per step ─────────────────────────────────────────────────

    @Test
    fun `location then form then location each get a fresh surface and fresh state`() {
        val controller = launch()
        val activity = controller.awaitSurface("location:step_a")
        val locationForm = activity.form()!!
        locationForm.values["street_name"] = "First Street"
        activity.write("frontageDocumentId", "doc_a")

        // Location step -> form step.
        onAdvance = { ok(formView("step_b")) }
        activity.call("submitLocation")
        controller.awaitSurface("form:step_b")
        val plainForm = activity.form()!!
        assertNotSame(locationForm, plainForm)
        assertNull("the form does not inherit the location step's value", plainForm.values["street_name"])
        assertNull(plainForm.statusLine)
        assertNull(plainForm.secondaryAction)
        assertNull("the location step's state is gone", activity.read<Any?>("locationSpec"))
        assertNull(activity.read<String?>("frontageDocumentId"))
        val sent = JSONObject(requests.last { it.first.endsWith("/advance") }.second).getJSONObject("inputs")
        assertEquals("doc_a", sent.getString("frontage_document_id"))
        assertEquals("spoken_description", sent.getString("rung"))
        assertFalse(sent.has("latitude"))

        // Form step -> location step.
        plainForm.values["street_name"] = "Second Street"
        onAdvance = { ok(locationView("step_c")) }
        activity.call("submitForm")
        controller.awaitSurface("location:step_c")
        val secondLocation = activity.form()!!
        assertNotSame(plainForm, secondLocation)
        assertNull(secondLocation.values["street_name"])
        assertNull(activity.read<LocationFix?>("locationFix"))
        assertNull(activity.read<String?>("frontageDocumentId"))
        assertEquals("Add a photo of the building", secondLocation.secondaryAction!!.title)
    }

    @Test
    fun `two location steps in a row do not share a fix, a photo or typed values`() {
        val controller = launch()
        val activity = controller.awaitSurface("location:step_a")
        val firstForm = activity.form()!!
        firstForm.values["street_name"] = "First Street"
        activity.write("locationFix", LocationFix(6.4281, 3.4219, 24f))
        activity.write("locationFixHeldAtMs", SystemClock.elapsedRealtime())
        activity.write("frontageDocumentId", "doc_a")

        onAdvance = { ok(locationView("step_b")) }
        activity.call("submitLocation")
        controller.awaitSurface("location:step_b")

        val sent = JSONObject(requests.last { it.first.endsWith("/advance") }.second).getJSONObject("inputs")
        assertEquals(6.4281, sent.getDouble("latitude"), 0.0)
        assertEquals(false, sent.getBoolean("attested"))
        assertEquals("at_the_door", sent.getString("rung"))
        assertNotSame(firstForm, activity.form())
        assertNull(activity.form()!!.values["street_name"])
        assertNull("the second step takes its own fix", activity.read<LocationFix?>("locationFix"))
        assertNull("the second step takes its own photo", activity.read<String?>("frontageDocumentId"))
    }

    @Test
    fun `two form steps in a row each render their own form`() {
        currentView = formView("step_a")
        val controller = launch()
        val activity = controller.awaitSurface("form:step_a")
        val first = activity.form()!!
        first.values["street_name"] = "First Street"

        onAdvance = { ok(formView("step_b")) }
        activity.call("submitForm")
        controller.awaitSurface("form:step_b")

        assertNotSame(first, activity.form())
        assertNull(activity.form()!!.values["street_name"])
    }

    // ── Errors and dead ends ─────────────────────────────────────────────────

    @Test
    fun `a server invalid_input on a key the form does not show is shown, and the form is kept`() {
        val controller = launch()
        val activity = controller.awaitSurface("location:step_a")
        val form = activity.form()!!
        form.values["street_name"] = "First Street"
        onAdvance = {
            MockResponse().setResponseCode(422).setBody(
                """{"error":"Invalid input","code":"invalid_input",
                    "details":{"errors":[{"field_key":"frontage_document_id","message":"That photo could not be used."}]}}""",
            )
        }

        activity.call("submitLocation")
        waitFor("the error") { form.notice != null }

        assertEquals("That photo could not be used.", form.notice)
        assertEquals(form, activity.form())
        assertEquals("First Street", form.values["street_name"])
        assertFalse(form.isBusy)
        assertEquals("the run is not ended", emptyList<String>(), recorder.events.toList())
    }

    @Test
    fun `an app that declares no location permission is shown no dead button`() {
        // The server should never send the step to such an app (the runner
        // does not announce location_v1). If it does, the person can still
        // continue and is not offered a prompt that cannot appear.
        val controller = launch()
        val activity = controller.awaitSurface("location:step_a")

        // address_capture_v1 needs no permission; nothing that needs location is announced.
        assertEquals("device_signals_v1,address_capture_v1,agent_visit_v1", requests.first().let { server.takeRequest().requestUrl!!.queryParameter("caps") })
        val form = activity.form()!!
        assertTrue(form.statusLine!!.contains("still continue"))
        assertNull(form.statusAction)
    }

    @Test
    fun `an app that declares the permissions is asked in context and announces the capability`() {
        declare(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val controller = launch()
        val activity = controller.awaitSurface("location:step_a")

        // The test device has no camera, so check_in_v1 and door_photo_v1 are not announced.
        assertEquals("device_signals_v1,location_v1,address_capture_v1,agent_visit_v1", server.takeRequest().requestUrl!!.queryParameter("caps"))
        val form = activity.form()!!
        assertTrue(form.statusLine!!.contains("confirm this address"))
        assertEquals("Share my location", form.statusAction!!.title)
    }

    @Test
    fun `leaving the screen stops the burst and coming back restarts it`() {
        declare(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val manager = app.getSystemService(android.content.Context.LOCATION_SERVICE) as android.location.LocationManager
        shadowOf(manager).setProviderEnabled(android.location.LocationManager.GPS_PROVIDER, true)
        val listening = { shadowOf(manager).getLocationRequests(android.location.LocationManager.GPS_PROVIDER).isNotEmpty() }
        val controller = launch()
        controller.awaitSurface("location:step_a")
        assertTrue("the burst runs while the step is on screen", listening())

        controller.pause().stop()
        assertFalse("no listener in the background", listening())

        controller.start().resume()
        assertTrue("still waiting for a fix, so it starts again", listening())

        controller.pause().stop().destroy()
        assertFalse(listening())
    }

    @Test
    fun `a fix held for more than two minutes is taken again before it is submitted`() {
        declare(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val manager = app.getSystemService(android.content.Context.LOCATION_SERVICE) as android.location.LocationManager
        shadowOf(manager).setProviderEnabled(android.location.LocationManager.GPS_PROVIDER, true)
        val controller = launch()
        val activity = controller.awaitSurface("location:step_a")
        // The person left the form open: the fix in hand is 121 seconds old.
        activity.write("locationFix", LocationFix(6.0, 3.0, 20f))
        activity.write("locationFixHeldAtMs", SystemClock.elapsedRealtime() - 121_000L)
        onAdvance = { ok(formView("step_b")) }

        activity.call("submitLocation")
        settle()

        assertTrue("the stale fix is not sent", requests.none { it.first.endsWith("/advance") })
        assertNull(activity.read<LocationFix?>("locationFix"))
        assertTrue(activity.form()!!.isBusy)

        // The new burst answers: the submit goes out with the fresh position.
        shadowOf(manager).simulateLocation(
            android.location.Location(android.location.LocationManager.GPS_PROVIDER).apply {
                latitude = 6.4281
                longitude = 3.4219
                accuracy = 15f
                time = System.currentTimeMillis()
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
            },
        )
        settle()
        controller.awaitSurface("form:step_b")
        val sent = JSONObject(requests.single { it.first.endsWith("/advance") }.second).getJSONObject("inputs")
        assertEquals(6.4281, sent.getDouble("latitude"), 0.0)
        assertEquals(15, sent.getInt("accuracy_m"))
    }

    @Test
    fun `a stale fix that cannot be retaken in time is dropped, and the step still advances`() {
        declare(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val manager = app.getSystemService(android.content.Context.LOCATION_SERVICE) as android.location.LocationManager
        shadowOf(manager).setProviderEnabled(android.location.LocationManager.GPS_PROVIDER, true)
        val controller = launch()
        val activity = controller.awaitSurface("location:step_a")
        activity.write("locationFix", LocationFix(6.0, 3.0, 20f))
        activity.write("locationFixHeldAtMs", SystemClock.elapsedRealtime() - 121_000L)
        onAdvance = { ok(formView("step_b")) }

        activity.call("submitLocation")
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(10))
        controller.awaitSurface("form:step_b")

        val sent = JSONObject(requests.single { it.first.endsWith("/advance") }.second).getJSONObject("inputs")
        assertFalse(sent.has("latitude"))
        assertEquals("spoken_description", sent.getString("rung"))
    }

    @Test
    fun `a runner recreated after its process died closes quietly and leaves no capture file`() {
        // The host's callback died with the process, so there is nothing to
        // report to. Documented in the README; the run can be resumed.
        val leftover = FrontagePhoto.newCaptureFile(app)
        UseSenseFlows.pendingOptions = null
        UseSenseFlows.pendingCallback = null

        val controller = Robolectric.buildActivity(FlowsActivity::class.java).create(android.os.Bundle())

        assertTrue(controller.get().isFinishing)
        assertFalse(leftover.exists())
        assertEquals(emptyList<String>(), recorder.events.toList())
        controller.destroy()
    }
}
