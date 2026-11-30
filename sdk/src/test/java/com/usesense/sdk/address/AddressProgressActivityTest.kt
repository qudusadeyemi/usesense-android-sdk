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

    @Volatile private var initSession: MockResponse = MockResponse().setBody(
        """{"session_id":"ses_1","session_token":"t","nonce":"n","policy":{"requires_audio":false,"requires_stepup":false,"challenge_type":"none"},
           "upload":{"max_frames":24,"target_fps":6,"capture_duration_ms":4000}}""",
    )
    @Volatile private var progress = """{"window_id":"win_1","profile":"home","route":"passive","state":"observing","units":{"confirmed":1,"needed":3},
        "days":[],"ends_at":"2026-12-06T22:00:00Z","health":{"state":"working"},"next_action":{"kind":"none"}}"""

    @Before
    fun setUp() {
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
                        path.endsWith("/progress") -> MockResponse().setBody(progress)
                        path.endsWith("/check-ins/init-session") -> initSession
                        path.endsWith("/check-ins") -> MockResponse().setBody("""{"result":"not_at_place","message_key":"check_in.not_at_place"}""")
                        path.endsWith("/consents") || path.endsWith("/stop") -> MockResponse().setResponseCode(204)
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            start()
        }
    }

    @After
    fun tearDown() {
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
        AddressProgressActivity::class.java.getDeclaredField("state").apply { isAccessible = true }.get(this) as ProgressScreenState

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
        val a = launch("usesense-address://prompt?n=n1&w=win_1&code=abcDEF123456")
        waitFor("progress") { a.state().progress != null }

        assertEquals("/v1/address/tokens/exchange", requests[0].path)
        val ex = JSONObject(requests[0].body.readUtf8())
        assertEquals(setOf("code", "binding"), ex.keys().asSequence().toSet())
        assertEquals(AddressStore(app).bindingId(), ex.getString("binding"))
        val pr = requests[1]
        assertEquals("/v1/address/windows/win_1/progress", pr.path)
        assertEquals("Bearer obs_tok", pr.getHeader("Authorization"))
        assertEquals("obs_tok", AddressStore(app).token()!!.token)
        assertTrue(a.state().progress!!.headline().startsWith("1 of 3 nights confirmed."))
        assertNull("the code is not kept on the intent", a.intent.getStringExtra(AddressProgressActivity.EXTRA_LINK))
    }

    @Test
    fun `a used or lapsed code says so and offers no retry`() {
        exchange = MockResponse().setResponseCode(410).setBody("""{"error":"gone","code":"code_invalid"}""")
        val a = launch("usesense-address://prompt?n=n1&code=abcDEF123456")
        waitFor("the error") { a.state().error != null }
        assertTrue(a.state().error!!.contains("expired or has already been used"))
        assertEquals(false, a.state().canRetry)
        assertNull(AddressStore(app).token())
    }

    @Test
    fun `stopping one purpose sends a withdrawal for that purpose only (PR-2, PR-4)`() {
        val a = launch("usesense-address://prompt?code=abcDEF123456")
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
            val a = launch("usesense-address://prompt?code=abcDEF123456")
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
        val a = launch("usesense-address://prompt?n=n1&w=win_1&code=abcDEF123456")
        waitFor("progress") { a.state().progress != null }
        assertTrue("no exchange", requests.none { it.path!!.endsWith("/tokens/exchange") })
        assertEquals("Bearer obs_held", requests.single { it.path!!.endsWith("/progress") }.getHeader("Authorization"))
    }

    @Test
    fun `a code for another window is still exchanged, and the new observation token becomes the window's token`() {
        hold(AddressToken("obs_old", "win_0", null, 0, server.url("/").toString().trimEnd('/')))
        val a = launch("usesense-address://prompt?n=n1&w=win_1&code=abcDEF123456")
        waitFor("progress") { a.state().progress != null }
        assertEquals(1, requests.count { it.path!!.endsWith("/tokens/exchange") })
        assertEquals("obs_tok", AddressStore(app).token()!!.token)
        assertEquals("win_1", AddressStore(app).token()!!.windowId)
    }

    @Test
    fun `an address token from a claim prompt never replaces the window's token`() {
        hold(AddressToken("obs_held", "win_1", null, 0, server.url("/").toString().trimEnd('/')))
        exchange = MockResponse().setBody("""{"token":"adt_1","token_type":"address","claim_id":"clm_1","expires_at":"2099-01-01T00:00:00Z","attestation_tier":"none"}""")
        val a = launch("usesense-address://prompt?n=n1&c=clm_1&code=abcDEF123456")
        waitFor("progress") { a.state().progress != null }
        assertEquals(1, requests.count { it.path!!.endsWith("/tokens/exchange") })
        assertEquals("obs_held", AddressStore(app).token()!!.token)
    }

    @Test
    fun `check in now records the consent and starts the face session on the window with the observation token`() {
        progress = progress.replace(""""next_action":{"kind":"none"}""", """"next_action":{"kind":"check_in","available_now":true}""")
        val a = launch("usesense-address://prompt?n=n1&w=win_1&code=abcDEF123456")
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
        val a = launch("usesense-address://prompt?n=n1&w=win_1&code=abcDEF123456")
        waitFor("progress") { a.state().progress != null }
        val token = AddressStore(app).token()!!
        val burst = com.usesense.sdk.flows.HaaBurst.encode("b_1", emptyList())
        val fn = AddressProgressActivity::class.members.first { it.name == "submitCheckIn" }
        fn.isAccessible = true
        kotlinx.coroutines.runBlocking { fn.callSuspend(a, token, burst, "ses_7") }
        val sub = requests.single { it.path!!.endsWith("/check-ins") }
        assertEquals("/v1/address/windows/win_1/check-ins", sub.path)
        assertEquals("Bearer obs_tok", sub.getHeader("Authorization"))
        assertEquals("""{"burst":{"burst_id":"b_1","readings":[]},"session_id":"ses_7"}""", sub.body.readUtf8())
        assertTrue(a.state().checkInResult!!.contains("did not match"))
        assertEquals(false, a.state().checkInGood)
    }
}
