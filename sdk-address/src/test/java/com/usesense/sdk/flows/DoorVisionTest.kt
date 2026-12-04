package com.usesense.sdk.flows

import com.usesense.sdk.address.AddressCopy
import com.usesense.sdk.door.DoorScanAvailability
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The address vision check as the door screens read it (vision contract section 4, DR-16, DR-19). */
class DoorVisionTest {

    private val copy = AddressCopy(null)

    @Test
    fun `the upload's vision decodes, and blurred is true only when the server says true`() {
        val v = DoorVision.decode(JSONObject("""{"class":"shop_front","confidence":0.82,"blurred":true,"faces":1,"plates":0,"signboard":"Mama Put Kitchen"}"""))!!
        assertEquals("shop_front", v.cls)
        assertEquals(0.82, v.confidence, 1e-9)
        assertTrue(v.blurred)
        assertEquals(1, v.faces)
        assertEquals("Mama Put Kitchen", v.signboard)
        assertNull(v.doorNumber)
        assertFalse(DoorVision.decode(JSONObject("""{"class":"gate","confidence":0.6,"blurred":"true"}"""))!!.blurred)
        assertFalse(DoorVision.decode(JSONObject("""{"class":"gate","confidence":0.6}"""))!!.blurred)
        assertNull(DoorVision.decode(JSONObject("""{"confidence":0.6,"blurred":true}""")))
        assertNull(DoorVision.decode(null))
    }

    @Test
    fun `each refusal code has its words, and only the image refusals ask for a retake`() {
        fun of(code: String) = VisionCheck.refusalOf(FlowError(FlowError.Code.UNKNOWN, "x", code))
        assertEquals(VisionCheck.Refusal.BLUR_FAILED, of("not_checked:frontage_blur"))
        assertEquals(VisionCheck.Refusal.INTERIOR, of("interior_image"))
        assertEquals(VisionCheck.Refusal.UNAVAILABLE, VisionCheck.refusalOf(FlowError(FlowError.Code.PROVIDER_UNAVAILABLE, "x", "vision_unavailable")))
        assertNull(of("invalid_request"))
        assertNull(VisionCheck.refusalOf(java.io.IOException()))
        assertTrue(VisionCheck.Refusal.BLUR_FAILED.retake)
        assertTrue(VisionCheck.Refusal.INTERIOR.retake)
        assertFalse("an outage is never a failure: try again later", VisionCheck.Refusal.UNAVAILABLE.retake)
        assertEquals(copy.t("door.retake.blur_failed"), VisionCheck.text(VisionCheck.Refusal.BLUR_FAILED, copy))
        assertEquals(copy.t("door.retake.interior"), VisionCheck.text(VisionCheck.Refusal.INTERIOR, copy))
        assertEquals(copy.t("door.vision_unavailable"), VisionCheck.text(VisionCheck.Refusal.UNAVAILABLE, copy))
        VisionCheck.KEYS.forEach { assertTrue(it, DoorScan.messageText(it) != null) }
    }

    @Test
    fun `what the check saw is said in plain words, and blurring only when every image says so`() {
        val home = DoorVision("dwelling_front", 0.9, true, 0, 1, null, "12B")
        val shop = DoorVision("shop_front", 0.8, true, 2, 0, "Mama Put Kitchen", null)
        assertEquals(
            listOf("The check saw a shop front.", "Door number read: 12B", "Sign read: Mama Put Kitchen", "Faces and number plates were blurred."),
            VisionCheck.seenLines(listOf(home, shop), copy),
        )
        val unblurred = shop.copy(blurred = false)
        val lines = VisionCheck.seenLines(listOf(home, unblurred), copy)
        assertTrue(lines.none { it.contains("blur", ignoreCase = true) })
        assertEquals("The check saw something it could not place.", VisionCheck.seenLines(listOf(home.copy(cls = "spaceship")), copy).first())
        assertEquals("nothing is said when the check did not run", emptyList<String>(), VisionCheck.seenLines(emptyList(), copy))
    }

    @Test
    fun `a retake outcome asks for the shop front again, even without checks`() {
        val retake = DoorPhotoCapture.decodeOutcome(JSONObject("""{"door":{"outcome":"retake","checks":{},"message_key":"door.retake.shop_front","rescan_allowed":false,"retries_left":0}}"""))!!
        assertTrue(retake.retake)
        assertEquals(copy.t("door.retake.shop_front"), DoorPhotoCapture.reviewText(retake))
        val accepted = DoorPhotoCapture.decodeOutcome(JSONObject("""{"door":{"outcome":"accepted","checks":{"frontage_vision":"pass"},"message_key":"door.photos_received"}}"""))!!
        assertFalse(accepted.retake)
        assertNull(DoorPhotoCapture.decodeOutcome(JSONObject("""{"door":{"outcome":"accepted","checks":{}}}""")))
    }

    @Test
    fun `an upload result is stored with its vision, refused with its reason, or failed`() = runBlocking {
        assertEquals(FrontageUpload.Stored("d1", null), FrontageUpload.of { FrontageUpload.Stored("d1", null) })
        assertEquals(FrontageUpload.Failed, FrontageUpload.of { null })
        assertEquals(FrontageUpload.Refused(VisionCheck.Refusal.INTERIOR), FrontageUpload.of { throw FlowError(FlowError.Code.UNKNOWN, "x", "interior_image") })
        assertEquals(FrontageUpload.Failed, FrontageUpload.of { throw FlowError(FlowError.Code.NETWORK_UNAVAILABLE, "x") })
    }

    @Test
    fun `a refused keyframe stops the scan with its reason and keeps what was stored`() = runBlocking {
        val dir = kotlin.io.path.createTempDirectory("scan").toFile()
        val rec = java.io.File(dir, "recording.json").apply { writeText("{}") }
        val kf = listOf("start", "mid", "door").associateWith { java.io.File(dir, "$it.jpg").apply { writeBytes(byteArrayOf(1)) } }
        val scan = DoorScan.Finished(DoorScan.SCAN_DEPTH, rec, kf, 0)
        val provider = object : com.usesense.sdk.door.DoorScanProvider {
            override fun availability(context: android.content.Context) = DoorScanAvailability.READY
            override fun supportsDepth(context: android.content.Context) = true
            override fun scanIntent(context: android.content.Context, request: com.usesense.sdk.door.DoorScanRequest) = throw UnsupportedOperationException()
            override fun payload(recording: java.io.File, scanId: String, retry: Int, keyframeDocumentIds: Map<String, String>) = "{}"
        }
        var n = 0
        val prepared = DoorScan.prepare(scan, provider, upload = { n++; if (n == 2) throw KeyframeRefused(VisionCheck.Refusal.BLUR_FAILED) else "doc_$n" }) { null }
        assertTrue(prepared is DoorScan.Prepared.Refused)
        assertEquals(VisionCheck.Refusal.BLUR_FAILED, (prepared as DoorScan.Prepared.Refused).refusal)
        assertEquals("the first keyframe stays stored", 1, scan.documentIds.size)
    }
}
