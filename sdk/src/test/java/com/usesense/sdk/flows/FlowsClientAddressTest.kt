package com.usesense.sdk.flows

import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

/** The Human at Address calls of the run client: paths, auth, bodies. */
class FlowsClientAddressTest {

    private val seen = mutableListOf<Request>()

    private fun client(status: Int = 200, body: String = "{}"): FlowsClient {
        val http = OkHttpClient.Builder().addInterceptor(
            Interceptor { chain ->
                val req = chain.request()
                seen += req
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(status).message("x")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            },
        ).build()
        return FlowsClient("fr_1", "tok_secret", "https://api.example", http)
    }

    @Test
    fun `reference reads go under the run with the run's token, and are read once per run`() {
        val c = client(body = """{"country":"NG","profile":{}}""")
        c.addressProfile("ng")
        c.addressProfile("NG")
        assertEquals(1, seen.size)
        val req = seen.single()
        assertEquals("https://api.example/v1/sdk/flow-runs/fr_1/address/profiles/NG", req.url.toString())
        assertEquals("Bearer tok_secret", req.header("Authorization"))
        assertNull("the token is never in the URL", req.url.queryParameter("t"))

        c.addressRegions("NG", "NG-LA", "Ìkẹjà road")
        val regions = seen.last().url
        assertEquals("/v1/sdk/flow-runs/fr_1/address/regions", regions.encodedPath)
        assertEquals("NG", regions.queryParameter("country"))
        assertEquals("NG-LA", regions.queryParameter("parent"))
        assertEquals("Ìkẹjà road", regions.queryParameter("q"))
        c.addressRegions("NG", null, null)
        assertNull(seen.last().url.queryParameter("parent"))
    }

    @Test
    fun `a consent is recorded with the screen and copy version shown (PR-1, PR-3)`() {
        val c = client(status = 204, body = "")
        c.recordAddressConsent("address.door_capture", "granted", "door_capture.v1", "door_capture.intro", "en-NG")
        val req = seen.single()
        assertEquals("/v1/sdk/flow-runs/fr_1/address/consents", req.url.encodedPath)
        val body = JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
        assertEquals("address.door_capture", body.getString("purpose"))
        assertEquals("granted", body.getString("action"))
        assertEquals("door_capture.v1", body.getString("text_version"))
        assertEquals("door_capture.intro", body.getString("screen_id"))
        assertEquals("en-NG", body.getString("locale"))
    }

    @Test
    fun `a refused consent is an error the caller can see`() {
        val c = client(status = 404, body = """{"error":"Address tools are not enabled","code":"address_not_enabled"}""")
        try {
            c.recordAddressConsent("address.claim", "granted", "v1", "s", "en")
            fail()
        } catch (e: FlowError) {
            assertEquals("address_not_enabled", e.serverCode)
        }
    }

    @Test
    fun `a door advance posts the inputs to the run and hands back the raw response`() {
        val c = client(body = """{"flowRun":{"id":"fr_1","state":"in_progress"},"door":{"checks":{"frontage_vision":"pass"}}}""")
        val inputs = DoorPhotoCapture.buildInputs(listOf(DoorPhotoCapture.Photo("doc_1", 0L, HaaBurst.encode("b1", emptyList()))))
        val (view, body) = c.advanceWithBody(inputs)
        assertEquals("fr_1", view.id)
        assertEquals("pass", body.getJSONObject("door").getJSONObject("checks").getString("frontage_vision"))
        val req = seen.single()
        assertEquals("/v1/sdk/flow-runs/fr_1/advance", req.url.encodedPath)
        assertEquals("Bearer tok_secret", req.header("Authorization"))
        val sent = JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
        assertEquals(inputs.toString(), sent.getJSONObject("inputs").toString())
    }
}
