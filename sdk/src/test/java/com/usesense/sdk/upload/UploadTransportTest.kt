package com.usesense.sdk.upload

import com.usesense.sdk.flows.FlowError
import com.usesense.sdk.flows.FlowsClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** FlowsClient.uploadDocument through an UploadCall: same body, real bytes, the item's key (SPEC section 2). */
class UploadTransportTest {
    private lateinit var server: MockWebServer

    @Before fun setUp() { server = MockWebServer().apply { start() } }
    @After fun tearDown() { server.shutdown() }

    private fun client() = FlowsClient("fr_1", "tok", server.url("/").toString().trimEnd('/'))

    @Test
    fun `the document body is unchanged, with the Idempotency-Key and counted bytes`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"document_id":"doc_1","status":"completed"}"""))
        val seen = mutableListOf<Pair<Long, Long>>()
        val call = UploadCall.standalone("key-123") { sent, total -> seen += sent to total }
        val res = client().uploadDocument(call, data = "QUJD", mimeType = "image/jpeg", side = "front", documentType = "passport", captureMethod = "camera")
        assertEquals("doc_1", res.documentId)
        val req = server.takeRequest()
        assertEquals("key-123", req.getHeader("Idempotency-Key"))
        assertTrue(req.getHeader("Authorization")!!.startsWith("Bearer "))
        val body = JSONObject(req.body.readUtf8())
        assertEquals("QUJD", body.getString("data"))
        assertEquals("image/jpeg", body.getString("mimeType"))
        assertEquals("front", body.getString("side"))
        assertEquals("passport", body.getString("documentType"))
        assertEquals("camera", body.getString("captureMethod"))
        assertEquals(0L, seen.first().first)
        assertEquals(seen.last().second, seen.last().first)
        assertEquals(req.bodySize, seen.last().second)
    }

    @Test
    fun `a 503 carries its status for the queue to retry`() {
        server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":"later","code":"provider_unavailable"}"""))
        try {
            client().uploadDocument(UploadCall.standalone(), "QUJD", "image/jpeg", "front", null, null)
            fail("expected a FlowError")
        } catch (e: FlowError) {
            assertEquals(503, e.httpStatus)
            assertTrue(UploadErrors.classify(e) is UploadErrorClass.Retry)
        }
    }

    @Test
    fun `a 429 carries Retry-After`() {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "4").setBody("""{"error":"slow down"}"""))
        try {
            client().uploadDocument(UploadCall.standalone(), "QUJD", "image/jpeg", "front", null, null)
            fail("expected a FlowError")
        } catch (e: FlowError) {
            assertEquals(429, e.httpStatus)
            assertEquals(4_000L, e.retryAfterMs)
            assertEquals(UploadErrorClass.Retry(4_000L), UploadErrors.classify(e))
        }
    }

    @Test
    fun `a 422 is not retried`() {
        server.enqueue(MockResponse().setResponseCode(422).setBody("""{"error":"x","code":"interior_image"}"""))
        try {
            client().uploadDocument(UploadCall.standalone(), "QUJD", "image/jpeg", "single", "frontage", "camera")
            fail("expected a FlowError")
        } catch (e: FlowError) {
            assertEquals(422, e.httpStatus)
            assertNull(e.retryAfterMs)
            assertEquals(UploadErrorClass.Fatal, UploadErrors.classify(e))
        }
    }

    @Test
    fun `a 409 upload_in_progress carries its code and Retry-After`() {
        server.enqueue(MockResponse().setResponseCode(409).setHeader("Retry-After", "2").setBody("""{"error":"busy","code":"upload_in_progress"}"""))
        try {
            client().uploadDocument(UploadCall.standalone(), "QUJD", "image/jpeg", "front", null, null)
            fail("expected a FlowError")
        } catch (e: FlowError) {
            assertTrue(UploadErrors.isInProgress(e))
            assertEquals(2_000L, e.retryAfterMs)
        }
    }

    @Test
    fun `no OkHttp read or call timeout ends an upload while the server checks`() {
        // A client whose own timeouts are 1 s; the answer takes 2 s. The queue owns timing.
        val quick = okhttp3.OkHttpClient.Builder()
            .readTimeout(1, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(1, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"document_id":"doc_slow","status":"completed"}""")
                .setHeadersDelay(2, java.util.concurrent.TimeUnit.SECONDS),
        )
        val c = FlowsClient("fr_1", "tok", server.url("/").toString().trimEnd('/'), quick)
        val res = c.uploadDocument(UploadCall.standalone(), "QUJD", "image/jpeg", "front", null, null)
        assertEquals("doc_slow", res.documentId)
    }
}
