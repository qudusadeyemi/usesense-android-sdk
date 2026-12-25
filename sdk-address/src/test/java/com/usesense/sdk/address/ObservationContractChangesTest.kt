package com.usesense.sdk.address

import com.usesense.sdk.flows.ObservationActionConfig
import com.usesense.sdk.flows.AddressAction
import com.usesense.sdk.flows.AddressActions
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * The contract's later changes (haa-phase2-contract.md): the Place's
 * `time_zone`, the server's walkthrough wording, CDMA never sent, the
 * canonical observation action, and the unannounced check-in's slot,
 * reminders and countdown (RE-24, SDK-35).
 */
class ObservationContractChangesTest {
    private val lagos: ZoneId = ZoneId.of("Africa/Lagos")
    private val tokyo: ZoneId = ZoneId.of("Asia/Tokyo")

    private fun lagosAt(day: Int, h: Int, m: Int = 0) = ZonedDateTime.of(2026, 12, day, h, m, 0, 0, lagos).toInstant().toEpochMilli()

    private fun setupAnswer(extra: String = "") = JSONObject(
        """
        {"window_id":"w1","observation_token":"obs_1","route":"passive","state":"observing",
         "collect_from":"2026-12-01T12:00:00Z","collect_until":"2026-12-05T06:00:00Z","ends_at":"2026-12-05T08:00:00Z",
         "daily_period":{"start":"21:00","end":"06:00"},"check_in_slots":[{"start":"18:00","end":"23:00"},{"start":"05:00","end":"08:00"}],
         "cadence":{"period_margin_minutes":0},"radio":{"wifi":true,"cell":true}$extra}
        """.trimIndent(),
    )

    // ── 1. time_zone (contract section 3) ────────────────────────────────────

    @Test
    fun `the daily period is read in the Place's time_zone, not the phone's`() {
        val w = ObservationWindow.fromSetup(setupAnswer(""","time_zone":"Africa/Lagos""""), "https://api", false, "home")!!
        assertEquals("Africa/Lagos", w.timeZone)
        assertEquals(lagos, w.placeZone(tokyo))
        // 20:30 in Lagos is 04:30 in Tokyo: outside the period at the Place, inside it on a Tokyo clock.
        assertFalse("20:30 at the Place is outside 21:00 to 06:00", ObservationGate.inPeriod(w, lagosAt(2, 20, 30), tokyo))
        assertTrue("22:00 at the Place is inside", ObservationGate.inPeriod(w, lagosAt(2, 22), tokyo))
        assertEquals("check-in slots are kept", listOf(TimeRange(18 * 60, 23 * 60), TimeRange(5 * 60, 8 * 60)), w.checkInSlots)
        val back = ObservationWindow.fromJson(w.toJson())!!
        assertEquals("the zone and the slots survive the store", "Africa/Lagos", back.timeZone)
        assertEquals(w.checkInSlots, back.checkInSlots)
    }

    @Test
    fun `without time_zone the phone's zone is the fallback, and an unknown zone counts as absent`() {
        val w = ObservationWindow.fromSetup(setupAnswer(), "https://api", false, "home")!!
        assertNull(w.timeZone)
        assertEquals(tokyo, w.placeZone(tokyo))
        // On a Tokyo clock 22:00 Tokyo is inside.
        val tokyo22 = ZonedDateTime.of(2026, 12, 2, 22, 0, 0, 0, tokyo).toInstant().toEpochMilli()
        assertTrue(ObservationGate.inPeriod(w, tokyo22, tokyo))
        assertEquals(tokyo, w.copy(timeZone = "Not/AZone").placeZone(tokyo))
    }

    @Test
    fun `a retune's time_zone moves the period to the new zone, and a retune without one keeps the zone`() {
        val w = ObservationWindow.fromSetup(setupAnswer(""","time_zone":"Africa/Lagos""""), "https://api", false, "home")!!
        val moved = AddressObservation.retuned(w, JSONObject().put("time_zone", "Asia/Tokyo"))
        assertEquals("Asia/Tokyo", moved.timeZone)
        // 22:00 in Lagos is 06:00 in Tokyo: outside 21:00 to 06:00 once the Place is in Tokyo.
        assertFalse(ObservationGate.inPeriod(moved, lagosAt(2, 22), lagos))
        assertEquals("Africa/Lagos", AddressObservation.retuned(w, JSONObject().put("cadence", JSONObject())).timeZone)
    }

    @Test
    fun `the setup answer's time_zone is the zone of its prompts`() {
        val body = setupAnswer(""","time_zone":"America/New_York","notifications":[{"notification_id":"n1","template":"NT-X","title":"T","body":"B"}]""")
        assertEquals("America/New_York", LocalPrompt.decodeList(body, 0L, "w1").single().timeZone)
    }

    // ── 2. Walkthrough text (contract section 8) ─────────────────────────────

    private val walkthroughJson = JSONObject(
        """
        {"id":"samsung_oneui","manufacturer":"samsung","os_family":"oneui","locale":"fr-FR","steps":[
          {"text_key":"walkthrough.samsung.unrestricted","text":"Ouvrez Batterie et choisissez Sans restriction.","intent":{"action":"android.settings.APPLICATION_DETAILS_SETTINGS","data":"package:{package}"}},
          {"text_key":"walkthrough.samsung.sleeping","intent":null}]}
        """.trimIndent(),
    )

    @Test
    fun `a walkthrough step shows the server's text as is, and the local line only when text is missing`() {
        val w = Walkthrough.decode(walkthroughJson)!!
        assertEquals("fr-FR", w.locale)
        assertEquals("Ouvrez Batterie et choisissez Sans restriction.", ObservationCopy.stepText(w.steps[0]))
        assertFalse("text_key is never shown", ObservationCopy.stepText(w.steps[0]).contains("walkthrough."))
        assertEquals(ObservationCopy.walkthroughText("walkthrough.samsung.sleeping"), ObservationCopy.stepText(w.steps[1]))
        val stored = Walkthrough.decode(w.toJson())!!
        assertEquals("text and locale survive the store", w, stored)
        val viaRetune = AddressObservation.retuned(
            ObservationWindow.fromSetup(setupAnswer(), "https://api", false, "home")!!,
            JSONObject().put("walkthrough", walkthroughJson),
        )
        assertEquals("a retune carries the walkthrough with its text", "Ouvrez Batterie et choisissez Sans restriction.", viaRetune.walkthrough!!.steps[0].text)
        assertEquals("a step with text and no key is kept", "Hi", Walkthrough.decode(JSONObject().put("steps", JSONArray().put(JSONObject().put("text", "Hi"))))!!.steps[0].text)
    }

    // ── 3. CDMA never sent (contract section 4) ──────────────────────────────

    @Test
    fun `a CDMA cell is never sent, whatever it carries`() {
        assertNull(RadioHash.cellMessage("cdma", "621", "30", 12345L, 67890123L))
        val cells = BurstAssembler.cells(
            listOf(
                ObsCell("cdma", "621", "30", 12345L, 67890123L, -60, true),
                ObsCell("lte", "621", "30", 12345L, 67890123L, -90, false),
            ),
            "sense-pepper-v1",
        )
        assertEquals(1, cells.length())
        assertEquals("lte", cells.getJSONObject(0).getString("rat"))
        for (rat in listOf("gsm", "wcdma", "lte", "nr")) assertTrue(rat, RadioHash.cellMessage(rat, "621", "30", 1L, 2L) != null)
    }

    // ── 4. The canonical observation action (contract section 1) ─────────────

    @Test
    fun `capture observation is the observation action, with its fallback left to the server`() {
        val raw = JSONObject(
            """
            {"kind":"capture","capture":"observation","toolId":"residency_digital","step_id":"s1","window_id":"w1",
             "fallback":{"kind":"capture","capture":"check_in","toolId":"residency_digital","window_id":"w1"},
             "observationConfig":{"profile":"shop","routes":["passive","check_in"],"background_ready":true,
               "unannounced_check_in":{"slot_hours":3},"check_in":{}}}
            """.trimIndent(),
        )
        val a = AddressActions.decode(raw) as AddressAction.Observation
        assertEquals("s1", a.stepId)
        assertEquals("w1", a.windowId)
        assertEquals("shop", a.config.profile)
        assertEquals(3, a.config.unannouncedSlotHours)
        assertTrue(a.config.passiveOffered)
    }

    // ── 5. The unannounced check-in (RE-24, SDK-35) ──────────────────────────

    @Test
    fun `the slot is offered inside the check-in slots the server sent, else the fixed list`() {
        val home = listOf(TimeRange(18 * 60, 23 * 60), TimeRange(5 * 60, 8 * 60))
        assertEquals(listOf(5 * 60, 18 * 60, 19 * 60, 20 * 60), UnannouncedCheckIn.slotStarts(home, 3))
        assertEquals("a slot across midnight", listOf(0, 60, 22 * 60, 23 * 60), UnannouncedCheckIn.slotStarts(listOf(TimeRange(22 * 60, 3 * 60)), 2))
        assertEquals(UnannouncedCheckIn.FALLBACK_STARTS, UnannouncedCheckIn.slotStarts(emptyList(), 3))
        assertEquals("the server's evening default is preselected", 18 * 60, UnannouncedCheckIn.preselected(UnannouncedCheckIn.slotStarts(home, 3)))
        assertEquals("18:00 to 21:00", UnannouncedCheckIn.label(18 * 60, 3))
        assertEquals("22:00 to 01:00", UnannouncedCheckIn.label(22 * 60, 3))
    }

    @Test
    fun `the action says when the step has an unannounced check-in, from its config or its check_in config`() {
        val direct = ObservationActionConfig.decode(JSONObject("""{"unannounced_check_in":{"slot_hours":3,"check_in_slots":[{"start":"18:00","end":"23:00"}]}}"""))
        assertEquals(3, direct.unannouncedSlotHours)
        assertEquals(listOf("18:00" to "23:00"), direct.checkInSlots)
        assertEquals(3, ObservationActionConfig.decode(JSONObject("""{"unannounced_check_in":false,"check_in":{"unannounced_check_in":{"slot_hours":3}}}""")).unannouncedSlotHours)
        assertNull(ObservationActionConfig.decode(JSONObject("""{"unannounced_check_in":false,"check_in":{}}""")).unannouncedSlotHours)
    }

    @Test
    fun `setup asks for the slot just before the setup call, on either route, and only when there is one`() {
        fun walk(slot: Boolean, passive: Boolean): List<SetupStage> {
            var f = SetupFacts(34, passive, passive, passive, passive, passive, activityAvailable = false, notificationsAskable = true, unannouncedSlot = slot)
            var stage = SetupFlow.first(f)
            val out = mutableListOf(stage)
            while (stage != SetupStage.SUBMIT && out.size < 20) {
                val next = SetupFlow.next(stage, f)
                f = f.copy(visited = f.visited + stage)
                stage = next
                out += stage
            }
            return out
        }
        assertEquals(listOf(SetupStage.EXPLAIN, SetupStage.NOTIFICATIONS, SetupStage.SLOT, SetupStage.SUBMIT), walk(slot = true, passive = true))
        assertEquals(listOf(SetupStage.NOTIFICATIONS, SetupStage.SLOT, SetupStage.SUBMIT), walk(slot = true, passive = false))
        assertEquals(listOf(SetupStage.EXPLAIN, SetupStage.NOTIFICATIONS, SetupStage.SUBMIT), walk(slot = false, passive = true))
        val body = SetupRequest.build(null, emptyList(), JSONObject(), emptyList(), JSONObject(), JSONObject(), false, "19:00")
        assertEquals("19:00", body.getString("unannounced_slot_start"))
        assertFalse(SetupRequest.build(null, emptyList(), JSONObject(), emptyList(), JSONObject(), JSONObject(), false).has("unannounced_slot_start"))
    }

    @Test
    fun `a reminder at the start of the slot on every remaining day, in Place time, until the window ends`() {
        val w = ObservationWindow.fromSetup(setupAnswer(""","time_zone":"Africa/Lagos""""), "https://api", false, "home", unannouncedSlotStart = "19:00")!!
        // Setup at 20:00 on 1 December, Lagos: today's 19:00 has passed. Ends 5 December 09:00 Lagos.
        val r = UnannouncedCheckIn.reminders(w, lagosAt(1, 20), tokyo)
        assertEquals(listOf(lagosAt(2, 19), lagosAt(3, 19), lagosAt(4, 19)), r.map { it.dueAtMs })
        assertEquals(listOf(lagosAt(2, 22), lagosAt(3, 22), lagosAt(4, 22)), r.map { it.expiresAtMs })
        assertEquals("unannounced-slot:w1:2026-12-02", r.first().id)
        assertTrue(r.all { it.template == UnannouncedCheckIn.REMINDER_TEMPLATE && it.timeZone == "Africa/Lagos" && it.windowId == "w1" })
        assertTrue("the day of the check-in is not given away", r.map { it.body }.distinct().size == 1)
        assertNull("the person chose the time: not held by quiet hours", AddressNotifications.quietUntil(r.first().copy(dueAtMs = lagosAt(2, 5)), lagosAt(2, 5)))
        assertTrue("no slot chosen, no reminders", UnannouncedCheckIn.reminders(w.copy(unannouncedSlotStart = null), lagosAt(1, 20)).isEmpty())
        // The Place moves zone: the reminders follow it.
        val moved = UnannouncedCheckIn.reminders(w.copy(timeZone = "Asia/Tokyo"), lagosAt(1, 20), lagos)
        assertEquals(ZonedDateTime.of(2026, 12, 2, 19, 0, 0, 0, tokyo).toInstant().toEpochMilli(), moved.first().dueAtMs)
    }

    @Test
    fun `the countdown is 20 minutes from opening, never past the check-in's expiry`() {
        val open = Instant.parse("2026-12-02T18:00:00Z").toEpochMilli()
        assertEquals(open + 20 * 60_000L, UnannouncedCheckIn.deadline(open, 0L))
        assertEquals(open + 20 * 60_000L, UnannouncedCheckIn.deadline(open, open + 2 * 3_600_000L))
        assertEquals("opened 10 minutes before expiry: 10 minutes", open + 10 * 60_000L, UnannouncedCheckIn.deadline(open, open + 10 * 60_000L))
        val d = UnannouncedCheckIn.deadline(open, 0L)
        assertTrue(UnannouncedCheckIn.inside(d, d - 1))
        assertFalse(UnannouncedCheckIn.inside(d, d))
        assertEquals("You have 20:00 to check in.", UnannouncedCheckIn.text(d, open))
        assertEquals("You have 0:01 to check in.", UnannouncedCheckIn.text(d, d - 1))
        assertEquals(UnannouncedCheckIn.EXPIRED_TEXT, UnannouncedCheckIn.text(d, d))
    }

    // ── 6. A shop's daily_periods (contract section 3, WP 27) ────────────────

    private fun shop(margin: Int = 0) = ObservationWindow.fromSetup(
        JSONObject(
            """
            {"window_id":"w_shop","route":"passive","state":"observing","collect_from":"2026-11-30T00:00:00Z","collect_until":"2026-12-10T00:00:00Z",
             "daily_period":{"start":"07:00","end":"15:00"},"time_zone":"Africa/Lagos","check_in_slots":null,
             "daily_periods":{"mon":[],"tue":[{"start":"07:00","end":"15:00"}],"thu":[{"start":"08:00","end":"18:00"}],
               "fri":[{"start":"20:00","end":"04:00"}],"sat":[{"start":"06:00","end":"16:00"}],"sun":[]},
             "cadence":{"period_margin_minutes":$margin}}
            """.trimIndent(),
        ),
        "https://api", false, "shop",
    )!!

    @Test
    fun `a shop collects inside each weekday's own hours, in Place time`() {
        val w = shop()
        // 30 November 2026 is a Monday.
        assertFalse("Monday is closed, whatever daily_period says", ObservationGate.inPeriod(w, lagosAt0(30, 10), tokyo))
        assertTrue(ObservationGate.inPeriod(w, lagosAt(1, 10), tokyo))
        assertFalse(ObservationGate.inPeriod(w, lagosAt(1, 15, 30), tokyo))
        assertTrue("Thursday has its own hours", ObservationGate.inPeriod(w, lagosAt(3, 17), tokyo))
        assertFalse(ObservationGate.inPeriod(w, lagosAt(1, 17), tokyo))
        assertTrue("Friday's hours run past midnight into Saturday", ObservationGate.inPeriod(w, lagosAt(5, 2), tokyo))
        assertFalse(ObservationGate.inPeriod(w, lagosAt(5, 5), tokyo))
        assertTrue("a weekday left out uses daily_period", ObservationGate.inPeriod(w, lagosAt(2, 10), tokyo))
        val margin = shop(margin = 30)
        assertTrue("the margin widens each day's hours", ObservationGate.inPeriod(margin, lagosAt(1, 6, 31), tokyo))
        assertFalse(ObservationGate.inPeriod(margin, lagosAt(1, 6, 29), tokyo))
        assertEquals("they survive the store", w.dailyPeriods, ObservationWindow.fromJson(w.toJson())!!.dailyPeriods)
        assertNull("a home has none", ObservationWindow.fromSetup(setupAnswer(), "https://api", false, "home")!!.dailyPeriods)
    }

    @Test
    fun `a retune's daily_periods replace the shop's hours, and null clears them`() {
        val w = shop()
        val r = AddressObservation.retuned(w, JSONObject("""{"daily_periods":{"mon":[{"start":"09:00","end":"12:00"}],"tue":[],"wed":[],"thu":[],"fri":[],"sat":[],"sun":[]}}"""))
        assertTrue(ObservationGate.inPeriod(r, lagosAt0(30, 10), tokyo))
        assertFalse(ObservationGate.inPeriod(r, lagosAt(1, 10), tokyo))
        val cleared = AddressObservation.retuned(w, JSONObject().put("daily_periods", JSONObject.NULL))
        assertNull(cleared.dailyPeriods)
        assertTrue("back to daily_period", ObservationGate.inPeriod(cleared, lagosAt0(30, 10), tokyo))
    }

    private fun lagosAt0(day: Int, h: Int, m: Int = 0) = ZonedDateTime.of(2026, 11, day, h, m, 0, 0, lagos).toInstant().toEpochMilli()
}
