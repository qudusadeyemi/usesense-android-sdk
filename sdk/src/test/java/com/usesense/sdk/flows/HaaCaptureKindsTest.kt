package com.usesense.sdk.flows

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The check-in and door payloads: the burst the residency engine reads
 * (`CheckInBurst`, residency/types.ts), the check-in advance (engine.ts
 * submitCheckIn) and the door photo metadata and answer (16.3).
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
    fun `one to three door photos, each named and tied to its own burst`() {
        assertFalse(DoorPhotoCapture.canSubmit(0))
        assertTrue(DoorPhotoCapture.canSubmit(1))
        assertTrue(DoorPhotoCapture.canSubmit(3))
        assertFalse(DoorPhotoCapture.canTakeAnother(3))
        val meta = DoorPhotoCapture.metadata(
            listOf(DoorPhotoCapture.Photo("photo_1", 1_764_000_000_000L, HaaBurst.encode("b1", emptyList()))),
        )
        assertEquals("door_photo", meta.getString("kind"))
        assertEquals("photo", meta.getString("capability"))
        val photo = meta.getJSONArray("photos").getJSONObject(0)
        assertEquals("photo_1", photo.getString("part"))
        assertEquals("b1", photo.getJSONObject("burst").getString("burst_id"))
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
        val pass = DoorPhotoCapture.decodeOutcome(JSONObject("""{"outcome":"accepted","checks":{"frontage_vision":"pass"},"message_key":"door.ok","rescan_allowed":false}"""))
        assertEquals("pass", pass.checks["frontage_vision"])
        assertTrue(DoorPhotoCapture.reviewText(pass).contains("front of the place"))
        val inside = DoorPhotoCapture.decodeOutcome(JSONObject("""{"outcome":"rejected","checks":{"frontage_vision":"fail"},"rescan_allowed":true}"""))
        assertTrue(inside.rescanAllowed)
        assertTrue(DoorPhotoCapture.reviewText(inside).contains("outside"))
    }
}
