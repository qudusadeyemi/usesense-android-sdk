package com.usesense.sdk.flows

import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The phone's maker and model, for the per-model door scan switch (DR-7):
 * `client.device` next to the capabilities in a run, and the
 * `X-UseSense-Device` header on the run read (the progress read out of a
 * run is tested in sdk-address).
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
    fun `the header value is printable ASCII, and an unknown phone sends none`() {
        assertEquals("Xiaomi/Redmi Note 8?", ClientDevice("Xiaomi", "Redmi Note 8é").header())
        assertEquals("a/b", ClientDevice(" a\n", "b\t").header())
        assertEquals(null, ClientDevice("", "").header())
    }
}
