package com.usesense.sdk.address

import com.usesense.sdk.flows.HaaBurst
import org.json.JSONArray
import org.json.JSONObject
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Wi-Fi and cell hashes (contract section 4, SDK-14): `h` = lowercase hex of
 * the first 16 bytes of HMAC-SHA256 keyed with the UTF-8 pepper. The pepper
 * is a public domain separator, not a secret. SSIDs, ICCID, IMSI and phone
 * numbers are never read anywhere in this module.
 */
internal object RadioHash {
    private val BSSID = Regex("^[0-9a-f]{2}(:[0-9a-f]{2}){5}$")

    @JvmStatic
    fun h(pepper: String, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(pepper.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(message.toByteArray(Charsets.UTF_8)).copyOfRange(0, 16).joinToString("") { "%02x".format(it) }
    }

    /**
     * `"wifi|" + bssid`, the BSSID lowercase and colon separated; null for a
     * value that is not a BSSID, the all-zero or broadcast address, or a
     * randomised or locally administered one (the second-least-significant
     * bit of the first octet set), which is skipped.
     */
    @JvmStatic
    fun wifiMessage(bssid: String?): String? {
        val b = bssid?.trim()?.lowercase(java.util.Locale.ROOT)?.replace('-', ':') ?: return null
        if (!BSSID.matches(b)) return null
        if (b == "00:00:00:00:00:00" || b == "ff:ff:ff:ff:ff:ff") return null
        val first = b.substring(0, 2).toInt(16)
        if (first and 0x02 != 0) return null
        return "wifi|$b"
    }

    /** The `rat` values the contract allows (section 4). */
    val RATS = setOf("gsm", "wcdma", "lte", "nr")

    /**
     * `"cell|" + rat + "|" + mcc + "|" + mnc + "|" + area + "|" + cid`,
     * decimal numbers; `area` is the LAC or TAC, empty when unknown (an NR
     * cell's TAC may be). Null for a cell without a known cid, or without a
     * known MCC and MNC, which is skipped, and for any technology other
     * than gsm, wcdma, lte and nr: CDMA cells are never sent.
     */
    @JvmStatic
    fun cellMessage(rat: String, mcc: String?, mnc: String?, area: Long?, cid: Long?): String? {
        // Only the contract's four technologies: CDMA (and anything else) is never sent.
        if (rat !in RATS) return null
        if (cid == null || cid < 0) return null
        val m = mcc?.trim()?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) } ?: return null
        val n = mnc?.trim()?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) } ?: return null
        // Decimal numbers: "030" and "30" are one network.
        return "cell|$rat|${m.toInt()}|${n.toInt()}|${area?.takeIf { it >= 0 }?.toString().orEmpty()}|$cid"
    }
}

/** One location fix as the platform gave it. */
internal data class ObsFix(
    val lat: Double,
    val lng: Double,
    val accuracyM: Float?,
    /** Location.time, UTC ms. */
    val timeMs: Long,
    /** Location.elapsedRealtimeNanos, 0 when unknown. */
    val elapsedRealtimeNanos: Long,
    val mock: Boolean,
    val provider: String?,
    val altM: Double? = null,
    val speedMps: Float? = null,
)

/**
 * One Wi-Fi access point seen in a scan: the BSSID and signal only, never
 * the SSID. [seenAtElapsedMicros] is ScanResult.timestamp (elapsedRealtime
 * in microseconds); 0 when unknown.
 */
internal data class ObsWifi(val bssid: String, val rssi: Int, val seenAtElapsedMicros: Long = 0L)

/** One cell from getAllCellInfo. [area] is the LAC or TAC; [cid] the cell id (NCI for nr). */
internal data class ObsCell(val rat: String, val mcc: String?, val mnc: String?, val area: Long?, val cid: Long?, val dbm: Int?, val serving: Boolean)

/** The person's activity from Activity Recognition transitions. */
internal data class ObsActivity(val type: String, val confidence: Int)

/**
 * Builds one burst (contract section 4, spec 8.4): up to 5 readings over at
 * most 20 seconds, plus one snapshot of the surroundings. Pure, so the rules
 * are tested on the JVM.
 */
internal object BurstAssembler {
    const val MAX_READINGS = 5
    const val MAX_WIFI = 20
    const val MAX_CELLS = 6
    const val MAX_AGE_MS = 60_000L
    const val MAX_BURST_MS = 20_000L

    val TRIGGERS = setOf("periodic", "geofence_enter", "geofence_exit", "significant_change", "visit", "activity_change", "setup_test", "foreground")
    val ACTIVITIES = setOf("still", "walking", "running", "on_bicycle", "in_vehicle", "unknown")

    /**
     * SDK-13: a reading older than 60 seconds at capture is discarded. The
     * age is read on the monotonic clock when the fix has one (a fix's wall
     * time is the provider's), else on the wall clock.
     */
    fun fresh(f: ObsFix, nowMs: Long, nowElapsedNanos: Long): Boolean {
        if (f.elapsedRealtimeNanos > 0L && nowElapsedNanos > 0L) return (nowElapsedNanos - f.elapsedRealtimeNanos) / 1_000_000L <= MAX_AGE_MS
        return f.timeMs > 0L && nowMs - f.timeMs <= MAX_AGE_MS
    }

    private fun validPosition(f: ObsFix): Boolean {
        if (f.lat.isNaN() || f.lng.isNaN() || f.lat.isInfinite() || f.lng.isInfinite()) return false
        if (f.lat < -90.0 || f.lat > 90.0 || f.lng < -180.0 || f.lng > 180.0) return false
        return !(Math.abs(f.lat) < HaaBurst.NULL_ISLAND_DEGREES && Math.abs(f.lng) < HaaBurst.NULL_ISLAND_DEGREES)
    }

    /**
     * The readings: fresh fixes only, oldest first, at most 5 (the newest).
     * A mocked reading carries no position at all: `{captured_at,
     * accuracy_m: null, mock: true}`.
     */
    fun readings(fixes: List<ObsFix>, nowMs: Long, nowElapsedNanos: Long): JSONArray {
        val kept = fixes.filter { fresh(it, nowMs, nowElapsedNanos) && it.timeMs > 0L && (it.mock || validPosition(it)) }
            .sortedBy { it.timeMs }.takeLast(MAX_READINGS)
        val arr = JSONArray()
        for (f in kept) {
            if (f.mock) {
                arr.put(JSONObject().put("captured_at", HaaBurst.isoTime(f.timeMs)).put("accuracy_m", JSONObject.NULL).put("mock", true))
                continue
            }
            val o = JSONObject().put("lat", HaaBurst.round6(f.lat)).put("lng", HaaBurst.round6(f.lng))
            val acc = f.accuracyM
            o.put("accuracy_m", if (acc != null && !acc.isNaN() && !acc.isInfinite() && acc >= 0f) HaaBurst.round1(acc) else JSONObject.NULL)
            o.put("captured_at", HaaBurst.isoTime(f.timeMs)).put("mock", false)
            provider(f.provider)?.let { o.put("provider", it) }
            f.altM?.takeIf { !it.isNaN() && !it.isInfinite() }?.let { o.put("alt_m", java.math.BigDecimal.valueOf(it).setScale(1, java.math.RoundingMode.HALF_UP).toDouble()) }
            f.speedMps?.takeIf { !it.isNaN() && !it.isInfinite() && it >= 0f }?.let { o.put("speed_mps", HaaBurst.round1(it)) }
            if (f.elapsedRealtimeNanos > 0L) o.put("elapsed_ms", f.elapsedRealtimeNanos / 1_000_000L)
            arr.put(o)
        }
        return arr
    }

    private fun provider(p: String?): String? = when (p) {
        "fused", "gps", "network" -> p
        null -> null
        else -> "fused"
    }

    /** The oldest scan result a burst may carry: 120 seconds, or `wifi_scan_min_seconds` when longer. */
    const val MIN_WIFI_AGE_S = 120L

    /**
     * M6: the scan results seen within max(120 s, [wifiScanMinSeconds]) of
     * the burst ([nowElapsedNanos]). The platform hands back its last scan,
     * however old: an older one says where the phone was, not where it is.
     * A result without a timestamp, or a burst without a clock, keeps none.
     */
    fun freshWifi(aps: List<ObsWifi>, nowElapsedNanos: Long, wifiScanMinSeconds: Int): List<ObsWifi> {
        if (nowElapsedNanos <= 0L) return emptyList()
        val nowMicros = nowElapsedNanos / 1_000L
        val maxAgeMicros = maxOf(MIN_WIFI_AGE_S, wifiScanMinSeconds.toLong()) * 1_000_000L
        return aps.filter { it.seenAtElapsedMicros > 0L && nowMicros - it.seenAtElapsedMicros <= maxAgeMicros }
    }

    /** Wi-Fi: hashed, randomised BSSIDs skipped, strongest first, at most 20; one entry per BSSID. */
    fun wifi(aps: List<ObsWifi>, connectedBssid: String?, pepper: String): JSONArray {
        val connected = RadioHash.wifiMessage(connectedBssid)
        val seen = HashSet<String>()
        val arr = JSONArray()
        aps.sortedByDescending { it.rssi }.forEach { ap ->
            if (arr.length() >= MAX_WIFI) return@forEach
            val msg = RadioHash.wifiMessage(ap.bssid) ?: return@forEach
            if (!seen.add(msg)) return@forEach
            arr.put(JSONObject().put("h", RadioHash.h(pepper, msg)).put("rssi", ap.rssi).put("connected", msg == connected))
        }
        return arr
    }

    /** Cells: hashed, unknown cids skipped, strongest first (unknown signal last), at most 6. */
    fun cells(cells: List<ObsCell>, pepper: String): JSONArray {
        val arr = JSONArray()
        val seen = HashSet<String>()
        cells.sortedWith(compareByDescending<ObsCell> { it.dbm ?: Int.MIN_VALUE }.thenByDescending { it.serving }).forEach { c ->
            if (arr.length() >= MAX_CELLS) return@forEach
            val msg = RadioHash.cellMessage(c.rat, c.mcc, c.mnc, c.area, c.cid) ?: return@forEach
            if (!seen.add(msg)) return@forEach
            val o = JSONObject().put("h", RadioHash.h(pepper, msg)).put("rat", c.rat)
            o.put("dbm", c.dbm ?: JSONObject.NULL).put("serving", c.serving)
            arr.put(o)
        }
        return arr
    }

    /**
     * The burst, or null when it is dropped: no reading left and no radio
     * or activity (a burst with no reading is still sent when it carries
     * radio or activity, contract section 4).
     */
    fun burst(
        burstId: String,
        trigger: String,
        fixes: List<ObsFix>,
        nowMs: Long,
        nowElapsedNanos: Long,
        activity: ObsActivity? = null,
        pressureHpa: Float? = null,
        wifi: List<ObsWifi>? = null,
        connectedBssid: String? = null,
        cells: List<ObsCell>? = null,
        pepper: String? = null,
    ): JSONObject? {
        val readings = readings(fixes, nowMs, nowElapsedNanos)
        val o = JSONObject().put("burst_id", burstId).put("trigger", if (trigger in TRIGGERS) trigger else "periodic").put("readings", readings)
        var extra = false
        if (activity != null && activity.type in ACTIVITIES) {
            o.put("activity", JSONObject().put("type", activity.type).put("confidence", activity.confidence.coerceIn(0, 100)))
            extra = true
        }
        if (pressureHpa != null && !pressureHpa.isNaN() && pressureHpa > 0f) {
            o.put("pressure_hpa", HaaBurst.round1(pressureHpa))
            extra = true
        }
        if (pepper != null && wifi != null) {
            val w = wifi(wifi, connectedBssid, pepper)
            if (w.length() > 0) {
                o.put("wifi", w)
                extra = true
            }
        }
        if (pepper != null && cells != null) {
            val c = cells(cells, pepper)
            if (c.length() > 0) {
                o.put("cell", c)
                extra = true
            }
        }
        if (readings.length() == 0 && !extra) return null
        return o
    }

    /** The server drops readings captured more than this after it receives them (contract change b). */
    const val SERVER_MAX_AHEAD_MS = 5 * 60_000L

    /** ... or more than this before the window's `collect_from`. */
    const val SERVER_MAX_BEFORE_COLLECT_MS = 15 * 60_000L

    /**
     * Contract change (b): the readings of [burst] the server would drop are
     * not sent. A reading captured more than 5 minutes after [nowMs] (the
     * upload, standing for the server's receipt) or more than 15 minutes
     * before [collectFromMs] goes; the count of those is returned, for
     * `dropped`. The burst itself goes when nothing is left to send (no
     * reading, radio, activity, pressure or visit), except a `setup_test`
     * burst, which the server needs to start the window (RE-32). The same
     * object comes back when nothing was removed.
     */
    fun forServer(burst: JSONObject, nowMs: Long, collectFromMs: Long): Pair<JSONObject?, Int> {
        val readings = burst.optJSONArray("readings") ?: return burst to 0
        val kept = JSONArray()
        var removed = 0
        for (i in 0 until readings.length()) {
            val r = readings.opt(i)
            val at = (r as? JSONObject)?.optString("captured_at", "")?.let(::parseIso)
            val late = at != null && at > nowMs + SERVER_MAX_AHEAD_MS
            val early = at != null && collectFromMs > 0L && at < collectFromMs - SERVER_MAX_BEFORE_COLLECT_MS
            if (late || early) removed++ else kept.put(r)
        }
        if (removed == 0) return burst to 0
        val out = JSONObject(burst.toString()).put("readings", kept)
        val extra = listOf("activity", "pressure_hpa", "wifi", "cell", "visit").any { out.has(it) }
        if (kept.length() == 0 && !extra && out.optString("trigger") != "setup_test") return null to removed
        return out to removed
    }

    /** How many readings a burst carries (the queue counts them, SDK-27). */
    fun readingCount(burst: JSONObject): Int = burst.optJSONArray("readings")?.length() ?: 0
}
