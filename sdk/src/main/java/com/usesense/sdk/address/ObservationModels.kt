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
    fun toJson(): JSONObject = JSONObject()
        .put("centre", JSONObject().put("lat", lat).put("lng", lng))
        .put("radius_m", radiusM.toDouble()).put("outer_radius_m", outerRadiusM.toDouble())

    companion object {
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
 * engine's TimeRange; it may cross midnight). The setup answer carries no
 * zone in the contract, so [timeZone] is the one the server sent anywhere
 * (`daily_period.time_zone`, `timezone` or `time_zone` on the answer), else
 * the phone's.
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

/** `walkthrough` (contract section 8): the battery settings to change, from the server. */
internal data class Walkthrough(val id: String, val manufacturer: String?, val osFamily: String?, val steps: List<Step>) {
    data class Step(val textKey: String, val intent: StepIntent?)

    data class StepIntent(val action: String, val pkg: String?, val cls: String?, val data: String?)

    companion object {
        fun decode(o: JSONObject?): Walkthrough? {
            if (o == null) return null
            val arr = o.optJSONArray("steps") ?: return null
            val steps = (0 until arr.length()).mapNotNull { i ->
                val s = arr.optJSONObject(i) ?: return@mapNotNull null
                val key = s.optStringOrNull("text_key") ?: return@mapNotNull null
                val io = s.optJSONObject("intent")
                val intent = io?.optStringOrNull("action")?.let { StepIntent(it, io.optStringOrNull("package"), io.optStringOrNull("class"), io.optStringOrNull("data")) }
                Walkthrough.Step(key, intent)
            }
            if (steps.isEmpty()) return null
            return Walkthrough(o.optString("id", ""), o.optStringOrNull("manufacturer"), o.optStringOrNull("os_family"), steps)
        }
    }
}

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
) {
    val isPassive: Boolean get() = route == ROUTE_PASSIVE

    fun toJson(): JSONObject = JSONObject()
        .put("window_id", windowId).put("api", apiBaseUrl).put("route", route).put("state", state ?: JSONObject.NULL)
        .put("collect_from_ms", collectFromMs).put("collect_until_ms", collectUntilMs).put("ends_at_ms", endsAtMs)
        .put("daily_period", dailyPeriod?.toJson() ?: JSONObject.NULL)
        .put("geofence", geofence?.toJson() ?: JSONObject.NULL)
        .put("cadence", cadence.toJson())
        .put("pepper", pepper ?: JSONObject.NULL).put("pepper_version", pepperVersion)
        .put("radio_wifi", radioWifi).put("radio_cell", radioCell).put("activity_consent", activityConsent)
        .put("upload", upload.toJson())
        .put("walkthrough", walkthrough?.let { raw -> walkthroughJson(raw) } ?: JSONObject.NULL)
        .put("collecting", collecting).put("health", health ?: JSONObject.NULL).put("stop_reason", stopReason ?: JSONObject.NULL)
        .put("integrity_nonce", integrityNonce ?: JSONObject.NULL).put("integrity_nonce_expires_at_ms", integrityNonceExpiresAtMs)
        .put("profile", profile ?: JSONObject.NULL)

    companion object {
        const val ROUTE_PASSIVE = "passive"
        const val ROUTE_CHECK_IN = "check_in"

        private fun walkthroughJson(w: Walkthrough): JSONObject = JSONObject()
            .put("id", w.id).put("manufacturer", w.manufacturer ?: JSONObject.NULL).put("os_family", w.osFamily ?: JSONObject.NULL)
            .put("steps", JSONArray(w.steps.map { s ->
                JSONObject().put("text_key", s.textKey).put("intent", s.intent?.let { i ->
                    JSONObject().put("action", i.action).put("package", i.pkg ?: JSONObject.NULL).put("class", i.cls ?: JSONObject.NULL).put("data", i.data ?: JSONObject.NULL)
                } ?: JSONObject.NULL)
            }))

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
            )
        }

        /**
         * The setup answer (contract section 3). [activityConsent] is whether
         * the person granted `address.physical_activity` during setup. Null
         * when the answer has no window or no token.
         */
        fun fromSetup(body: JSONObject, apiBaseUrl: String, activityConsent: Boolean, profile: String?): ObservationWindow? {
            val id = body.optStringOrNull("window_id") ?: return null
            val zone = body.optStringOrNull("timezone") ?: body.optStringOrNull("time_zone")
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

    /** Inside `[collect_from, collect_until)`. A window without a known end is not collected. */
    fun inCollection(w: ObservationWindow, nowMs: Long): Boolean =
        w.collecting && w.isPassive && w.collectUntilMs > 0L && nowMs >= w.collectFromMs - CLOCK_SKEW_MS && nowMs < w.collectUntilMs

    /**
     * The setup test burst (RE-32) is taken right after setup, whatever
     * `collect_from` says: the server waits for it to start the window.
     */
    fun setupTestAllowed(w: ObservationWindow, nowMs: Long): Boolean =
        w.collecting && w.isPassive && w.collectUntilMs > nowMs

    /** Past `collect_until`: collection stops (SDK-30). */
    fun pastCollection(w: ObservationWindow, nowMs: Long): Boolean = w.collectUntilMs in 1..nowMs

    /**
     * Inside the daily period widened by the margin on both sides. No period
     * (a shop, whose period is its opening hours, or an answer without one)
     * reads as always inside: an honest person is never missed for a gap in
     * the config, at some cost in battery.
     */
    fun inPeriod(w: ObservationWindow, nowMs: Long, phoneZone: ZoneId = ZoneId.systemDefault()): Boolean {
        val p = w.dailyPeriod ?: return true
        val zone = p.timeZone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: phoneZone
        val local = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone)
        val minute = local.hour * 60 + local.minute
        val margin = w.cadence.periodMarginMinutes.coerceIn(0, 12 * 60)
        val start = p.startMin - margin
        val length = ((p.endMin - p.startMin + 1440) % 1440).let { if (it == 0) 1440 else it } + 2 * margin
        if (length >= 1440) return true
        val offset = ((minute - start) % 1440 + 1440) % 1440
        return offset < length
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
