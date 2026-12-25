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
import com.usesense.sdk.flows.VisitCapture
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

    @Volatile private var exchange = """{"token":"adt_claim","token_type":"address","claim_id":"c1","expires_at":"2099-01-01T00:00:00Z",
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
    @Volatile private var documentAnswer: MockResponse = MockResponse().setResponseCode(201).setBody("""{"document_id":"doc_1","status":"received","request_id":"r1","dispute_id":null,"charged":true}""")
    @Volatile private var visitAnswer: MockResponse = MockResponse().setBody("""{"visit_id":"v1","status":"awaiting_authorisation","availability":{"days":["2026-12-04"],"band":"morning"},"attempt":1,"booked_at":null,"closed_reason":null}""")
    @Volatile private var bookAnswer: MockResponse = MockResponse().setResponseCode(201).setBody("""{"visit_id":"vis_9","status":"awaiting_authorisation","availability":{"days":["2026-12-07"],"band":"morning"},"attempt":1,"booked_at":null,"closed_reason":null,"can_change":true,"request_id":"r1","dispute_id":null}""")
    @Volatile private var currentAnswer: MockResponse = MockResponse().setBody("""{"visit_id":"vis_1","status":"requested","availability":{"days":["2026-12-07"],"band":"evening"},"can_change":false}""")
    @Volatile private var disputeAnswer: MockResponse = MockResponse().setResponseCode(201).setBody("""{"dispute_id":"d1","status":"awaiting_customer","requested_evidence":["check_in"],"due_at":"2099-01-01T00:00:00Z"}""")

    @Before
    fun setUp() {
        AddressCheck.configure("acmebank")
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
                        path == "/v1/address/claims/c1/documents" -> documentAnswer
                        path == "/v1/address/claims/c1/visits" -> bookAnswer
                        path == "/v1/address/claims/c1/visits/current" -> currentAnswer
                        path.startsWith("/v1/address/claims/c1/visits/") -> visitAnswer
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
        AddressCheck.resetForTest()
        AddressStore.boxOverride = null
        AddressStore(app).clearAll()
        server.shutdown()
    }

    private fun launch(action: String, extra: String = ""): AddressProgressActivity {
        val intent = Intent(app, AddressProgressActivity::class.java)
            .putExtra(AddressProgressActivity.EXTRA_API, server.url("/").toString().trimEnd('/'))
            .putExtra(AddressProgressActivity.EXTRA_LINK, "acmebank://prompt?n=n1&a=$action&c=c1&code=abcDEF123456$extra")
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
        val consent = b.getJSONObject("consent")
        assertEquals("address.claim", consent.getString("purpose"))
        assertEquals("address_capture.v1", consent.getString("text_version"))
        assertEquals("address.recapture", consent.getString("screen_id"))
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

    // ── What was asked (SDK gaps sections 2 to 5) ──────────────────────────

    private fun answerWith(requested: String) {
        exchange = exchange.replace("\"operator_name\":\"Acme Bank\"}", "\"operator_name\":\"Acme Bank\",\"purpose\":\"evidence_request\",\"requested\":$requested}")
    }

    @Test
    fun `the exchange's requested kind is what is offered, and a closed request needs nothing more`() {
        answerWith("""{"kind":"check_in","request_id":"r1","state":"open","due_at":null,"dispute_id":null}""")
        val a = launch("requested_step")
        waitFor("the evidence screen") { a.state().claimPrompt != null && !a.state().loading }
        assertEquals("check_in", a.state().claimPrompt!!.requested!!.kind)
        assertFalse(a.state().claimDone)

        exchange = exchange.replace("\"state\":\"open\"", "\"state\":\"fulfilled\"")
        val b = launch("requested_step")
        waitFor("nothing more") { b.state().claimDone }
        assertEquals("Nothing more is needed from you now.", b.state().claimMessage)
        assertTrue(requests.none { it.path!!.contains("/documents") || it.path!!.contains("/check-ins") })
    }

    @Test
    fun `k and r in the link name what was asked when the answer does not`() {
        val a = launch("requested_step", "&k=re_enter_address&r=req_1")
        waitFor("the evidence screen") { a.state().claimPrompt != null && !a.state().loading }
        assertEquals(ClaimPrompt.Requested("re_enter_address", "req_1", null), a.state().claimPrompt!!.requested)
    }

    @Test
    fun `which is right posts the bill and home answer`() {
        answerWith("""{"kind":"which_is_right","request_id":"r1","state":"open","due_at":null,"dispute_id":null}""")
        val a = launch("requested_step")
        waitFor("the evidence screen") { a.state().claimPrompt != null && !a.state().loading }
        a.call("answerBillHome", "live_at_bill_address")
        waitFor("the answer") { a.state().claimDone }
        val b = body("/v1/address/claims/c1/answers")
        assertEquals("bill_home", b.getString("question"))
        assertEquals("live_at_bill_address", b.getString("answer"))
        assertEquals("Thanks. We have your answer.", a.state().claimMessage)
    }

    @Test
    fun `a requested document is uploaded with its consent parts under the address token`() {
        answerWith("""{"kind":"document","request_id":"r1","state":"open","due_at":null,"dispute_id":null}""")
        val a = launch("requested_step")
        waitFor("the evidence screen") { a.state().claimPrompt != null && !a.state().loading }
        val file = java.io.File(app.cacheDir, "bill.pdf").apply { writeBytes("%PDF-1.4 test".toByteArray()) }
        val d = DocumentUploadState()
        a.state().document = d
        a.call("documentStart", true)
        assertEquals("the consent is asked first", AddressCopy(null).t("address.document.error.consent", "operator" to "Acme Bank"), d.error)
        d.agreed = true
        a.call("uploadClaimDocument", android.net.Uri.fromFile(file), "upload")
        waitFor("the answer") { a.state().claimDone }
        val r = requests.single { it.path == "/v1/address/claims/c1/documents" }
        assertEquals("Bearer adt_claim", r.getHeader("Authorization"))
        assertTrue(r.getHeader("Content-Type")!!.startsWith("multipart/form-data"))
        assertNotNull("Content-Length is sent", r.getHeader("Content-Length"))
        val raw = bodies[r]!!
        fun part(name: String) = Regex("name=\"$name\"\r\n(?:Content-Length: \\d+\r\n)?\r\n([^\r]*)").find(raw)?.groupValues?.get(1)
        assertEquals("upload", part("captureMethod"))
        assertEquals("address.document", part("consent_purpose"))
        assertEquals("address_document_v1", part("consent_text_version"))
        assertEquals("address.document_upload", part("consent_screen_id"))
        assertTrue(raw.contains("Content-Type: application/pdf"))
        assertTrue(raw.contains("%PDF-1.4 test"))
        assertNull(a.state().document)
        assertEquals(AddressCopy(null).t("address.document.received"), a.state().claimMessage)
    }

    @Test
    fun `an unreadable document asks for a retake, and one not asked for ends the screen`() {
        documentAnswer = MockResponse().setResponseCode(200).setBody("""{"document_id":"doc_1","status":"failed","reason":"unreadable","charged":false}""")
        val a = launch("requested_step", "&k=document&r=r1")
        waitFor("the evidence screen") { a.state().claimPrompt != null && !a.state().loading }
        // A real (synthetic) image: the SDK re-encodes photos before sending (UPLOAD-v1).
        val file = java.io.File(app.cacheDir, "bill.jpg")
        file.outputStream().use { android.graphics.Bitmap.createBitmap(320, 240, android.graphics.Bitmap.Config.ARGB_8888).compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }
        val d = DocumentUploadState().apply { agreed = true }
        a.state().document = d
        a.call("uploadClaimDocument", android.net.Uri.fromFile(file), "camera")
        waitFor("the retake") { d.error != null }
        assertEquals(AddressCopy(null).t("address.document.retake"), d.error)
        assertFalse(a.state().claimDone)

        documentAnswer = MockResponse().setResponseCode(409).setBody("""{"error":"no","code":"document_not_requested"}""")
        a.call("uploadClaimDocument", android.net.Uri.fromFile(file), "camera")
        waitFor("the refusal") { a.state().claimDone }
        assertEquals(AddressCopy(null).t("address.claim.not_requested"), a.state().claimMessage)
    }

    @Test
    fun `a re-entry refused for consent goes back to its first screen`() {
        recaptureAnswer = MockResponse().setResponseCode(403).setBody("""{"error":"no","code":"consent_required"}""")
        val a = launch("requested_step", "&k=re_enter_address")
        waitFor("the evidence screen") { a.state().claimPrompt != null && !a.state().loading }
        val m = AddressProgressActivity::class.java.declaredMethods.first { it.name == "startRecapture" && it.parameterCount == 2 }
        m.isAccessible = true
        m.invoke(a, "home", null)
        val c = a.state().recapture!!
        c.next()
        assertTrue("Start on the first screen is the grant", a.state().recaptureConsented)
        c.state.stage = com.usesense.sdk.flows.AddressCaptureState.Stage.CONFIRM
        a.call("submitRecapture", c, JSONObject("""{"country":"NG","region_ids":["NG-LA"],"entry_mode":"typed","directions":"Blue gate after the pharmacy"}"""))
        waitFor("back to the first screen") { c.state.stage == com.usesense.sdk.flows.AddressCaptureState.Stage.INTRO }
        assertFalse(a.state().recaptureConsented)
        assertEquals("address.claim", body("/v1/address/claims/c1/recapture").getJSONObject("consent").getString("purpose"))
    }

    @Test
    fun `change or cancel from a link posts to the claim's visit routes`() {
        val token = AddressToken("adt_claim", null, "c1", 0L, server.url("/").toString().trimEnd('/'), AddressToken.ADDRESS)
        val client = AddressClient(token.apiBaseUrl)
        client.changeVisit(token, "v1", listOf("2026-12-07", "2026-12-04"), "evening")
        val ch = requests.single { it.path == "/v1/address/claims/c1/visits/v1/availability" }
        assertEquals("Bearer adt_claim", ch.getHeader("Authorization"))
        assertEquals("""{"availability":{"days":["2026-12-04","2026-12-07"],"band":"evening"}}""", bodies[ch])
        client.cancelVisit(token, "v1")
        assertNotNull(requests.single { it.path == "/v1/address/claims/c1/visits/v1/cancel" })
        visitAnswer = MockResponse().setResponseCode(409).setBody("""{"error":"booked","code":"visit_already_booked"}""")
        val e = runCatching { client.changeVisit(token, "v1", listOf("2026-12-04"), "evening") }.exceptionOrNull() as com.usesense.sdk.flows.FlowError
        assertEquals("visit_already_booked", e.serverCode)
    }

    // ── Agent visit from a link (section 5, "Booking from a link") ─────────

    private fun visitOf(a: AddressProgressActivity) = a.state().visit

    @Test
    fun `an agent_visit request opens the times and books with the consent block and one key per answer`() {
        answerWith("""{"kind":"agent_visit","request_id":"r1","state":"open","due_at":null,"dispute_id":null,"visit_id":null,"visit_status":null}""")
        bookAnswer = MockResponse().setResponseCode(503).setBody("""{"error":"later","code":"unavailable"}""")
        val a = launch("requested_step")
        waitFor("the visit times") { visitOf(a) != null }
        val v = visitOf(a)!!
        assertFalse(v.booked)
        assertEquals(VisitCapture.nextWorkingDays(), v.config.days)
        a.call("bookVisit", v)
        assertTrue("nothing sent before the checks", requests.none { it.path == "/v1/address/claims/c1/visits" })
        v.toggleDay(v.config.days[1]); v.band = "morning"; v.agreed = true
        a.call("bookVisit", v)
        waitFor("the failure") { !v.busy && v.notice != null }
        bookAnswer = MockResponse().setResponseCode(201).setBody("""{"visit_id":"vis_9","status":"awaiting_authorisation","availability":{"days":["${v.config.days[1]}"],"band":"morning"},"can_change":true}""")
        a.call("bookVisit", v)
        waitFor("booked") { v.booked && !v.busy }
        val posts = requests.filter { it.path == "/v1/address/claims/c1/visits" }
        assertEquals(2, posts.size)
        assertEquals("Bearer adt_claim", posts[1].getHeader("Authorization"))
        assertNotNull(posts[0].getHeader("Idempotency-Key"))
        assertEquals("the same answer sent again keeps its key", posts[0].getHeader("Idempotency-Key"), posts[1].getHeader("Idempotency-Key"))
        val b = JSONObject(bodies[posts[1]]!!)
        assertEquals("morning", b.getJSONObject("availability").getString("band"))
        assertEquals("address.agent_visit", b.getJSONObject("consent").getString("purpose"))
        assertEquals("visit.availability", b.getJSONObject("consent").getString("screen_id"))
        assertEquals("vis_9", v.visitId)
        assertTrue(v.canChange)
    }

    @Test
    fun `a visit already made opens Booked from current, changes only while it can, and cancels after one inline confirmation`() {
        answerWith("""{"kind":"agent_visit","request_id":"r1","state":"open","due_at":null,"dispute_id":null,"visit_id":"vis_1","visit_status":"requested"}""")
        val a = launch("requested_step")
        waitFor("Booked") { visitOf(a)?.let { it.booked && !it.busy } == true }
        val v = visitOf(a)!!
        assertEquals("vis_1", v.visitId)
        assertFalse(v.canChange)
        assertEquals("Bearer adt_claim", requests.single { it.path == "/v1/address/claims/c1/visits/current" }.getHeader("Authorization"))
        v.changing = true
        a.call("changeLinkVisit", v)
        a.call("cancelLinkVisit", v)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("no change while the provider has it, no cancel before the confirmation",
            requests.none { it.path!!.startsWith("/v1/address/claims/c1/visits/vis_1/") })
        v.confirmingCancel = true
        a.call("cancelLinkVisit", v)
        waitFor("cancelled") { v.cancelled }
        assertNotNull(requests.single { it.path == "/v1/address/claims/c1/visits/vis_1/cancel" })
    }

    @Test
    fun `the link's v= opens Booked, and the times change while can_change`() {
        currentAnswer = MockResponse().setBody("""{"visit_id":"vis_2","status":"awaiting_authorisation","availability":{"days":[],"band":"morning"},"can_change":true}""")
        val a = launch("requested_step", "&k=agent_visit&r=r1&v=vis_2")
        waitFor("Booked") { visitOf(a)?.let { it.booked && !it.busy } == true }
        val v = visitOf(a)!!
        assertEquals("vis_2", v.visitId)
        v.changing = true
        v.toggleDay(v.config.days[0]); v.band = "evening"
        a.call("changeLinkVisit", v)
        waitFor("saved") { v.changeMessage != null && !v.busy }
        val r = requests.single { it.path == "/v1/address/claims/c1/visits/vis_2/availability" }
        assertEquals("evening", JSONObject(bodies[r]!!).getJSONObject("availability").getString("band"))
    }

    @Test
    fun `a visit no longer asked for needs nothing more, and a missing phone asks for one`() {
        answerWith("""{"kind":"agent_visit","request_id":"r1","state":"open","due_at":null,"dispute_id":null,"visit_id":null}""")
        bookAnswer = MockResponse().setResponseCode(400).setBody("""{"error":"phone","code":"invalid_request","field":"contact_phone"}""")
        val a = launch("requested_step")
        waitFor("the visit times") { visitOf(a) != null }
        val v = visitOf(a)!!
        v.toggleDay(v.config.days[0]); v.band = "morning"; v.agreed = true
        a.call("bookVisit", v)
        waitFor("the phone asked") { v.phoneAsked && !v.busy }
        assertTrue(v.errors.containsKey(VisitCapture.PHONE))

        bookAnswer = MockResponse().setResponseCode(409).setBody("""{"error":"no","code":"visit_not_requested"}""")
        v.phone = "+2348030000000"
        a.call("bookVisit", v)
        waitFor("nothing more") { a.state().claimDone }
        assertNull(visitOf(a))
        assertEquals("Nothing more is needed from you now.", a.state().claimMessage)
        assertEquals("+2348030000000", JSONObject(bodies[requests.last { it.path == "/v1/address/claims/c1/visits" }]!!).getString("contact_phone"))
    }

    @Test
    fun `an agent_visit request no longer open needs nothing more`() {
        answerWith("""{"kind":"agent_visit","request_id":"r1","state":"lapsed","due_at":null,"dispute_id":null,"visit_id":null}""")
        val a = launch("requested_step")
        waitFor("nothing more") { a.state().claimDone }
        assertNull(visitOf(a))
        assertTrue(requests.none { it.path!!.contains("/visits") })
    }
}
