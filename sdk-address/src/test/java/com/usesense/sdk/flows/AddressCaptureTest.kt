package com.usesense.sdk.flows

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The address kind's contract with the server: the decode of `addressConfig`,
 * the advance payload (keys of modules/address/capture/inputs.ts), the shop
 * hours rule, and the 7.6 sanity nudges with the server's own test vectors
 * (capture/typed-tests_test.ts).
 */
class AddressCaptureTest {

    private fun action(config: String) = JSONObject("""{"kind":"capture","capture":"address","toolId":"address_capture","addressConfig":$config}""")

    // ── Decode ───────────────────────────────────────────────────────────────

    @Test
    fun `the step's config decodes with the server's defaults for anything absent or unknown`() {
        val c = AddressCaptureConfig.decode(action("""{"place_type":"castle","countries":["ng","KE","x1","NG"],"entry_modes":["typed","teleport"],"here_now":"maybe"}"""))
        assertEquals("ask", c.placeType)
        assertEquals(listOf("NG", "KE"), c.countries)
        assertEquals(listOf("typed"), c.entryModes)
        assertEquals("offer", c.hereNow)
        assertEquals("address_capture", c.toolId)

        val empty = AddressCaptureConfig.decode(JSONObject("""{"kind":"capture","capture":"address"}"""))
        assertEquals(AddressCaptureConfig(), empty)
    }

    @Test
    fun `an address step decodes as the address kind, a map-only one too, which this SDK does not draw itself`() {
        assertTrue(AddressActions.decode(action("""{"entry_modes":["map","typed"]}""")) is AddressAction.CaptureAddress)
        val mapOnly = AddressActions.decode(action("""{"entry_modes":["map"]}"""))
        assertTrue(mapOnly is AddressAction.CaptureAddress)
        assertFalse(AddressCapture.renderable((mapOnly as AddressAction.CaptureAddress).config))
    }

    @Test
    fun `check-in and door steps decode as their kinds`() {
        val checkIn = AddressActions.decode(JSONObject("""{"kind":"capture","capture":"check_in","toolId":"residency_digital"}"""))
        assertEquals(AddressAction.CaptureCheckIn("residency_digital"), checkIn)
        val withNonce = AddressActions.decode(JSONObject("""{"kind":"capture","capture":"check_in","toolId":"residency_digital","window_id":"w",
            "checkInConfig":{"attestation_nonce":"an_x","attestation_nonce_expires_at":"2026-11-30T10:10:00Z"}}""")) as AddressAction.CaptureCheckIn
        assertEquals("an_x", withNonce.attestationNonce)
        assertNull(withNonce.subjectArea); assertNull(withNonce.subjectRegion); assertNull(withNonce.operatorName)
        val whose = AddressActions.decode(JSONObject("""{"kind":"capture","capture":"check_in","toolId":"residency_digital","window_id":"w",
            "subject_address":{"area":"Ikeja","region":"Lagos"},"operator_name":"Acme Bank"}""")) as AddressAction.CaptureCheckIn
        assertEquals("Ikeja", whose.subjectArea)
        assertEquals("Lagos", whose.subjectRegion)
        assertEquals("Acme Bank", whose.operatorName)
        val regionOnly = AddressActions.decode(JSONObject("""{"kind":"capture","capture":"check_in","subject_address":{"region":"Lagos"},"operator_name":null}""")) as AddressAction.CaptureCheckIn
        assertNull(regionOnly.subjectArea); assertEquals("Lagos", regionOnly.subjectRegion); assertNull(regionOnly.operatorName)
        val nulls = AddressActions.decode(JSONObject("""{"kind":"capture","capture":"check_in","subject_address":null,"operator_name":null}""")) as AddressAction.CaptureCheckIn
        assertNull(nulls.subjectRegion); assertNull(nulls.operatorName)

        assertEquals(listOf("Address: Ikeja, Lagos", "Checked for: Acme Bank"), CheckInCapture.whoseLines("Ikeja", "Lagos", "Acme Bank"))
        assertEquals(listOf("Address: Lagos"), CheckInCapture.whoseLines(null, "Lagos", null))
        assertEquals(listOf("Checked for: Acme Bank"), CheckInCapture.whoseLines(null, null, "Acme Bank"))
        assertEquals(emptyList<String>(), CheckInCapture.whoseLines(null, null, null))
        assertEquals(java.time.Instant.parse("2026-11-30T10:10:00Z").toEpochMilli(), withNonce.attestationNonceExpiresAtMs)
        val door = AddressActions.decode(JSONObject("""{"kind":"capture","capture":"door"}"""))
        assertEquals(AddressAction.CaptureDoor(null), door)
    }

    // ── Capabilities (8.2, SDK-5) ────────────────────────────────────────────

    @Test
    fun `each kind is announced only when it can work in the host`() {
        assertEquals(listOf("device_signals_v1", "address_capture_v1", "agent_visit_v1"), RunnerCapabilities.of(false, true, true))
        assertEquals(
            listOf("device_signals_v1", "location_v1", "address_capture_v1", "agent_visit_v1", "check_in_v1", "door_photo_v1"),
            RunnerCapabilities.of(true, true, true),
        )
        assertEquals(listOf("device_signals_v1", "location_v1", "address_capture_v1", "agent_visit_v1", "door_photo_v1"), RunnerCapabilities.of(true, false, true))
        assertEquals(listOf("device_signals_v1", "location_v1", "address_capture_v1", "agent_visit_v1", "check_in_v1"), RunnerCapabilities.of(true, true, false))
    }

    @Test
    fun `here-now is asked only when offered and a burst can follow`() {
        assertTrue(AddressCapture.asksHereNow(AddressCaptureConfig(hereNow = "offer"), locationSupported = true))
        assertFalse(AddressCapture.asksHereNow(AddressCaptureConfig(hereNow = "offer"), locationSupported = false))
        assertFalse(AddressCapture.asksHereNow(AddressCaptureConfig(hereNow = "require"), locationSupported = true))
        assertFalse(AddressCapture.asksHereNow(AddressCaptureConfig(hereNow = "off"), locationSupported = true))
    }

    // ── Payload ──────────────────────────────────────────────────────────────

    private val typed = mapOf(
        "street" to "  Allen Avenue ",
        "number" to "12",
        "area" to "Ikeja GRA",
        "landmark" to "",
        "directions" to "Blue gate after the pharmacy",
        "building" to "ignored",
    )

    @Test
    fun `the advance carries exactly the server's keys, trimmed, with empty fields left out`() {
        val inputs = AddressCapture.encodeInputs(
            config = AddressCaptureConfig(placeType = "ask"),
            country = "ng",
            regionIds = listOf("NG-LA", "NG-LA-ikeja"),
            placeType = "home",
            typed = typed,
            openingHours = mapOf("mon" to DayHours("08:00", "18:00")),
            hereNow = false,
            sdkVersion = "4.16.1",
        )
        assertEquals(
            setOf("country", "region_ids", "place_type", "entry_mode", "street", "number", "area", "directions", "here_now", "sdk"),
            inputs.keys().asSequence().toSet(),
        )
        assertEquals("NG", inputs.getString("country"))
        assertEquals("NG-LA-ikeja", inputs.getJSONArray("region_ids").getString(1))
        assertEquals("typed", inputs.getString("entry_mode"))
        assertEquals("Allen Avenue", inputs.getString("street"))
        assertEquals(false, inputs.getBoolean("here_now"))
        assertEquals("android", inputs.getJSONObject("sdk").getString("platform"))
    }

    @Test
    fun `a fixed place type is not sent, and a shop sends its hours`() {
        val inputs = AddressCapture.encodeInputs(
            config = AddressCaptureConfig(placeType = "shop"),
            country = "KE",
            regionIds = listOf("KE-30"),
            placeType = null,
            typed = typed,
            openingHours = mapOf("tue" to DayHours("09:00", "17:00"), "mon" to DayHours("08:00", "18:00")),
            hereNow = null,
            sdkVersion = "x",
        )
        assertFalse(inputs.has("place_type"))
        val hours = inputs.getJSONObject("opening_hours")
        assertEquals("08:00", hours.getJSONObject("mon").getString("open"))
        assertEquals("17:00", hours.getJSONObject("tue").getString("close"))
    }

    @Test
    fun `here_now follows the step, off sends nothing, require sends true, offer sends the answer`() {
        fun send(hereNow: String, answer: Boolean?) = AddressCapture.encodeInputs(
            AddressCaptureConfig(hereNow = hereNow), "NG", listOf("NG-LA"), "home", typed, null, answer, "x",
        )
        assertFalse(send("off", true).has("here_now"))
        assertTrue(send("require", null).getBoolean("here_now"))
        assertTrue(send("offer", true).getBoolean("here_now"))
        // AC-18: no answer is no.
        assertFalse(send("offer", null).getBoolean("here_now"))
    }

    // ── Shop hours (7.1) ─────────────────────────────────────────────────────

    @Test
    fun `a shop must be open at least 4 hours a day on at least 3 days`() {
        val three = mapOf("mon" to DayHours("08:00", "12:00"), "tue" to DayHours("08:00", "12:00"), "wed" to DayHours("22:00", "02:00"))
        assertNull(AddressCapture.openingHoursProblem(three))
        val two = three - "wed" + ("wed" to DayHours("08:00", "11:59"))
        assertEquals("The shop must be open at least 4 hours a day on at least 3 days.", AddressCapture.openingHoursProblem(two))
        assertEquals(
            "Opening hours must give an opening and a closing time (HH:MM) for each day.",
            AddressCapture.openingHoursProblem(three + ("thu" to DayHours("8am", "6pm"))),
        )
        assertEquals(4.0, AddressCapture.hoursOf(DayHours("22:00", "02:00"))!!, 0.0)
    }

    // ── 7.6 sanity nudges ────────────────────────────────────────────────────

    private val rules = SanityRules()

    @Test
    fun `a real address gets no nudge`() {
        val good = mapOf("street" to "Allen Avenue", "number" to "12", "area" to "Ikeja GRA", "landmark" to "Opposite Ikeja City Mall", "directions" to "Blue gate after the pharmacy")
        assertEquals(emptyMap<String, String>(), AddressCapture.nudges(good, rules))
        assertEquals(emptyMap<String, String>(), AddressCapture.nudges(emptyMap(), rules))
    }

    @Test
    fun `each server test vector is nudged under the field it comes from`() {
        val cases = listOf(
            mapOf("street" to "ab", "directions" to "near the market there") to ("street" to SanityFailure.TOO_FEW_LETTERS),
            mapOf("street" to "qwerty road", "area" to "Ikeja", "directions" to "near the market there") to ("street" to SanityFailure.KEYBOARD_RUN),
            mapOf("street" to "Allen Avenueeee", "area" to "Ikeja", "directions" to "near the market there") to ("street" to SanityFailure.REPEATED_CHARACTERS),
            mapOf("street" to "Bcdfghjk Street", "area" to "Ikeja", "directions" to "near the market there") to ("street" to SanityFailure.FEW_VOWELS),
            mapOf("street" to "N/A", "area" to "Ikeja town", "directions" to "near the market there") to ("street" to SanityFailure.PLACEHOLDER),
            mapOf("street" to "12345", "area" to "Ikeja town", "directions" to "near the market there") to ("street" to SanityFailure.DIGITS_ONLY),
            mapOf("street" to "Allen Avenue", "landmark" to "Big mosque", "directions" to "near the market there") to ("landmark" to SanityFailure.LANDMARK_WITHOUT_AREA),
        )
        for ((fields, expected) in cases) {
            val byField = AddressCapture.sanityByField(fields, rules)
            assertTrue("${expected.second} for $fields: $byField", byField[expected.first]?.contains(expected.second) == true)
        }
    }

    @Test
    fun `the nudges use the profile's numbers, not built-in ones`() {
        val fields = mapOf("street" to "Allen Rd", "area" to "Ikeja")
        assertEquals(emptyMap<String, String>(), AddressCapture.nudges(fields, rules))
        val strict = SanityRules.decode(JSONObject("""{"min_letters":20}"""))
        assertEquals(mapOf("area" to AddressCapture.nudgeText(SanityFailure.TOO_FEW_LETTERS)), AddressCapture.nudges(fields, strict))
    }

    @Test
    fun `keyboard mashing is high and real words are not, as on the server`() {
        assertTrue(AddressCapture.adjacentKeyRatio("asdfgh") > 0.6)
        assertTrue(AddressCapture.adjacentKeyRatio("ogunnusi") <= 0.6)
        assertTrue(AddressCapture.adjacentKeyRatio("crescent") <= 0.6)
    }

    @Test
    fun `names fold as the server folds them`() {
        assertEquals("ikeja", AddressCapture.fold("Ìkẹjà"))
        assertEquals("jamaare", AddressCapture.fold("Jama'are"))
        assertEquals("danbatta", AddressCapture.fold("Ɗanɓatta"))
        assertEquals("n a", AddressCapture.fold(" N/A "))
    }

    // ── Profile and client checks ────────────────────────────────────────────

    @Test
    fun `the profile projection decodes the picked levels, the fields the server reads and the attribution`() {
        val body = JSONObject(
            """{"country":"NG","profile":{"country":"NG","levels":[
                {"level":1,"label":"State","input":"picked","source":"iso3166_2"},
                {"level":2,"label":"LGA","input":"picked","source":"address_regions"},
                {"level":3,"label":"Area","input":"typed"}],
              "fields":["street","number","building","area","landmark","directions"],"postcode":null,
              "sanity_rules":{"min_letters":6,"placeholders":["nil"]},
              "attributions":[{"source":"geoboundaries","text":"geoBoundaries, CC BY 4.0","licence":"CC BY 4.0"}]}}""",
        )
        val p = AddressProfile.decode(body)
        assertEquals(listOf("State", "LGA"), p.pickedLevels.map { it.label })
        assertEquals(listOf("street", "number", "area", "landmark", "directions"), p.fields)
        assertNull(p.postcode)
        assertEquals(6, p.sanity.minLetters)
        assertEquals(listOf("nil"), p.sanity.placeholders)
        assertEquals(listOf("geoBoundaries, CC BY 4.0"), p.attributions)
    }

    @Test
    fun `the client mirrors the server's submit checks`() {
        val pc = PostcodeRule("Postcode", required = true, pattern = "[0-9]{5}", example = "00100")
        val errors = AddressCapture.submitErrors(mapOf("directions" to "short", "postcode" to "12"), pc, regionIdsPicked = 1, regionLevels = 2)
        assertEquals(setOf("region_ids", "directions", "postcode"), errors.keys)
        assertEquals("Pick all 2 regions from the lists.", errors["region_ids"])
        assertTrue(AddressCapture.submitErrors(mapOf("directions" to "x".repeat(10), "postcode" to "00100"), pc, 2, 2).isEmpty())
        assertEquals(setOf("directions"), AddressCapture.submitErrors(mapOf("directions" to "x".repeat(281)), null, 1, 1).keys)
    }

    @Test
    fun `region lists decode the server's rows`() {
        val list = RegionOption.decodeList(JSONObject("""{"regions":[{"id":"NG-LA-ikeja","name":"Ikeja","level":2,"parent":"NG-LA","has_children":false},{"name":"no id"}]}"""))
        assertEquals(listOf(RegionOption("NG-LA-ikeja", "Ikeja", 2, "NG-LA", false)), list)
    }
}
