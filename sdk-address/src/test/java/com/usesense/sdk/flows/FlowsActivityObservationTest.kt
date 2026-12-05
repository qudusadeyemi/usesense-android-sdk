package com.usesense.sdk.flows

import android.app.Activity
import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.usesense.sdk.address.AndroidObservationPlatform
import com.usesense.sdk.address.ObservationSetupActivity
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The `observation` action in the real runner: announced only when the
 * phone and app can observe, rendered by the setup screen, and handed back
 * to the host as `pending` / `awaiting_observation` (SDK-39).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FlowsActivityObservationTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer
    private val paths = CopyOnWriteArrayList<String>()
    private val results = CopyOnWriteArrayList<FlowRunResult>()
    private val errors = CopyOnWriteArrayList<FlowError>()

    private val observationView = """
        {"flowRun":{"id":"fr_1","state":"in_progress","outcome":null,"cursorStepId":"step_o","environment":"sandbox",
          "pendingAction":{"kind":"capture","capture":"observation","step_id":"step_o","window_id":"c0000000-0000-4000-8000-000000000001",
            "observationConfig":{"profile":"home","routes":["passive","check_in"],"background_ready":true,
              "consent_texts":{"background_location":{"text_version":"bg.v1","screen_id":"s1"}},
              "explain":{"headline_key":"h","body_key":"b","stop_key":"s"},"unannounced_check_in":false,"check_in":{}}}},
         "branding":null}
    """.trimIndent()

    @Before
    fun setUp() {
        org.robolectric.shadows.ShadowChoreographer.setPaused(true)
        org.robolectric.shadows.ShadowChoreographer.setFrameDelay(java.time.Duration.ofMillis(16))
        AndroidObservationPlatform.playServicesOverride = true
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    paths += request.path.orEmpty()
                    return MockResponse().setResponseCode(200).setBody(observationView)
                }
            }
            start()
        }
    }

    @After
    fun tearDown() {
        AndroidObservationPlatform.playServicesOverride = null
        UseSenseFlows.pendingOptions = null
        UseSenseFlows.pendingCallback = null
        ObservationSetupActivity.current = null
        server.shutdown()
    }

    private fun declare(vararg permissions: String) {
        shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).requestedPermissions = arrayOf(*permissions)
    }

    private fun launch(): FlowsActivity {
        registerAddressModule()
        UseSenseFlows.pendingOptions = RunFlowOptions("fr_1", "tok", server.url("/").toString().trimEnd('/'))
        UseSenseFlows.pendingCallback = object : FlowsCallback {
            override fun onResult(result: FlowRunResult) { results += result }
            override fun onError(error: FlowError) { errors += error }
        }
        return Robolectric.buildActivity(FlowsActivity::class.java).setup().get()
    }

    private fun waitFor(what: String, done: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16))
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for $what; paths=$paths")
            Thread.sleep(10)
        }
    }

    @Test
    fun `the observation action decodes its config`() {
        val a = AddressActions.decode(JSONObject(observationView).getJSONObject("flowRun").getJSONObject("pendingAction")) as AddressAction.Observation
        assertEquals("step_o", a.stepId)
        assertEquals("c0000000-0000-4000-8000-000000000001", a.windowId)
        assertTrue(a.config.passiveOffered)
        assertEquals("bg.v1", a.config.backgroundConsentVersion)
        assertEquals(null, a.config.unannouncedSlotHours)
        assertFalse(ObservationActionConfig.decode(JSONObject().put("routes", org.json.JSONArray().put("passive"))).passiveOffered)
    }

    @Test
    fun `observation is announced with its radio capabilities, and setup done hands back pending awaiting_observation`() {
        declare("android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_BACKGROUND_LOCATION", "android.permission.ACCESS_WIFI_STATE")
        val runner = launch()
        waitFor("the setup screen") { shadowOf(runner).peekNextStartedActivityForResult() != null }
        assertTrue(paths.first().contains("residency_observation_v1"))
        val started = shadowOf(runner).nextStartedActivityForResult
        assertEquals(ObservationSetupActivity::class.java.name, started.intent.component!!.className)
        assertNotNull("the run token is handed over in memory, not in the intent", ObservationSetupActivity.current)
        assertTrue(started.intent.extras?.keySet().orEmpty().isEmpty())
        shadowOf(runner).receiveResult(started.intent, Activity.RESULT_OK, null)
        waitFor("the result") { results.isNotEmpty() }
        assertEquals(FlowRunState.PENDING, results.single().state)
        assertEquals(FlowRunResult.AWAITING_OBSERVATION, results.single().pendingReason)
        assertEquals(null, results.single().outcome)
        assertTrue(runner.isFinishing)
    }

    @Test
    fun `a setup that lost its hand-over makes the runner read the run again, not cancel it`() {
        declare("android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_BACKGROUND_LOCATION")
        val runner = launch()
        waitFor("the setup screen") { shadowOf(runner).peekNextStartedActivityForResult() != null }
        val started = shadowOf(runner).nextStartedActivityForResult
        val reads = paths.count { it.startsWith("/v1/sdk/flow-runs/fr_1?") }
        shadowOf(runner).receiveResult(started.intent, ObservationSetupActivity.RESULT_RELOAD, null)
        waitFor("the run read again") { paths.count { it.startsWith("/v1/sdk/flow-runs/fr_1?") } > reads }
        assertTrue("no cancel", paths.none { it.contains("cancel") })
        assertTrue(errors.isEmpty())
        assertTrue(results.isEmpty())
    }

    @Test
    fun `an app that removed background location does not announce observation`() {
        declare("android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION")
        launch()
        waitFor("the run read") { paths.isNotEmpty() }
        assertFalse(paths.first().contains("residency_observation_v1"))
        assertTrue("location is still announced", paths.first().contains("location_v1"))
    }
}
