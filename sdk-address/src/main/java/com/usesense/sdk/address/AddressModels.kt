package com.usesense.sdk.address

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import java.util.TimeZone

/**
 * The address token the module holds (SDK-8, API-11): an observation token
 * scoped to one window, or an address token scoped to one claim. Sent as
 * `Authorization: Bearer obs_...`. Kept only in [AddressStore], encrypted.
 */
internal data class AddressToken(
    val token: String,
    val windowId: String?,
    val claimId: String?,
    /** UTC milliseconds, 0 when the server gave none. */
    val expiresAtMs: Long,
    val apiBaseUrl: String,
    /** The exchange's `token_type`: [OBSERVATION] (a window) or [ADDRESS] (a claim). */
    val type: String = OBSERVATION,
) {
    fun isExpired(nowMs: Long): Boolean = expiresAtMs in 1..nowMs

    /** An observation token is the window's token: the one this module keeps. */
    val isObservation: Boolean get() = type == OBSERVATION

    fun toJson(): JSONObject = JSONObject()
        .put("token", token)
        .put("window_id", windowId ?: JSONObject.NULL)
        .put("claim_id", claimId ?: JSONObject.NULL)
        .put("expires_at_ms", expiresAtMs)
        .put("api", apiBaseUrl)
        .put("token_type", type)

    companion object {
        const val OBSERVATION = "observation"
        const val ADDRESS = "address"

        fun fromJson(o: JSONObject): AddressToken? {
            val token = o.optString("token", "").takeIf { it.isNotEmpty() } ?: return null
            return AddressToken(
                token = token,
                windowId = o.optStringOrNull("window_id"),
                claimId = o.optStringOrNull("claim_id"),
                expiresAtMs = o.optLong("expires_at_ms", 0L),
                apiBaseUrl = o.optString("api", AddressDefaults.API_BASE_URL),
                type = o.optStringOrNull("token_type") ?: OBSERVATION,
            )
        }

        /**
         * The exchange answer (`POST /v1/address/tokens/exchange`):
         * `{token, token_type, window_id?, claim_id?, expires_at,
         * attestation_tier}`. The token is read from `token` only. A missing
         * `token_type` falls back to the token's prefix (`obs_`, `adt_`).
         * Null when there is no token or its type is not one we know.
         */
        fun fromExchange(body: JSONObject, apiBaseUrl: String, fallbackWindow: String?, fallbackClaim: String?): AddressToken? {
            val token = body.optStringOrNull("token") ?: return null
            val type = body.optStringOrNull("token_type") ?: when {
                token.startsWith("obs_") -> OBSERVATION
                token.startsWith("adt_") -> ADDRESS
                else -> null
            }
            if (type != OBSERVATION && type != ADDRESS) return null
            return AddressToken(
                token = token,
                windowId = body.optStringOrNull("window_id") ?: fallbackWindow,
                claimId = body.optStringOrNull("claim_id") ?: fallbackClaim,
                expiresAtMs = body.optStringOrNull("expires_at")?.let(::parseIso) ?: 0L,
                apiBaseUrl = apiBaseUrl,
                type = type,
            )
        }
    }
}

internal object AddressDefaults {
    const val API_BASE_URL = "https://api.usesense.ai"
}

/**
 * `<deep_link_scheme>://prompt?n=&a=&w=&c=&code=&k=&r=&v=` (contract, "Reminder links
 * and the token exchange", decided D2): each organisation has its own scheme,
 * which the host app registers and gives the SDK. Ids and a one-time exchange
 * code only; never a token. [scheme] is the scheme the link arrived on; the
 * exchange sends it.
 */
internal data class AddressDeepLink(
    val notificationId: String?,
    val action: String?,
    val windowId: String?,
    val claimId: String?,
    val exchangeCode: String?,
    val scheme: String? = null,
    /** `k=`: what an evidence request or a dispute asks for (`check_in`, `re_enter_address`, `document`, `agent_visit`, `which_is_right`). */
    val requestedKind: String? = null,
    /** `r=`: that request's id. */
    val requestId: String? = null,
    /** `v=`: the agent visit the message is about. */
    val visitId: String? = null,
) {
    companion object {
        const val HOST = "prompt"
        private val ID = Regex("^[A-Za-z0-9:._-]{1,128}$")
        private val CODE = Regex("^[A-Za-z0-9._~-]{8,512}$")

        /**
         * Null when [uri] is not one of ours: its scheme must equal
         * [scheme] (the host's configured one) and its host be `prompt`.
         * With no scheme configured nothing is taken. Values of an
         * unexpected shape are dropped.
         */
        fun parse(uri: Uri?, scheme: String?): AddressDeepLink? {
            if (uri == null || scheme == null || uri.scheme != scheme || uri.host != HOST) return null
            fun q(name: String, shape: Regex) = runCatching { uri.getQueryParameter(name) }.getOrNull()?.takeIf { shape.matches(it) }
            return AddressDeepLink(
                notificationId = q("n", ID),
                action = q("a", ID),
                windowId = q("w", ID),
                claimId = q("c", ID),
                exchangeCode = q("code", CODE),
                scheme = scheme,
                requestedKind = q("k", ID)?.takeIf { it in ClaimPrompt.REQUESTED_KINDS },
                requestId = q("r", ID),
                visitId = q("v", ID),
            )
        }
    }
}

/**
 * The organisation's deep link scheme as the server accepts it
 * (`deep_link_scheme`): lowercase, 3 to 64 characters, a letter first, then
 * `a-z`, `0-9`, `+`, `.`, `-`, and none of the schemes the contract refuses.
 */
internal object AddressScheme {
    private val SHAPE = Regex("^[a-z][a-z0-9+.-]{2,63}$")
    private val REFUSED = setOf(
        "usesense-address", "http", "https", "file", "ftp", "mailto", "tel", "telprompt", "sms", "facetime",
        "facetime-audio", "maps", "itms", "itms-apps", "itms-services", "market", "intent", "content", "android-app",
        "javascript", "data", "about", "blob", "ws", "wss", "geo", "shareddocuments", "prefs", "app-settings", "usesense",
    )

    fun valid(scheme: String): Boolean =
        SHAPE.matches(scheme) && scheme !in REFUSED && !scheme.startsWith("x-apple-") && !scheme.startsWith("usesense-")
}

/** One local notification the module shows (SDK-37). Texts come from the server. */
internal data class LocalPrompt(
    val id: String,
    val template: String,
    val title: String,
    val body: String,
    /** When to show it, UTC milliseconds. 0: as soon as it arrives. */
    val dueAtMs: Long,
    /** After this it is not worth showing, 0 for no limit. */
    val expiresAtMs: Long,
    /** The first action's id (`open_progress`, `check_in` ...), for the tap. */
    val action: String?,
    /** The window it is about: a reminder for a window that has ended, or whose token went, is not shown. */
    val windowId: String? = null,
    /** The Place's IANA time zone, when the server gave it, for quiet hours (NT-4). */
    val timeZone: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("template", template).put("title", title).put("body", body)
        .put("due_at_ms", dueAtMs).put("expires_at_ms", expiresAtMs).put("action", action ?: JSONObject.NULL)
        .put("window_id", windowId ?: JSONObject.NULL).put("time_zone", timeZone ?: JSONObject.NULL)

    companion object {
        const val FIRST_EVENING = "NT-FIRST-EVENING"

        fun fromStored(o: JSONObject): LocalPrompt? {
            val id = o.optStringOrNull("id") ?: return null
            return LocalPrompt(
                id = id,
                template = o.optString("template", ""),
                title = o.optString("title", ""),
                body = o.optString("body", ""),
                dueAtMs = o.optLong("due_at_ms", 0L),
                expiresAtMs = o.optLong("expires_at_ms", 0L),
                action = o.optStringOrNull("action"),
                windowId = o.optStringOrNull("window_id"),
                timeZone = o.optStringOrNull("time_zone"),
            )
        }

        /**
         * The prompts in a server answer: a `prompts` array (`GET
         * /v1/address/windows/:id/prompts`, the service's takeLocalPrompts)
         * or a `notifications` array, of `{notification_id|id, template,
         * title, body, due_at?, expires_at?, time_zone?, actions: [{id,
         * label}]}`. [windowId] is the window they were read for.
         *
         * NT-FIRST-EVENING is scheduled on the device (SDK-37, catalogue
         * `deviceScheduled`): when it comes without `due_at`, its time is
         * worked out here from `first_period_date`, `timezone` and `profile`
         * (on the entry or the answer), as the server's firstEveningDue does.
         */
        fun decodeList(body: JSONObject, nowMs: Long, windowId: String? = null): List<LocalPrompt> {
            val arr: JSONArray = body.optJSONArray("prompts") ?: body.optJSONArray("notifications") ?: return emptyList()
            val out = ArrayList<LocalPrompt>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optStringOrNull("notification_id") ?: o.optStringOrNull("id") ?: continue
                val template = o.optString("template", "")
                val title = o.optString("title", "")
                if (title.isBlank()) continue
                var due = o.optStringOrNull("due_at")?.let(::parseIso) ?: 0L
                if (due == 0L && template == FIRST_EVENING) {
                    val date = o.optStringOrNull("first_period_date") ?: body.optStringOrNull("first_period_date")
                    val zone = o.optStringOrNull("time_zone") ?: o.optStringOrNull("timezone") ?: body.optStringOrNull("time_zone") ?: body.optStringOrNull("timezone")
                    val profile = o.optStringOrNull("profile") ?: body.optStringOrNull("profile") ?: "home"
                    if (date == null || zone == null) continue
                    due = firstEveningAt(date, zone, profile, nowMs) ?: continue
                }
                out += LocalPrompt(
                    id = id,
                    template = template,
                    title = title,
                    body = o.optString("body", ""),
                    dueAtMs = due,
                    expiresAtMs = o.optStringOrNull("expires_at")?.let(::parseIso) ?: 0L,
                    action = o.optJSONArray("actions")?.optJSONObject(0)?.optStringOrNull("id"),
                    windowId = o.optStringOrNull("window_id") ?: windowId,
                    // The Place's zone: the prompt's own, else the answer's (setup: `time_zone`, contract section 3).
                    timeZone = o.optStringOrNull("time_zone") ?: o.optStringOrNull("timezone") ?: body.optStringOrNull("time_zone") ?: body.optStringOrNull("timezone"),
                )
            }
            return out
        }

        /**
         * notifications/schedule.ts firstEveningDue: 18:30 Place time on the
         * first night's date for a home, 07:30 for a shop; null when that
         * time has already passed (the setup screen has just said the same).
         */
        fun firstEveningAt(firstPeriodDate: String, timeZone: String, profile: String, nowMs: Long): Long? {
            val date = runCatching { LocalDate.parse(firstPeriodDate) }.getOrNull() ?: return null
            val zone = runCatching { ZoneId.of(timeZone) }.getOrNull() ?: return null
            val time = if (profile == "shop") LocalTime.of(7, 30) else LocalTime.of(18, 30)
            val at = ZonedDateTime.of(date, time, zone).toInstant().toEpochMilli()
            return at.takeIf { it > nowMs }
        }
    }
}

/** One day of the progress screen (16.4). */
internal data class ProgressDay(
    val date: String,
    val state: String,
    val firstInside: String?,
    val lastInside: String?,
    val observations: Int?,
    val reason: String?,
)

/** `GET /v1/address/windows/{id}/progress` (16.4, residency engine progressView). */
internal data class ProgressView(
    val windowId: String,
    val profile: String,
    val route: String,
    val state: String,
    val confirmed: Int,
    val needed: Int,
    val days: List<ProgressDay>,
    val endsAtMs: Long,
    val extended: Boolean,
    val health: String?,
    val nextAction: String,
    val nextOpensAtMs: Long,
    val nextClosesAtMs: Long,
    val nextAvailableNow: Boolean,
    val stopCode: String?,
    /** R12 `subject_address.area`: the claimed address's area, never the street. */
    val subjectArea: String? = null,
    /** R12 `subject_address.region`. */
    val subjectRegion: String? = null,
    /** R12 `operator_name`: who asked for the check. */
    val operatorName: String? = null,
    /**
     * Phase 2b contract section 6: `next_action.scan` when the door capture
     * is next and the server offers the scan to this phone; null means photos only.
     */
    val doorScan: com.usesense.sdk.flows.DoorScanBlock? = null,
    /**
     * `next_action.upcoming_slots` when the next action is a check-in: every
     * check-in slot still to end on the window's remaining dates, sorted, at
     * most 14. Empty when an older server sent none ([checkInSlots] then
     * falls back to `opens_at`/`closes_at`).
     */
    val upcomingSlots: List<CheckInSlot> = emptyList(),
) {
    /** The check-in slots to remind at: [upcomingSlots], else the single next slot, else none. */
    fun checkInSlots(): List<CheckInSlot> = when {
        nextAction != "check_in" -> emptyList()
        upcomingSlots.isNotEmpty() -> upcomingSlots
        nextOpensAtMs > 0L -> listOf(CheckInSlot(nextOpensAtMs, nextClosesAtMs))
        else -> emptyList()
    }

    /** "Ikeja, Lagos": whose address this check is about, in short (A3, R12). Null when the server sent none. */
    fun place(): String? = listOfNotNull(subjectArea, subjectRegion).joinToString(", ").ifBlank { null }

    /** "2 of 3 nights confirmed. Ends Sunday." Shop wording says trading days (17.2). */
    fun headline(zone: TimeZone = TimeZone.getDefault(), locale: Locale = Locale.getDefault()): String {
        val unit = if (profile == "shop") "trading days" else "nights"
        val head = "$confirmed of $needed $unit confirmed."
        if (state == "ended") return "$head The check has ended."
        if (endsAtMs <= 0L) return head
        val day = SimpleDateFormat("EEEE", locale).apply { timeZone = zone }.format(java.util.Date(endsAtMs))
        return "$head Ends $day."
    }

    /** The health line, and whether it needs the person to do something (PR-7). */
    fun healthText(): Pair<String, Boolean>? = when (health) {
        null -> null
        "working" -> "Your check is working." to false
        "degraded" -> "Your check is not working fully. A phone setting may be stopping it." to true
        "not_working" -> "Your check is not working. A phone setting is stopping it." to true
        else -> null
    }

    companion object {
        fun decode(o: JSONObject): ProgressView {
            val units = o.optJSONObject("units")
            val daysArr = o.optJSONArray("days")
            val days = (0 until (daysArr?.length() ?: 0)).mapNotNull { i ->
                val d = daysArr!!.optJSONObject(i) ?: return@mapNotNull null
                ProgressDay(
                    date = d.optString("date", ""),
                    state = d.optString("state", ""),
                    firstInside = d.optStringOrNull("first_inside"),
                    lastInside = d.optStringOrNull("last_inside"),
                    observations = if (d.has("observations") && !d.isNull("observations")) d.optInt("observations") else null,
                    reason = d.optStringOrNull("reason"),
                )
            }
            val next = o.optJSONObject("next_action")
            return ProgressView(
                windowId = o.optString("window_id", ""),
                profile = o.optString("profile", "home"),
                route = o.optString("route", ""),
                state = o.optString("state", ""),
                confirmed = units?.optInt("confirmed", 0) ?: 0,
                needed = units?.optInt("needed", 0) ?: 0,
                days = days,
                endsAtMs = o.optStringOrNull("ends_at")?.let(::parseIso) ?: 0L,
                extended = o.optBoolean("extended", false),
                health = o.optJSONObject("health")?.optStringOrNull("state"),
                nextAction = next?.optString("kind", "none") ?: "none",
                nextOpensAtMs = next?.optStringOrNull("opens_at")?.let(::parseIso) ?: 0L,
                nextClosesAtMs = next?.optStringOrNull("closes_at")?.let(::parseIso) ?: 0L,
                nextAvailableNow = next?.optBoolean("available_now", false) ?: false,
                stopCode = o.optStringOrNull("stop_code"),
                subjectArea = o.optJSONObject("subject_address")?.optStringOrNull("area"),
                subjectRegion = o.optJSONObject("subject_address")?.optStringOrNull("region"),
                operatorName = o.optStringOrNull("operator_name"),
                doorScan = if (next?.optString("kind", "") == "door_capture") com.usesense.sdk.flows.DoorScan.decodeBlock(next.optJSONObject("scan")) else null,
                upcomingSlots = if (next?.optString("kind", "") == "check_in") CheckInSlot.decodeList(next.optJSONArray("upcoming_slots")) else emptyList(),
            )
        }
    }
}

/** One check-in slot of `next_action.upcoming_slots`, UTC milliseconds (closes 0: not known). */
internal data class CheckInSlot(val opensAtMs: Long, val closesAtMs: Long) {
    companion object {
        /** At most this many are read, as the server sends. */
        const val MAX = 14

        /** The slots of [arr], those without a readable `opens_at` left out, sorted by opening. */
        fun decodeList(arr: JSONArray?): List<CheckInSlot> {
            if (arr == null) return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val opens = o.optStringOrNull("opens_at")?.let(::parseIso) ?: return@mapNotNull null
                CheckInSlot(opens, o.optStringOrNull("closes_at")?.let(::parseIso) ?: 0L)
            }.sortedBy { it.opensAtMs }.take(MAX)
        }
    }
}

internal fun JSONObject.optStringOrNull(name: String): String? =
    if (!has(name) || isNull(name)) null else optString(name, "").takeIf { it.isNotEmpty() }

/** ISO 8601 to UTC milliseconds, or null. */
internal fun parseIso(value: String): Long? = runCatching { java.time.Instant.parse(value).toEpochMilli() }.getOrNull()
    ?: runCatching { java.time.OffsetDateTime.parse(value).toInstant().toEpochMilli() }.getOrNull()
