package com.usesense.sdk.address

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Background observation, Phase 2 (haa-phase2-contract.md): the shapes the
 * server sends and the window this phone observes. Everything here is plain
 * data; the work is in [AddressObservation].
 */

/** `cadence` (contract section 3): how often to wake, and the heartbeat floor. */
internal data class Cadence(
    val movingSeconds: Int = 300,
    val stillSeconds: Int = 900,
    val heartbeatSeconds: Int = 21_600,
    val wifiScanMinSeconds: Int = 1_800,
    val periodMarginMinutes: Int = 60,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("moving_seconds", movingSeconds).put("still_seconds", stillSeconds)
        .put("heartbeat_seconds", heartbeatSeconds).put("wifi_scan_min_seconds", wifiScanMinSeconds)
        .put("period_margin_minutes", periodMarginMinutes)

    companion object {
        /**
         * The fields present in [o] over [base] (a `retune` carries only what
         * changes). Values below a floor are raised to it, so a bad config can
         * never make the phone wake more often than once a minute (SDK-20).
         */
        fun decode(o: JSONObject?, base: Cadence = Cadence()): Cadence {
            if (o == null) return base
            fun int(name: String, floor: Int, cur: Int) = if (o.has(name) && !o.isNull(name)) o.optInt(name, cur).coerceAtLeast(floor) else cur
            return Cadence(
                movingSeconds = int("moving_seconds", 60, base.movingSeconds),
                stillSeconds = int("still_seconds", 60, base.stillSeconds),
                heartbeatSeconds = int("heartbeat_seconds", 900, base.heartbeatSeconds),
                wifiScanMinSeconds = int("wifi_scan_min_seconds", 60, base.wifiScanMinSeconds),
                periodMarginMinutes = int("period_margin_minutes", 0, base.periodMarginMinutes),
            )
        }
    }
}

/** `geofence`: the pin or anchor, 150 m, with a 500 m outer ring (8.5). */
internal data class ObservationGeofence(val lat: Double, val lng: Double, val radiusM: Float, val outerRadiusM: Float) {
    /** Bug 10: the two centres are one place, so a newer check here replaces an older one, another person's included. */
    fun isSamePlace(other: ObservationGeofence): Boolean {
        val toRad = Math.PI / 180
        val dLat = (other.lat - lat) * toRad
        val dLng = (other.lng - lng) * toRad
        val a = Math.sin(dLat / 2) * Math.sin(dLat / 2) + Math.cos(lat * toRad) * Math.cos(other.lat * toRad) * Math.sin(dLng / 2) * Math.sin(dLng / 2)
        return 2 * 6_371_000.0 * Math.asin(Math.min(1.0, Math.sqrt(a))) <= SAME_PLACE_M
    }

    fun toJson(): JSONObject = JSONObject()
        .put("centre", JSONObject().put("lat", lat).put("lng", lng))
        .put("radius_m", radiusM.toDouble()).put("outer_radius_m", outerRadiusM.toDouble())

    companion object {
        /** Within this, two checks' centres are one place (the server's `SAME_PLACE_M`). */
        const val SAME_PLACE_M = 200.0

        fun decode(o: JSONObject?): ObservationGeofence? {
            val c = o?.optJSONObject("centre") ?: return null
            val lat = c.optDouble("lat", Double.NaN)
            val lng = c.optDouble("lng", Double.NaN)
            if (lat.isNaN() || lng.isNaN() || lat !in -90.0..90.0 || lng !in -180.0..180.0) return null
            val r = o.optDouble("radius_m", 150.0).toFloat().takeIf { it > 0f } ?: 150f
            val outer = o.optDouble("outer_radius_m", 500.0).toFloat().takeIf { it > r } ?: 0f
            return ObservationGeofence(lat, lng, r, outer)
        }
    }
}

/**
 * `daily_period` `{start: "HH:MM", end: "HH:MM"}` in the Place's time (the
 * engine's TimeRange; it may cross midnight). The zone it is read in is the
 * window's `time_zone` (contract section 3, [ObservationWindow.timeZone]);
 * [timeZone] is kept only for a window stored before that field existed.
 */
internal data class DailyPeriod(val startMin: Int, val endMin: Int, val timeZone: String?) {
    fun toJson(): JSONObject = JSONObject()
        .put("start", hhmm(startMin)).put("end", hhmm(endMin)).put("time_zone", timeZone ?: JSONObject.NULL)

    companion object {
        private val HHMM = Regex("^([01]\\d|2[0-3]):([0-5]\\d)$")

        fun minutes(v: String?): Int? = v?.let { HHMM.matchEntire(it) }?.let { it.groupValues[1].toInt() * 60 + it.groupValues[2].toInt() }

        fun hhmm(m: Int): String = "%02d:%02d".format(m / 60, m % 60)

        fun decode(o: JSONObject?, zone: String?): DailyPeriod? {
            if (o == null) return null
            val s = minutes(o.optStringOrNull("start")) ?: return null
            val e = minutes(o.optStringOrNull("end")) ?: return null
            return DailyPeriod(s, e, o.optStringOrNull("time_zone") ?: o.optStringOrNull("timezone") ?: zone)
        }
    }
}

/**
 * `walkthrough` (contract section 8): the battery settings to change, from
 * the server. Each step's [Step.text] is the server's wording in [locale],
 * shown as is; [Step.textKey] is for analytics and never shown.
 */
internal data class Walkthrough(val id: String, val manufacturer: String?, val osFamily: String?, val steps: List<Step>, val locale: String? = null) {
    data class Step(val textKey: String, val intent: StepIntent?, val text: String? = null)

    data class StepIntent(val action: String, val pkg: String?, val cls: String?, val data: String?)

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("manufacturer", manufacturer ?: JSONObject.NULL).put("os_family", osFamily ?: JSONObject.NULL)
        .put("locale", locale ?: JSONObject.NULL)
        .put("steps", JSONArray(steps.map { s ->
            JSONObject().put("text_key", s.textKey).put("text", s.text ?: JSONObject.NULL).put("intent", s.intent?.let { i ->
                JSONObject().put("action", i.action).put("package", i.pkg ?: JSONObject.NULL).put("class", i.cls ?: JSONObject.NULL).put("data", i.data ?: JSONObject.NULL)
            } ?: JSONObject.NULL)
        }))

    companion object {
        /** A step needs words: the server's `text`, or a `text_key` the local generic line covers. */
        fun decode(o: JSONObject?): Walkthrough? {
            if (o == null) return null
            val arr = o.optJSONArray("steps") ?: return null
            val steps = (0 until arr.length()).mapNotNull { i ->
                val s = arr.optJSONObject(i) ?: return@mapNotNull null
                val key = s.optStringOrNull("text_key")
                val text = s.optStringOrNull("text")?.takeIf { it.isNotBlank() }
                if (key == null && text == null) return@mapNotNull null
                val io = s.optJSONObject("intent")
                val intent = io?.optStringOrNull("action")?.let { StepIntent(it, io.optStringOrNull("package"), io.optStringOrNull("class"), io.optStringOrNull("data")) }
                Walkthrough.Step(key ?: "", intent, text)
            }
            if (steps.isEmpty()) return null
            return Walkthrough(o.optString("id", ""), o.optStringOrNull("manufacturer"), o.optStringOrNull("os_family"), steps, o.optStringOrNull("locale"))
        }
    }
}

/**
 * `check_in_slots` (contract section 3): the check-in slots in Place time,
 * `[{start: "HH:MM", end: "HH:MM"}]`; a slot may cross midnight.
 */
internal data class TimeRange(val startMin: Int, val endMin: Int) {
    /** Minutes from start to end, across midnight; a range whose ends meet is a whole day. */
    val lengthMin: Int get() = ((endMin - startMin + 1440) % 1440).let { if (it == 0) 1440 else it }

    fun toJson(): JSONObject = JSONObject().put("start", DailyPeriod.hhmm(startMin)).put("end", DailyPeriod.hhmm(endMin))

    companion object {
        fun decode(o: JSONObject?): TimeRange? {
            val s = DailyPeriod.minutes(o?.optStringOrNull("start")) ?: return null
            val e = DailyPeriod.minutes(o?.optStringOrNull("end")) ?: return null
            return TimeRange(s, e)
        }

        fun decodeList(arr: JSONArray?): List<TimeRange> =
            (0 until (arr?.length() ?: 0)).mapNotNull { decode(arr!!.optJSONObject(it)) }

        fun toJsonArray(list: List<TimeRange>): JSONArray = JSONArray(list.map { it.toJson() })
    }
}

/**
 * `daily_periods` (contract section 3, shop only): per weekday `mon` to
 * `sun`, a list of `{start, end}` in Place time; an empty list is a closed
 * day, and an end at or before its start runs past midnight. A weekday the
 * server left out is absent from [days], and that day falls back to
 * `daily_period` (never "closed" by omission).
 */
internal data class DailyPeriods(val days: Map<java.time.DayOfWeek, List<TimeRange>>) {
    fun toJson(): JSONObject = JSONObject().apply {
        for ((d, ranges) in days) put(KEYS[d.value - 1], TimeRange.toJsonArray(ranges))
    }

    companion object {
        val KEYS = listOf("mon", "tue", "wed", "thu", "fri", "sat", "sun")

        /** Null for null or for an object with no weekday key in it. */
        fun decode(o: JSONObject?): DailyPeriods? {
            if (o == null) return null
            val days = LinkedHashMap<java.time.DayOfWeek, List<TimeRange>>()
            KEYS.forEachIndexed { i, k ->
                val arr = o.optJSONArray(k) ?: return@forEachIndexed
                days[java.time.DayOfWeek.of(i + 1)] = TimeRange.decodeList(arr)
            }
            return if (days.isEmpty()) null else DailyPeriods(days)
        }
    }
}

/** An IANA zone name the phone knows, else null (an unknown name is treated as absent). */
internal fun zoneOrNull(name: String?): ZoneId? = name?.let { runCatching { ZoneId.of(it) }.getOrNull() }

/** `upload` limits (contract sections 3 and 4). */
internal data class UploadLimits(val maxReadings: Int = 200, val maxCompressedBytes: Int = 65_536, val minIntervalSeconds: Int = 10) {
    fun toJson(): JSONObject = JSONObject().put("max_readings", maxReadings).put("max_compressed_bytes", maxCompressedBytes).put("min_interval_seconds", minIntervalSeconds)

    companion object {
        /** The contract's own limits are the ceiling: a server value can only make batches smaller. */
        fun decode(o: JSONObject?): UploadLimits {
            if (o == null) return UploadLimits()
            return UploadLimits(
                maxReadings = o.optInt("max_readings", 200).coerceIn(1, 200),
                maxCompressedBytes = o.optInt("max_compressed_bytes", 65_536).coerceIn(4_096, 65_536),
                minIntervalSeconds = o.optInt("min_interval_seconds", 10).coerceAtLeast(10),
            )
        }
    }
}

/**
 * One window this phone observes: the setup answer, what a `retune` changed,
 * and the little state the module keeps between wake-ups. Kept sealed by
 * [ObservationStore] (the geofence centre is the person's address).
 */
internal data class ObservationWindow(
    val windowId: String,
    val apiBaseUrl: String,
    val route: String,
    val state: String?,
    val collectFromMs: Long,
    val collectUntilMs: Long,
    val endsAtMs: Long,
    val dailyPeriod: DailyPeriod?,
    val geofence: ObservationGeofence?,
    val cadence: Cadence,
    val pepper: String?,
    val pepperVersion: Int,
    val radioWifi: Boolean,
    val radioCell: Boolean,
    /** `address.physical_activity` granted at setup and not withdrawn since. */
    val activityConsent: Boolean,
    val upload: UploadLimits,
    val walkthrough: Walkthrough?,
    /** Background collection runs for this window (false after a stop, SDK-30). */
    val collecting: Boolean,
    val health: String? = null,
    val stopReason: String? = null,
    /** `integrity_nonce` from the last envelope, waiting for the next heartbeat (section 6). */
    val integrityNonce: String? = null,
    val integrityNonceExpiresAtMs: Long = 0L,
    val profile: String? = null,
    /**
     * The Place's IANA zone (contract section 3 `time_zone`, or a retune's):
     * the daily period and the check-in slots are read in it. Null only for
     * an answer without one, when the phone's zone is the fallback.
     */
    val timeZone: String? = null,
    /** `check_in_slots` in Place time; empty when the server sent none (a shop). */
    val checkInSlots: List<TimeRange> = emptyList(),
    /** The 3-hour unannounced slot the person picked at setup (RE-24), "HH:MM" Place time. */
    val unannouncedSlotStart: String? = null,
    /** `unannounced_check_in.slot_hours` (3). */
    val unannouncedSlotHours: Int = UnannouncedCheckIn.DEFAULT_SLOT_HOURS,
    /** `daily_periods`: a shop's opening hours per weekday; null for a home (contract section 3). */
    val dailyPeriods: DailyPeriods? = null,
    /**
     * Bug 10 (Dec 2026 field test): a newer check of the same kind was set up
     * on this phone. This one is told so (a heartbeat with `replaced_by`,
     * under its own token) until the server has heard, and the server ends it.
     */
    val replacedBy: String? = null,
) {
    val isPassive: Boolean get() = route == ROUTE_PASSIVE

    /**
     * The zone the window's local times are in: [timeZone], else the zone a
     * window stored before that field kept on its period, else the phone's.
     */
    fun placeZone(phoneZone: ZoneId = ZoneId.systemDefault()): ZoneId =
        zoneOrNull(timeZone) ?: zoneOrNull(dailyPeriod?.timeZone) ?: phoneZone

    fun toJson(): JSONObject = JSONObject()
        .put("window_id", windowId).put("api", apiBaseUrl).put("route", route).put("state", state ?: JSONObject.NULL)
        .put("collect_from_ms", collectFromMs).put("collect_until_ms", collectUntilMs).put("ends_at_ms", endsAtMs)
        .put("daily_period", dailyPeriod?.toJson() ?: JSONObject.NULL)
        .put("geofence", geofence?.toJson() ?: JSONObject.NULL)
        .put("cadence", cadence.toJson())
        .put("pepper", pepper ?: JSONObject.NULL).put("pepper_version", pepperVersion)
        .put("radio_wifi", radioWifi).put("radio_cell", radioCell).put("activity_consent", activityConsent)
        .put("upload", upload.toJson())
        .put("walkthrough", walkthrough?.toJson() ?: JSONObject.NULL)
        .put("collecting", collecting).put("health", health ?: JSONObject.NULL).put("stop_reason", stopReason ?: JSONObject.NULL)
        .put("integrity_nonce", integrityNonce ?: JSONObject.NULL).put("integrity_nonce_expires_at_ms", integrityNonceExpiresAtMs)
        .put("profile", profile ?: JSONObject.NULL)
        .put("time_zone", timeZone ?: JSONObject.NULL)
        .put("check_in_slots", TimeRange.toJsonArray(checkInSlots))
        .put("unannounced_slot_start", unannouncedSlotStart ?: JSONObject.NULL)
        .put("unannounced_slot_hours", unannouncedSlotHours)
        .put("daily_periods", dailyPeriods?.toJson() ?: JSONObject.NULL)
        .put("replaced_by", replacedBy ?: JSONObject.NULL)

    companion object {
        const val ROUTE_PASSIVE = "passive"
        const val ROUTE_CHECK_IN = "check_in"

        fun fromJson(o: JSONObject): ObservationWindow? {
            val id = o.optStringOrNull("window_id") ?: return null
            return ObservationWindow(
                windowId = id,
                apiBaseUrl = o.optString("api", AddressDefaults.API_BASE_URL),
                route = o.optString("route", ROUTE_CHECK_IN),
                state = o.optStringOrNull("state"),
                collectFromMs = o.optLong("collect_from_ms", 0L),
                collectUntilMs = o.optLong("collect_until_ms", 0L),
                endsAtMs = o.optLong("ends_at_ms", 0L),
                dailyPeriod = DailyPeriod.decode(o.optJSONObject("daily_period"), null),
                geofence = ObservationGeofence.decode(o.optJSONObject("geofence")),
                cadence = Cadence.decode(o.optJSONObject("cadence")),
                pepper = o.optStringOrNull("pepper"),
                pepperVersion = o.optInt("pepper_version", 1),
                radioWifi = o.optBoolean("radio_wifi", false),
                radioCell = o.optBoolean("radio_cell", false),
                activityConsent = o.optBoolean("activity_consent", false),
                upload = UploadLimits.decode(o.optJSONObject("upload")),
                walkthrough = Walkthrough.decode(o.optJSONObject("walkthrough")),
                collecting = o.optBoolean("collecting", false),
                health = o.optStringOrNull("health"),
                stopReason = o.optStringOrNull("stop_reason"),
                integrityNonce = o.optStringOrNull("integrity_nonce"),
                integrityNonceExpiresAtMs = o.optLong("integrity_nonce_expires_at_ms", 0L),
                profile = o.optStringOrNull("profile"),
                timeZone = o.optStringOrNull("time_zone"),
                checkInSlots = TimeRange.decodeList(o.optJSONArray("check_in_slots")),
                unannouncedSlotStart = o.optStringOrNull("unannounced_slot_start"),
                unannouncedSlotHours = o.optInt("unannounced_slot_hours", UnannouncedCheckIn.DEFAULT_SLOT_HOURS),
                dailyPeriods = DailyPeriods.decode(o.optJSONObject("daily_periods")),
                replacedBy = o.optStringOrNull("replaced_by"),
            )
        }

        /**
         * The setup answer (contract section 3). [activityConsent] is whether
         * the person granted `address.physical_activity` during setup. Null
         * when the answer has no window or no token.
         */
        fun fromSetup(
            body: JSONObject,
            apiBaseUrl: String,
            activityConsent: Boolean,
            profile: String?,
            unannouncedSlotStart: String? = null,
            unannouncedSlotHours: Int = UnannouncedCheckIn.DEFAULT_SLOT_HOURS,
        ): ObservationWindow? {
            val id = body.optStringOrNull("window_id") ?: return null
            // Contract section 3: `time_zone`, the Place's IANA zone. `timezone` is an older spelling.
            val zone = body.optStringOrNull("time_zone") ?: body.optStringOrNull("timezone")
            val radio = body.optJSONObject("radio")
            return ObservationWindow(
                windowId = id,
                apiBaseUrl = apiBaseUrl,
                route = if (body.optString("route") == ROUTE_PASSIVE) ROUTE_PASSIVE else ROUTE_CHECK_IN,
                state = body.optStringOrNull("state"),
                collectFromMs = body.optStringOrNull("collect_from")?.let(::parseIso) ?: 0L,
                collectUntilMs = body.optStringOrNull("collect_until")?.let(::parseIso) ?: 0L,
                endsAtMs = body.optStringOrNull("ends_at")?.let(::parseIso) ?: 0L,
                dailyPeriod = DailyPeriod.decode(body.optJSONObject("daily_period"), zone),
                geofence = ObservationGeofence.decode(body.optJSONObject("geofence")),
                cadence = Cadence.decode(body.optJSONObject("cadence")),
                pepper = body.optStringOrNull("pepper"),
                pepperVersion = body.optInt("pepper_version", 1),
                radioWifi = radio?.optBoolean("wifi", false) ?: false,
                radioCell = radio?.optBoolean("cell", false) ?: false,
                activityConsent = activityConsent,
                upload = UploadLimits.decode(body.optJSONObject("upload")),
                walkthrough = Walkthrough.decode(body.optJSONObject("walkthrough")),
                collecting = body.optString("route") == ROUTE_PASSIVE,
                profile = profile,
                timeZone = zone,
                checkInSlots = TimeRange.decodeList(body.optJSONArray("check_in_slots")),
                unannouncedSlotStart = unannouncedSlotStart,
                unannouncedSlotHours = unannouncedSlotHours,
                dailyPeriods = DailyPeriods.decode(body.optJSONObject("daily_periods")),
            )
        }
    }
}

/**
 * When collection may run (SDK-19): only between `collect_from` and
 * `collect_until`, and periodic bursts only inside the daily period plus
 * `period_margin_minutes` either side. Pure, so it is tested on the JVM.
 */
internal object ObservationGate {
    /**
     * The phone's clock may run a little behind the server's, which set
     * `collect_from` to the moment of setup: collection starts up to this
     * much before it, so the first minutes are never lost to the skew.
     */
    const val CLOCK_SKEW_MS = 15 * 60_000L

    /**
     * RE-29 (Dec 2026 field test, bug 6): the phone keeps collecting this long
     * past `collect_until`, so an extension the server decided while the
     * phone was out of reach still finds it collecting. What it reads then
     * stays on the phone until the server moves `collect_until` past it, and
     * is deleted unsent if it never does (and at once on any server answer
     * that does not extend): nothing read after the end the person agreed to
     * leaves the phone.
     */
    const val GRACE_MS = 24 * 3600_000L

    /** Inside `[collect_from, collect_until + grace)`. A window without a known end is not collected. */
    fun inCollection(w: ObservationWindow, nowMs: Long): Boolean =
        w.collecting && w.isPassive && w.collectUntilMs > 0L && nowMs >= w.collectFromMs - CLOCK_SKEW_MS && nowMs < w.collectUntilMs + GRACE_MS

    /** Past `collect_until`, inside the grace. */
    fun inGrace(w: ObservationWindow, nowMs: Long): Boolean =
        w.collectUntilMs > 0L && nowMs >= w.collectUntilMs && nowMs < w.collectUntilMs + GRACE_MS

    /**
     * The setup test burst (RE-32) is taken right after setup, whatever
     * `collect_from` says: the server waits for it to start the window.
     */
    fun setupTestAllowed(w: ObservationWindow, nowMs: Long): Boolean =
        w.collecting && w.isPassive && w.collectUntilMs > nowMs

    /** Past `collect_until` and the grace: collection stops (SDK-30). */
    fun pastCollection(w: ObservationWindow, nowMs: Long): Boolean = w.collectUntilMs > 0L && nowMs >= w.collectUntilMs + GRACE_MS

    /**
     * Inside the daily period widened by the margin on both sides. No period
     * (a shop, whose period is its opening hours, or an answer without one)
     * reads as always inside: an honest person is never missed for a gap in
     * the config, at some cost in battery.
     */
    fun inPeriod(w: ObservationWindow, nowMs: Long, phoneZone: ZoneId = ZoneId.systemDefault()): Boolean {
        w.dailyPeriods?.let { return inDailyPeriods(w, it, nowMs, w.placeZone(phoneZone)) }
        val p = w.dailyPeriod ?: return true
        // The Place's zone (contract section 3), never the phone's while the server sent one.
        val zone = w.placeZone(phoneZone)
        val local = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone)
        val minute = local.hour * 60 + local.minute
        val margin = w.cadence.periodMarginMinutes.coerceIn(0, 12 * 60)
        val start = p.startMin - margin
        val length = ((p.endMin - p.startMin + 1440) % 1440).let { if (it == 0) 1440 else it } + 2 * margin
        if (length >= 1440) return true
        val offset = ((minute - start) % 1440 + 1440) % 1440
        return offset < length
    }

    /**
     * A shop's opening hours by weekday (contract section 3, `daily_periods`):
     * inside when [nowMs] falls in any day's period widened by the margin,
     * counting yesterday's period that runs past midnight and tomorrow's
     * whose margin starts before midnight. A closed day has no period. A
     * weekday the server left out uses `daily_period` (or always inside
     * without one), so an omission never stops collection.
     */
    private fun inDailyPeriods(w: ObservationWindow, periods: DailyPeriods, nowMs: Long, zone: ZoneId): Boolean {
        val margin = w.cadence.periodMarginMinutes.coerceIn(0, 12 * 60) * 60_000L
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        for (offset in -1L..1L) {
            val date = today.plusDays(offset)
            val ranges = periods.days[date.dayOfWeek]
                ?: (w.dailyPeriod?.let { listOf(TimeRange(it.startMin, it.endMin)) } ?: return true)
            for (r in ranges) {
                val start = ZonedDateTime.of(date, java.time.LocalTime.of(r.startMin / 60, r.startMin % 60), zone).toInstant().toEpochMilli()
                val end = start + r.lengthMin * 60_000L
                if (nowMs >= start - margin && nowMs < end + margin) return true
            }
        }
        return false
    }

    /** Periodic bursts: collection on and inside the period. */
    fun periodicAllowed(w: ObservationWindow, nowMs: Long, phoneZone: ZoneId = ZoneId.systemDefault()): Boolean =
        inCollection(w, nowMs) && inPeriod(w, nowMs, phoneZone)
}

/**
 * The command envelope of every 200 from the batch and heartbeat routes
 * (contract section 7). The client applies every field present, whatever
 * `command` names.
 */
internal data class ObservationEnvelope(
    val ack: String?,
    val command: String,
    val stopReason: String?,
    val retune: JSONObject?,
    val prompts: JSONObject?,
    val integrityNonce: String?,
    val integrityNonceExpiresAtMs: Long,
    val health: String?,
    val route: String?,
) {
    companion object {
        fun decode(o: JSONObject?): ObservationEnvelope {
            val nonce = o?.optJSONObject("integrity_nonce")
            return ObservationEnvelope(
                ack = o?.optStringOrNull("ack"),
                command = o?.optStringOrNull("command") ?: "continue",
                stopReason = o?.optStringOrNull("stop_reason"),
                retune = o?.optJSONObject("retune"),
                // LocalPrompt.decodeList reads a `prompts` array.
                prompts = o?.optJSONArray("prompts")?.let { JSONObject().put("prompts", it) },
                integrityNonce = nonce?.optStringOrNull("nonce"),
                integrityNonceExpiresAtMs = nonce?.optStringOrNull("expires_at")?.let(::parseIso) ?: 0L,
                health = o?.optStringOrNull("health"),
                route = o?.optStringOrNull("route"),
            )
        }
    }
}
