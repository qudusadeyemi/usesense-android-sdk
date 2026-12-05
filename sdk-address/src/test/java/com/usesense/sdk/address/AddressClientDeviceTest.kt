package com.usesense.sdk.address

import com.usesense.sdk.flows.ClientDevice
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Test

/** The phone's maker and model on the progress read out of a run (DR-7). */
class AddressClientDeviceTest {
    private val phone = ClientDevice("samsung", "SM-A035F")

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
}
