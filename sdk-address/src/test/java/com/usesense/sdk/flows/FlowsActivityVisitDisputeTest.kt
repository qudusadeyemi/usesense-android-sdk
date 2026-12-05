package com.usesense.sdk.flows

import android.app.Application
import android.os.Looper
import androidx.compose.ui.platform.ComposeView
import androidx.test.core.app.ApplicationProvider
import com.usesense.sdk.address.AddressCopy
import com.usesense.sdk.address.AddressStepResults
import com.usesense.sdk.address.DisputeState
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
 * The agent visit kind (agent_visit_v1) and "This is wrong" on the result screen,
 * in the real runner Activity against a mock server.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FlowsActivityVisitDisputeTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer
    private val requests = CopyOnWriteArrayList<Triple<String, String, String>>()

    @Volatile private var currentView: String = ""
    @Volatile private var onAdvance: () -> MockResponse = { ok(view("next", """{"kind":"capture","capture":"form","fields":["x"]}""")) }
    @Volatile private var consentStatus = 204
    @Volatile private var disputeAnswer: MockResponse = MockResponse().setResponseCode(201).setBody("""{"dispute_id":"d1","status":"open","requested_evidence":[],"due_at":"2026-12-10T00:00:00Z"}""")

    @Volatile private var visitAnswer: MockResponse = MockResponse().setBody("""{"visit_id":"vis_1","status":"awaiting_authorisation","availability":{"days":["2026-12-07"],"band":"morning"},"attempt":1,"booked_at":null,"closed_reason":null}""")

    private fun ok(body: String) = MockResponse().setResponseCode(200).setBody(body)

    private fun view(stepId: String, action: String?, state: String = "in_progress", outcome: String? = null, stepRuns: String = "[]") = """
        {"flowRun":{"id":"fr_1","state":"$state","outcome":${outcome?.let { "\"$it\"" } ?: "null"},"cursorStepId":"$stepId",
          "environment":"sandbox","pendingAction":${action ?: "null"}},"stepRuns":$stepRuns,"branding":null}
    """.trimIndent()

    private fun visitAction(choice: Boolean = false, needsPhone: Boolean = false) = """{"kind":"capture","capture":"visit","toolId":"residency_agent_visit",
        "visitConfig":{"days":["2026-12-04","2026-12-07","2026-12-08","2026-12-09"],"bands":["morning","afternoon","evening"],
          "choice":$choice,"needs_phone":$needsPhone,
          "consent":{"purpose":"address.agent_visit","text_version":"visit_consent_v1","screen_id":"visit.availability"},
          "expect":{"working_days":2,"description":null}}}"""

    @Before
    fun setUp() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(java.time.Duration.ofMillis(16))
        currentView = view("visit", visitAction())
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    requests += Triple(request.method.orEmpty(), path, request.body.readUtf8())
                    val bare = path.substringBefore('?')
                    return when {
                        bare.endsWith("/advance") -> onAdvance()
                        bare.endsWith("/address/consents") -> MockResponse().setResponseCode(consentStatus)
                        bare.endsWith("/address/disputes") -> disputeAnswer
                        bare.contains("/address/visits/") -> visitAnswer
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
        override fun onResult(result: FlowRunResult) { events += "result:${result.state.wire}:${result.outcome?.wire}" }
        override fun onError(error: FlowError) { events += "error:${error.code}" }
    }

    private val recorder = Recorder()

    private fun launch(): ActivityController<FlowsActivity> {
        registerAddressModule()
        UseSenseFlows.pendingOptions = RunFlowOptions("fr_1", "tok", server.url("/").toString().trimEnd('/'))
        UseSenseFlows.pendingCallback = recorder
        return Robolectric.buildActivity(FlowsActivity::class.java).setup()
    }

    private fun waitFor(what: String, done: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16))
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for $what; requests=$requests events=${recorder.events}")
            Thread.sleep(10)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> FlowsActivity.read(name: String): T? =
        readRunner<T?>(name)

    private fun FlowsActivity.submitVisit(s: VisitScreenState) {
        AddressFlowSession::class.java.getDeclaredMethod("submitVisit", VisitScreenState::class.java, AddressCopy::class.java)
            .apply { isAccessible = true }.invoke(addressSession(), s, AddressCopy(null))
    }

    // ── Visit ────────────────────────────────────────────────────────────────

    @Test
    fun `agent_visit_v1 is announced and visit_v1 is not, and the screen records the consent before it advances with the times`() {
        val activity = launch().get()
        waitFor("the visit screen") { activity.read<VisitScreenState>("visitState") != null }
        val caps = requests.first().second.substringAfter("caps=").substringBefore('&').split(',')
        assertTrue("agent_visit_v1 announced (SDK-5)", "agent_visit_v1" in caps)
        assertFalse("visit_v1 is the Phase 2 observation capability, not these screens", "visit_v1" in caps)
        val s = activity.read<VisitScreenState>("visitState")!!

        activity.submitVisit(s)
        assertTrue("nothing sent before the checks pass", requests.none { it.second.contains("/consents") || it.second.contains("/advance") })
        assertEquals(setOf(VisitCapture.DAYS, VisitCapture.BAND, VisitCapture.CONSENT), s.errors.keys.toSet())

        s.toggleDay("2026-12-08")
        s.toggleDay("2026-12-04")
        s.band = "afternoon"
        s.directions = "Blue gate"
        s.agreed = true
        activity.submitVisit(s)
        waitFor("the booked screen") { s.booked }

        val consentAt = requests.indexOfFirst { it.second.endsWith("/address/consents") }
        val advanceAt = requests.indexOfFirst { it.second.endsWith("/advance") }
        assertTrue("the consent goes first", consentAt in 0 until advanceAt)
        val consent = JSONObject(requests[consentAt].third)
        assertEquals("address.agent_visit", consent.getString("purpose"))
        assertEquals("granted", consent.getString("action"))
        assertEquals("visit_consent_v1", consent.getString("text_version"))
        assertEquals("visit.availability", consent.getString("screen_id"))
        val inputs = JSONObject(requests[advanceAt].third).getJSONObject("inputs")
        assertEquals("[\"2026-12-04\",\"2026-12-08\"]", inputs.getJSONArray("visit_days").toString())
        assertEquals("afternoon", inputs.getString("visit_band"))
        assertEquals("Blue gate", inputs.getString("visit_directions"))
        assertFalse(inputs.has("visit_phone"))

        // Continue on "Booked" shows the run's next step.
        val v = activity.read<ComposeView>("visitView")
        assertNotNull(v)
        AddressFlowSession::class.java.getDeclaredMethod("removeVisitChrome").apply { isAccessible = true }.invoke(activity.addressSession())
        assertNull(activity.read<VisitScreenState>("visitState"))
        assertEquals(emptyList<String>(), recorder.events.toList())
    }

    @Test
    fun `a consent that does not go through stops the visit before any times are sent`() {
        consentStatus = 503
        val activity = launch().get()
        waitFor("the visit screen") { activity.read<VisitScreenState>("visitState") != null }
        val s = activity.read<VisitScreenState>("visitState")!!
        s.toggleDay("2026-12-04"); s.band = "morning"; s.agreed = true
        activity.submitVisit(s)
        waitFor("the notice") { s.notice != null }
        assertEquals(AddressCopy(null).t("address.visit.error.consent_failed"), s.notice)
        assertTrue(requests.none { it.second.endsWith("/advance") })
        assertFalse(s.busy)
    }

    @Test
    fun `another way records no consent and sends only the choice`() {
        currentView = view("visit", visitAction(choice = true, needsPhone = true))
        val activity = launch().get()
        waitFor("the visit screen") { activity.read<VisitScreenState>("visitState") != null }
        val s = activity.read<VisitScreenState>("visitState")!!
        s.choice = VisitCapture.CHOICE_OTHER
        activity.submitVisit(s)
        waitFor("the next step") { requests.any { it.second.endsWith("/advance") } && activity.read<VisitScreenState>("visitState") == null }
        assertTrue(requests.none { it.second.endsWith("/address/consents") })
        assertEquals("{\"visit_choice\":\"other\"}", JSONObject(requests.single { it.second.endsWith("/advance") }.third).getJSONObject("inputs").toString())
        assertFalse("no booked screen for another way", s.booked)
    }

    @Test
    fun `the visit served again keeps the screen and what was chosen`() {
        onAdvance = { ok(view("visit", visitAction())) }
        val activity = launch().get()
        waitFor("the visit screen") { activity.read<VisitScreenState>("visitState") != null }
        val s = activity.read<VisitScreenState>("visitState")!!
        s.toggleDay("2026-12-04"); s.band = "evening"; s.agreed = true
        activity.submitVisit(s)
        waitFor("the answer") { !s.busy && requests.any { it.second.endsWith("/advance") } }
        assertTrue(activity.read<VisitScreenState>("visitState") === s)
        assertFalse(s.booked)
        assertEquals(listOf("2026-12-04"), s.days.toList())
    }

    // ── "This is wrong" ──────────────────────────────────────────────────────

    private val reviewedAddress = """[{"stepId":"addr","toolId":"residency_digital","verdict":"review","signals":{"address":{"claim_id":"claim_7"}}}]"""

    @Test
    fun `a completed run with an address step in review keeps the result up and disputes with the run token`() {
        currentView = view("addr", null, state = "completed", outcome = "MANUAL_REVIEW", stepRuns = reviewedAddress)
        val activity = launch().get()
        waitFor("the result") { recorder.events.isNotEmpty() }
        assertEquals(listOf("result:completed:MANUAL_REVIEW"), recorder.events.toList())
        assertFalse("kept up for This is wrong", activity.isFinishing)
        val target = com.usesense.sdk.address.AddressStepResults.disputable(activity.read<FlowRunView>("view")!!.stepRuns)!!
        assertEquals("claim_7", target.claimId)

        val state = DisputeState()
        state.explanation = "i_live_there"
        state.statement = " I have lived here 4 years "
        AddressFlowSession::class.java.getDeclaredMethod("sendDispute", DisputeState::class.java, AddressCopy::class.java, AddressStepResults.Disputable::class.java)
            .apply { isAccessible = true }.invoke(activity.addressSession(), state, AddressCopy(null), target)
        waitFor("the answer") { state.done != null }
        assertEquals("We're looking at it again.", state.done)
        val req = requests.single { it.second.endsWith("/address/disputes") }
        assertEquals("/v1/sdk/flow-runs/fr_1/address/disputes", req.second.substringBefore('?'))
        val body = JSONObject(req.third)
        assertEquals("claim_7", body.getString("claim_id"))
        assertEquals("i_live_there", body.getString("explanation"))
        assertEquals("I have lived here 4 years", body.getString("statement"))
        assertEquals("reported once", 1, recorder.events.size)
    }

    @Test
    fun `an open dispute and the limit each have their words, and a failure keeps the picker`() {
        currentView = view("addr", null, state = "awaiting_review", stepRuns = reviewedAddress)
        val activity = launch().get()
        waitFor("the review screen") { recorder.events.isNotEmpty() }
        val target = com.usesense.sdk.address.AddressStepResults.disputable(activity.read<FlowRunView>("view")!!.stepRuns)!!
        val send = AddressFlowSession::class.java.getDeclaredMethod("sendDispute", DisputeState::class.java, AddressCopy::class.java, AddressStepResults.Disputable::class.java).apply { isAccessible = true }

        disputeAnswer = MockResponse().setResponseCode(409).setBody("""{"error":"open","code":"dispute_open"}""")
        val a = DisputeState().apply { explanation = "other" }
        send.invoke(activity.addressSession(), a, AddressCopy(null), target)
        waitFor("open") { a.done != null }
        assertEquals("We're already looking at this.", a.done)

        disputeAnswer = MockResponse().setResponseCode(409).setBody("""{"error":"limit","code":"dispute_limit_reached"}""")
        val b = DisputeState().apply { explanation = "other" }
        send.invoke(activity.addressSession(), b, AddressCopy(null), target)
        waitFor("limit") { b.done != null }
        assertTrue(b.done!!.startsWith("You've asked us to look again 3 times."))

        disputeAnswer = MockResponse().setResponseCode(500).setBody("""{"error":"boom","code":"internal"}""")
        val c = DisputeState().apply { explanation = "other" }
        send.invoke(activity.addressSession(), c, AddressCopy(null), target)
        waitFor("failure") { c.error != null }
        assertNull(c.done)
    }

    @Test
    fun `a completed run with no disputable address step closes as before`() {
        currentView = view("addr", null, state = "completed", outcome = "APPROVE",
            stepRuns = """[{"stepId":"addr","verdict":"pass","signals":{"address":{"claim_id":"c1"}}}]""")
        val activity = launch().get()
        waitFor("the result") { recorder.events.isNotEmpty() }
        assertTrue(activity.isFinishing)
    }

    // ── Change or cancel (SDK gaps section 5) ───────────────────────────────

    private fun bookedWithVisit(): Pair<FlowsActivity, VisitScreenState> {
        onAdvance = { ok(view("wait", null, stepRuns = """[{"stepId":"visit","toolId":"residency_agent_visit","verdict":null,"signals":{"address":{"visit":{"id":"vis_1","status":"awaiting_authorisation"}}}}]""")) }
        val activity = launch().get()
        waitFor("the visit screen") { activity.read<VisitScreenState>("visitState") != null }
        val s = activity.read<VisitScreenState>("visitState")!!
        s.toggleDay("2026-12-04"); s.band = "morning"; s.agreed = true
        activity.submitVisit(s)
        waitFor("the booked screen") { s.booked }
        return activity to s
    }

    private fun FlowsActivity.visitCall(name: String, s: VisitScreenState) {
        AddressFlowSession::class.java.getDeclaredMethod(name, VisitScreenState::class.java, AddressCopy::class.java)
            .apply { isAccessible = true }.invoke(addressSession(), s, AddressCopy(null))
    }

    @Test
    fun `the booked visit's times change under the run token`() {
        val (activity, s) = bookedWithVisit()
        assertEquals("vis_1", s.visitId)
        s.changing = true
        s.toggleDay("2026-12-04")
        s.toggleDay("2026-12-09")
        s.toggleDay("2026-12-07")
        s.band = "evening"
        activity.visitCall("changeVisit", s)
        waitFor("saved") { s.changeMessage != null && !s.busy }
        assertEquals("Your new times are saved.", s.changeMessage)
        assertFalse(s.changing)
        val r = requests.single { it.second.contains("/address/visits/") }
        assertEquals("/v1/sdk/flow-runs/fr_1/address/visits/vis_1/availability", r.second.substringBefore('?'))
        assertEquals("""{"availability":{"days":["2026-12-07","2026-12-09"],"band":"evening"}}""", r.third)
    }

    @Test
    fun `a visit the provider already has cannot change, and can still be cancelled`() {
        val (activity, s) = bookedWithVisit()
        s.changing = true
        visitAnswer = MockResponse().setResponseCode(409).setBody("""{"error":"booked","code":"visit_already_booked"}""")
        activity.visitCall("changeVisit", s)
        waitFor("refused") { s.changeMessage != null && !s.busy }
        assertEquals(AddressCopy(null).t("address.visit.change.already_booked"), s.changeMessage)
        assertTrue("still on change or cancel", s.changing)

        visitAnswer = MockResponse().setBody("""{"visit_id":"vis_1","status":"cancelled","closed_reason":"customer"}""")
        activity.visitCall("cancelVisit", s)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("no cancel without the inline confirmation", requests.none { it.second.contains("/cancel") })
        s.confirmingCancel = true
        activity.visitCall("cancelVisit", s)
        waitFor("cancelled") { s.cancelled }
        assertTrue(requests.any { it.second.substringBefore('?') == "/v1/sdk/flow-runs/fr_1/address/visits/vis_1/cancel" })
        assertFalse(s.changing)
        assertFalse(s.confirmingCancel)
    }

    @Test
    fun `without a visit id there is no change or cancel`() {
        val activity = launch().get()
        waitFor("the visit screen") { activity.read<VisitScreenState>("visitState") != null }
        val s = activity.read<VisitScreenState>("visitState")!!
        s.toggleDay("2026-12-04"); s.band = "morning"; s.agreed = true
        activity.submitVisit(s)
        waitFor("the booked screen") { s.booked }
        assertNull(s.visitId)
        activity.visitCall("changeVisit", s)
        assertTrue(requests.none { it.second.contains("/address/visits/") })
    }
}
