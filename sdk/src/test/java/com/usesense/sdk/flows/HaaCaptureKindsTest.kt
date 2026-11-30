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

    private val end = 1_764_000_060_000L // 2025-11-24T16:01:00Z, when the burst ended

    @Test
    fun `a burst sends every usable reading with its own mock flag, accuracy and capture time`() {
        val burst = HaaBurst.encode(
            "b1",
            listOf(
                LocationReading(6.6, 3.4, accuracyM = null, mock = true, capturedAtMs = end - 1_000L),
                LocationReading(6.5, 3.3, accuracyM = 12.5f, capturedAtMs = end - 30_000L),
            ),
            endedAtMs = end,
        )
        assertEquals(setOf("burst_id", "readings"), burst.keys().asSequence().toSet())
        assertEquals("b1", burst.getString("burst_id"))
        val readings = burst.getJSONArray("readings")
        assertEquals(2, readings.length())
        val first = readings.getJSONObject(0)
        assertEquals(setOf("lat", "lng", "accuracy_m", "captured_at", "mock"), first.keys().asSequence().toSet())
        assertEquals(6.5, first.getDouble("lat"), 0.0)
        assertEquals(3.3, first.getDouble("lng"), 0.0)
        assertEquals(12.5, first.getDouble("accuracy_m"), 0.0)
        assertEquals("oldest first", "2025-11-24T16:00:30.000Z", first.getString("captured_at"))
        assertFalse(first.getBoolean("mock"))
        val second = readings.getJSONObject(1)
        assertTrue("a mocked reading is sent flagged: the server decides (RE-52)", second.getBoolean("mock"))
        assertTrue("unknown accuracy is null", second.isNull("accuracy_m"))
        assertFalse("no attested, no radio lists", burst.has("attested") || burst.has("wifi") || burst.has("cell"))
    }

    @Test
    fun `the contract's drop rules`() {
        fun kept(r: LocationReading) = HaaBurst.encode("b", listOf(r), endedAtMs = end).getJSONArray("readings").length() == 1
        val ok = LocationReading(6.5, 3.3, accuracyM = 5f, capturedAtMs = end - 1_000L)
        assertTrue(kept(ok))
        assertFalse("NaN", kept(ok.copy(latitude = Double.NaN)))
        assertFalse("infinite", kept(ok.copy(longitude = Double.POSITIVE_INFINITY)))
        assertFalse("out of range", kept(ok.copy(latitude = 90.5)))
        assertFalse("out of range", kept(ok.copy(longitude = -180.01)))
        assertFalse("0,0", kept(ok.copy(latitude = 0.0, longitude = 0.0)))
        assertFalse("within 0.0001 of 0,0", kept(ok.copy(latitude = 0.00009, longitude = -0.00009)))
        assertTrue("just outside 0.0001 of 0,0", kept(ok.copy(latitude = 0.0002, longitude = 0.0)))
        assertTrue("exactly 60 s before the end", kept(ok.copy(capturedAtMs = end - 60_000L)))
        assertFalse("more than 60 s before the end", kept(ok.copy(capturedAtMs = end - 60_001L)))
        assertFalse("no capture time cannot meet the age rule", kept(ok.copy(capturedAtMs = 0L)))
        val negative = HaaBurst.encode("b", listOf(ok.copy(accuracyM = -1f)), endedAtMs = end).getJSONArray("readings").getJSONObject(0)
        assertTrue("a negative accuracy is sent as null", negative.isNull("accuracy_m"))
        val nan = HaaBurst.encode("b", listOf(ok.copy(accuracyM = Float.NaN)), endedAtMs = end).getJSONArray("readings").getJSONObject(0)
        assertTrue(nan.isNull("accuracy_m"))
    }

    @Test
    fun `a burst with no usable reading is still sent, with an empty list`() {
        val burst = HaaBurst.encode("b9", listOf(LocationReading(0.0, 0.0, capturedAtMs = end)), endedAtMs = end)
        assertEquals(setOf("burst_id", "readings"), burst.keys().asSequence().toSet())
        assertEquals("b9", burst.getString("burst_id"))
        assertEquals(0, burst.getJSONArray("readings").length())
    }

    @Test
    fun `the check-in submission is exactly the burst and the face session`() {
        val burst = HaaBurst.encode("b1", emptyList())
        val inputs = CheckInCapture.encodeInputs(burst, "ses_1")
        assertEquals(setOf("burst", "session_id"), inputs.keys().asSequence().toSet())
        assertEquals("ses_1", inputs.getString("session_id"))
        assertEquals("check_in", CheckInCapture.FACE_PURPOSE)
        assertEquals("the native burst runs up to 20 s", 20_000, CheckInCapture.BURST_WAIT_MS)
    }

    @Test
    fun `the check-in result is read from check_in at the top level of the advance response`() {
        val r = CheckInCapture.decodeAdvance(JSONObject("""{"flowRun":{"id":"fr_1"},"check_in":{"result":"counted","unit_date":"2026-12-01","message_key":"check_in.counted"}}"""))!!
        assertEquals(CheckInCapture.Result("counted", "2026-12-01", "check_in.counted"), r)
        assertTrue(CheckInCapture.isGood(r))
        assertEquals("Thanks. Your check-in counted.", CheckInCapture.resultText(r))
        val failed = CheckInCapture.decodeResult(JSONObject("""{"result":"not_at_place","unit_date":null,"message_key":"check_in.location_too_coarse"}"""))!!
        assertNull(failed.unitDate)
        assertFalse(CheckInCapture.isGood(failed))
        assertTrue(CheckInCapture.resultText(failed).contains("precise"))
        assertNull("no check_in object: nothing to show", CheckInCapture.decodeAdvance(JSONObject("""{"flowRun":{"id":"fr_1"}}""")))
        assertNull(CheckInCapture.decodeAdvance(JSONObject("""{"check_in":{"message_key":"x"}}""")))
    }

    @Test
    fun `one to three door photos, or what the action's min_photos and max_photos say`() {
        assertFalse(DoorPhotoCapture.canSubmit(0))
        assertTrue(DoorPhotoCapture.canSubmit(1))
        assertTrue(DoorPhotoCapture.canSubmit(3))
        assertFalse(DoorPhotoCapture.canTakeAnother(3))
        assertFalse(DoorPhotoCapture.canSubmit(1, min = 2, max = 3))
        assertFalse(DoorPhotoCapture.canTakeAnother(1, max = 1))
        val door = PendingAction.decode(JSONObject("""{"kind":"capture","capture":"door","toolId":"residency_digital","min_photos":2,"max_photos":2}"""))
        assertEquals(PendingAction.CaptureDoor("residency_digital", 2, 2), door)
        val wild = PendingAction.decode(JSONObject("""{"kind":"capture","capture":"door","min_photos":9,"max_photos":7}"""))
        assertEquals("held to 1..3", PendingAction.CaptureDoor(null, 3, 3), wild)
        assertEquals(PendingAction.CaptureDoor(null, 1, 3), PendingAction.decode(JSONObject("""{"kind":"capture","capture":"door"}""")))
    }

    @Test
    fun `the door advance is the iOS and web contract, field for field`() {
        val burst = HaaBurst.encode(
            "8f0e4b1c-0000-4000-8000-000000000001",
            listOf(LocationReading(6.5, 3.3, accuracyM = 12.5f, capturedAtMs = 1_764_000_000_500L)),
            endedAtMs = 1_764_000_010_000L,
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

    @Test
    fun `a reading's age is judged on the monotonic clock, whatever the provider's wall time says (A5)`() {
        val endNanos = 500_000_000_000L
        fun kept(r: LocationReading) =
            HaaBurst.encode("b", listOf(r), endedAtMs = end, endedAtRealtimeNanos = endNanos).getJSONArray("readings").length() == 1
        // GPS time a second ago, but the fix was taken 90 s ago on the phone's own clock: too old.
        assertFalse(kept(LocationReading(6.5, 3.3, accuracyM = 5f, capturedAtMs = end - 1_000L, realtimeNanos = endNanos - 90_000_000_000L)))
        // GPS time two minutes off the phone's clock, but the fix is 2 s old: kept, with its own captured_at.
        val skewed = LocationReading(6.5, 3.3, accuracyM = 5f, capturedAtMs = end - 120_000L, realtimeNanos = endNanos - 2_000_000_000L)
        assertTrue(kept(skewed))
        assertTrue(HaaBurst.isUsable(skewed, end, endNanos))
        assertFalse("without the monotonic times the wall clocks are compared", HaaBurst.isUsable(skewed, end))
    }

    @Test
    fun `check_in recorded says the check-in was kept without counting, not that the day already had one (A12)`() {
        val recorded = CheckInCapture.Result("duplicate_date", "2026-12-01", "check_in.recorded")
        val text = CheckInCapture.resultText(recorded)
        assertFalse(text, text.contains("already"))
        assertTrue(text, text.contains("recorded") && text.contains("does not add to the count"))
        val already = CheckInCapture.resultText(CheckInCapture.Result("duplicate_date", "2026-12-01", "check_in.already_counted"))
        assertTrue(already.contains("already have a check-in for this day"))
    }

    // ── Attestation (contract, "Attestation", D1) ───────────────────────────

    private val nonce = "an_" + "A".repeat(43)
    private val burstId = "3f1c2a54-6b1e-4d2a-9c3e-0a1b2c3d4e5f"

    /** The contract's worked example ("Attestation"), as sent. */
    private val exampleBurst = JSONObject(
        """{"burst_id":"3f2b8c1e-9a4d-4e7b-8c2a-1d5e6f7a8b9c","readings":[
            {"lat":6.601234,"lng":3.351511,"accuracy_m":12.5,"captured_at":"2026-12-01T19:00:01.000Z","mock":false},
            {"lat":-0.5,"lng":3.35,"accuracy_m":null,"captured_at":"2026-12-01T19:00:02.000Z"}]}""",
    )

    @Test
    fun `the contract's worked example gives exactly its R, and D ends with hex SHA-256 of R (FS1)`() {
        val r = CheckInAttestation.readingsText(exampleBurst)
        assertEquals("6.601234,3.351511,12.5,2026-12-01T19:00:01.000Z,0\n-0.500000,3.350000,,2026-12-01T19:00:02.000Z,", r)
        // Computed independently (Python hashlib) from the contract's R; the server's H is pinned alongside when published.
        assertEquals("67637819fe0543c5b958f05221043072296de4d1d125ead0f7d68bd04cb2f3fa", CheckInAttestation.sha256Hex(r))
        assertEquals(
            "an_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA|3f2b8c1e-9a4d-4e7b-8c2a-1d5e6f7a8b9c|ses_7Qx2Lm9Pz|67637819fe0543c5b958f05221043072296de4d1d125ead0f7d68bd04cb2f3fa",
            CheckInAttestation.attestedData(nonce, exampleBurst, "ses_7Qx2Lm9Pz"),
        )
        assertEquals("5326645ffe826081e9f2d65902f0973ff4311b2e5b9fe2ea50faf47e5f1eed21", CheckInAttestation.requestHash(nonce, exampleBurst, "ses_7Qx2Lm9Pz"))
        assertEquals("UyZkX_6CYIHp8tZZAvCXP_QxGy5bn-LqUPr0fl8e7SE", CheckInAttestation.classicNonce(nonce, exampleBurst, "ses_7Qx2Lm9Pz"))
    }

    @Test
    fun `R does not depend on the phone's locale (FS1)`() {
        val before = java.util.Locale.getDefault()
        try {
            for (tag in listOf("de-DE", "ar-EG-u-nu-arab", "fr-FR", "hi-IN-u-nu-deva")) {
                java.util.Locale.setDefault(java.util.Locale.forLanguageTag(tag))
                assertEquals(tag, "6.601234,3.351511,12.5,2026-12-01T19:00:01.000Z,0\n-0.500000,3.350000,,2026-12-01T19:00:02.000Z,", CheckInAttestation.readingsText(exampleBurst))
            }
        } finally {
            java.util.Locale.setDefault(before)
        }
        assertEquals("no readings give an empty R", "", CheckInAttestation.readingsText(HaaBurst.encode("b", emptyList())))
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", CheckInAttestation.sha256Hex(""))
    }

    @Test
    fun `a burst sends lat and lng rounded to 6 decimals and accuracy_m to 1, so R rebuilds from what is parsed (FS1)`() {
        val burst = HaaBurst.encode(
            "b",
            listOf(
                LocationReading(6.6012344999, 3.35151150001, accuracyM = 12.34f, capturedAtMs = end - 2_000L),
                LocationReading(-0.5000005, 3.35, accuracyM = 12.35f, capturedAtMs = end - 1_000L, mock = true),
            ),
            endedAtMs = end,
        )
        val readings = burst.getJSONArray("readings")
        assertEquals(6.601234, readings.getJSONObject(0).getDouble("lat"), 0.0)
        assertEquals(3.351512, readings.getJSONObject(0).getDouble("lng"), 0.0)
        assertEquals(12.3, readings.getJSONObject(0).getDouble("accuracy_m"), 0.0)
        assertEquals(-0.500001, readings.getJSONObject(1).getDouble("lat"), 0.0)
        assertEquals(12.4, readings.getJSONObject(1).getDouble("accuracy_m"), 0.0)
        // The server parses the JSON as sent and formats it back: the same R.
        val parsed = JSONObject(burst.toString())
        assertEquals(CheckInAttestation.readingsText(burst), CheckInAttestation.readingsText(parsed))
        assertEquals(
            "6.601234,3.351512,12.3,2025-11-24T16:00:58.000Z,0\n-0.500001,3.350000,12.4,2025-11-24T16:00:59.000Z,1",
            CheckInAttestation.readingsText(parsed),
        )
    }

    @Test
    fun `the attestation input has exactly kind, nonce, token and package_name, and rides beside burst and session_id`() {
        val a = CheckInAttestation.encode(nonce, "tok.jws", "com.example.app")
        assertEquals(
            mapOf("kind" to "play_integrity", "nonce" to nonce, "token" to "tok.jws", "package_name" to "com.example.app"),
            a.keys().asSequence().associateWith { a.get(it) },
        )
        val inputs = CheckInCapture.encodeInputs(HaaBurst.encode(burstId, emptyList()), "ses_42", a)
        assertEquals(setOf("burst", "session_id", "attestation"), inputs.keys().asSequence().toSet())
        assertEquals(setOf("burst", "session_id"), CheckInCapture.encodeInputs(HaaBurst.encode(burstId, emptyList()), "ses_42").keys().asSequence().toSet())
    }

    @Test
    fun `attest asks for a token over the attested data, and gives none rather than blocking`() {
        val context = io.mockk.mockk<android.content.Context>()
        io.mockk.every { context.packageName } returns "com.example.app"
        val burst = HaaBurst.encode(burstId, emptyList())
        val before = CheckInAttestation.tokenSource
        try {
            var asked: String? = null
            CheckInAttestation.tokenSource = { _, data -> asked = data; "tok.jws" }
            val a = kotlinx.coroutines.runBlocking { CheckInAttestation.attest(context, nonce, end + 60_000, burst, "ses_42", nowMs = end) }!!
            assertEquals("$nonce|$burstId|ses_42|e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", asked)
            assertEquals("tok.jws", a.getString("token"))
            assertEquals("com.example.app", a.getString("package_name"))
            assertEquals(nonce, a.getString("nonce"))

            assertNull("no nonce", kotlinx.coroutines.runBlocking { CheckInAttestation.attest(context, null, 0, burst, "ses_42") })
            assertNull("expired nonce", kotlinx.coroutines.runBlocking { CheckInAttestation.attest(context, nonce, end - 1, burst, "ses_42", nowMs = end) })
            CheckInAttestation.tokenSource = { _, _ -> null }
            assertNull("no token", kotlinx.coroutines.runBlocking { CheckInAttestation.attest(context, nonce, 0, burst, "ses_42") })
            CheckInAttestation.tokenSource = { _, _ -> throw IllegalStateException("Play services missing") }
            assertNull("a failure", kotlinx.coroutines.runBlocking { CheckInAttestation.attest(context, nonce, 0, burst, "ses_42") })
        } finally {
            CheckInAttestation.tokenSource = before
        }
    }

    @Test
    fun `the out-of-run init-session gives the environment and the nonce bound to its session (A15)`() {
        val o = JSONObject("""{"session_id":"ses_1","environment":"sandbox","attestation_nonce":"$nonce","attestation_nonce_expires_at":"2026-11-30T10:10:00Z"}""")
        val d = CheckInCapture.decodeOutOfRunSession(o)
        assertEquals("sandbox", d.environment)
        assertEquals(nonce, d.attestationNonce)
        assertEquals(java.time.Instant.parse("2026-11-30T10:10:00Z").toEpochMilli(), d.attestationNonceExpiresAtMs)
        assertEquals(com.usesense.sdk.UseSenseEnvironment.SANDBOX, CheckInCapture.environmentOf("sandbox"))
        assertEquals(com.usesense.sdk.UseSenseEnvironment.PRODUCTION, CheckInCapture.environmentOf("production"))
        assertNull("never AUTO", CheckInCapture.environmentOf(null))
        assertNull(CheckInCapture.environmentOf("staging"))
        assertNull(CheckInCapture.decodeOutOfRunSession(JSONObject("""{"session_id":"s"}""")).attestationNonce)
    }

    @Test
    fun `out of a run only a 401, a token_ code or an ended window costs the token (FS3)`() {
        assertTrue(HaaRefusal.forgetsToken(FlowsClient.translate(401, "token_invalid", "x")))
        assertTrue(HaaRefusal.forgetsToken(FlowsClient.translate(401, "token_expired", "x")))
        assertTrue(HaaRefusal.forgetsToken(FlowsClient.translate(401, null, "x")))
        assertTrue(HaaRefusal.forgetsToken(FlowError(FlowError.Code.TOKEN_EXPIRED, "x", "window_ended")))
        assertFalse(HaaRefusal.forgetsToken(FlowsClient.translate(403, "consent_required", "x")))
        assertFalse(HaaRefusal.forgetsToken(FlowsClient.translate(403, null, "x")))
        assertFalse(HaaRefusal.forgetsToken(FlowsClient.translate(409, "session_used", "x")))
        assertFalse(HaaRefusal.forgetsToken(FlowsClient.translate(429, "rate_limited", "x")))
        assertEquals("You have started as many check-ins as allowed today. Please try again tomorrow.", HaaRefusal.outOfRunText("rate_limited"))
        assertEquals(HaaRefusal.checkInText("consent_required"), HaaRefusal.outOfRunText("consent_required"))
        assertNull(HaaRefusal.outOfRunText("internal"))
    }
}
