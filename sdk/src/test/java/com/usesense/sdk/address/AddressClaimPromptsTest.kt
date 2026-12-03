package com.usesense.sdk.address

import android.app.Application
import android.content.Context
import android.content.Intent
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Claim messages with no window open (NT-11), on the progress screen against
 * a mock server: NT-REFRESH opens its window, NT-MOVE-CHECK asks on screen,
 * evidence requests and dispute updates offer what the token allows, and
 * re-entry posts the capture's inputs and runs the step it is given.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AddressClaimPromptsTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val bodies = java.util.concurrent.ConcurrentHashMap<RecordedRequest, String>()

    private val exchange = """{"token":"adt_claim","token_type":"address","claim_id":"c1","expires_at":"2099-01-01T00:00:00Z",
        "attestation_tier":"none","subject_address":{"area":"Ikeja","region":"Lagos"},"operator_name":"Acme Bank"}"""
    private val setupAnswer = """{"window_id":"w_r","purpose":"monitoring_refresh","observation_token":"obs_r","token_expires_at":"2099-01-01T00:00:00Z",
        "route":"check_in","state":"observing","units_needed":1,"notifications":[]}"""
    private val progress = """{"window_id":"w_r","profile":"home","route":"check_in","state":"observing","units":{"confirmed":0,"needed":1},
        "days":[],"ends_at":"2099-01-01T00:00:00Z","health":null,"next_action":{"kind":"check_in","available_now":true}}"""

    @Volatile private var windowsAnswer: MockResponse = MockResponse().setBody(setupAnswer)
    @Volatile private var answersStatus = 204
    @Volatile private var recaptureAnswer: MockResponse = MockResponse().setResponseCode(201).setBody(
        """{"claim_id":"c2","previous_claim_id":"c1","source":"monitoring","status":"open","replayed":false,
            "capture":{"result":"saved","reasons":[]},"address_token":{"token":"adt_new","expires_at":"2099-01-01T00:00:00Z"},
            "next":{"kind":"check_in","reason":null,"setup":$setupAnswer}}""",
    )
    @Volatile private var disputeAnswer: MockResponse = MockResponse().setResponseCode(201).setBody("""{"dispute_id":"d1","status":"awaiting_customer","requested_evidence":["check_in"],"due_at":"2099-01-01T00:00:00Z"}""")

    @Before
    fun setUp() {
        UseSenseAddress.configure("acmebank")
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(java.time.Duration.ofMillis(16))
        app.getSharedPreferences(AddressStore.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        AddressStore.boxOverride = object : SecretBox {
            override fun seal(plain: ByteArray) = plain.reversedArray()
            override fun open(sealed: ByteArray) = sealed.reversedArray()
        }
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    bodies[request] = request.body.readUtf8()
                    requests += request
                    val path = request.path.orEmpty().substringBefore('?')
                    return when {
                        path.endsWith("/tokens/exchange") -> MockResponse().setBody(exchange)
                        path == "/v1/address/claims/c1/windows" -> windowsAnswer
                        path == "/v1/address/claims/c1/check-ins" -> MockResponse().setBody(setupAnswer.replace("monitoring_refresh", "evidence_check_in"))
                        path == "/v1/address/claims/c1/answers" -> MockResponse().setResponseCode(answersStatus).apply {
                            if (answersStatus != 204) setBody("""{"error":"none","code":"question_not_open"}""")
                        }
                        path == "/v1/address/claims/c1/disputes" -> disputeAnswer
                        path == "/v1/address/claims/c1/recapture" -> recaptureAnswer
                        path == "/v1/address/claims/c1/profiles/NG" -> MockResponse().setBody(
                            """{"country":"NG","profile":{"country":"NG","levels":[{"level":1,"label":"State","input":"picked"}],"fields":["street","area","directions"],"postcode":null,"sanity_rules":{},"attributions":[]}}""",
                        )
                        path == "/v1/address/claims/c1/regions" -> MockResponse().setBody("""{"regions":[{"id":"NG-LA","name":"Lagos","level":1,"parent":null,"has_children":false}]}""")
                        path.endsWith("/progress") -> MockResponse().setBody(progress)
                        path.endsWith("/prompts") -> MockResponse().setBody("""{"prompts":[]}""")
                        else -> MockResponse().setResponseCode(404).setBody("""{"error":"no","code":"not_found"}""")
                    }
                }
            }
            start()
        }
    }

    @After
    fun tearDown() {
        UseSenseAddress.resetForTest()
        AddressStore.boxOverride = null
        AddressStore(app).clearAll()
        server.shutdown()
    }

    private fun launch(action: String): AddressProgressActivity {
        val intent = Intent(app, AddressProgressActivity::class.java)
            .putExtra(AddressProgressActivity.EXTRA_API, server.url("/").toString().trimEnd('/'))
            .putExtra(AddressProgressActivity.EXTRA_LINK, "acmebank://prompt?n=n1&a=$action&c=c1&code=abcDEF123456")
        return Robolectric.buildActivity(AddressProgressActivity::class.java, intent).setup().get()
    }

    private fun AddressProgressActivity.state(): ProgressScreenState =
        (AddressProgressActivity::class.java.getDeclaredField("session").apply { isAccessible = true }.get(this) as ProgressSession).state

    private fun AddressProgressActivity.call(name: String, vararg args: Any) {
        val m = AddressProgressActivity::class.java.declaredMethods.first { it.name == name && it.parameterCount == args.size }
        m.isAccessible = true
        m.invoke(this, *args)
    }

    private fun waitFor(what: String, done: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16))
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for $what; requests=${requests.map { it.path }}")
            Thread.sleep(10)
        }
    }

    private fun body(path: String): JSONObject = JSONObject(bodies[requests.single { it.path!!.substringBefore('?') == path }]!!)

    @Test
    fun `NT-REFRESH opens the refresh window with the address token and runs it as a check-in window`() {
        val a = launch("check_in")
        waitFor("the progress of the refresh window") { a.state().progress != null }
        val w = requests.single { it.path == "/v1/address/claims/c1/windows" }
        assertEquals("Bearer adt_claim", w.getHeader("Authorization"))
        val b = body("/v1/address/claims/c1/windows")
        assertEquals("android", b.getJSONObject("device").getString("platform"))
        assertEquals("no background capability, so the server answers check_in (MN-6)", 0, b.getJSONArray("capabilities").length())
        assertEquals(0, b.getJSONArray("consents").length())
        assertEquals("unavailable", b.getString("setup_test"))
        assertEquals("obs_r", AddressStore(app).token()!!.token)
        assertEquals("w_r", AddressStore(app).token()!!.windowId)
        val pr = requests.first { it.path!!.endsWith("/progress") }
        assertEquals("/v1/address/windows/w_r/progress", pr.path)
        assertEquals("Bearer obs_r", pr.getHeader("Authorization"))
        assertEquals("check_in", a.state().progress!!.nextAction)
        assertNull(a.state().claimPrompt)
    }

    @Test
    fun `a refresh with no active monitoring says so and keeps no window`() {
        windowsAnswer = MockResponse().setResponseCode(409).setBody("""{"error":"no","code":"monitoring_not_active"}""")
        val a = launch("check_in")
        waitFor("the refusal") { a.state().claimDone }
        assertEquals(AddressCopy(null).t("address.claim.not_active"), a.state().claimMessage)
        assertNull(AddressStore(app).token())
    }

    @Test
    fun `NT-MOVE-CHECK asks on screen, posts nothing until answered, and only away clears it`() {
        val a = launch("still_here")
        waitFor("the question") { a.state().claimPrompt != null && !a.state().loading }
        assertEquals(ClaimPrompt.Kind.MOVE_CHECK, a.state().claimPrompt!!.kind)
        assertEquals("Ikeja, Lagos", a.state().claimPrompt!!.place)
        assertTrue("the message's own action is not taken as the answer", requests.none { it.path!!.endsWith("/answers") })
        a.call("answerMove", "only_away")
        waitFor("the answer") { a.state().claimDone }
        val b = body("/v1/address/claims/c1/answers")
        assertEquals("move_check", b.getString("question"))
        assertEquals("only_away", b.getString("answer"))
        assertEquals("Thanks. Nothing changes.", a.state().claimMessage)
        assertTrue(requests.none { it.path == "/v1/address/claims/c1/windows" })
    }

    @Test
    fun `yes, still here opens the refresh window for the one check-in`() {
        val a = launch("moved")
        waitFor("the question") { a.state().claimPrompt != null && !a.state().loading }
        a.call("answerMove", "still_here")
        waitFor("the window's progress") { a.state().progress != null }
        assertEquals("still_here", body("/v1/address/claims/c1/answers").getString("answer"))
        assertEquals("obs_r", AddressStore(app).token()!!.token)
    }

    @Test
    fun `a question no longer open says so`() {
        answersStatus = 422
        val a = launch("still_here")
        waitFor("the question") { a.state().claimPrompt != null && !a.state().loading }
        a.call("answerMove", "moved")
        waitFor("the refusal") { a.state().claimDone }
        assertEquals(AddressCopy(null).t("address.claim.no_question"), a.state().claimMessage)
        assertNull(a.state().recapture)
    }

    @Test
    fun `I've moved opens the address screens, reads regions under the claim token and sends the new address`() {
        val a = launch("moved")
        waitFor("the question") { a.state().claimPrompt != null && !a.state().loading }
        a.call("answerMove", "moved")
        waitFor("the address screens") { a.state().recapture != null }
        val c = a.state().recapture!!
        c.next() // intro
        c.state.chooseCountry("NG")
        if (c.state.stage == com.usesense.sdk.flows.AddressCaptureState.Stage.BASICS) c.next()
        waitFor("the states") { c.state.options[0] != null }
        val pr = requests.first { it.path == "/v1/address/claims/c1/profiles/NG" }
        assertEquals("Bearer adt_claim", pr.getHeader("Authorization"))
        c.pick(0, c.state.options[0]!!.single())
        c.next()
        c.state.typed["street"] = "Allen Avenue"
        c.state.typed["directions"] = "Blue gate after the pharmacy"
        c.next()
        assertEquals(com.usesense.sdk.flows.AddressCaptureState.Stage.CONFIRM, c.state.stage)
        c.next()
        waitFor("the new window's progress") { a.state().progress != null }

        val b = body("/v1/address/claims/c1/recapture")
        assertEquals("NG", b.getString("country"))
        assertEquals("NG-LA", b.getJSONArray("region_ids").getString(0))
        assertEquals("typed", b.getString("entry_mode"))
        assertEquals("Allen Avenue", b.getString("street"))
        assertFalse("the old claim's place type is kept by the server", b.has("place_type"))
        assertFalse("no here-now burst out of a run", b.has("here_now"))
        assertTrue(b.has("setup"))
        assertEquals("obs_r", AddressStore(app).token()!!.token)
        assertEquals("We have your new address.", a.state().notice)
        assertNull(a.state().recapture)
    }

    @Test
    fun `a re-entry that was not asked for says so, and done leaves nothing more to do`() {
        recaptureAnswer = MockResponse().setResponseCode(409).setBody("""{"error":"no","code":"recapture_not_requested"}""")
        val a = launch("requested_step")
        waitFor("the evidence screen") { a.state().claimPrompt != null && !a.state().loading }
        assertEquals(ClaimPrompt.Kind.EVIDENCE, a.state().claimPrompt!!.kind)
        a.call("submitRecapture", startedRecapture(a), JSONObject("""{"country":"NG","region_ids":["NG-LA"],"entry_mode":"typed","directions":"Blue gate after the pharmacy"}"""))
        waitFor("the refusal") { a.state().claimDone }
        assertEquals(AddressCopy(null).t("address.claim.not_requested"), a.state().claimMessage)

        recaptureAnswer = MockResponse().setResponseCode(201).setBody("""{"claim_id":"c2","capture":{"result":"review"},"address_token":{"token":"adt_new","expires_at":"2099-01-01T00:00:00Z"},"next":{"kind":"done","reason":"residency_off","setup":null}}""")
        val b = launch("requested_step")
        waitFor("the evidence screen") { b.state().claimPrompt != null && !b.state().loading }
        b.call("submitRecapture", startedRecapture(b), JSONObject("""{"country":"NG","region_ids":["NG-LA"],"entry_mode":"typed","directions":"Blue gate after the pharmacy"}"""))
        waitFor("done") { b.state().claimDone }
        assertEquals("We have your new address. Acme Bank will look at it. Nothing more to do now.", b.state().claimMessage)
        assertNull(AddressStore(app).token())
        assertEquals("adt_new", AddressStore(app).claimToken()!!.token)
    }

    private fun startedRecapture(a: AddressProgressActivity): com.usesense.sdk.flows.AddressCaptureController {
        val m = AddressProgressActivity::class.java.declaredMethods.first { it.name == "startRecapture" && it.parameterCount == 2 }
        m.isAccessible = true
        m.invoke(a, "home", null)
        return a.state().recapture!!
    }

    @Test
    fun `an evidence request's check-in opens a claim check-in window`() {
        val a = launch("requested_step")
        waitFor("the evidence screen") { a.state().claimPrompt != null && !a.state().loading }
        a.call("openClaimWindow", true, false)
        waitFor("the window's progress") { a.state().progress != null }
        val r = requests.single { it.path == "/v1/address/claims/c1/check-ins" }
        assertEquals("Bearer adt_claim", r.getHeader("Authorization"))
        assertTrue(requests.none { it.path == "/v1/address/claims/c1/windows" })
    }

    @Test
    fun `a dispute update offers This is wrong, sent with the address token`() {
        val a = launch("open_result")
        waitFor("the result screen") { a.state().claimPrompt != null && !a.state().loading }
        assertEquals(ClaimPrompt.Kind.RESULT, a.state().claimPrompt!!.kind)
        val d = DisputeState().apply { explanation = "address_typed_wrong"; statement = "Wrong street number" }
        a.state().dispute = d
        a.call("sendLinkDispute", d)
        waitFor("the answer") { d.done != null }
        val r = requests.single { it.path == "/v1/address/claims/c1/disputes" }
        assertEquals("Bearer adt_claim", r.getHeader("Authorization"))
        val b = body("/v1/address/claims/c1/disputes")
        assertEquals("address_typed_wrong", b.getString("explanation"))
        assertEquals("Wrong street number", b.getString("statement"))
        assertFalse(b.has("claim_id"))
        assertTrue("requested evidence: the next step comes by message", d.done!!.contains("next step"))
    }

    @Test
    fun `a claim link with any other action keeps the earlier message`() {
        val a = launch("open_progress")
        waitFor("the screen") { !a.state().loading }
        assertNull(a.state().claimPrompt)
        assertEquals("You do not have an address check running right now.", a.state().error)
        assertNotNull(AddressStore(app).claimToken())
    }
}
