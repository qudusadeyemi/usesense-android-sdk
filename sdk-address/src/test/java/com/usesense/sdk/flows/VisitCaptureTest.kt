package com.usesense.sdk.flows

import com.usesense.sdk.address.AddressCopy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The `visit` kind (Phase 3 contract, AV-21): decoding, the screen's checks and the advance inputs. */
class VisitCaptureTest {

    private val copy = AddressCopy(null)

    private val action = JSONObject(
        """{"kind":"capture","capture":"visit","toolId":"residency_agent_visit",
            "visitConfig":{"days":["2026-12-04","2026-12-07","2026-12-08","2026-12-09"],"bands":["morning","afternoon","evening"],
              "choice":false,"needs_phone":true,
              "consent":{"purpose":"address.agent_visit","text_version":"visit_consent_v1","screen_id":"visit.availability"},
              "expect":{"working_days":2,"description":"Blue gate opposite the church"}},
            "fallback":{"kind":"capture","capture":"form","fields":[]}}""",
    )

    @Test
    fun `the action decodes with the contract's fields`() {
        val a = AddressActions.decode(action) as AddressAction.CaptureVisit
        val c = a.config
        assertEquals("residency_agent_visit", c.toolId)
        assertEquals(listOf("2026-12-04", "2026-12-07", "2026-12-08", "2026-12-09"), c.days)
        assertEquals(VisitCapture.BANDS, c.bands)
        assertFalse(c.choice)
        assertTrue(c.needsPhone)
        assertEquals("address.agent_visit", c.consentPurpose)
        assertEquals("visit_consent_v1", c.consentTextVersion)
        assertEquals("visit.availability", c.consentScreenId)
        assertEquals(2, c.workingDays)
        assertEquals("Blue gate opposite the church", c.description)
        assertFalse(c.rebooking)
    }

    @Test
    fun `bad days and unknown bands are dropped, and defaults fill what is missing`() {
        val c = VisitCaptureConfig.decode(JSONObject("""{"visitConfig":{"days":["2026-12-04","tomorrow","2026-12-04"],"bands":["night","evening"],"rebooking":true,"expect":{"description":null}}}"""))
        assertEquals(listOf("2026-12-04"), c.days)
        assertEquals(listOf("evening"), c.bands)
        assertTrue(c.rebooking)
        assertNull(c.description)
        val empty = VisitCaptureConfig.decode(JSONObject("{}"))
        assertEquals(VisitCapture.BANDS, empty.bands)
        assertEquals(VisitCapture.CONSENT_PURPOSE, empty.consentPurpose)
        assertEquals(VisitCapture.CONSENT_TEXT_VERSION, empty.consentTextVersion)
        assertEquals(VisitCapture.CONSENT_SCREEN, empty.consentScreenId)
        assertEquals(2, empty.workingDays)
    }

    @Test
    fun `nothing may be sent until a day, a band, the phone asked for and the consent are given`() {
        val s = VisitScreenState(VisitCaptureConfig.decode(action))
        assertEquals(setOf(VisitCapture.DAYS, VisitCapture.BAND, VisitCapture.PHONE, VisitCapture.CONSENT), VisitCapture.errors(s, copy).keys)
        s.toggleDay("2026-12-08")
        s.band = "afternoon"
        s.phone = "0803 000 0000"
        assertEquals(setOf(VisitCapture.CONSENT), VisitCapture.errors(s, copy).keys)
        s.agreed = true
        assertTrue(VisitCapture.errors(s, copy).isEmpty())
        s.phone = "abc"
        assertEquals(setOf(VisitCapture.PHONE), VisitCapture.errors(s, copy).keys)
    }

    @Test
    fun `the inputs carry the days in the server's order, the band, the phone asked for and directions`() {
        val s = VisitScreenState(VisitCaptureConfig.decode(action))
        s.toggleDay("2026-12-09")
        s.toggleDay("2026-12-04")
        s.band = "morning"
        s.phone = " +2348030000000 "
        s.directions = "  Blue gate  "
        s.agreed = true
        val i = VisitCapture.encodeInputs(s)
        assertEquals(setOf("visit_days", "visit_band", "visit_phone", "visit_directions"), i.keys().asSequence().toSet())
        assertEquals("[\"2026-12-04\",\"2026-12-09\"]", i.getJSONArray("visit_days").toString())
        assertEquals("morning", i.getString("visit_band"))
        assertEquals("+2348030000000", i.getString("visit_phone"))
        assertEquals("Blue gate", i.getString("visit_directions"))
        assertFalse("the native client records the consent through the route, not the form key", i.has("visit_consent"))
        assertTrue(VisitCapture.needsConsent(s))
    }

    @Test
    fun `no phone is sent when the step does not ask, and long directions are capped`() {
        val s = VisitScreenState(VisitCaptureConfig(days = listOf("2026-12-04"), needsPhone = false))
        s.toggleDay("2026-12-04")
        s.band = "evening"
        s.phone = "0803"
        s.directions = "x".repeat(700)
        val i = VisitCapture.encodeInputs(s)
        assertFalse(i.has("visit_phone"))
        assertEquals(VisitCapture.DIRECTIONS_MAX, i.getString("visit_directions").length)
        assertFalse(i.has("visit_choice"))
    }

    @Test
    fun `another way sends only the choice, needs no consent and no times`() {
        val s = VisitScreenState(VisitCaptureConfig(days = listOf("2026-12-04"), choice = true, needsPhone = true))
        assertEquals(setOf(VisitCapture.CHOICE), VisitCapture.errors(s, copy).keys)
        s.choice = VisitCapture.CHOICE_OTHER
        assertTrue(VisitCapture.errors(s, copy).isEmpty())
        assertEquals("{\"visit_choice\":\"other\"}", VisitCapture.encodeInputs(s).toString())
        assertFalse(VisitCapture.needsConsent(s))
        s.choice = VisitCapture.CHOICE_VISIT
        assertTrue(VisitCapture.needsConsent(s))
        assertEquals("visit", VisitCapture.encodeInputs(s).getString("visit_choice"))
    }

    @Test
    fun `a day reads as a weekday and date, and an unreadable one as written`() {
        assertEquals("Fri 4 Dec", VisitCapture.dayLabel("2026-12-04", java.util.Locale.UK))
        assertEquals("soon", VisitCapture.dayLabel("soon"))
    }

    @Test
    fun `a link offers the next 4 working days`() {
        assertEquals(listOf("2026-12-07", "2026-12-08", "2026-12-09", "2026-12-10"), VisitCapture.nextWorkingDays(java.time.LocalDate.parse("2026-12-04")))
        assertEquals(listOf("2026-12-04", "2026-12-07", "2026-12-08", "2026-12-09"), VisitCapture.nextWorkingDays(java.time.LocalDate.parse("2026-12-03")))
    }

    @Test
    fun `a link booking carries the times, the phone when asked, directions and the consent block`() {
        val s = VisitScreenState(VisitCaptureConfig(days = listOf("2026-12-07", "2026-12-08")))
        s.toggleDay("2026-12-08"); s.band = "afternoon"; s.directions = " Blue gate "; s.agreed = true
        val b = VisitCapture.bookingBody(s, "en-NG-u-nu-latn")
        assertEquals("""{"days":["2026-12-08"],"band":"afternoon"}""", b.getJSONObject("availability").toString())
        assertFalse("no phone unless asked", b.has("contact_phone"))
        assertEquals("Blue gate", b.getString("directions"))
        val c = b.getJSONObject("consent")
        assertEquals("address.agent_visit", c.getString("purpose"))
        assertEquals("visit_consent_v1", c.getString("text_version"))
        assertEquals("en-NG", c.getString("locale"))
        assertEquals("visit.availability", c.getString("screen_id"))
        s.phoneAsked = true
        s.phone = "0803 000 0000"
        assertEquals("0803 000 0000", VisitCapture.bookingBody(s, "en").getString("contact_phone"))
    }

    @Test
    fun `one idempotency key per answer`() {
        val s = VisitScreenState(VisitCaptureConfig(days = listOf("2026-12-07")))
        val a = JSONObject("""{"availability":{"band":"morning"}}""")
        val k1 = VisitCapture.idempotencyKey(s, a)
        assertEquals("the same answer sent again keeps its key", k1, VisitCapture.idempotencyKey(s, JSONObject(a.toString())))
        val k2 = VisitCapture.idempotencyKey(s, JSONObject("""{"availability":{"band":"evening"}}"""))
        assertTrue("a changed answer gets a new key", k1 != k2)
    }
}
