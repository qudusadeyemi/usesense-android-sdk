package com.usesense.sdk.flows

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.usesense.sdk.address.AddressCopy
import com.usesense.sdk.ui.compose.screens.DoorScreenState
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.util.concurrent.CopyOnWriteArrayList

/** The in-run door photos against the address vision check (vision contract section 4). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FlowsActivityVisionTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer
    private val requests = CopyOnWriteArrayList<Triple<String, String, String>>()
    private val copy = AddressCopy(null)

    private val doorAction = """{"kind":"capture","capture":"door","toolId":"residency_digital"}"""
    private fun view(door: String? = null) = """{"flowRun":{"id":"fr_1","state":"in_progress","outcome":null,"cursorStepId":"step_d",
        "environment":"sandbox","pendingAction":$doorAction},"branding":null${door?.let { ",\"door\":$it" } ?: ""}}"""

    /** Answers for each /documents call, in order; the last repeats. */
    @Volatile private var documents: List<MockResponse> = listOf(ok("""{"document_id":"doc_1","status":"completed"}"""))
    private val documentCalls = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var advance: MockResponse = ok(view("""{"outcome":"accepted","checks":{"frontage_vision":"pass"},"message_key":"door.photos_received","rescan_allowed":false}"""))

    private fun ok(body: String) = MockResponse().setResponseCode(200).setBody(body)

    @Before
    fun setUp() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(java.time.Duration.ofMillis(16))
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    requests += Triple(request.method.orEmpty(), path, request.body.readUtf8())
                    val bare = path.substringBefore('?')
                    return when {
                        bare.endsWith("/advance") -> advance
                        bare.endsWith("/documents") -> documents[minOf(documentCalls.getAndIncrement(), documents.size - 1)]
                        bare.endsWith("/address/consents") -> MockResponse().setResponseCode(204)
                        else -> ok(view())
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

    private val events = CopyOnWriteArrayList<String>()

    private fun launch(): FlowsActivity {
        registerAddressModule()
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

    @Suppress("UNCHECKED_CAST")
    private fun <T> FlowsActivity.read(name: String): T = readRunner(name)

    private fun withPhotos(a: FlowsActivity, count: Int): DoorScreenState {
        waitFor("the door surface") { a.read<Any?>("doorState") != null }
        val state: DoorScreenState = a.read("doorState")
        val bursts: java.util.concurrent.ConcurrentHashMap<String, JSONObject> = a.read("doorBursts")
        repeat(count) { i ->
            val file = FrontagePhoto.newCaptureFile(a, "door")
            val bmp = android.graphics.Bitmap.createBitmap(400, 300, android.graphics.Bitmap.Config.ARGB_8888)
            file.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }
            state.photos.add(com.usesense.sdk.ui.compose.screens.HeldPhoto(file, 1_764_000_000_000L + i * 5_000L))
            bursts[file.path] = HaaBurst.encode("burst_$i", emptyList())
        }
        state.stage = DoorScreenState.Stage.REVIEW
        return state
    }

    private fun send(a: FlowsActivity, s: DoorScreenState) =
        AddressFlowSession::class.java.getDeclaredMethod("sendDoorPhotos", DoorScreenState::class.java).apply { isAccessible = true }.invoke(a.addressSession(), s)

    @Test
    fun `a photo that could not be made private is dropped and taken again, nothing advanced`() {
        documents = listOf(
            ok("""{"document_id":"doc_1","status":"completed","vision":{"class":"dwelling_front","confidence":0.9,"blurred":true,"faces":0,"plates":0}}"""),
            MockResponse().setResponseCode(422).setBody("""{"error":"x","code":"not_checked:frontage_blur","message_key":"door.retake.blur_failed"}"""),
        )
        val a = launch()
        val s = withPhotos(a, 2)
        val held = s.photos.toList()
        send(a, s)
        waitFor("the retake") { s.notice != null && s.stage != DoorScreenState.Stage.SENDING }
        assertEquals(copy.t("door.retake.blur_failed"), s.notice)
        assertEquals("the refused photo is dropped, the stored one kept", 1, s.photos.size)
        // Two photos send at once, so either may be the one the server refused.
        val dropped = held.single { it !in s.photos }
        assertFalse(dropped.file.exists())
        assertEquals(DoorScreenState.Stage.REVIEW, s.stage)
        assertTrue(requests.none { it.second.contains("/advance") })
        assertEquals(emptyList<String>(), events.toList())
    }

    @Test
    fun `an inside photo says why and is taken again`() {
        documents = listOf(MockResponse().setResponseCode(422).setBody("""{"error":"x","code":"interior_image","message_key":"door.retake.interior"}"""))
        val a = launch()
        val s = withPhotos(a, 1)
        send(a, s)
        waitFor("the retake") { s.notice != null && s.stage != DoorScreenState.Stage.SENDING }
        assertEquals(copy.t("door.retake.interior"), s.notice)
        assertTrue(s.photos.isEmpty())
        assertEquals(DoorScreenState.Stage.INTRO, s.stage)
    }

    @Test
    fun `a vision outage is sent again by the upload queue and never fails the step`() {
        // UPLOAD-v1: a 503 is retried (1 s, then 2 s, then 4 s) with the same
        // Idempotency-Key, so a short outage ends in the result, not a notice.
        documents = listOf(
            MockResponse().setResponseCode(503).setBody("""{"error":"later","code":"vision_unavailable","message_key":"door.vision_unavailable"}"""),
            ok("""{"document_id":"doc_2","status":"completed","vision":{"class":"gate","confidence":0.7,"blurred":true,"faces":0,"plates":1}}"""),
        )
        val a = launch()
        val s = withPhotos(a, 1)
        send(a, s)
        waitFor("the result") { s.stage == DoorScreenState.Stage.RESULT }
        assertEquals("not a failure", emptyList<String>(), events.toList())
        val sends = requests.filter { it.second.substringBefore('?').endsWith("/documents") }
        assertEquals("sent twice, the second after the outage", 2, sends.size)
        assertTrue(s.seen.contains("The check saw a gate."))
        assertTrue(s.seen.contains("Faces and number plates were blurred."))
    }

    @Test
    fun `the result says what the check saw, and never claims blurring without the server saying so`() {
        documents = listOf(ok("""{"document_id":"doc_1","status":"completed","vision":{"class":"shop_front","confidence":0.8,"blurred":false,"faces":0,"plates":0,"signboard":"Ade Stores"}}"""))
        val a = launch()
        val s = withPhotos(a, 1)
        send(a, s)
        waitFor("the result") { s.stage == DoorScreenState.Stage.RESULT }
        assertEquals(listOf("The check saw a shop front.", "Sign read: Ade Stores"), s.seen)

        documents = listOf(ok("""{"document_id":"doc_9","status":"completed"}"""))
        documentCalls.set(0)
        val b = launch()
        val t = withPhotos(b, 1)
        send(b, t)
        waitFor("the result") { t.stage == DoorScreenState.Stage.RESULT }
        assertEquals("vision off: nothing about the check or blurring", emptyList<String>(), t.seen)
    }

    @Test
    fun `a shop's photos without the shop front ask for a retake`() {
        documents = listOf(ok("""{"document_id":"doc_1","status":"completed","vision":{"class":"street","confidence":0.6,"blurred":true,"faces":0,"plates":0}}"""))
        advance = ok(view("""{"outcome":"retake","checks":{"at_place":"not_checked","frontage_vision":"fail"},"message_key":"door.retake.shop_front","rescan_allowed":false,"retries_left":0}"""))
        val a = launch()
        val s = withPhotos(a, 1)
        send(a, s)
        waitFor("the result") { s.stage == DoorScreenState.Stage.RESULT }
        assertEquals(copy.t("door.retake.shop_front"), s.resultText)
        assertTrue("the step still waits for a shop front", s.canRetake)
    }
}
