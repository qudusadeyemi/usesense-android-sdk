package com.usesense.sdk.address

import android.content.Context
import java.time.ZoneId

/**
 * NT-CHECKIN-SLOT, scheduled on the device (SDK-37, catalogue
 * `deviceScheduled`): the server does not send it as a local prompt, so the
 * module sets one reminder per check-in slot still to come, from the
 * progress view's `next_action.upcoming_slots` (or its single
 * `opens_at`/`closes_at` on an older server). The reminders do not depend on
 * the person opening the app again: every slot the server listed has its own.
 *
 * A slot's reminder is at its opening, moved out of the quiet hours (NT-4: a
 * time inside 21:00 to 07:00 Place time moves to 07:00), and only when that
 * time is in the future, before the slot closes, and before the token
 * expires. Ids carry the window and the slot's opening, so the reminders of
 * one window coexist, and planning again replaces that window's only.
 */
internal object CheckInReminders {
    const val TEMPLATE = "NT-CHECKIN-SLOT"
    /** The prefix of the ids the module makes, so a server prompt of the same template is never touched. */
    const val ID_PREFIX = "checkin-slot:"
    const val TITLE = "Address check"

    fun body(profile: String): String =
        if (profile == "shop") "You can check in at your shop now. It takes 10 seconds."
        else "You can check in at home now. It takes 10 seconds."

    fun id(windowId: String, opensAtMs: Long) = "$ID_PREFIX$windowId:$opensAtMs"

    /**
     * The reminders for [p] at [nowMs]: none for a window that has ended or
     * whose next action is not a check-in. [zone] is the Place's zone (the
     * phone's when the server sent none); [tokenExpiresAtMs] 0 means no
     * known expiry. Pure, so the rules are tested on the JVM.
     */
    fun plan(p: ProgressView, nowMs: Long, tokenExpiresAtMs: Long, zone: ZoneId): List<LocalPrompt> {
        if (p.state == "ended" || p.nextAction != "check_in") return emptyList()
        if (tokenExpiresAtMs in 1..nowMs) return emptyList()
        val out = ArrayList<LocalPrompt>()
        for (slot in p.checkInSlots()) {
            val at = AddressNotifications.outsideQuietHours(slot.opensAtMs, zone)
            if (at <= nowMs) continue
            if (slot.closesAtMs > 0L && at >= slot.closesAtMs) continue
            if (tokenExpiresAtMs > 0L && at >= tokenExpiresAtMs) continue
            out += LocalPrompt(
                id = id(p.windowId, slot.opensAtMs),
                template = TEMPLATE,
                title = TITLE,
                body = body(p.profile),
                dueAtMs = at,
                // Not shown once the slot has closed (or the token has gone).
                expiresAtMs = listOf(slot.closesAtMs, tokenExpiresAtMs).filter { it > 0L }.minOrNull() ?: 0L,
                action = "check_in",
                windowId = p.windowId,
                timeZone = zone.id,
            )
        }
        return out
    }

    /**
     * Plans [windowId]'s check-in reminders from [p] and puts them on the
     * schedule in place of that window's earlier ones. Other windows'
     * reminders, and every other reminder of this window, are left alone.
     */
    fun apply(context: Context, store: AddressStore, windowId: String, p: ProgressView, tokenExpiresAtMs: Long, nowMs: Long = System.currentTimeMillis()) {
        val zone = runCatching { ObservationStore(context).window(windowId)?.placeZone(ZoneId.systemDefault()) }.getOrNull() ?: ZoneId.systemDefault()
        val planned = plan(p, nowMs, tokenExpiresAtMs, zone)
        AddressNotifications.replaceWindowReminders(context, store, windowId, ID_PREFIX, planned, nowMs)
    }
}
