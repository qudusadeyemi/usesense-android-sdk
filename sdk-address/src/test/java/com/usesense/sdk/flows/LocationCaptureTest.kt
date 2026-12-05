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

    private val lagos = LocationFix(latitude = 6.4281, longitude = 3.4219, accuracyM = 24f)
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
        assertEquals(false, out["attested"])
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
    fun `attested is always false`() {
        // Nothing on this client is hardware attested, so it never says so:
        // the same as the iOS and web clients.
        assertEquals(false, LocationCapture.buildInputs(lagos, emptyMap(), null)["attested"])
        assertEquals(false, LocationCapture.encodeInputs(lagos, emptyMap(), CaptureRung.AT_THE_DOOR).get("attested"))
    }

    @Test
    fun `a mocked fix is not submitted as a position`() {
        // The wire shape has no mock field, so a mocked position sent with
        // coordinates would look exactly like a real one. It is treated as no
        // fix: descriptors only, at the no-fix rung. The step still advances.
        val out = LocationCapture.buildInputs(lagos.copy(mocked = true), descriptors, CaptureRung.AT_THE_DOOR, "doc_1")
        assertFalse(out.containsKey("latitude"))
        assertFalse(out.containsKey("longitude"))
        assertFalse(out.containsKey("accuracy_m"))
        assertFalse(out.containsKey("attested"))
        assertEquals("spoken_description", out["rung"])
        assertEquals("Victoria Island", out["locality"])
        assertEquals("doc_1", out["frontage_document_id"])
    }

    @Test
    fun `a mocked burst tells the person the location could not be confirmed`() {
        assertEquals(
            LocationCaptureState.UNCONFIRMED,
            LocationCapture.stateForFix(lagos.copy(mocked = true), LocationGrant.PRECISE),
        )
        val text = LocationCapture.statusText(LocationCaptureState.UNCONFIRMED)!!
        assertTrue(text.contains("could not confirm"))
        assertTrue(text.contains("still continue"))
        assertEquals(LocationAction.RETRY, LocationCapture.actionFor(LocationCaptureState.UNCONFIRMED))
    }

    @Test
    fun `a fix in hand shows as precise or approximate by the grant`() {
        assertEquals(LocationCaptureState.READY, LocationCapture.stateForFix(lagos, LocationGrant.PRECISE))
        assertEquals(LocationCaptureState.APPROXIMATE, LocationCapture.stateForFix(lagos, LocationGrant.APPROXIMATE))
    }

    // ── Reserved keys ────────────────────────────────────────────────────────

    @Test
    fun `a descriptor can never stand in for a reserved key`() {
        val hostile = mapOf<String, Any>(
            "latitude" to "51.5", "longitude" to "-0.12", "accuracy_m" to "1", "attested" to true,
            "rung" to "agent_visit", "frontage_document_id" to "doc_evil",
            "lat" to "51.5", "lng" to "-0.12", "accuracyM" to "1",
            "street_name" to "Adeola Odeku Street",
        )
        // With no fix: none of the typed values may reach the server.
        val noFix = LocationCapture.buildInputs(null, hostile, CaptureRung.AT_THE_DOOR)
        assertEquals(setOf("street_name", "rung"), noFix.keys)
        assertEquals("spoken_description", noFix["rung"])

        // With a fix: the device's values, never the typed ones.
        val withFix = LocationCapture.buildInputs(lagos, hostile, CaptureRung.AT_THE_DOOR, "doc_1")
        assertEquals(6.4281, withFix["latitude"])
        assertEquals(3.4219, withFix["longitude"])
        assertEquals(24, withFix["accuracy_m"])
        assertEquals(false, withFix["attested"])
        assertEquals("at_the_door", withFix["rung"])
        assertEquals("doc_1", withFix["frontage_document_id"])
        assertFalse(withFix.containsKey("lat"))
        assertFalse(withFix.containsKey("lng"))
        assertFalse(withFix.containsKey("accuracyM"))
    }

    // ── The frozen wire shape ────────────────────────────────────────────────

    private fun keysOf(json: JSONObject): Set<String> = json.keys().asSequence().toSet()

    @Test
    fun `the advance inputs are exactly the frozen shape`() {
        // location-capture-contract.md section 2, as the old branch sent it:
        // decimal degrees, whole metres, a boolean, the rung's wire string,
        // the descriptors flat beside them. No timestamp, provider, altitude
        // or mock field exists on this kind, and attested is always false.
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
              "attested": false,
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
        // Without a fix: only a description was given.
        val out = LocationCapture.buildInputs(null, emptyMap(), CaptureRung.AGENT_VISIT)
        assertEquals("spoken_description", out["rung"])

        // With a fix: a device fix is at_the_door, whatever the step asked
        // for. The requested rung is a ceiling, never echoed back.
        for (asked in CaptureRung.entries) {
            val reported = LocationCapture.buildInputs(lagos, emptyMap(), asked)["rung"]
            val expected = if (asked == CaptureRung.SPOKEN_DESCRIPTION) "spoken_description" else "at_the_door"
            assertEquals("asked for ${asked.wire}", expected, reported)
        }
        assertEquals("at_the_door", LocationCapture.buildInputs(lagos, emptyMap(), null)["rung"])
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
        assertFalse(fix.mocked)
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
    fun `one mocked reading marks the whole burst mocked`() {
        val fix = LocationBurst.reduce(listOf(reading(50f, mock = true), reading(10f)))!!
        assertEquals(10f, fix.accuracyM)
        assertTrue(fix.mocked)
        // Also when the mocked reading itself has already been dropped.
        assertTrue(LocationBurst.reduce(listOf(reading(10f)), sawMock = true)!!.mocked)
    }

    @Test
    fun `without a target a burst is complete at five readings`() {
        val four = List(4) { reading(80f) }
        assertFalse(LocationBurst.isComplete(four, accuracyTargetM = null))
        assertTrue(LocationBurst.isComplete(four + reading(80f), accuracyTargetM = null))
        // Unusable readings do not count towards the five.
        assertFalse(LocationBurst.isComplete(List(5) { LocationReading(0.0, 0.0, 5f) }, accuracyTargetM = null))
    }

    @Test
    fun `with a target only the target completes the burst`() {
        // The contract: keep sampling until the target or the wait budget.
        // Five readings that miss the target are not a reason to stop.
        assertFalse(LocationBurst.isComplete(List(5) { reading(80f) }, accuracyTargetM = 50.0))
        assertFalse(LocationBurst.isComplete(List(12) { reading(80f) }, accuracyTargetM = 50.0))
        assertTrue(LocationBurst.isComplete(listOf(reading(50f)), accuracyTargetM = 50.0))
        assertFalse(LocationBurst.isComplete(listOf(reading(null)), accuracyTargetM = 150.0))
    }

    @Test
    fun `a long burst keeps only its best five readings`() {
        val readings = listOf(90f, 20f, 70f, 40f, 60f, 30f, 80f).mapIndexed { i, a -> reading(a, lat = 6.40 + i * 0.01) }
        val kept = LocationBurst.keepBest(readings)
        assertEquals(listOf(20f, 70f, 40f, 60f, 30f), kept.map { it.accuracyM })
        assertEquals(20f, LocationBurst.reduce(kept)!!.accuracyM)
        // Short lists are left alone; unusable readings are dropped.
        assertEquals(2, LocationBurst.keepBest(listOf(reading(5f), reading(9f), LocationReading(0.0, 0.0, 1f))).size)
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
        val coarse = LocationFix(latitude = 6.43, longitude = 3.42, accuracyM = 2000f)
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
        val action = AddressActions.decode(raw)
        assertTrue(action is AddressAction.CaptureLocation)
        val spec = (action as AddressAction.CaptureLocation).spec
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
        val action = AddressActions.decode(JSONObject("""{"kind":"capture","capture":"location"}"""))
        val spec = (action as AddressAction.CaptureLocation).spec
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
        val spec = (AddressActions.decode(raw) as AddressAction.CaptureLocation).spec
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

    // ── Which apps can run a location step ───────────────────────────────────

    @Test
    fun `the app opts in by declaring the permissions`() {
        // The SDK declares neither, so an app that declares none is unaffected.
        assertFalse(LocationPermissions.supported(fineDeclared = false, coarseDeclared = false, sdkInt = 34))
        assertFalse(LocationPermissions.supported(false, false, sdkInt = 34, alreadyGranted = true))
        assertTrue(LocationPermissions.supported(fineDeclared = true, coarseDeclared = true, sdkInt = 34))
        assertTrue(LocationPermissions.supported(fineDeclared = true, coarseDeclared = true, sdkInt = 28))
    }

    @Test
    fun `only one of the two declared never leaves a dead button`() {
        // Coarse alone: the prompt shows, and the fix is approximate.
        assertTrue(LocationPermissions.supported(fineDeclared = false, coarseDeclared = true, sdkInt = 34))
        assertTrue(LocationPermissions.supported(fineDeclared = false, coarseDeclared = true, sdkInt = 28))
        // Fine alone: fine below Android 12. From Android 12 the system may
        // not show a prompt for fine without coarse, so the step is not
        // offered at all, unless the app already holds the grant.
        assertTrue(LocationPermissions.supported(fineDeclared = true, coarseDeclared = false, sdkInt = 30))
        assertFalse(LocationPermissions.supported(fineDeclared = true, coarseDeclared = false, sdkInt = 31))
        assertTrue(LocationPermissions.supported(true, false, sdkInt = 34, alreadyGranted = true))
    }

    // ── A dismissed prompt is not a final refusal ────────────────────────────

    @Test
    fun `a refusal the system will prompt for again can be asked again`() {
        assertTrue(LocationPermissions.canAskAgain(rationaleBefore = false, rationaleAfter = true, promptMs = 4_000))
        assertTrue(LocationPermissions.canAskAgain(rationaleBefore = true, rationaleAfter = true, promptMs = 4_000))
    }

    @Test
    fun `the second refusal is final`() {
        assertFalse(LocationPermissions.canAskAgain(rationaleBefore = true, rationaleAfter = false, promptMs = 4_000))
    }

    @Test
    fun `a prompt the person dismissed can be asked once more`() {
        // Android 11 and up: dismissing the prompt grants nothing and sets no
        // rationale, exactly like a final refusal, except that it took time.
        assertTrue(LocationPermissions.canAskAgain(rationaleBefore = false, rationaleAfter = false, promptMs = 2_500))
        val grant = LocationPermissions.grant(
            fineGranted = false,
            coarseGranted = false,
            canAskAgain = LocationPermissions.canAskAgain(false, false, 2_500),
        )
        assertEquals(LocationGrant.DENIED, grant)
        assertEquals(LocationAction.ASK, LocationCapture.actionFor(LocationCapture.stateFor(grant)))
    }

    @Test
    fun `a prompt the system never showed is a final refusal`() {
        // It returned at once: the system answered for the person. This is
        // also what the ask after a dismissal gets when the refusal is final,
        // so the extra ask can never loop.
        assertFalse(LocationPermissions.canAskAgain(rationaleBefore = false, rationaleAfter = false, promptMs = 40))
        val grant = LocationPermissions.grant(false, false, LocationPermissions.canAskAgain(false, false, 40))
        assertEquals(LocationGrant.PERMANENTLY_DENIED, grant)
        assertEquals(LocationAction.OPEN_SETTINGS, LocationCapture.actionFor(LocationCapture.stateFor(grant)))
    }

    // ── A held fix goes stale ────────────────────────────────────────────────

    @Test
    fun `a fix held for more than two minutes is taken again`() {
        assertFalse(LocationCapture.isStale(0))
        assertFalse(LocationCapture.isStale(120_000))
        assertTrue(LocationCapture.isStale(120_001))
    }

    // ── Server errors with no field to sit under ─────────────────────────────

    @Test
    fun `an invalid_input on a key the form does not show is surfaced`() {
        val fields = listOf("street_name", "locality")
        assertEquals(
            "Latitude is out of range.",
            LocationCapture.unplacedError(mapOf("latitude" to "Latitude is out of range."), fields, "Invalid input"),
        )
        // Field errors are shown under their fields, not repeated.
        assertNull(LocationCapture.unplacedError(mapOf("street_name" to "Required"), fields, "Invalid input"))
        assertEquals(
            "Bad rung.",
            LocationCapture.unplacedError(mapOf("street_name" to "Required", "rung" to "Bad rung."), fields, "Invalid input"),
        )
        // No keyed error at all: fall back to the server's message.
        assertEquals("Invalid input", LocationCapture.unplacedError(emptyMap(), fields, "Invalid input"))
        assertNull(LocationCapture.unplacedError(emptyMap(), fields, null))
    }

    // ── One surface per step ─────────────────────────────────────────────────

    @Test
    fun `the same step rendered again keeps its form`() {
        val key = FormSurface.key("form", "step_1")
        // After a server invalid_input, and when a busy run returns the same view.
        assertTrue(FormSurface.reuses(key, key, hasStepId = true, afterInvalidInput = true))
        assertTrue(FormSurface.reuses(key, key, hasStepId = true, afterInvalidInput = false))
    }

    @Test
    fun `two form steps in a row each get their own form`() {
        // The fix for the second form step never rendering its fields.
        val first = FormSurface.key("form", "step_1")
        val second = FormSurface.key("form", "step_2")
        assertFalse(FormSurface.reuses(first, second, hasStepId = true, afterInvalidInput = false))
    }

    @Test
    fun `form then location, location then form and two location steps are all fresh surfaces`() {
        val form = FormSurface.key("form", "step_1")
        val location = FormSurface.key("location", "step_2")
        val location2 = FormSurface.key("location", "step_3")
        assertFalse(FormSurface.reuses(form, location, hasStepId = true, afterInvalidInput = false))
        assertFalse(FormSurface.reuses(location, form, hasStepId = true, afterInvalidInput = false))
        assertFalse(FormSurface.reuses(location, location2, hasStepId = true, afterInvalidInput = false))
        // Same kind on the same step id but a different kind key never matches.
        assertFalse(FormSurface.reuses(FormSurface.key("form", "s"), FormSurface.key("location", "s"), true, false))
        // Nothing on screen: always a new surface.
        assertFalse(FormSurface.reuses(null, form, hasStepId = true, afterInvalidInput = true))
    }

    @Test
    fun `without a step id a form is only reused for an invalid_input re-render`() {
        // Two steps of one kind cannot be told apart, so do not guess.
        val key = FormSurface.key("location", null)
        assertFalse(FormSurface.reuses(key, key, hasStepId = false, afterInvalidInput = false))
        assertTrue(FormSurface.reuses(key, key, hasStepId = false, afterInvalidInput = true))
    }

    @Test
    fun `the runner does not declare location_v1 for an app without the permissions`() {
        assertEquals(listOf("device_signals_v1"), LocationCapture.runnerCapabilities(locationSupported = false))
    }
}
