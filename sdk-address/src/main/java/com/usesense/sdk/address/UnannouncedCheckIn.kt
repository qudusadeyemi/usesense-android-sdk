package com.usesense.sdk.address

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * The unannounced check-in (RE-24, SDK-35), on the device:
 *
 * - At setup the person picks a slot of `slot_hours` (3) in Place time; the
 *   setup call carries its start as `unannounced_slot_start: "HH:MM"`. The
 *   server picks a random minute inside it on a random remaining day and
 *   keeps it to itself.
 * - A local reminder at the start of the slot on every remaining day, so
 *   the day is not revealed. Inexact alarms only (AddressNotifications): no
 *   exact alarm is needed.
 * - When the person opens the unannounced prompt, a 20-minute countdown
 *   starts, inside the 2 hours the server allows, and a check-in is started
 *   only inside it.
 *
 * Pure apart from [openedAt], so the rules are tested on the JVM.
 */
internal object UnannouncedCheckIn {
    /** The time the countdown reads; tests replace it. */
    @Volatile internal var clock: () -> Long = { System.currentTimeMillis() }

    const val DEFAULT_SLOT_HOURS = 3

    /** SDK-35: from the moment the prompt is opened. */
    const val COUNTDOWN_MS = 20 * 60_000L

    /** The server's prompt for the check-in itself (spec 17, NT-UNANNOUNCED). */
    const val PROMPT_TEMPLATE = "NT-UNANNOUNCED"

    /** The device's own reminder at the start of the chosen slot. */
    const val REMINDER_TEMPLATE = "NT-UNANNOUNCED-SLOT"

    /** Reminders are set this many days ahead at most (a window is a few days; an extension a few more). */
    const val MAX_REMINDER_DAYS = 21

    /**
     * Starts offered when the server sent no check-in slots before setup:
     * every 3 hours from 06:00 (the same list as iOS).
     */
    val FALLBACK_STARTS: List<Int> = listOf(6 * 60, 9 * 60, 12 * 60, 15 * 60, 18 * 60)

    /** The server's own default when no slot is sent (residency/unannounced.ts): the evening slot's start. */
    const val SERVER_DEFAULT_START = 18 * 60

    /**
     * The slot starts the person may pick: on the hour from each check-in
     * slot's start, every start whose [slotHours] fit inside that slot (a
     * slot no longer than [slotHours] offers its own start). In time of day
     * order. Without slots, [FALLBACK_STARTS].
     */
    fun slotStarts(slots: List<TimeRange>, slotHours: Int = DEFAULT_SLOT_HOURS): List<Int> {
        if (slots.isEmpty()) return FALLBACK_STARTS
        val len = slotHours.coerceIn(1, 24) * 60
        val out = sortedSetOf<Int>()
        for (s in slots) {
            if (s.lengthMin <= len) {
                out += s.startMin
                continue
            }
            var offset = 0
            while (offset + len <= s.lengthMin) {
                out += (s.startMin + offset) % 1440
                offset += 60
            }
        }
        return out.toList()
    }

    /** The start chosen before the person picks: the server's evening default when offered, else the first after noon, else the first. */
    fun preselected(options: List<Int>): Int? =
        options.firstOrNull { it == SERVER_DEFAULT_START } ?: options.firstOrNull { it >= 12 * 60 } ?: options.firstOrNull()

    /** "18:00 to 21:00". */
    fun label(startMin: Int, slotHours: Int = DEFAULT_SLOT_HOURS): String =
        "${DailyPeriod.hhmm(startMin)} to ${DailyPeriod.hhmm((startMin + slotHours * 60) % 1440)}"

    /**
     * The slot's start on every remaining day, in [zone] (the Place's):
     * each instant after [nowMs] and before [endMs], at most
     * [MAX_REMINDER_DAYS] of them. A start that does not exist on a day (a
     * daylight saving gap) moves forward, as java.time does.
     */
    fun reminderTimes(slotStart: String, zone: ZoneId, nowMs: Long, endMs: Long): List<Long> {
        val minutes = DailyPeriod.minutes(slotStart) ?: return emptyList()
        if (endMs <= nowMs) return emptyList()
        val time = LocalTime.of(minutes / 60, minutes % 60)
        var day: LocalDate = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val out = ArrayList<Long>()
        while (out.size < MAX_REMINDER_DAYS) {
            val at = ZonedDateTime.of(day, time, zone).toInstant().toEpochMilli()
            if (at >= endMs) break
            if (at > nowMs) out += at
            day = day.plusDays(1)
        }
        return out
    }

    /**
     * The reminders for [w] from [nowMs]: one per remaining day at the start
     * of the chosen slot, in the Place's zone ([ObservationWindow.placeZone]).
     * Each expires when its slot ends; ids carry the date, so setting them
     * again (a retuned zone) replaces each day's. None without a chosen slot.
     */
    fun reminders(w: ObservationWindow, nowMs: Long, phoneZone: ZoneId = ZoneId.systemDefault()): List<LocalPrompt> {
        val start = w.unannouncedSlotStart ?: return emptyList()
        val zone = w.placeZone(phoneZone)
        // The later of the window's end and collect_until (an extension may move only the latter).
        val end = maxOf(w.endsAtMs, w.collectUntilMs)
        val hours = w.unannouncedSlotHours.coerceIn(1, 24)
        val home = w.profile != "shop"
        val startMin = DailyPeriod.minutes(start) ?: return emptyList()
        return reminderTimes(start, zone, nowMs, end).map { at ->
            val date = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
            LocalPrompt(
                id = "unannounced-slot:${w.windowId}:$date",
                template = REMINDER_TEMPLATE,
                title = "Your check-in time has started",
                body = "Until ${DailyPeriod.hhmm((startMin + hours * 60) % 1440)} we may ask you to check in at ${if (home) "home" else "your shop"}. " +
                    "Keep your phone with you. You will have 20 minutes once you open the request.",
                dueAtMs = at,
                expiresAtMs = at + hours * 3_600_000L,
                action = "open_progress",
                windowId = w.windowId,
                timeZone = zone.id,
            )
        }
    }

    // ── The countdown (SDK-35) ───────────────────────────────────────────────

    /**
     * When the countdown ends: 20 minutes after the prompt was first opened,
     * and never after the check-in's own expiry (`expires_at`, 2 hours from
     * the server's minute) when it is known.
     */
    fun deadline(openedAtMs: Long, expiresAtMs: Long): Long {
        val end = openedAtMs + COUNTDOWN_MS
        return if (expiresAtMs > 0L) minOf(end, expiresAtMs) else end
    }

    /** True while a check-in may still be started. */
    fun inside(deadlineMs: Long, nowMs: Long): Boolean = nowMs < deadlineMs

    /** "You have 19:59 to check in." or, once it has run out, why nothing can start. */
    fun text(deadlineMs: Long, nowMs: Long): String {
        val left = deadlineMs - nowMs
        if (left <= 0L) return EXPIRED_TEXT
        val s = (left + 999) / 1000
        return "You have %d:%02d to check in.".format(s / 60, s % 60)
    }

    const val EXPIRED_TEXT = "The 20 minutes for this check-in have passed. We will ask again if another check-in is needed."

    /** The key a countdown is kept under: one unannounced check-in is one window and one expiry. */
    fun key(expiresAtMs: Long): String = "unannounced_opened.$expiresAtMs"

    /**
     * When the person first opened this unannounced check-in ([windowId],
     * [expiresAtMs]): kept, so leaving and opening it again does not start
     * the 20 minutes over. The first call records [nowMs].
     */
    fun openedAt(store: ObservationStore, windowId: String, expiresAtMs: Long, nowMs: Long): Long {
        val k = key(expiresAtMs)
        val kept = store.long(k, windowId)
        if (kept > 0L) return kept
        store.putLong(k, nowMs, windowId)
        return nowMs
    }
}
