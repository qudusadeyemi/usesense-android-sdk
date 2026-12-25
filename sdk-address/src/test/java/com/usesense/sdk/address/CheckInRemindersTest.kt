package com.usesense.sdk.address

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/** NT-CHECKIN-SLOT on the device: one reminder per upcoming check-in slot (SDK-37). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CheckInRemindersTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val lagos = ZoneId.of("Africa/Lagos")
    /** 2026-12-04 12:00 Lagos. */
    private val now = at(4, 12, 0)

    private fun at(day: Int, hour: Int, minute: Int = 0) = ZonedDateTime.of(2026, 12, day, hour, minute, 0, 0, lagos).toInstant().toEpochMilli()
    private fun iso(ms: Long) = Instant.ofEpochMilli(ms).toString()
    private fun slot(opens: Long, closes: Long) = JSONObject().put("opens_at", iso(opens)).put("closes_at", iso(closes))

    private fun progress(window: String = "win_1", kind: String = "check_in", state: String = "observing", profile: String = "home", slots: List<JSONObject>? = null, opens: Long? = null, closes: Long? = null): ProgressView {
        val next = JSONObject().put("kind", kind)
        opens?.let { next.put("opens_at", iso(it)) }
        closes?.let { next.put("closes_at", iso(it)) }
        slots?.let { next.put("upcoming_slots", JSONArray(it)) }
        return ProgressView.decode(
            JSONObject().put("window_id", window).put("profile", profile).put("route", "check_in").put("state", state)
                .put("units", JSONObject().put("confirmed", 0).put("needed", 3)).put("days", JSONArray()).put("next_action", next),
        )
    }

    @Before
    fun setUp() {
        AddressStore.boxOverride = object : SecretBox {
            override fun seal(plain: ByteArray) = plain.reversedArray()
            override fun open(sealed: ByteArray) = sealed.reversedArray()
        }
        app.getSharedPreferences(AddressStore.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        AddressStore(app).clearAll()
        AddressStore.boxOverride = null
    }

    // ── Parsing ───────────────────────────────────────────────────────────────

    @Test
    fun `upcoming_slots are read sorted and at most 14, only for a check-in`() {
        val slots = (20 downTo 0).map { slot(at(5, 18) + it * 86_400_000L, at(5, 21) + it * 86_400_000L) }
        val p = progress(slots = slots, opens = at(5, 18), closes = at(5, 21))
        assertEquals(14, p.upcomingSlots.size)
        assertEquals(p.upcomingSlots.sortedBy { it.opensAtMs }, p.upcomingSlots)
        assertEquals(CheckInSlot(at(5, 18), at(5, 21)), p.checkInSlots().first())
        assertTrue(progress(kind = "door_capture", slots = slots).checkInSlots().isEmpty())
    }

    @Test
    fun `an older server without upcoming_slots falls back to the single opens_at and closes_at`() {
        val p = progress(opens = at(5, 18), closes = at(5, 21))
        assertTrue(p.upcomingSlots.isEmpty())
        assertEquals(listOf(CheckInSlot(at(5, 18), at(5, 21))), p.checkInSlots())
        assertTrue(progress().checkInSlots().isEmpty())
    }

    // ── Planning ──────────────────────────────────────────────────────────────

    @Test
    fun `one reminder per upcoming slot, each with its own id, at the slot's opening`() {
        val p = progress(slots = listOf(slot(at(4, 18), at(4, 21)), slot(at(5, 18), at(5, 21)), slot(at(6, 18), at(6, 21))))
        val plan = CheckInReminders.plan(p, now, 0L, lagos)
        assertEquals(listOf(at(4, 18), at(5, 18), at(6, 18)), plan.map { it.dueAtMs })
        assertEquals(3, plan.map { it.id }.toSet().size)
        assertTrue(plan.all { it.template == "NT-CHECKIN-SLOT" && it.windowId == "win_1" && it.action == "check_in" })
        assertEquals("each expires when its slot closes", listOf(at(4, 21), at(5, 21), at(6, 21)), plan.map { it.expiresAtMs })
        assertEquals("You can check in at home now. It takes 10 seconds.", plan.first().body)
        assertEquals("You can check in at your shop now. It takes 10 seconds.", CheckInReminders.plan(progress(profile = "shop", slots = listOf(slot(at(5, 18), at(5, 21)))), now, 0L, lagos).single().body)
    }

    @Test
    fun `a slot opening in quiet hours is reminded at 07 00, and only when still open then`() {
        val p = progress(
            slots = listOf(
                slot(at(5, 5), at(5, 9)), // 05:00 to 09:00: reminded at 07:00
                slot(at(5, 22), at(5, 23, 30)), // 22:00 to 23:30: 07:00 next day is after it closes
                slot(at(6, 6), at(6, 7)), // closes at 07:00 exactly: not reminded
            ),
        )
        val plan = CheckInReminders.plan(p, now, 0L, lagos)
        assertEquals(listOf(at(5, 7)), plan.map { it.dueAtMs })
    }

    @Test
    fun `past slots, slots after the token's expiry, and anything once the token expired are left out`() {
        val p = progress(slots = listOf(slot(at(4, 6), at(4, 13)), slot(at(4, 18), at(4, 21)), slot(at(5, 18), at(5, 21)), slot(at(6, 18), at(6, 21))))
        val plan = CheckInReminders.plan(p, now, at(5, 18), lagos)
        assertEquals("the open slot is not reminded; the token ends as the 5th's opens", listOf(at(4, 18)), plan.map { it.dueAtMs })
        assertEquals(at(4, 21), plan.single().expiresAtMs)
        assertTrue(CheckInReminders.plan(p, now, now - 1, lagos).isEmpty())
    }

    @Test
    fun `no reminders when the window ended or the next action is not a check-in`() {
        val slots = listOf(slot(at(5, 18), at(5, 21)))
        assertTrue(CheckInReminders.plan(progress(state = "ended", slots = slots), now, 0L, lagos).isEmpty())
        assertTrue(CheckInReminders.plan(progress(kind = "none", slots = slots), now, 0L, lagos).isEmpty())
    }

    // ── Scheduling ────────────────────────────────────────────────────────────

    @Test
    fun `planning again replaces only this window's check-in reminders`() {
        val store = AddressStore(app)
        val other = CheckInReminders.plan(progress(window = "win_2", slots = listOf(slot(at(5, 18), at(5, 21)))), now, 0L, lagos)
        val serverPrompt = LocalPrompt("ntf_9", "NT-CHECKIN-SLOT", "t", "b", at(7, 10), 0L, "check_in", "win_1", "Africa/Lagos")
        val unannounced = LocalPrompt("unannounced-slot:win_1:2026-12-05", UnannouncedCheckIn.REMINDER_TEMPLATE, "t", "b", at(5, 18), 0L, "open_progress", "win_1")
        AddressNotifications.schedule(app, store, other + serverPrompt + unannounced, now)

        val three = progress(slots = listOf(slot(at(4, 18), at(4, 21)), slot(at(5, 18), at(5, 21)), slot(at(6, 18), at(6, 21))))
        CheckInReminders.apply(app, store, "win_1", three, 0L, now)
        assertEquals(6, store.scheduled().size)
        val alarms = shadowOf(app.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        assertEquals(6, alarms.scheduledAlarms.size)

        // The 4th's check-in was done: the server lists the 5th and 6th only.
        val two = progress(slots = listOf(slot(at(5, 18), at(5, 21)), slot(at(6, 18), at(6, 21))))
        CheckInReminders.apply(app, store, "win_1", two, 0L, now)
        val mine = store.scheduled().filter { it.windowId == "win_1" && it.id.startsWith(CheckInReminders.ID_PREFIX) }
        assertEquals(listOf(at(5, 18), at(6, 18)), mine.map { it.dueAtMs }.sorted())
        assertTrue("the other window's stay", store.scheduled().any { it.id == other.single().id })
        assertTrue("the server's prompt stays", store.scheduled().any { it.id == "ntf_9" })
        assertTrue("the unannounced slot reminder stays", store.scheduled().any { it.id == unannounced.id })
        assertEquals(5, alarms.scheduledAlarms.size)

        // Nothing left to check in: this window's check-in reminders go.
        CheckInReminders.apply(app, store, "win_1", progress(kind = "none"), 0L, now)
        assertTrue(store.scheduled().none { it.windowId == "win_1" && it.id.startsWith(CheckInReminders.ID_PREFIX) })
        assertEquals(3, store.scheduled().size)
    }

    @Test
    fun `a full stop cancels every window's reminders`() {
        val store = AddressStore(app)
        CheckInReminders.apply(app, store, "win_1", progress(slots = listOf(slot(at(5, 18), at(5, 21)))), 0L, now)
        CheckInReminders.apply(app, store, "win_2", progress(window = "win_2", slots = listOf(slot(at(5, 18), at(5, 21)))), 0L, now)
        assertEquals(2, store.scheduled().size)
        AddressCheck.clear(app)
        assertTrue(AddressStore(app).scheduled().isEmpty())
        assertTrue(shadowOf(app.getSystemService(Context.ALARM_SERVICE) as AlarmManager).scheduledAlarms.isEmpty())
    }

    @Test
    fun `a check-in slot reminder that comes due shows only outside quiet hours and before its slot closes`() {
        val store = AddressStore(app)
        store.saveToken(AddressToken("obs", "win_1", null, 0L, "https://api.example", AddressToken.OBSERVATION))
        val reminder = CheckInReminders.plan(progress(slots = listOf(slot(at(5, 20, 50), at(5, 22)))), now, 0L, lagos).single()
        assertEquals(AddressNotifications.Fire.Show, AddressNotifications.onDue(reminder, store, at(5, 20, 55)))
        // An inexact alarm late into the quiet hours: held to 07:00, by when the slot has closed.
        assertEquals(AddressNotifications.Fire.Drop, AddressNotifications.onDue(reminder, store, at(5, 21, 5)))
    }
}
