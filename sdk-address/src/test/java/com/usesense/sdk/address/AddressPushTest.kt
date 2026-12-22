package com.usesense.sdk.address

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Hosted push: the app's FCM token is registered for every window held, and a tapped Sense push opens its prompt. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AddressPushTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        AddressPush.forget(app)
        AddressPush.launch = { work -> runBlocking { work() } }
    }

    @After
    fun tearDown() {
        server.shutdown()
        AddressPush.forget(app)
    }

    private fun window(id: String, type: String = AddressToken.OBSERVATION) =
        AddressToken("obs_$id", id, null, 0, server.url("/").toString(), type)

    @Test
    fun `the token is registered for every observation window, and a window saved later is registered too`() {
        repeat(3) { server.enqueue(MockResponse().setResponseCode(204)) }
        AddressPush.register(app, listOf(window("win_1"), window("win_2"), AddressToken("adr_1", null, "c1", 0, server.url("/").toString(), AddressToken.ADDRESS)), "fcm-token-1")
        val first = server.takeRequest()
        assertEquals("PUT", first.method)
        assertEquals("/v1/address/windows/win_1/push-token", first.path)
        assertEquals("Bearer obs_win_1", first.getHeader("Authorization"))
        val body = JSONObject(first.body.readUtf8())
        assertEquals("android", body.getString("platform"))
        assertEquals("fcm-token-1", body.getString("token"))
        assertEquals("/v1/address/windows/win_2/push-token", server.takeRequest().path)
        assertEquals(2, server.requestCount)

        // No token handed over: a saved window sends nothing.
        AddressPush.onWindowSaved(app, window("win_3"))
        assertEquals(2, server.requestCount)
        app.getSharedPreferences("usesense_address_push", Context.MODE_PRIVATE).edit().putString("fcm_token", "fcm-token-2").commit()
        AddressPush.onWindowSaved(app, window("win_3"))
        assertEquals("/v1/address/windows/win_3/push-token", server.takeRequest().path)
    }

    @Test
    fun `a Sense push is told apart from anyone else's, and its tap names the prompt`() {
        assertTrue(AddressCheck.isAddressPush(mapOf("usesense_notification_id" to "n_7", "usesense_window_id" to "win_1")))
        assertFalse(AddressCheck.isAddressPush(mapOf("notification_id" to "n_7")))
        val tap = Intent().putExtra("usesense_notification_id", "n_7").putExtra("usesense_window_id", "win_1")
        assertEquals(AddressDeepLink("n_7", null, "win_1", null, null), AddressPush.tapLink(tap))
        assertNull(AddressPush.tapLink(Intent().putExtra("other", "x")))
    }

    @Test
    fun `showPush refuses anyone else's message and drops an expired one`() {
        assertFalse(AddressCheck.showPush(app, mapOf("a" to "b"), "t", "b"))
        assertTrue(AddressCheck.showPush(app, mapOf("usesense_notification_id" to "n_1", "usesense_expires_at" to "2001-01-01T00:00:00Z"), "t", "b"))
    }
}
