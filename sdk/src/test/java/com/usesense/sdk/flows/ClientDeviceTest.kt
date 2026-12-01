package com.usesense.sdk.flows

import com.usesense.sdk.address.AddressClient
import com.usesense.sdk.address.AddressToken
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The phone's maker and model, for the per-model door scan switch (DR-7):
 * `client.device` next to the capabilities in a run, and the
 * `X-UseSense-Device` header on the progress read out of a run.
 */
class ClientDeviceTest {
    private val phone = ClientDevice("samsung", "SM-A035F")

    private fun runView() = JSONObject(
        """{"flowRun":{"id":"fr_1","state":"pending","outcome":null,"cursorStepId":null,"environment":"production","pendingAction":null},"definitionSteps":[],"stepRuns":[],"branding":null}""",
    )

    private fun capturing(seen: MutableList<Request>) = OkHttpClient.Builder().addInterceptor(
        Interceptor { chain ->
            val req = chain.request()
            seen += req
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(runView().toString().toResponseBody("application/json".toMediaType())).build()
        },
    ).build()

    private fun body(req: Request) = JSONObject(okio.Buffer().also { req.body!!.writeTo(it) }.readUtf8())

    @Test
    fun `an advance sends client device with the capabilities`() {
        val seen = ArrayList<Request>()
        val client = FlowsClient("fr_1", "t", "https://api.usesense.ai", capturing(seen))
        client.device = phone
        client.advance(JSONObject().put("x", 1))
        val c = body(seen.single()).getJSONObject("client")
        assertEquals(JSONObject().put("manufacturer", "samsung").put("model", "SM-A035F").toString(), c.getJSONObject("device").toString())
        assertEquals(true, c.has("capabilities"))
    }

    @Test
    fun `a run view read sends the device with its capabilities`() {
        val seen = ArrayList<Request>()
        val client = FlowsClient("fr_1", "t", "https://api.usesense.ai", capturing(seen))
        client.device = phone
        client.get()
        assertEquals("samsung/SM-A035F", seen.single().header(ClientDevice.HEADER))
    }

    @Test
    fun `the progress read sends X-UseSense-Device`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"window_id":"win_1"}"""))
        server.start()
        try {
            AddressClient(server.url("/").toString()).progress(AddressToken("obs_1", "win_1", null, 0, ""), listOf("door_photo_v1"), phone)
            val req = server.takeRequest()
            assertEquals("X-UseSense-Device", ClientDevice.HEADER)
            assertEquals("samsung/SM-A035F", req.getHeader("X-UseSense-Device"))
            assertEquals("door_photo_v1", req.getHeader(AddressClient.CAPABILITIES_HEADER))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `the header value is printable ASCII, and an unknown phone sends none`() {
        assertEquals("Xiaomi/Redmi Note 8?", ClientDevice("Xiaomi", "Redmi Note 8é").header())
        assertEquals("a/b", ClientDevice(" a\n", "b\t").header())
        assertEquals(null, ClientDevice("", "").header())
    }
}
