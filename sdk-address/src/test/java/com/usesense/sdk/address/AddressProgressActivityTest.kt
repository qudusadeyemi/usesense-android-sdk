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
import kotlin.reflect.full.callSuspend
import kotlin.reflect.jvm.isAccessible

/** The progress screen against a mock server: the link's code swapped once, then progress under the token. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AddressProgressActivityTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    @Volatile private var exchange: MockResponse = MockResponse().setBody("""{"token":"obs_tok","token_type":"observation","window_id":"win_1","expires_at":"2099-01-01T00:00:00Z","attestation_tier":"none"}""")

    private val attestNonce = "an_" + "E".repeat(43)
    @Volatile private var initSession: MockResponse = MockResponse().setBody(
        """{"session_id":"ses_1","session_token":"t","nonce":"n","policy":{"requires_audio":false,"requires_stepup":false,"challenge_type":"none"},
           "upload":{"max_frames":24,"target_fps":6,"capture_duration_ms":4000},"environment":"sandbox",
           "attestation_nonce":"$attestNonce","attestation_nonce_expires_at":"2099-01-01T00:00:00Z"}""",
    )
    @Volatile private var progress = """{"window_id":"win_1","profile":"home","route":"passive","state":"observing","units":{"confirmed":1,"needed":3},
        "days":[],"ends_at":"2026-12-06T22:00:00Z","health":{"state":"working"},"next_action":{"kind":"none"}}"""

    /** The other window's progress, read with obs_old. */
    @Volatile private var progressOld = """{"window_id":"win_0","profile":"home","route":"passive","state":"observing","units":{"confirmed":2,"needed":3},
        "days":[],"ends_at":"2026-12-06T22:00:00Z","health":{"state":"working"},"next_action":{"kind":"none"},
        "subject_address":{"area":"Yaba","region":"Lagos"},"operator_name":"Old Bank"}"""
    @Volatile private var prompts = """{"prompts":[]}"""
    @Volatile private var consentStatus = 204
    @Volatile private var checkInAnswer: MockResponse = MockResponse().setBody("""{"result":"not_at_place","message_key":"check_in.not_at_place"}""")

    @Before
    fun setUp() {
        com.usesense.sdk.ui.CaptureLaunchProbe.clear()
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
                    requests += request
                    val path = request.path.orEmpty()
                    return when {
                        path.endsWith("/tokens/exchange") -> exchange
                        path.endsWith("/progress") && request.getHeader("Authorization") == "Bearer obs_old" -> MockResponse().setBody(progressOld)
                        path.endsWith("/progress") && progress == "__403__" -> MockResponse().setResponseCode(403).setBody("""{"error":"no","code":"forbidden"}""")
                        path.endsWith("/progress") -> MockResponse().setBody(progress)
                        path.endsWith("/prompts") -> MockResponse().setBody(prompts)
                        path.endsWith("/handled") -> MockResponse().setResponseCode(204)
                        path.endsWith("/check-ins/init-session") -> initSession
                        path.endsWith("/check-ins") -> checkInAnswer
                        path.endsWith("/consents") -> MockResponse().setResponseCode(consentStatus)
                        path.endsWith("/stop") -> MockResponse().setResponseCode(204)
                        else -> MockResponse().setResponseCode(404)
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

    private fun launch(link: String?): AddressProgressActivity {
        val intent = Intent(app, AddressProgressActivity::class.java)
            .putExtra(AddressProgressActivity.EXTRA_API, server.url("/").toString().trimEnd('/'))
        link?.let { intent.putExtra(AddressProgressActivity.EXTRA_LINK, it) }
        return Robolectric.buildActivity(AddressProgressActivity::class.java, intent).setup().get()
    }

    private fun AddressProgressActivity.state(): ProgressScreenState =
        (AddressProgressActivity::class.java.getDeclaredField("session").apply { isAccessible = true }.get(this) as ProgressSession).state

    private fun waitFor(what: String, done: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16))
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for $what")
            Thread.sleep(10)
        }
    }

    @Test
    fun `a link's code is swapped for the token, which is kept sealed and used for progress`() {
        val a = launch("acmebank://prompt?n=n1&w=win_1&code=abcDEF123456")
        waitFor("progress") { a.state().progress != null }

        assertEquals("/v1/address/tokens/exchange", requests[0].path)
        val ex = JSONObject(requests[0].body.readUtf8())
        assertEquals(setOf("code", "binding", "scheme"), ex.keys().asSequence().toSet())
        assertEquals("the scheme the link arrived on (D2)", "acmebank", ex.getString("scheme"))
        assertEquals(AddressStore(app).bindingId(), ex.getString("binding"))
        val pr = requests.first { it.path!!.endsWith("/progress") }
        assertEquals("/v1/address/windows/win_1/progress", pr.path)
        // Phase 2b contract section 6: photos are always announced out of a run; no sdk-ar here, so no scan.
        assertEquals("door_photo_v1", pr.getHeader("X-UseSense-Capabilities"))
        assertEquals("Bearer obs_tok", pr.getHeader("Authorization"))
        assertEquals("obs_tok", AddressStore(app).token()!!.token)
        assertTrue(a.state().progress!!.headline().startsWith("1 of 3 nights confirmed."))
        assertNull("the code is not kept on the intent", a.intent.getStringExtra(AddressProgressActivity.EXTRA_LINK))
    }

    @Test
    fun `a used or lapsed code says so and offers no retry`() {
        exchange = MockResponse().setResponseCode(410).setBody("""{"error":"gone","code":"code_invalid"}""")
        val a = launch("acmebank://prompt?n=n1&code=abcDEF123456")
        waitFor("the error") { a.state().error != null }
        assertTrue(a.state().error!!.contains("expired or has already been used"))
        assertEquals(false, a.state().canRetry)
        assertNull(AddressStore(app).token())
    }

    @Test
    fun `a code issued under another scheme says the link is for another app, offers no retry and keeps nothing (D2)`() {
        exchange = MockResponse().setResponseCode(403).setBody("""{"error":"The link was issued for another app","code":"scheme_mismatch"}""")
        val a = launch("acmebank://prompt?n=n1&w=win_1&code=abcDEF123456")
        waitFor("the error") { a.state().error != null }
        assertEquals("This link is not for this app. Open it from the app that sent it.", a.state().error)
        assertEquals(false, a.state().canRetry)
        assertNull(AddressStore(app).token())
    }

    @Test
    fun `a link on another scheme reaching the screen is not exchanged (D2)`() {
        val a = launch("usesense-address://prompt?n=n1&w=win_1&code=abcDEF123456")
        waitFor("the screen") { !a.state().loading }
        assertTrue(requests.none { it.path!!.endsWith("/tokens/exchange") })
    }

    @Test
    fun `stopping one purpose sends a withdrawal for that purpose only (PR-2, PR-4)`() {
        val a = launch("acmebank://prompt?code=abcDEF123456")
        waitFor("progress") { a.state().progress != null }
        AddressProgressActivity::class.java.getDeclaredMethod("withdraw", String::class.java).apply { isAccessible = true }
            .invoke(a, "address.physical_activity")
        waitFor("the withdrawal") { a.state().withdrawn.contains("address.physical_activity") }
        val w = requests.single { it.path!!.endsWith("/consents") }
        assertEquals("/v1/address/windows/win_1/consents", w.path)
        assertEquals("Bearer obs_tok", w.getHeader("Authorization"))
        val body = JSONObject(w.body.readUtf8())
        assertEquals(setOf("purpose", "action", "text_version", "locale", "screen_id"), body.keys().asSequence().toSet())
        assertEquals("address.physical_activity", body.getString("purpose"))
        assertEquals("withdrawn", body.getString("action"))
        assertEquals(AddressProgressActivity.COLLECTED_SCREEN, body.getString("screen_id"))
    }

    @Test
    fun `a withdrawal out of a run sends the locale without extensions (A2)`() {
        val before = java.util.Locale.getDefault()
        java.util.Locale.setDefault(java.util.Locale.forLanguageTag("en-GB-u-ca-gregory-nu-latn"))
        try {
            val a = launch("acmebank://prompt?code=abcDEF123456")
            waitFor("progress") { a.state().progress != null }
            AddressProgressActivity::class.java.getDeclaredMethod("withdraw", String::class.java).apply { isAccessible = true }
                .invoke(a, "address.physical_activity")
            waitFor("the withdrawal") { a.state().withdrawn.contains("address.physical_activity") }
            val body = JSONObject(requests.single { it.path!!.endsWith("/consents") }.body.readUtf8())
            assertEquals("en-GB", body.getString("locale"))
        } finally {
            java.util.Locale.setDefault(before)
        }
    }

    private fun hold(token: AddressToken) = AddressStore(app).saveToken(token)

    @Test
    fun `with the window's observation token held, a link's code is ignored`() {
        hold(AddressToken("obs_held", "win_1", null, 0, server.url("/").toString().trimEnd('/')))
        val a = launch("acmebank://prompt?n=n1&w=win_1&code=abcDEF123456")
        waitFor("progress") { a.state().progress != null }
        assertTrue("no exchange", requests.none { it.path!!.endsWith("/tokens/exchange") })
        assertEquals("Bearer obs_held", requests.single { it.path!!.endsWith("/progress") }.getHeader("Authorization"))
    }

    private fun api() = server.url("/").toString().trimEnd('/')

    /** The system destroys the screen and makes a new one from its saved state (not finishing). */
    private fun recreate(
        old: org.robolectric.android.controller.ActivityController<AddressProgressActivity>,
    ): org.robolectric.android.controller.ActivityController<AddressProgressActivity> {
        val saved = android.os.Bundle()
        old.pause().saveInstanceState(saved).stop().destroy()
        return Robolectric.buildActivity(AddressProgressActivity::class.java, old.intent).create(saved).start().postCreate(saved).resume().visible()
    }

    private fun withWhose() {
        progress = progress.replace(""""next_action":{"kind":"none"}""", """"next_action":{"kind":"none"},"subject_address":{"area":"Ikeja","region":"Lagos"},"operator_name":"Acme Bank"""")
    }

    @Test
    fun `a link for another window never replaces the held token without the person saying so, and says whose check it is (A3)`() {
        withWhose()
        hold(AddressToken("obs_old", "win_0", null, 0, api()))
        val a = launch("acmebank://prompt?n=n1&w=win_1&code=abcDEF123456")
        waitFor("the question") { a.state().switchOffer != null }
        assertEquals(1, requests.count { it.path!!.endsWith("/tokens/exchange") })
        val store = AddressStore(app)
        assertEquals("the held check is still the one shown", "obs_old", store.token()!!.token)
        assertNull("the new token is not kept yet", store.tokenFor("win_1"))
        val text = a.state().switchOffer!!.text()
        assertTrue(text, text.contains("Ikeja, Lagos") && text.contains("Acme Bank") && text.contains("Yaba, Lagos"))
        waitFor("the held check's progress") { a.state().progress != null }
        assertEquals("win_0", a.state().progress!!.windowId)

        AddressProgressActivity::class.java.getDeclaredMethod("declineSwitch").apply { isAccessible = true }.invoke(a)
        assertNull(a.state().switchOffer)
        assertEquals("obs_old", AddressStore(app).token()!!.token)
        assertNull(AddressStore(app).tokenFor("win_1"))
        assertNull(AddressStore(app).pendingToken())
    }

    @Test
    fun `confirming the switch keeps a token per window and shows the new one (A3)`() {
        hold(AddressToken("obs_old", "win_0", null, 0, api()))
        val a = launch("acmebank://prompt?n=n1&w=win_1&code=abcDEF123456")
        waitFor("the question") { a.state().switchOffer != null }
        AddressProgressActivity::class.java.getDeclaredMethod("acceptSwitch").apply { isAccessible = true }.invoke(a)
        waitFor("the new check's progress") { a.state().progress?.windowId == "win_1" }
        val store = AddressStore(app)
        assertEquals("obs_tok", store.token()!!.token)
        assertEquals("the other window keeps its token", "obs_old", store.tokenFor("win_0")!!.token)
        // A later link for the first window opens it with no exchange and no question.
        requests.clear()
        val b = launch("acmebank://prompt?n=n2&w=win_0&code=zzzZZZ123456")
        waitFor("progress") { b.state().progress?.windowId == "win_0" }
        assertTrue(requests.none { it.path!!.endsWith("/tokens/exchange") })
        assertNull(b.state().switchOffer)
    }

    @Test
    fun `confirming the switch after the screen was recreated still marks the link opened and keeps its reminders (FS7)`() {
        hold(AddressToken("obs_old", "win_0", null, 0, api()))
        exchange = MockResponse().setBody(
            """{"token":"obs_tok","token_type":"observation","window_id":"win_1","expires_at":"2099-01-01T00:00:00Z","attestation_tier":"none",
                "notifications":[{"notification_id":"ntf_9","template":"NT-X","title":"Later","body":"b","due_at":"2099-01-01T00:00:00Z"}]}""",
        )
        val intent = Intent(app, AddressProgressActivity::class.java)
            .putExtra(AddressProgressActivity.EXTRA_API, api())
            .putExtra(AddressProgressActivity.EXTRA_LINK, "acmebank://prompt?n=ntf_1&w=win_1&code=abcDEF123456")
        val controller = Robolectric.buildActivity(AddressProgressActivity::class.java, intent).setup()
        waitFor("the question") { controller.get().state().switchOffer != null }
        val again = recreate(controller).get()
        assertNotNull("the question is still up", again.state().switchOffer)
        AddressProgressActivity::class.java.getDeclaredMethod("acceptSwitch").apply { isAccessible = true }.invoke(again)
        waitFor("the opened mark") { requests.any { it.path!!.endsWith("/prompts/ntf_1/handled") } }
        assertEquals("Bearer obs_tok", requests.single { it.path!!.endsWith("/prompts/ntf_1/handled") }.getHeader("Authorization"))
        assertTrue("the link's reminder is scheduled", AddressStore(app).scheduled().any { it.id == "ntf_9" })
    }

    @Test
    fun `progress says whose address and who asked, and the check-in explanation names them (A3, R12)`() {
        withWhose()
        progress = progress.replace(""""next_action":{"kind":"none"}""", """"next_action":{"kind":"check_in","available_now":true}""")
        val a = launch("acmebank://prompt?n=n1&w=win_1&code=abcDEF123456")
        waitFor("progress") { a.state().progress != null }
        val p = a.state().progress!!
        assertEquals("Ikeja, Lagos", p.place())
        assertEquals("Acme Bank", p.operatorName)
        val explain = AddressProgressActivity.checkInExplanation(p)
        assertTrue(explain, explain.contains("at Ikeja, Lagos for Acme Bank"))
        // Both are optional: an older server sends neither.
        val bare = ProgressView.decode(JSONObject("""{"window_id":"w","state":"observing","subject_address":{"region":"Lagos"}}"""))
        assertEquals("Lagos", bare.place())
        assertNull(bare.operatorName)
        assertNull(ProgressView.decode(JSONObject("""{"window_id":"w"}""")).place())
        assertTrue(AddressProgressActivity.checkInExplanation(ProgressView.decode(JSONObject("""{"window_id":"w"}"""))).contains("at the address."))
    }

    @Test
    fun `a claim prompt's token survives the screen being recreated, even after the process is gone (A9)`() {
        exchange = MockResponse().setBody("""{"token":"adt_1","token_type":"address","claim_id":"clm_1","expires_at":"2099-01-01T00:00:00Z","attestation_tier":"none"}""")
        val intent = Intent(app, AddressProgressActivity::class.java)
            .putExtra(AddressProgressActivity.EXTRA_API, api())
            .putExtra(AddressProgressActivity.EXTRA_LINK, "acmebank://prompt?n=n1&c=clm_1&code=abcDEF123456")
        val controller = Robolectric.buildActivity(AddressProgressActivity::class.java, intent).setup()
        waitFor("the claim screen") { controller.get().state().error != null }
        assertEquals("You do not have an address check running right now.", controller.get().state().error)
        // The process went: nothing in memory carries over.
        AddressProgressActivity::class.java.getDeclaredField("retained").apply { isAccessible = true }.set(null, null)
        val again = recreate(controller).get()
        waitFor("the recreated screen") { !again.state().loading }
        assertEquals("You do not have an address check running right now.", again.state().error)
        assertEquals("the single-use code is not exchanged again", 1, requests.count { it.path!!.endsWith("/tokens/exchange") })
    }

    @Test
    fun `a check-in's selfie answer is sent and shown even when the screen was recreated meanwhile (A8)`() {
        progress = progress.replace(""""next_action":{"kind":"none"}""", """"next_action":{"kind":"check_in","available_now":true}""")
        val intent = Intent(app, AddressProgressActivity::class.java)
            .putExtra(AddressProgressActivity.EXTRA_API, api())
            .putExtra(AddressProgressActivity.EXTRA_LINK, "acmebank://prompt?n=n1&w=win_1&code=abcDEF123456")
        val controller = Robolectric.buildActivity(AddressProgressActivity::class.java, intent).setup()
        waitFor("progress") { controller.get().state().progress != null }
        AddressProgressActivity::class.java.getDeclaredMethod("startCheckIn").apply { isAccessible = true }.invoke(controller.get())
        waitFor("the face capture") { com.usesense.sdk.ui.CaptureLaunchProbe.all().isNotEmpty() }
        val launch = com.usesense.sdk.ui.CaptureLaunchProbe.all().single()

        val again = recreate(controller).get()
        launch.callback!!.onSuccess(com.usesense.sdk.UseSenseResult("ses_9", "enrollment", null, "APPROVE", "2026-11-30T10:00:00Z"))
        waitFor("the answer on the new screen") { again.state().checkInResult != null }
        val sub = requests.single { it.path!!.endsWith("/check-ins") }
        assertEquals("ses_9", JSONObject(sub.body.readUtf8()).getString("session_id"))
        assertTrue(again.state().checkInResult!!.contains("did not match"))
        assertNull(again.state().checkInStatus)
    }

    @Test
    fun `progress reads the window's waiting reminders and marks the link's message opened (A4)`() {
        prompts = """{"prompts":[{"notification_id":"ntf_7","template":"NT-CHECKIN-SLOT","title":"Check in now","body":"It takes a minute.",
            "actions":[{"id":"check_in","label":"Check in"}],"expires_at":"2099-01-01T00:00:00Z"}]}"""
        val a = launch("acmebank://prompt?n=ntf_1&w=win_1&code=abcDEF123456")
        waitFor("the prompts") { requests.any { it.path!!.endsWith("/prompts") } }
        waitFor("the opened mark") { requests.any { it.path!!.endsWith("/handled") } }
        val read = requests.first { it.path!!.endsWith("/prompts") }
        assertEquals("GET", read.method)
        assertEquals("/v1/address/windows/win_1/prompts", read.path)
        assertEquals("Bearer obs_tok", read.getHeader("Authorization"))
        val handled = requests.single { it.path!!.endsWith("/handled") }
        assertEquals("/v1/address/windows/win_1/prompts/ntf_1/handled", handled.path)
        assertEquals("""{"how":"opened"}""", handled.body.readUtf8())
        assertNotNull(a)
    }

    @Test
    fun `an address token from a claim prompt never replaces the window's token`() {
        hold(AddressToken("obs_held", "win_1", null, 0, server.url("/").toString().trimEnd('/')))
        exchange = MockResponse().setBody("""{"token":"adt_1","token_type":"address","claim_id":"clm_1","expires_at":"2099-01-01T00:00:00Z","attestation_tier":"none"}""")
        val a = launch("acmebank://prompt?n=n1&c=clm_1&code=abcDEF123456")
        waitFor("progress") { a.state().progress != null }
        assertEquals(1, requests.count { it.path!!.endsWith("/tokens/exchange") })
        assertEquals("obs_held", AddressStore(app).token()!!.token)
    }

    @Test
    fun `check in now records the consent and starts the face session on the window with the observation token`() {
        progress = progress.replace(""""next_action":{"kind":"none"}""", """"next_action":{"kind":"check_in","available_now":true}""")
        val a = launch("acmebank://prompt?n=n1&w=win_1&code=abcDEF123456")
        waitFor("progress") { a.state().progress != null }
        AddressProgressActivity::class.java.getDeclaredMethod("startCheckIn").apply { isAccessible = true }.invoke(a)
        // The test app declares no location permission: the burst is empty and the check-in goes on.
        waitFor("the face capture") { shadowOf(a).peekNextStartedActivity() != null }
        val consent = requests.single { it.path!!.endsWith("/consents") }
        assertEquals("/v1/address/windows/win_1/consents", consent.path)
        assertEquals("Bearer obs_tok", consent.getHeader("Authorization"))
        val c = JSONObject(consent.body.readUtf8())
        assertEquals(setOf("purpose", "action", "text_version", "locale", "screen_id"), c.keys().asSequence().toSet())
        assertEquals("address.check_in", c.getString("purpose"))
        assertEquals("granted", c.getString("action"))
        assertEquals(AddressProgressActivity.CHECK_IN_SCREEN, c.getString("screen_id"))
        val init = requests.single { it.path!!.endsWith("/check-ins/init-session") }
        assertEquals("/v1/address/windows/win_1/check-ins/init-session", init.path)
        assertEquals("Bearer obs_tok", init.getHeader("Authorization"))
        assertEquals("""{"purpose":"check_in"}""", init.body.readUtf8())
        assertEquals(com.usesense.sdk.ui.HostedPageActivity::class.java.name, shadowOf(a).nextStartedActivity.component!!.className)
    }

    @Test
    fun `the face session's id goes to the window's check-ins with the burst, and the answer is shown`() {
        val a = launch("acmebank://prompt?n=n1&w=win_1&code=abcDEF123456")
        waitFor("progress") { a.state().progress != null }
        val token = AddressStore(app).token()!!
        val burst = com.usesense.sdk.flows.HaaBurst.encode("b_1", emptyList())
        val fn = AddressProgressActivity::class.members.first { it.name == "submitCheckIn" }
        fn.isAccessible = true
        kotlinx.coroutines.runBlocking { fn.callSuspend(a, token, burst, "ses_7", null) }
        val sub = requests.single { it.path!!.endsWith("/check-ins") }
        assertEquals("/v1/address/windows/win_1/check-ins", sub.path)
        assertEquals("Bearer obs_tok", sub.getHeader("Authorization"))
        assertEquals("""{"burst":{"burst_id":"b_1","readings":[]},"session_id":"ses_7"}""", sub.body.readUtf8())
        assertTrue(a.state().checkInResult!!.contains("did not match"))
        assertEquals(false, a.state().checkInGood)
    }

    private fun startOutOfRunCheckIn(): org.robolectric.android.controller.ActivityController<AddressProgressActivity> {
        progress = progress.replace(""""next_action":{"kind":"none"}""", """"next_action":{"kind":"check_in","available_now":true}""")
        val intent = Intent(app, AddressProgressActivity::class.java)
            .putExtra(AddressProgressActivity.EXTRA_API, api())
            .putExtra(AddressProgressActivity.EXTRA_LINK, "acmebank://prompt?n=n1&w=win_1&code=abcDEF123456")
        val controller = Robolectric.buildActivity(AddressProgressActivity::class.java, intent).setup()
        waitFor("progress") { controller.get().state().progress != null }
        AddressProgressActivity::class.java.getDeclaredMethod("startCheckIn").apply { isAccessible = true }.invoke(controller.get())
        return controller
    }

    /** Check-in slots from tomorrow at 18:00 to 21:00 on the phone's clock, one a day. */
    private fun upcoming(days: IntRange): Pair<String, List<Long>> {
        val zone = java.time.ZoneId.systemDefault()
        val base = java.time.LocalDate.now(zone).plusDays(1)
        val opens = days.map { java.time.ZonedDateTime.of(base.plusDays(it.toLong()), java.time.LocalTime.of(18, 0), zone).toInstant().toEpochMilli() }
        val json = opens.joinToString(",", "[", "]") {
            """{"opens_at":"${java.time.Instant.ofEpochMilli(it)}","closes_at":"${java.time.Instant.ofEpochMilli(it + 3 * 3_600_000L)}"}"""
        }
        return json to opens
    }

    private fun checkInSlotReminders() = AddressStore(app).scheduled().filter { it.template == "NT-CHECKIN-SLOT" && it.windowId == "win_1" }

    @Test
    fun `progress schedules a reminder for every upcoming check-in slot (NT-CHECKIN-SLOT)`() {
        val (slots, opens) = upcoming(0..2)
        progress = progress.replace(""""next_action":{"kind":"none"}""", """"next_action":{"kind":"check_in","available_now":false,"upcoming_slots":$slots}""")
        val a = launch("acmebank://prompt?n=n1&w=win_1&code=abcDEF123456")
        waitFor("the reminders") { checkInSlotReminders().size == 3 }
        assertEquals(opens, checkInSlotReminders().map { it.dueAtMs }.sorted())
        assertEquals(3, checkInSlotReminders().map { it.id }.toSet().size)
        assertNotNull(a)
    }

    @Test
    fun `a check-in just sent plans the reminders again from the progress read after it`() {
        val (slots, _) = upcoming(0..2)
        progress = progress.replace(""""next_action":{"kind":"none"}""", """"next_action":{"kind":"check_in","available_now":true,"upcoming_slots":$slots}""")
        val intent = Intent(app, AddressProgressActivity::class.java)
            .putExtra(AddressProgressActivity.EXTRA_API, api())
            .putExtra(AddressProgressActivity.EXTRA_LINK, "acmebank://prompt?n=n1&w=win_1&code=abcDEF123456")
        val controller = Robolectric.buildActivity(AddressProgressActivity::class.java, intent).setup()
        waitFor("the reminders") { checkInSlotReminders().size == 3 }
        // After this check-in the server lists one slot fewer.
        val (fewer, left) = upcoming(1..2)
        progress = progress.replace(slots, fewer)
        AddressProgressActivity::class.java.getDeclaredMethod("startCheckIn").apply { isAccessible = true }.invoke(controller.get())
        waitFor("the face capture") { com.usesense.sdk.ui.CaptureLaunchProbe.all().isNotEmpty() }
        com.usesense.sdk.ui.CaptureLaunchProbe.all().single().callback!!
            .onSuccess(com.usesense.sdk.UseSenseResult("ses_1", "enrollment", null, "APPROVE", "t"))
        waitFor("the answer") { controller.get().state().checkInResult != null }
        waitFor("the reminders planned again") { checkInSlotReminders().size == 2 }
        assertEquals(left, checkInSlotReminders().map { it.dueAtMs }.sorted())
    }

    @Test
    fun `an out-of-run check-in runs the selfie in the window's environment, never AUTO (A15)`() {
        val controller = startOutOfRunCheckIn()
        waitFor("the face capture") { com.usesense.sdk.ui.CaptureLaunchProbe.all().isNotEmpty() }
        assertEquals(com.usesense.sdk.UseSenseEnvironment.SANDBOX, com.usesense.sdk.ui.CaptureLaunchProbe.all().single().environment)
        assertNotNull(controller)
    }

    @Test
    fun `an out-of-run init-session without an environment starts no selfie (A15)`() {
        initSession = MockResponse().setBody(
            """{"session_id":"ses_1","session_token":"t","nonce":"n","policy":{"requires_audio":false,"requires_stepup":false,"challenge_type":"none"},
               "upload":{"max_frames":24,"target_fps":6,"capture_duration_ms":4000}}""",
        )
        val controller = startOutOfRunCheckIn()
        waitFor("the notice") { controller.get().state().notice != null }
        assertTrue(com.usesense.sdk.ui.CaptureLaunchProbe.all().isEmpty())
        assertNull(controller.get().state().checkInStatus)
    }

    @Test
    fun `an out-of-run check-in attaches an attestation over the init-session's nonce, the burst and the selfie's session (D1)`() {
        val before = com.usesense.sdk.flows.CheckInAttestation.tokenSource
        val asked = CopyOnWriteArrayList<String>()
        com.usesense.sdk.flows.CheckInAttestation.tokenSource = { _, data -> asked += data; "pi.token" }
        try {
            val controller = startOutOfRunCheckIn()
            waitFor("the face capture") { com.usesense.sdk.ui.CaptureLaunchProbe.all().isNotEmpty() }
            com.usesense.sdk.ui.CaptureLaunchProbe.all().single().callback!!
                .onSuccess(com.usesense.sdk.UseSenseResult("ses_1", "enrollment", null, "APPROVE", "t"))
            waitFor("the check-in") { requests.any { it.path!!.endsWith("/check-ins") } }
            val body = JSONObject(requests.single { it.path!!.endsWith("/check-ins") }.body.readUtf8())
            assertEquals(setOf("burst", "session_id", "attestation"), body.keys().asSequence().toSet())
            val burstId = body.getJSONObject("burst").getString("burst_id")
            assertEquals(listOf("$attestNonce|$burstId|ses_1|${com.usesense.sdk.flows.CheckInAttestation.sha256Hex(com.usesense.sdk.flows.CheckInAttestation.readingsText(body.getJSONObject("burst")))}"), asked.toList())
            assertEquals(
                """{"kind":"play_integrity","nonce":"$attestNonce","token":"pi.token","package_name":"${app.packageName}"}""",
                body.getJSONObject("attestation").toString(),
            )
            waitFor("the answer") { controller.get().state().checkInResult != null }
        } finally {
            com.usesense.sdk.flows.CheckInAttestation.tokenSource = before
        }
    }

    @Test
    fun `an out-of-run check-in whose token cannot be had goes without an attestation (D1)`() {
        val before = com.usesense.sdk.flows.CheckInAttestation.tokenSource
        com.usesense.sdk.flows.CheckInAttestation.tokenSource = { _, _ -> null }
        try {
            startOutOfRunCheckIn()
            waitFor("the face capture") { com.usesense.sdk.ui.CaptureLaunchProbe.all().isNotEmpty() }
            com.usesense.sdk.ui.CaptureLaunchProbe.all().single().callback!!
                .onSuccess(com.usesense.sdk.UseSenseResult("ses_1", "enrollment", null, "APPROVE", "t"))
            waitFor("the check-in") { requests.any { it.path!!.endsWith("/check-ins") } }
            val body = JSONObject(requests.single { it.path!!.endsWith("/check-ins") }.body.readUtf8())
            assertEquals(setOf("burst", "session_id"), body.keys().asSequence().toSet())
        } finally {
            com.usesense.sdk.flows.CheckInAttestation.tokenSource = before
        }
    }

    @Test
    fun `an out-of-run check-in refused for want of consent says so and keeps the window token (FS3)`() {
        checkInAnswer = MockResponse().setResponseCode(403).setBody("""{"error":"no grant","code":"consent_required"}""")
        val controller = startOutOfRunCheckIn()
        waitFor("the face capture") { com.usesense.sdk.ui.CaptureLaunchProbe.all().isNotEmpty() }
        com.usesense.sdk.ui.CaptureLaunchProbe.all().single().callback!!
            .onSuccess(com.usesense.sdk.UseSenseResult("ses_1", "enrollment", null, "APPROVE", "t"))
        waitFor("the notice") { controller.get().state().notice != null }
        assertEquals(com.usesense.sdk.flows.HaaRefusal.checkInText("consent_required"), controller.get().state().notice)
        assertEquals("the token is kept", "obs_tok", AddressStore(app).tokenFor("win_1")!!.token)
        assertNull(controller.get().state().checkInStatus)
    }

    @Test
    fun `an out-of-run init-session at today's limit says so (FS3)`() {
        initSession = MockResponse().setResponseCode(429).setBody("""{"error":"limit","code":"rate_limited"}""")
        val controller = startOutOfRunCheckIn()
        waitFor("the notice") { controller.get().state().notice != null }
        assertEquals("You have started as many check-ins as allowed today. Please try again tomorrow.", controller.get().state().notice)
        assertNotNull(AddressStore(app).tokenFor("win_1"))
    }

    @Test
    fun `a 403 on progress does not forget the window token (FS3)`() {
        hold(AddressToken("obs_held", "win_1", null, 0, api()))
        val held = progress
        progress = "__403__"
        try {
            val a = launch(null)
            waitFor("the error") { a.state().error != null }
            assertNotNull("a 403 keeps the token", AddressStore(app).tokenFor("win_1"))
        } finally {
            progress = held
        }
    }

    @Test
    fun `the out-of-run check-in consent is awaited, retried once, and the selfie waits for it (FS2)`() {
        consentStatus = 500
        try {
            val controller = startOutOfRunCheckIn()
            waitFor("the notice") { controller.get().state().notice != null }
            assertEquals(com.usesense.sdk.flows.HaaRefusal.CONSENT_FAILED, controller.get().state().notice)
            assertEquals(2, requests.count { it.path!!.endsWith("/consents") })
            assertTrue("no selfie without the grant", requests.none { it.path!!.endsWith("/check-ins/init-session") })
        } finally {
            consentStatus = 204
        }
    }

    // ── SDK-35: the unannounced check-in's countdown ─────────────────────────

    private fun launchFromPrompt(template: String, expiresAtMs: Long): AddressProgressActivity {
        val intent = Intent(app, AddressProgressActivity::class.java)
            .putExtra(AddressProgressActivity.EXTRA_API, api())
            .putExtra(AddressNotifications.EXTRA_NOTIFICATION, "n_u")
            .putExtra(AddressNotifications.EXTRA_ACTION, "check_in")
            .putExtra(AddressNotifications.EXTRA_WINDOW, "win_1")
            .putExtra(AddressNotifications.EXTRA_TEMPLATE, template)
            .putExtra(AddressNotifications.EXTRA_EXPIRES, expiresAtMs)
        return Robolectric.buildActivity(AddressProgressActivity::class.java, intent).setup().get()
    }

    @Test
    fun `opening the unannounced prompt starts a 20-minute countdown that survives reopening, and nothing starts after it (SDK-35)`() {
        progress = progress.replace(""""next_action":{"kind":"none"}""", """"next_action":{"kind":"check_in","available_now":true}""")
        hold(AddressToken("obs_held", "win_1", null, 0, api()))
        ObservationStore(app).clearAll()
        val t0 = java.time.Instant.parse("2026-12-02T18:00:00Z").toEpochMilli()
        var now = t0
        UnannouncedCheckIn.clock = { now }
        try {
            val expires = t0 + 2 * 3_600_000L
            val a = launchFromPrompt(UnannouncedCheckIn.PROMPT_TEMPLATE, expires)
            waitFor("progress") { a.state().progress != null }
            assertEquals(t0 + 20 * 60_000L, a.state().unannouncedDeadlineMs)
            // The words on screen are pinned in the in-run test (FlowsActivityHaaTest); here the state, which drives them.
            assertEquals("You have 20:00 to check in.", UnannouncedCheckIn.text(a.state().unannouncedDeadlineMs!!, now))

            // Opened again 5 minutes later: the 20 minutes do not start over.
            now = t0 + 5 * 60_000L
            val again = launchFromPrompt(UnannouncedCheckIn.PROMPT_TEMPLATE, expires)
            waitFor("progress again") { again.state().progress != null }
            assertEquals(t0 + 20 * 60_000L, again.state().unannouncedDeadlineMs)

            // Past the countdown: no consent, no selfie, and the person is told why.
            now = t0 + 20 * 60_000L
            AddressProgressActivity::class.java.getDeclaredMethod("startCheckIn").apply { isAccessible = true }.invoke(again)
            assertEquals(UnannouncedCheckIn.EXPIRED_TEXT, again.state().checkInResult)
            assertTrue(requests.none { it.path!!.endsWith("/consents") })

            // Inside it, the check-in goes ahead.
            now = t0 + 19 * 60_000L
            AddressProgressActivity::class.java.getDeclaredMethod("startCheckIn").apply { isAccessible = true }.invoke(again)
            waitFor("the consent") { requests.any { it.path!!.endsWith("/consents") } }
        } finally {
            UnannouncedCheckIn.clock = { System.currentTimeMillis() }
        }
    }

    @Test
    fun `any other prompt opens with no countdown`() {
        progress = progress.replace(""""next_action":{"kind":"none"}""", """"next_action":{"kind":"check_in","available_now":true}""")
        hold(AddressToken("obs_held", "win_1", null, 0, api()))
        val a = launchFromPrompt("NT-CHECK-IN-SLOT", 0L)
        waitFor("progress") { a.state().progress != null }
        assertNull(a.state().unannouncedDeadlineMs)
    }
}
