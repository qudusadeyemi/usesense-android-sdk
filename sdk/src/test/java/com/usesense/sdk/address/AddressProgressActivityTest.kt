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

/** The progress screen against a mock server: the link's code swapped once, then progress under the token. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AddressProgressActivityTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    @Volatile private var exchange: MockResponse = MockResponse().setBody("""{"token":"obs_tok","window_id":"win_1","expires_at":"2099-01-01T00:00:00Z"}""")

    private val progress = """{"window_id":"win_1","profile":"home","route":"passive","state":"observing","units":{"confirmed":1,"needed":3},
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
        assertEquals("address.physical_activity", body.getString("purpose"))
        assertEquals("withdrawn", body.getString("action"))
    }
}
