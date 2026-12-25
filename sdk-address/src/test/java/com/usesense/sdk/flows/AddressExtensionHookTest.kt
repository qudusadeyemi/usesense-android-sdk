package com.usesense.sdk.flows

import android.Manifest
import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.usesense.sdk.address.AddressCheck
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The hook between the core runner and this module: without the module
 * registered an address step is unsupported and nothing of Human at Address
 * is announced; registered, the module renders it and announces its kinds.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AddressExtensionHookTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer
    private val requests = CopyOnWriteArrayList<String>()

    private val addressAction = """{"kind":"capture","capture":"address","toolId":"address_capture",
        "addressConfig":{"place_type":"home","countries":["NG"],"entry_modes":["typed"]}}"""

    private val haaCapabilities = listOf(
        LocationCapture.CAPABILITY,
        AddressCapture.CAPABILITY,
        VisitCapture.CAPABILITY,
        CheckInCapture.CAPABILITY,
        DoorPhotoCapture.CAPABILITY,
    )

    private fun view(action: String) = """
        {"flowRun":{"id":"fr_1","state":"in_progress","outcome":null,"cursorStepId":"step_a",
          "environment":"sandbox","pendingAction":$action},"branding":null}
    """.trimIndent()

    @Before
    fun setUp() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(java.time.Duration.ofMillis(16))
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests += request.path.orEmpty()
                    val bare = request.path.orEmpty().substringBefore('?')
                    return when {
                        bare.endsWith("/address/profiles/NG") -> MockResponse().setBody(
                            """{"country":"NG","profile":{"country":"NG","levels":[{"level":1,"label":"State","input":"picked"}],
                               "fields":["street"],"postcode":null,"sanity_rules":{},"attributions":[]}}""",
                        )
                        else -> MockResponse().setBody(view(addressAction))
                    }
                }
            }
            start()
        }
        // The phone can locate, photograph the door and be checked in on (background
        // observation also needs Play services, which Robolectric does not have).
        shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).requestedPermissions =
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        shadowOf(app.packageManager).setSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA, true)
        shadowOf(app.packageManager).setSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_FRONT, true)
    }

    @After
    fun tearDown() {
        UseSenseFlows.pendingOptions = null
        UseSenseFlows.pendingCallback = null
        // Other tests in this JVM expect the module registered.
        registerAddressModule()
        server.shutdown()
    }

    private val events = CopyOnWriteArrayList<String>()

    private fun launch(): FlowsActivity {
        UseSenseFlows.pendingOptions = RunFlowOptions("fr_1", "tok", server.url("/").toString().trimEnd('/'))
        UseSenseFlows.pendingCallback = object : FlowsCallback {
            override fun onResult(result: FlowRunResult) { events += "result" }
            override fun onError(error: FlowError) { events += "error:${error.code}" }
        }
        return Robolectric.buildActivity(FlowsActivity::class.java).setup().get()
    }

    private fun waitFor(what: String, done: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16))
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for $what; requests=$requests events=$events")
            Thread.sleep(10)
        }
    }

    private fun caps(): List<String> = requests.first { it.contains("caps=") }.substringAfter("caps=").split(",")

    @Suppress("UNCHECKED_CAST")
    private fun <T> FlowsActivity.coreField(name: String): T? =
        FlowsActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this) as T?

    @Test
    fun `without the module an address action decodes as unsupported, exactly as before Human at Address`() {
        FlowRunnerExtensions.unregister(AddressFlowExtension)
        val action = PendingAction.decode(JSONObject(addressAction))
        assertEquals(PendingAction.Unsupported("capture:address", "Unknown capture variant: address"), action)
        for (capture in listOf("location", "check_in", "door", "observation", "visit")) {
            val a = PendingAction.decode(JSONObject("""{"kind":"capture","capture":"$capture"}"""))
            assertEquals("capture:$capture", (a as PendingAction.Unsupported).kind)
        }
        assertTrue(PendingAction.decode(JSONObject("""{"kind":"observation"}""")) is PendingAction.Unsupported)
    }

    @Test
    fun `registered, every address kind decodes as the module's action`() {
        AddressCheck.register()
        AddressCheck.register()
        assertEquals("registering twice keeps one", 1, FlowRunnerExtensions.all().count { it === AddressFlowExtension })
        val action = PendingAction.decode(JSONObject(addressAction))
        assertTrue(action is PendingAction.Extension)
        assertEquals("address", (action as PendingAction.Extension).kind)
        assertTrue(AddressActions.decode(action) is AddressAction.CaptureAddress)
        val top = PendingAction.decode(JSONObject("""{"kind":"observation","window_id":"w"}"""))
        assertTrue(AddressActions.decode(top as PendingAction.Extension) is AddressAction.Observation)
    }

    @Test
    fun `without the module the runner announces no Human at Address kind and shows the unsupported step`() {
        FlowRunnerExtensions.unregister(AddressFlowExtension)
        val activity = launch()
        waitFor("the retry screen") { activity.coreField<Any>("pendingUnsupportedError") != null }
        assertEquals(listOf(DeviceTrustSignals.CAPABILITY), caps())
        assertFalse(requests.any { it.contains("/address/") })
        assertTrue(activity.coreField<List<*>>("extensions")!!.isEmpty())
    }

    @Test
    fun `with the module the runner announces its kinds and the module renders the address step`() {
        registerAddressModule()
        val activity = launch()
        waitFor("the address screen") { activity.readRunner<Any?>("addressController") != null }
        val announced = caps()
        assertEquals(DeviceTrustSignals.CAPABILITY, announced.first())
        for (c in haaCapabilities) assertTrue("$c in $announced", c in announced)
        assertNull(activity.coreField<Any>("pendingUnsupportedError"))
        assertNotNull(activity.addressSession())
        assertTrue(events.isEmpty())
    }
}
