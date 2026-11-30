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
                        bare.endsWith("/address/consents") -> MockResponse().setResponseCode(204)
                        bare.endsWith("/address/profiles/NG") -> ok(
                            """{"country":"NG","profile":{"country":"NG","levels":[{"level":1,"label":"State","input":"picked"},
                               {"level":2,"label":"LGA","input":"picked"}],"fields":["street","area","directions"],"postcode":null,
                               "sanity_rules":{},"attributions":[{"text":"geoBoundaries"}]}}""",
                        )
                        bare.endsWith("/address/regions") && path.contains("parent=") ->
                            ok("""{"regions":[{"id":"NG-LA-ikeja","name":"Ikeja","level":2,"parent":"NG-LA","has_children":false}]}""")
                        bare.endsWith("/address/regions") ->
                            ok("""{"regions":[{"id":"NG-LA","name":"Lagos","level":1,"parent":null,"has_children":true}]}""")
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
        shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).requestedPermissions = arrayOf(*permissions)
    }

    private fun launch(): ActivityController<FlowsActivity> {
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
        FlowsActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this) as T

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

        FlowsActivity::class.java.getDeclaredMethod("startCheckIn", String::class.java).apply { isAccessible = true }.invoke(activity, "residency_digital")
        waitFor("the consent") { requests.any { it.second.endsWith("/address/consents") } }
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
        FlowsActivity::class.java.getDeclaredMethod("startCheckIn", String::class.java).apply { isAccessible = true }.invoke(activity, "residency_digital")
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

        FlowsActivity::class.java.getDeclaredMethod("startDoor").apply { isAccessible = true }.invoke(activity)
        waitFor("the consent") { requests.any { it.second.endsWith("/address/consents") } }
        assertTrue(shadowOf(activity).lastRequestedPermission!!.requestedPermissions.contains(Manifest.permission.CAMERA))
        assertEquals("address.door_capture", JSONObject(requests.single { it.second.endsWith("/address/consents") }.third).getString("purpose"))
    }
}
