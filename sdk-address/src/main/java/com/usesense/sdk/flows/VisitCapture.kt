package com.usesense.sdk.flows

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.usesense.sdk.address.AddressCopy
import org.json.JSONArray
import org.json.JSONObject

/**
 * The `visit` capture kind (HaA spec 12.2, AV-21; Phase 3 contract "SDK
 * capture kind `visit`"): when the person is usually at the address, so an
 * agent can come. Announced as `agent_visit_v1`; a client without it gets the
 * server's form fallback instead, so this kind is never served to an SDK
 * that cannot draw it (SDK-5).
 *
 * ```
 * { kind: "capture", capture: "visit", toolId: "residency_agent_visit",
 *   visitConfig: { days: ["YYYY-MM-DD" x4], bands: ["morning","afternoon","evening"],
 *                  choice, needs_phone,
 *                  consent: { purpose, text_version, screen_id },
 *                  expect: { working_days, description }, rebooking? } }
 * ```
 */
data class VisitCaptureConfig(
    val toolId: String? = null,
    /** The next working days, `YYYY-MM-DD`, in the server's order. */
    val days: List<String> = emptyList(),
    /** Of `morning`, `afternoon`, `evening`, as the provider supports. */
    val bands: List<String> = VisitCapture.BANDS,
    /** "Have someone visit" or "Another way" is asked first. */
    val choice: Boolean = false,
    /** The agent needs a phone number the server does not hold. */
    val needsPhone: Boolean = false,
    val consentPurpose: String = VisitCapture.CONSENT_PURPOSE,
    val consentTextVersion: String = VisitCapture.CONSENT_TEXT_VERSION,
    val consentScreenId: String = VisitCapture.CONSENT_SCREEN,
    /** About how many working days until the agent comes. */
    val workingDays: Int = 2,
    /** The stored description the agent uses to find the place, when there is one. */
    val description: String? = null,
    /** AV-11: the first visit could not finish; new times are asked. */
    val rebooking: Boolean = false,
) {
    companion object {
        private val DATE = Regex("^\\d{4}-\\d{2}-\\d{2}$")

        /** Reads the action; anything absent or unknown takes the server's default. Never throws. */
        @JvmStatic
        fun decode(raw: JSONObject): VisitCaptureConfig {
            val cfg = raw.optJSONObject("visitConfig") ?: JSONObject()
            val consent = cfg.optJSONObject("consent")
            val expect = cfg.optJSONObject("expect")
            fun str(o: JSONObject?, k: String): String? = if (o == null || !o.has(k) || o.isNull(k)) null else o.optString(k, "").takeIf { it.isNotBlank() }
            return VisitCaptureConfig(
                toolId = raw.opt("toolId") as? String,
                days = cfg.optJSONArray("days").toStringList().map { it.trim() }.filter { DATE.matches(it) }.distinct(),
                bands = cfg.optJSONArray("bands").toStringList().filter { it in VisitCapture.BANDS }.distinct().ifEmpty { VisitCapture.BANDS },
                choice = cfg.optBoolean("choice", false),
                needsPhone = cfg.optBoolean("needs_phone", false),
                consentPurpose = str(consent, "purpose") ?: VisitCapture.CONSENT_PURPOSE,
                consentTextVersion = str(consent, "text_version") ?: VisitCapture.CONSENT_TEXT_VERSION,
                consentScreenId = str(consent, "screen_id") ?: VisitCapture.CONSENT_SCREEN,
                workingDays = expect?.optInt("working_days", 2)?.takeIf { it in 1..30 } ?: 2,
                description = str(expect, "description"),
                rebooking = cfg.optBoolean("rebooking", false),
            )
        }
    }
}

/** What the person has chosen on the visit screen. Plain snapshot state so the screen observes it and JVM tests drive it. */
internal class VisitScreenState(val config: VisitCaptureConfig) {
    /** `visit` or `other`; preset to `visit` when the step does not ask. */
    var choice by mutableStateOf<String?>(if (config.choice) null else VisitCapture.CHOICE_VISIT)
    val days = mutableStateListOf<String>()
    var band by mutableStateOf<String?>(null)
    var phone by mutableStateOf("")
    var directions by mutableStateOf("")
    var agreed by mutableStateOf(false)
    val errors = androidx.compose.runtime.mutableStateMapOf<String, String>()
    var notice by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
    /** Shown after the times were accepted: what happens next (12.2 "Booked"). */
    var booked by mutableStateOf(false)

    /** The booked visit's id (`signals.address.visit.id`), when the server gave it: "Change or cancel" needs it. */
    var visitId by mutableStateOf<String?>(null)
    /** "Change or cancel" is open on the booked screen. */
    var changing by mutableStateOf(false)
    /** The visit was cancelled by the person. */
    var cancelled by mutableStateOf(false)
    /** What the last change or cancel did, in words. */
    var changeMessage by mutableStateOf<String?>(null)
    /** The phone number field is shown and required: the step asks, or the server said none is held. */
    var phoneAsked by mutableStateOf(config.needsPhone)
    /** The times may still change (`can_change`); cancelling is always offered. */
    var canChange by mutableStateOf(true)
    /** "Cancel the visit" was tapped once: the inline confirmation is showing. */
    var confirmingCancel by mutableStateOf(false)
    /** The Idempotency-Key of the last booking answer sent, and that answer, so a retry of the same answer reuses it. */
    var idempotencyKey: String? = null
    var idempotencyFor: String? = null

    val wantsVisit: Boolean get() = choice == VisitCapture.CHOICE_VISIT

    fun toggleDay(day: String) {
        if (day in days) days.remove(day) else days.add(day)
        errors.remove(VisitCapture.DAYS)
    }
}

internal object VisitCapture {
    /**
     * The visit screens' capability (renamed from `visit_v1`, which keeps
     * only its Phase 2 observation meaning and is never announced for these
     * screens).
     */
    const val CAPABILITY = "agent_visit_v1"
    const val CONSENT_PURPOSE = "address.agent_visit"
    const val CONSENT_TEXT_VERSION = "visit_consent_v1"
    const val CONSENT_SCREEN = "visit.availability"

    val BANDS = listOf("morning", "afternoon", "evening")
    const val CHOICE_VISIT = "visit"
    const val CHOICE_OTHER = "other"

    /** The `/advance` input keys (contract). */
    const val DAYS = "visit_days"
    const val BAND = "visit_band"
    const val PHONE = "visit_phone"
    const val DIRECTIONS = "visit_directions"
    const val CHOICE = "visit_choice"
    const val CONSENT = "visit_consent"

    /** The server keeps at most 500 characters of directions. */
    const val DIRECTIONS_MAX = 500
    private val PHONE_SHAPE = Regex("^\\+?[0-9 ()-]{7,20}$")

    /** Client checks before anything is sent; the server stays the authority. Empty when the screen may submit. */
    @JvmStatic
    fun errors(s: VisitScreenState, copy: AddressCopy): Map<String, String> = buildMap {
        if (s.config.choice && s.choice == null) put(CHOICE, copy.t("address.visit.error.choice"))
        if (!s.wantsVisit) return@buildMap
        if (s.days.none { it in s.config.days }) put(DAYS, copy.t("address.visit.error.days"))
        if (s.band == null || s.band !in s.config.bands) put(BAND, copy.t("address.visit.error.band"))
        if (s.phoneAsked && !PHONE_SHAPE.matches(s.phone.trim())) put(PHONE, copy.t("address.visit.error.phone"))
        if (!s.agreed) put(CONSENT, copy.t("address.visit.error.consent"))
    }

    /**
     * The `/advance` inputs: `visit_days` (a list, in the server's day
     * order), `visit_band`, `visit_phone` only when the step asks for it,
     * `visit_directions` when given (at most [DIRECTIONS_MAX]), and
     * `visit_choice` only when the step asks. "Another way" sends only
     * `{visit_choice: "other"}`: no times, no phone, nothing shared.
     * `visit_consent` is never sent: a native client records the consent
     * through the consent route first.
     */
    @JvmStatic
    fun encodeInputs(s: VisitScreenState): JSONObject {
        val out = JSONObject()
        if (s.config.choice) out.put(CHOICE, s.choice ?: CHOICE_VISIT)
        if (!s.wantsVisit) return out
        out.put(DAYS, JSONArray(s.config.days.filter { it in s.days }))
        s.band?.let { out.put(BAND, it) }
        if (s.phoneAsked) out.put(PHONE, s.phone.trim())
        s.directions.trim().take(DIRECTIONS_MAX).takeIf { it.isNotEmpty() }?.let { out.put(DIRECTIONS, it) }
        return out
    }

    /** Checks for new times: a day and a band. Empty when they may be sent. */
    @JvmStatic
    fun changeErrors(s: VisitScreenState, copy: AddressCopy): Map<String, String> = buildMap {
        if (s.days.none { it in s.config.days }) put(DAYS, copy.t("address.visit.error.days"))
        if (s.band == null || s.band !in s.config.bands) put(BAND, copy.t("address.visit.error.band"))
    }

    /**
     * The next [count] working days (Monday to Friday) after [today], as the
     * server offers them (12.2: "next 4 working days"), for a booking from a
     * link, where no step sends the days.
     */
    @JvmStatic
    @JvmOverloads
    fun nextWorkingDays(today: java.time.LocalDate = java.time.LocalDate.now(), count: Int = 4): List<String> =
        generateSequence(today.plusDays(1)) { it.plusDays(1) }
            .filter { it.dayOfWeek != java.time.DayOfWeek.SATURDAY && it.dayOfWeek != java.time.DayOfWeek.SUNDAY }
            .take(count).map { it.toString() }.toList()

    /**
     * A booking from a link (`POST /v1/address/claims/{id}/visits`):
     * `{availability: {days, band}, contact_phone?, directions?, consent}`.
     * The consent is the screen's own (`address.agent_visit`).
     */
    @JvmStatic
    fun bookingBody(s: VisitScreenState, locale: String): JSONObject {
        val out = JSONObject()
        out.put("availability", JSONObject().put("days", JSONArray(s.config.days.filter { it in s.days })).put("band", s.band))
        if (s.phoneAsked && s.phone.isNotBlank()) out.put("contact_phone", s.phone.trim())
        s.directions.trim().take(DIRECTIONS_MAX).takeIf { it.isNotEmpty() }?.let { out.put("directions", it) }
        out.put(
            "consent",
            JSONObject().put("purpose", s.config.consentPurpose).put("text_version", s.config.consentTextVersion)
                .put("locale", ConsentLocale.normalize(locale)).put("screen_id", s.config.consentScreenId),
        )
        return out
    }

    /** One Idempotency-Key per answer: the same answer sent again reuses its key, a changed one gets a new key. */
    @JvmStatic
    fun idempotencyKey(s: VisitScreenState, body: JSONObject): String {
        val answer = body.toString()
        val held = s.idempotencyKey
        if (held != null && s.idempotencyFor == answer) return held
        return java.util.UUID.randomUUID().toString().also {
            s.idempotencyKey = it
            s.idempotencyFor = answer
        }
    }

    /** True when the consent must be on file before the advance: only a visit shares anything. */
    @JvmStatic
    fun needsConsent(s: VisitScreenState): Boolean = s.wantsVisit

    /** "Thu 4 Dec" for a `YYYY-MM-DD` day, in the phone's language; the date itself when it cannot be read. */
    @JvmStatic
    @JvmOverloads
    fun dayLabel(day: String, locale: java.util.Locale = java.util.Locale.getDefault()): String = runCatching {
        java.time.LocalDate.parse(day).format(java.time.format.DateTimeFormatter.ofPattern("EEE d MMM", locale))
    }.getOrDefault(day)
}
