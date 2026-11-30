package com.usesense.sdk.flows

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The check-in and door payloads: the burst the residency engine reads
 * (`CheckInBurst`, residency/types.ts), the check-in advance (engine.ts
 * submitCheckIn) and the door advance and the vision checks it may carry.
 */
class HaaCaptureKindsTest {

    @Test
    fun `a burst sends every usable reading with its own mock flag, accuracy and capture time`() {
        val burst = HaaBurst.encode(
            "b1",
            listOf(
                LocationReading(6.5, 3.3, accuracyM = 12.5f, capturedAtMs = 1_764_000_000_000L),
                LocationReading(6.6, 3.4, accuracyM = null, mock = true, capturedAtMs = 0L),
                LocationReading(0.0, 0.0, accuracyM = 5f),
            ),
            nowMs = 1_764_000_001_000L,
        )
        assertEquals("b1", burst.getString("burst_id"))
        val readings = burst.getJSONArray("readings")
        assertEquals("null island is not a reading", 2, readings.length())
        val first = readings.getJSONObject(0)
        assertEquals(setOf("lat", "lng", "accuracy_m", "captured_at", "mock"), first.keys().asSequence().toSet())
        assertEquals(12.5, first.getDouble("accuracy_m"), 0.0)
        assertEquals("2025-11-24T16:00:00.000Z", first.getString("captured_at"))
        assertFalse(first.getBoolean("mock"))
        val second = readings.getJSONObject(1)
        assertTrue("a mocked reading is sent flagged: the engine counts it (RE-52)", second.getBoolean("mock"))
        assertTrue(second.isNull("accuracy_m"))
        assertEquals("a reading with no time takes the send time", "2025-11-24T16:00:01.000Z", second.getString("captured_at"))
        assertFalse("no radio lists without the setup pepper", burst.has("wifi") || burst.has("cell"))
    }

    @Test
    fun `the check-in advance is the burst and the face session`() {
        val burst = HaaBurst.encode("b1", emptyList())
        val inputs = CheckInCapture.encodeInputs(burst, "ses_1", "idn_1")
        assertEquals(setOf("burst", "session_id", "identity_id"), inputs.keys().asSequence().toSet())
        assertEquals("ses_1", inputs.getString("session_id"))
        assertFalse(CheckInCapture.encodeInputs(burst, "ses_1", null).has("identity_id"))
    }

    @Test
    fun `one to three door photos`() {
        assertFalse(DoorPhotoCapture.canSubmit(0))
        assertTrue(DoorPhotoCapture.canSubmit(1))
        assertTrue(DoorPhotoCapture.canSubmit(3))
        assertFalse(DoorPhotoCapture.canTakeAnother(3))
    }

    @Test
    fun `the door advance is the iOS and web contract, field for field`() {
        val burst = HaaBurst.encode(
            "8f0e4b1c-0000-4000-8000-000000000001",
            listOf(LocationReading(6.5, 3.3, accuracyM = 12.5f, capturedAtMs = 1_764_000_000_500L)),
        )
        val inputs = DoorPhotoCapture.buildInputs(
            listOf(
                DoorPhotoCapture.Photo("doc_1", 1_764_000_000_000L, burst),
                DoorPhotoCapture.Photo("doc_2", 1_764_000_005_000L, HaaBurst.encode("b2", emptyList())),
            ),
        )
        assertEquals("no camera_error when photos were taken", setOf("capability", "photos"), inputs.keys().asSequence().toSet())
        assertEquals("photo", inputs.getString("capability"))
        val photos = inputs.getJSONArray("photos")
        assertEquals(2, photos.length())
        val first = photos.getJSONObject(0)
        assertEquals(setOf("document_id", "captured_at", "burst"), first.keys().asSequence().toSet())
        assertEquals("doc_1", first.getString("document_id"))
        assertEquals("2025-11-24T16:00:00.000Z", first.getString("captured_at"))
        val b = first.getJSONObject("burst")
        assertEquals(setOf("burst_id", "readings"), b.keys().asSequence().toSet())
        assertEquals("8f0e4b1c-0000-4000-8000-000000000001", b.getString("burst_id"))
        val reading = b.getJSONArray("readings").getJSONObject(0)
        assertEquals(setOf("lat", "lng", "accuracy_m", "captured_at", "mock"), reading.keys().asSequence().toSet())
        assertEquals("doc_2", photos.getJSONObject(1).getString("document_id"))
        assertEquals(0, photos.getJSONObject(1).getJSONObject("burst").getJSONArray("readings").length())
        assertFalse("nothing from the old multipart metadata", inputs.has("kind") || inputs.has("version") || first.has("part") || first.has("taken_at"))
    }

    @Test
    fun `with no camera the advance has no photos and says why`() {
        val inputs = DoorPhotoCapture.buildInputs(emptyList(), DoorPhotoCapture.CAMERA_DENIED)
        assertEquals(setOf("capability", "photos", "camera_error"), inputs.keys().asSequence().toSet())
        assertEquals(0, inputs.getJSONArray("photos").length())
        assertEquals("denied", inputs.getString("camera_error"))
        assertEquals("unavailable", DoorPhotoCapture.CAMERA_UNAVAILABLE)
        assertFalse(DoorPhotoCapture.buildInputs(emptyList(), "").has("camera_error"))
    }

    @Test
    fun `door photos are stored as frontage documents taken with the camera`() {
        assertEquals("frontage", DoorPhotoCapture.DOCUMENT_TYPE)
        assertEquals("camera", DoorPhotoCapture.CAPTURE_METHOD)
    }

    @Test
    fun `DR-17 photos are 960 px at quality 80`() {
        assertEquals(960, DoorPhotoCapture.MAX_EDGE)
        assertEquals(80, DoorPhotoCapture.JPEG_QUALITY)
        assertEquals(960 to 720, FrontagePhoto.scaledSize(4000, 3000, DoorPhotoCapture.MAX_EDGE))
        assertEquals(10_000, DoorPhotoCapture.BURST_WAIT_MS)
    }

    @Test
    fun `the camera screen shows the framing line and the accuracy`() {
        assertTrue(DoorPhotoCapture.guidance(0).contains("door and signboard"))
        assertEquals("Location accurate to about 24 m", DoorPhotoCapture.accuracyText(24.2f, locating = false))
        assertEquals("Finding your location", DoorPhotoCapture.accuracyText(null, locating = true))
    }

    @Test
    fun `the review says what the server's vision check saw`() {
        val pass = DoorPhotoCapture.decodeOutcome(JSONObject("""{"flowRun":{},"door":{"outcome":"accepted","checks":{"frontage_vision":"pass"},"message_key":"door.ok","rescan_allowed":false}}"""))!!
        assertEquals("pass", pass.checks["frontage_vision"])
        assertTrue(DoorPhotoCapture.reviewText(pass).contains("front of the place"))
        val inside = DoorPhotoCapture.decodeOutcome(JSONObject("""{"door":{"outcome":"rejected","checks":{"frontage_vision":"fail"},"rescan_allowed":true}}"""))!!
        assertTrue(inside.rescanAllowed)
        assertTrue(DoorPhotoCapture.reviewText(inside).contains("outside"))
    }

    @Test
    fun `a run that returns no checks shows nothing`() {
        assertNull(DoorPhotoCapture.decodeOutcome(null))
        assertNull(DoorPhotoCapture.decodeOutcome(JSONObject("""{"flowRun":{"id":"fr_1","outcome":"APPROVE"}}""")))
        assertNull(DoorPhotoCapture.decodeOutcome(JSONObject("""{"door":{"outcome":"accepted"}}""")))
        assertNull(DoorPhotoCapture.decodeOutcome(JSONObject("""{"door":{"checks":{}}}""")))
    }
}
