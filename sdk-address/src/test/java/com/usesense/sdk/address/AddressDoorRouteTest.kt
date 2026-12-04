package com.usesense.sdk.address

import com.usesense.sdk.flows.DoorPhotoCapture
import com.usesense.sdk.flows.DoorScan
import com.usesense.sdk.flows.FlowError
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The door capture out of a run (haa-phase2b-contract.md section 6): the two window routes and their refusals. */
class AddressDoorRouteTest {
    private val seen = mutableListOf<Request>()
    private val token = AddressToken("obs_secret", "win 1", null, 0, "https://api.example")

    private fun client(status: Int = 200, body: String = "{}"): AddressClient {
        val http = OkHttpClient.Builder().addInterceptor(
            Interceptor { chain ->
                val req = chain.request()
                seen += req
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(status).message("x")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            },
        ).build()
        return AddressClient("https://api.example/", http)
    }

    private fun bodyOf(r: Request): String = Buffer().also { r.body!!.writeTo(it) }.readUtf8()

    @Test
    fun `a scan answer is posted to door-captures with the observation token, and the answer read back`() {
        val c = client(body = """{"outcome":"rescan","checks":{"tracking_quality":"fail"},"message_key":"door.scan_retry.tracking_quality","rescan_allowed":true,"retries_left":1}""")
        val inputs = DoorScan.inputs("scan", """{"kind":"door_scan"}""")
        val answer = DoorScan.decodeAnswer(c.doorCapture(token, inputs))!!
        val req = seen.single()
        assertEquals("POST", req.method)
        assertEquals("/v1/address/windows/win%201/door-captures", req.url.encodedPath)
        assertEquals("Bearer obs_secret", req.header("Authorization"))
        assertEquals(inputs.toString(), bodyOf(req))
        assertTrue(answer.canScanAgain)
    }

    @Test
    fun `a photo answer out of a run is exactly Phase 1's`() {
        val c = client(body = "{}")
        c.doorCapture(token, DoorPhotoCapture.buildInputs(emptyList(), DoorPhotoCapture.CAMERA_DENIED))
        assertEquals("""{"capability":"photo","photos":[],"camera_error":"denied"}""", bodyOf(seen.single()))
    }

    @Test
    fun `a keyframe goes to frontage-uploads as multipart with captureMethod scan_keyframe`() {
        val c = client(body = """{"document_id":"doc_9"}""")
        val id = c.frontageUpload(token, byteArrayOf(1, 2, 3), "image/jpeg", DoorScan.KEYFRAME_CAPTURE_METHOD)
        assertEquals("doc_9", id)
        val req = seen.single()
        assertEquals("/v1/address/windows/win%201/frontage-uploads", req.url.encodedPath)
        assertEquals("Bearer obs_secret", req.header("Authorization"))
        assertTrue(req.body!!.contentType().toString().startsWith("multipart/form-data"))
        val body = bodyOf(req)
        assertTrue(body.contains("name=\"captureMethod\"\r\nContent-Length: 13\r\n\r\nscan_keyframe"))
        assertFalse("only the image part and captureMethod", body.contains("documentType"))
        assertTrue(body.contains("name=\"file\"; filename=\"frontage.jpg\""))
        assertFalse("the token is never in the URL", req.url.toString().contains("obs_secret"))
    }

    @Test
    fun `the progress read announces the door capabilities in X-UseSense-Capabilities`() {
        val c = client(body = "{}")
        c.progress(token, listOf("door_photo_v1", "door_scan_v1"))
        val req = seen.single()
        assertEquals("/v1/address/windows/win%201/progress", req.url.encodedPath)
        assertEquals("door_photo_v1,door_scan_v1", req.header("X-UseSense-Capabilities"))
        assertEquals(null, req.url.query)
        c.progress(token)
        assertEquals(null, seen.last().header("X-UseSense-Capabilities"))
    }

    @Test
    fun `the progress view offers the scan only through next_action door_capture with a scan block`() {
        fun view(next: String) = ProgressView.decode(JSONObject("""{"window_id":"w","state":"active","next_action":$next}"""))
        val scan = view("""{"kind":"door_capture","scan":{"min_path_m":5,"max_path_m":150,"min_duration_s":15,"max_duration_s":120,"retries_left":1}}""")
        assertEquals("door_capture", scan.nextAction)
        assertEquals(com.usesense.sdk.flows.DoorScanBlock(5.0, 150.0, 15, 120, 1), scan.doorScan)
        assertEquals("no scan block: photos only", null, view("""{"kind":"door_capture"}""").doorScan)
        assertEquals("only for the door capture", null, view("""{"kind":"check_in","scan":{"retries_left":1}}""").doorScan)
    }

    @Test
    fun `an image over 4 MiB is not sent`() {
        val c = client(body = """{"document_id":"doc_9"}""")
        try {
            c.frontageUpload(token, ByteArray(AddressClient.MAX_FRONTAGE_BYTES + 1), "image/jpeg", "camera")
            fail("expected a refusal")
        } catch (e: FlowError) {
            assertEquals(FlowError.Code.INVALID_INPUT, e.code)
        }
        assertTrue(seen.isEmpty())
        c.frontageUpload(token, ByteArray(AddressClient.MAX_FRONTAGE_BYTES), "image/jpeg", "camera")
        assertEquals(1, seen.size)
    }

    @Test
    fun `refusals keep their codes, scan_not_offered falls back to photos, door_not_pending and window_ended end it`() {
        fun refused(status: Int, code: String): FlowError = try {
            client(status, """{"error":"no","code":"$code"}""").doorCapture(token, JSONObject())
            fail("expected $code")
            throw IllegalStateException()
        } catch (e: FlowError) {
            e
        }
        assertTrue(DoorScan.isScanNotOffered(refused(409, "scan_not_offered")))
        val notPending = refused(409, "door_not_pending")
        assertEquals("door_not_pending", notPending.serverCode)
        assertEquals("The front of this place is already done, or not needed now.", AddressDoorActivity.outOfRunText(notPending))
        val ended = refused(410, "window_ended")
        assertTrue(com.usesense.sdk.flows.HaaRefusal.forgetsToken(ended))
        assertEquals("consent_required", refused(403, "consent_required").serverCode)
        assertEquals("invalid_request", refused(400, "invalid_request").serverCode)
    }

    // ── The address vision check on the window route (vision contract section 4) ──

    @Test
    fun `a window upload returns its vision, and the vision refusals keep their codes`() {
        val stored = client(body = """{"document_id":"doc_9","vision":{"class":"gate","confidence":0.7,"blurred":true,"faces":0,"plates":2,"signboard":"Plot 14"}}""")
            .frontageUploadWithVision(token, byteArrayOf(1, 2, 3), "image/jpeg", DoorPhotoCapture.CAPTURE_METHOD)
        assertEquals("doc_9", stored.documentId)
        assertEquals("gate", stored.vision!!.cls)
        assertTrue(stored.vision!!.blurred)
        assertEquals("Plot 14", stored.vision!!.signboard)
        assertEquals(null, client(body = """{"document_id":"doc_8"}""").frontageUploadWithVision(token, byteArrayOf(1), "image/jpeg", "camera").vision)

        listOf(
            422 to "not_checked:frontage_blur" to com.usesense.sdk.flows.VisionCheck.Refusal.BLUR_FAILED,
            422 to "interior_image" to com.usesense.sdk.flows.VisionCheck.Refusal.INTERIOR,
            503 to "vision_unavailable" to com.usesense.sdk.flows.VisionCheck.Refusal.UNAVAILABLE,
        ).forEach { (sc, refusal) ->
            val (status, code) = sc
            val up = kotlinx.coroutines.runBlocking {
                com.usesense.sdk.flows.FrontageUpload.of {
                    client(status, """{"error":"x","code":"$code","message_key":"k"}""").frontageUploadWithVision(token, byteArrayOf(1), "image/jpeg", "camera")
                }
            }
            assertEquals(code, com.usesense.sdk.flows.FrontageUpload.Refused(refusal), up)
        }
    }

    @Test
    fun `the window's door answer retake reads as the shop front again`() {
        val body = client(body = """{"outcome":"retake","checks":{"at_place":"not_checked","frontage_vision":"fail"},"message_key":"door.retake.shop_front","rescan_allowed":false,"retries_left":0}""")
            .doorCapture(token, DoorPhotoCapture.buildInputs(emptyList()))
        val outcome = DoorPhotoCapture.decodeOutcome(JSONObject().put("door", body))!!
        assertTrue(outcome.retake)
        assertEquals(AddressCopy(null).t("door.retake.shop_front"), DoorPhotoCapture.reviewText(outcome))
    }
}
