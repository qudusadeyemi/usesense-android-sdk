package com.usesense.sdk.flows

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for location capture (address ladder rung 0).
 *
 * These guard a frozen wire contract that five clients implement
 * independently, so they assert the exact payload rather than "something
 * reasonable". The rule that matters most is that no failure path terminates
 * the step: a denied permission still submits and still advances.
 */
class LocationCaptureTest {

    private val lagos = LocationFix(latitude = 6.4281, longitude = 3.4219, accuracyM = 24f, attested = true)
    private val descriptors = mapOf<String, Any>(
        "street_name" to "Adeola Odeku Street",
        "locality" to "Victoria Island",
    )

    // ── Usable fix ───────────────────────────────────────────────────────────

    @Test
    fun `accepts a normal coordinate`() {
        assertTrue(LocationCapture.isUsableFix(6.4281, 3.4219))
    }

    @Test
    fun `rejects null island`() {
        // The device failed and reported zeroes. Submitting it would mint a
        // Place in the Gulf of Guinea inside a registry shared across every
        // customer, and a poisoned Place reaches every future subject who
        // resolves onto it.
        assertFalse(LocationCapture.isUsableFix(0.0, 0.0))
    }

    @Test
    fun `rejects out of range and non finite coordinates`() {
        assertFalse(LocationCapture.isUsableFix(91.0, 3.0))
        assertFalse(LocationCapture.isUsableFix(6.0, 181.0))
        assertFalse(LocationCapture.isUsableFix(Double.NaN, 3.4219))
        assertFalse(LocationCapture.isUsableFix(Double.POSITIVE_INFINITY, 3.4219))
    }

    // ── Payload ──────────────────────────────────────────────────────────────

    @Test
    fun `sends coordinate accuracy attestation and rung`() {
        val out = LocationCapture.buildInputs(lagos, descriptors, CaptureRung.AT_THE_DOOR)
        assertEquals(6.4281, out["latitude"])
        assertEquals(3.4219, out["longitude"])
        assertEquals(24, out["accuracy_m"])
        assertEquals(true, out["attested"])
        assertEquals("at_the_door", out["rung"])
        assertEquals("Adeola Odeku Street", out["street_name"])
    }

    @Test
    fun `rounds accuracy to whole metres`() {
        val fix = lagos.copy(accuracyM = 23.7419f)
        assertEquals(24, LocationCapture.buildInputs(fix, emptyMap(), null)["accuracy_m"])
    }

    @Test
    fun `omits accuracy when the device did not report one`() {
        val fix = lagos.copy(accuracyM = null)
        assertNull(LocationCapture.buildInputs(fix, emptyMap(), null)["accuracy_m"])
    }

    @Test
    fun `defaults the rung when the step did not name one`() {
        assertEquals("at_the_door", LocationCapture.buildInputs(lagos, emptyMap(), null)["rung"])
    }

    @Test
    fun `carries the frontage photo when there is one`() {
        val out = LocationCapture.buildInputs(lagos, emptyMap(), CaptureRung.AT_THE_DOOR, "doc_1")
        assertEquals("doc_1", out["frontage_document_id"])
    }

    @Test
    fun `a mocked location is submitted as unattested rather than rejected`() {
        // An unattested fix is a weaker evidence class, not a failure.
        // Rejecting it would push honest subjects on rooted or unusual
        // handsets off the ladder entirely.
        val mocked = lagos.copy(attested = false)
        val out = LocationCapture.buildInputs(mocked, emptyMap(), CaptureRung.AT_THE_DOOR)
        assertEquals(false, out["attested"])
        assertEquals("at_the_door", out["rung"])
    }

    // ── The frozen wire shape ────────────────────────────────────────────────

    private fun keysOf(json: JSONObject): Set<String> = json.keys().asSequence().toSet()

    @Test
    fun `the advance inputs are exactly the frozen shape`() {
        // location-capture-contract.md section 2, as the old branch sent it:
        // decimal degrees, whole metres, a boolean, the rung's wire string,
        // the descriptors flat beside them. No timestamp, provider, altitude
        // or mock field exists on this kind; a mocked fix is attested=false.
        val inputs = LocationCapture.encodeInputs(lagos, descriptors, CaptureRung.AT_THE_DOOR, "doc_1")
        val expected = JSONObject(
            """
            {
              "street_name": "Adeola Odeku Street",
              "locality": "Victoria Island",
              "frontage_document_id": "doc_1",
              "latitude": 6.4281,
              "longitude": 3.4219,
              "accuracy_m": 24,
              "attested": true,
              "rung": "at_the_door"
            }
            """.trimIndent()
        )
        assertEquals(keysOf(expected), keysOf(inputs))
        for (key in keysOf(expected)) assertEquals(key, expected.get(key).toString(), inputs.get(key).toString())
        assertTrue(inputs.get("latitude") is Double)
        assertTrue(inputs.get("longitude") is Double)
        assertTrue(inputs.get("accuracy_m") is Int)
        assertTrue(inputs.get("attested") is Boolean)
    }

    @Test
    fun `with no fix the inputs are the descriptors and the lower rung only`() {
        val inputs = LocationCapture.encodeInputs(null, descriptors, CaptureRung.AT_THE_DOOR)
        assertEquals(setOf("street_name", "locality", "rung"), keysOf(inputs))
        assertEquals("spoken_description", inputs.getString("rung"))
    }

    @Test
    fun `a burst with no descriptor fields sends the position alone`() {
        // The here-now burst (HaA spec AC-19): no typed fields at all.
        val inputs = LocationCapture.encodeInputs(lagos.copy(accuracyM = null), emptyMap(), null)
        assertEquals(setOf("latitude", "longitude", "attested", "rung"), keysOf(inputs))
    }

    @Test
    fun `every rung keeps its wire string`() {
        assertEquals(
            listOf(
                "validated_autocomplete", "at_the_door", "passive_inference", "walk_trace",
                "spoken_description", "neighbour_match", "agent_visit",
            ),
            CaptureRung.entries.map { it.wire },
        )
        for (rung in CaptureRung.entries) assertEquals(rung, CaptureRung.fromWire(rung.wire))
    }

    // ── No position is not a failure ─────────────────────────────────────────

    @Test
    fun `no fix submits descriptors alone at a lower rung`() {
        val out = LocationCapture.buildInputs(null, descriptors, CaptureRung.AT_THE_DOOR)
        assertNull(out["latitude"])
        assertNull(out["longitude"])
        assertEquals("spoken_description", out["rung"])
        assertEquals("Victoria Island", out["locality"])
    }

    @Test
    fun `null island is treated as no fix at all`() {
        val fix = LocationFix(latitude = 0.0, longitude = 0.0, accuracyM = 5f)
        val out = LocationCapture.buildInputs(fix, emptyMap(), CaptureRung.AT_THE_DOOR)
        assertNull(out["latitude"])
        assertEquals("spoken_description", out["rung"])
    }

    @Test
    fun `never claims a rung higher than it performed`() {
        val out = LocationCapture.buildInputs(null, emptyMap(), CaptureRung.AGENT_VISIT)
        assertEquals("spoken_description", out["rung"])
    }

    // ── Status copy ──────────────────────────────────────────────────────────

    @Test
    fun `denied, blocked and unavailable all say the subject can continue`() {
        assertTrue(LocationCapture.statusText(LocationCaptureState.DENIED)!!.contains("still continue"))
        assertTrue(LocationCapture.statusText(LocationCaptureState.BLOCKED)!!.contains("still continue"))
        assertTrue(LocationCapture.statusText(LocationCaptureState.UNAVAILABLE)!!.contains("still continue"))
    }

    @Test
    fun `the rationale says what the location is for and that it is not tracked`() {
        val text = LocationCapture.statusText(LocationCaptureState.RATIONALE)!!
        assertTrue(text.contains("confirm this address"))
        assertTrue(text.contains("once"))
        assertTrue(text.contains("not tracked"))
    }

    // ── What each permission answer leads to ─────────────────────────────────

    @Test
    fun `a grant starts the burst and a refusal names its state`() {
        assertEquals(LocationCaptureState.ACQUIRING, LocationCapture.stateFor(LocationGrant.PRECISE))
        assertEquals(LocationCaptureState.ACQUIRING, LocationCapture.stateFor(LocationGrant.APPROXIMATE))
        assertEquals(LocationCaptureState.DENIED, LocationCapture.stateFor(LocationGrant.DENIED))
        assertEquals(LocationCaptureState.BLOCKED, LocationCapture.stateFor(LocationGrant.PERMANENTLY_DENIED))
    }

    @Test
    fun `each state offers the one action that can change it`() {
        assertEquals(LocationAction.ASK, LocationCapture.actionFor(LocationCaptureState.RATIONALE))
        // Refused once: the system will still show the prompt.
        assertEquals(LocationAction.ASK, LocationCapture.actionFor(LocationCaptureState.DENIED))
        // Refused for good: asking again shows nothing, so point at Settings.
        assertEquals(LocationAction.OPEN_SETTINGS, LocationCapture.actionFor(LocationCaptureState.BLOCKED))
        assertEquals(LocationAction.RETRY, LocationCapture.actionFor(LocationCaptureState.UNAVAILABLE))
        assertNull(LocationCapture.actionFor(LocationCaptureState.ACQUIRING))
        assertNull(LocationCapture.actionFor(LocationCaptureState.READY))
    }

    @Test
    fun `an approximate fix offers the precise upgrade once`() {
        assertEquals(
            LocationAction.ASK_PRECISE,
            LocationCapture.actionFor(LocationCaptureState.APPROXIMATE, canAskPrecise = true),
        )
        assertNull(LocationCapture.actionFor(LocationCaptureState.APPROXIMATE, canAskPrecise = false))
    }

    @Test
    fun `denied and permanently denied both submit descriptors alone`() {
        // Neither state has a fix, so both report exactly what the old branch
        // reported for a refusal: no coordinates, rung spoken_description.
        val out = LocationCapture.buildInputs(null, descriptors, CaptureRung.AT_THE_DOOR)
        assertFalse(out.containsKey("latitude"))
        assertFalse(out.containsKey("longitude"))
        assertFalse(out.containsKey("accuracy_m"))
        assertFalse(out.containsKey("attested"))
        assertEquals("spoken_description", out["rung"])
        assertEquals("Adeola Odeku Street", out["street_name"])
    }

    @Test
    fun `reports the accuracy achieved not the one requested`() {
        assertTrue(LocationCapture.statusText(LocationCaptureState.READY, 137f)!!.contains("137 m"))
    }

    // ── Burst reduction ──────────────────────────────────────────────────────

    private fun reading(accuracy: Float?, lat: Double = 6.4281, mock: Boolean = false, ageMs: Long = 0L) =
        LocationReading(latitude = lat, longitude = 3.4219, accuracyM = accuracy, mock = mock, ageMs = ageMs)

    @Test
    fun `a burst reduces to its most accurate reading`() {
        val fix = LocationBurst.reduce(listOf(reading(60f), reading(18f, lat = 6.43), reading(35f)))!!
        assertEquals(18f, fix.accuracyM)
        assertEquals(6.43, fix.latitude, 0.0)
        assertTrue(fix.attested)
    }

    @Test
    fun `on a tie the later reading wins`() {
        val fix = LocationBurst.reduce(listOf(reading(20f, lat = 6.41), reading(20f, lat = 6.42)))!!
        assertEquals(6.42, fix.latitude, 0.0)
    }

    @Test
    fun `a reading without an accuracy ranks last but still counts`() {
        assertEquals(40f, LocationBurst.reduce(listOf(reading(null), reading(40f)))!!.accuracyM)
        val only = LocationBurst.reduce(listOf(reading(null)))!!
        assertNull(only.accuracyM)
        assertNull(LocationCapture.buildInputs(only, emptyMap(), null)["accuracy_m"])
    }

    @Test
    fun `an empty burst and a burst of unusable readings have no fix`() {
        assertNull(LocationBurst.reduce(emptyList()))
        assertNull(LocationBurst.reduce(listOf(LocationReading(0.0, 0.0, 5f), reading(5f, ageMs = 60_001L))))
    }

    @Test
    fun `readings older than sixty seconds are discarded`() {
        assertTrue(LocationBurst.accepts(reading(10f, ageMs = 60_000L)))
        assertFalse(LocationBurst.accepts(reading(10f, ageMs = 60_001L)))
        assertEquals(30f, LocationBurst.reduce(listOf(reading(5f, ageMs = 90_000L), reading(30f)))!!.accuracyM)
    }

    @Test
    fun `one mocked reading makes the whole burst unattested`() {
        val fix = LocationBurst.reduce(listOf(reading(50f, mock = true), reading(10f)))!!
        assertEquals(10f, fix.accuracyM)
        assertFalse(fix.attested)
    }

    @Test
    fun `a burst is complete at five readings or at the accuracy target`() {
        val four = List(4) { reading(80f) }
        assertFalse(LocationBurst.isComplete(four, accuracyTargetM = null))
        assertTrue(LocationBurst.isComplete(four + reading(80f), accuracyTargetM = null))
        assertFalse(LocationBurst.isComplete(four, accuracyTargetM = 50.0))
        assertTrue(LocationBurst.isComplete(listOf(reading(50f)), accuracyTargetM = 50.0))
        assertFalse(LocationBurst.isComplete(listOf(reading(null)), accuracyTargetM = 150.0))
        // Unusable readings do not count towards the five.
        assertFalse(LocationBurst.isComplete(List(5) { LocationReading(0.0, 0.0, 5f) }, accuracyTargetM = null))
    }

    @Test
    fun `the wait is the step's, inside sane bounds`() {
        assertEquals(20_000, LocationBurst.waitMs(20_000))
        assertEquals(25_000, LocationBurst.waitMs(25_000))
        assertEquals(20_000, LocationBurst.waitMs(0))
        assertEquals(20_000, LocationBurst.waitMs(-5))
        assertEquals(1_000, LocationBurst.waitMs(10))
        assertEquals(60_000, LocationBurst.waitMs(600_000))
    }

    // ── Permission answers ───────────────────────────────────────────────────

    @Test
    fun `an approximate-only grant is a grant, not a denial`() {
        // HaA spec SDK-4: the approximate-only grant was reported as denied.
        // Coarse granted with fine refused is what "Approximate" in the
        // Android 12 prompt produces, and a position is still available.
        val grant = LocationPermissions.grant(fineGranted = false, coarseGranted = true, canAskAgain = false)
        assertEquals(LocationGrant.APPROXIMATE, grant)
        assertTrue(grant.canLocate)
    }

    @Test
    fun `maps every permission answer`() {
        assertEquals(LocationGrant.PRECISE, LocationPermissions.grant(true, true, canAskAgain = false))
        assertEquals(LocationGrant.PRECISE, LocationPermissions.grant(true, false, canAskAgain = true))
        assertEquals(LocationGrant.APPROXIMATE, LocationPermissions.grant(false, true, canAskAgain = true))
        assertEquals(LocationGrant.DENIED, LocationPermissions.grant(false, false, canAskAgain = true))
        assertEquals(LocationGrant.PERMANENTLY_DENIED, LocationPermissions.grant(false, false, canAskAgain = false))
        assertFalse(LocationGrant.DENIED.canLocate)
        assertFalse(LocationGrant.PERMANENTLY_DENIED.canLocate)
    }

    @Test
    fun `an approximate grant never asks the GPS provider before Android 12`() {
        // The mechanism of the defect: below API 31 the GPS provider needs the
        // fine permission, so asking it with only coarse threw a
        // SecurityException that was reported as a denial.
        val enabled = listOf("gps", "network")
        assertEquals(listOf("network"), LocationPermissions.providers(LocationGrant.APPROXIMATE, enabled, sdkInt = 30))
        assertEquals(listOf("network"), LocationPermissions.providers(LocationGrant.APPROXIMATE, enabled, sdkInt = 28))
    }

    @Test
    fun `an approximate grant may use every provider from Android 12`() {
        val enabled = listOf("gps", "network", "fused")
        assertEquals(
            listOf("network", "fused", "gps"),
            LocationPermissions.providers(LocationGrant.APPROXIMATE, enabled, sdkInt = 31),
        )
    }

    @Test
    fun `a precise grant listens to GPS and network when they are on`() {
        assertEquals(
            listOf("gps", "network"),
            LocationPermissions.providers(LocationGrant.PRECISE, listOf("network", "gps", "fused"), sdkInt = 34),
        )
        assertEquals(listOf("network"), LocationPermissions.providers(LocationGrant.PRECISE, listOf("network"), sdkInt = 34))
    }

    @Test
    fun `no provider when location is off or refused`() {
        assertTrue(LocationPermissions.providers(LocationGrant.PRECISE, emptyList(), sdkInt = 34).isEmpty())
        assertTrue(LocationPermissions.providers(LocationGrant.DENIED, listOf("gps", "network"), sdkInt = 34).isEmpty())
        assertTrue(LocationPermissions.providers(LocationGrant.PERMANENTLY_DENIED, listOf("gps"), sdkInt = 34).isEmpty())
    }

    @Test
    fun `an approximate fix is submitted with its real accuracy`() {
        // Reported to the server exactly like any other fix: coordinates plus
        // the accuracy achieved. Nothing on the frozen wire shape changes.
        val coarse = LocationFix(latitude = 6.43, longitude = 3.42, accuracyM = 2000f, attested = true)
        val out = LocationCapture.buildInputs(coarse, descriptors, CaptureRung.AT_THE_DOOR)
        assertEquals(6.43, out["latitude"])
        assertEquals(2000, out["accuracy_m"])
        assertEquals("at_the_door", out["rung"])
    }

    @Test
    fun `an approximate fix says so, in kilometres when it is that wide`() {
        val text = LocationCapture.statusText(LocationCaptureState.APPROXIMATE, 2000f)!!
        assertTrue(text.startsWith("Approximate location found"))
        assertTrue(text.contains("2 km"))
        assertTrue(LocationCapture.statusText(LocationCaptureState.APPROXIMATE, 600f)!!.contains("600 m"))
    }

    // ── Decoding the action ──────────────────────────────────────────────────

    @Test
    fun `decodes a location capture`() {
        val raw = JSONObject(
            """
            {
              "kind": "capture",
              "capture": "location",
              "toolId": "address_capture",
              "locationRung": "at_the_door",
              "locationAccuracyTargetM": 150,
              "locationMaxWaitMs": 25000,
              "requireFrontagePhoto": true,
              "requireAttestation": true,
              "descriptorFields": [{ "key": "street_name", "type": "text", "label": "Street" }]
            }
            """.trimIndent()
        )
        val action = PendingAction.decode(raw)
        assertTrue(action is PendingAction.CaptureLocation)
        val spec = (action as PendingAction.CaptureLocation).spec
        assertEquals(CaptureRung.AT_THE_DOOR, spec.rung)
        assertEquals(25000, spec.maxWaitMs)
        assertEquals(150.0, spec.accuracyTargetM!!, 0.001)
        assertTrue(spec.requireFrontagePhoto)
        assertEquals(1, spec.descriptorFields.size)
        assertEquals("street_name", spec.descriptorFields[0].key)
    }

    @Test
    fun `decoding survives an empty action`() {
        // Every field is optional on the wire. A client that meets an action
        // with nothing set must render defaults, not fall over: this is a
        // frozen contract and the alternative is a crash mid-verification.
        val action = PendingAction.decode(JSONObject("""{"kind":"capture","capture":"location"}"""))
        val spec = (action as PendingAction.CaptureLocation).spec
        assertNull(spec.rung)
        assertEquals(20_000, spec.maxWaitMs)
        assertFalse(spec.requireAttestation)
        assertTrue(spec.descriptorFields.isEmpty())
    }

    @Test
    fun `an unrecognised rung is ignored rather than fatal`() {
        // The server takes the weaker of its own ceiling and whatever we
        // report, so falling back to null costs nothing and cannot overstate.
        val raw = JSONObject("""{"kind":"capture","capture":"location","locationRung":"teleportation"}""")
        val spec = (PendingAction.decode(raw) as PendingAction.CaptureLocation).spec
        assertNull(spec.rung)
    }

    @Test
    fun `an unknown capture variant decodes as unsupported`() {
        // On main an unknown variant no longer throws: it decodes as
        // Unsupported and the runner shows a retry screen. That screen is not
        // a fallback form, so a client that has not declared the capability
        // must still never be sent a kind it does not know.
        val action = PendingAction.decode(JSONObject("""{"kind":"capture","capture":"retina_scan"}"""))
        assertTrue(action is PendingAction.Unsupported)
        assertEquals("capture:retina_scan", (action as PendingAction.Unsupported).kind)
    }

    // ── Frontage photo ───────────────────────────────────────────────────────

    @Test
    fun `a frontage photo travels with the position`() {
        val out = LocationCapture.buildInputs(lagos, descriptors, CaptureRung.AT_THE_DOOR, "doc_1")
        assertEquals("doc_1", out["frontage_document_id"])
        assertEquals(6.4281, out["latitude"])
    }

    @Test
    fun `no frontage photo means the key is absent, not empty`() {
        val out = LocationCapture.buildInputs(lagos, descriptors, CaptureRung.AT_THE_DOOR, null)
        assertNull(out["frontage_document_id"])
        assertNull(LocationCapture.buildInputs(lagos, descriptors, CaptureRung.AT_THE_DOOR, "")["frontage_document_id"])
    }

    @Test
    fun `the photo does not change the rung either way`() {
        // Supporting evidence about the dwelling, not about how the position
        // was established. A subject who could not take it completes at the
        // same rung, one piece of evidence lighter.
        val withPhoto = LocationCapture.buildInputs(lagos, emptyMap(), CaptureRung.AT_THE_DOOR, "doc_1")
        val without = LocationCapture.buildInputs(lagos, emptyMap(), CaptureRung.AT_THE_DOOR, null)
        assertEquals(without["rung"], withPhoto["rung"])
    }
}