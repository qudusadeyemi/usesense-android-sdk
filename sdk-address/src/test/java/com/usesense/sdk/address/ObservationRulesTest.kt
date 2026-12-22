package com.usesense.sdk.address

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * The pure rules of background observation (haa-phase2-contract.md): the
 * hashes and their worked example, burst assembly, the collection gates,
 * the setup order, the permission states, the envelope and the backoff.
 */
class ObservationRulesTest {

    // ── Hashing (contract section 4) ─────────────────────────────────────────

    @Test
    fun `the worked examples hash to the pinned values the server pins too`() {
        // Pepper "sense-pepper-v1". The server's test pins these same two values.
        assertEquals("wifi|aa:bb:cc:dd:ee:ff", "wifi|" + "AA:BB:CC:DD:EE:FF".lowercase())
        assertEquals("b5b889873f779a283fe1f421246b5d45", RadioHash.h("sense-pepper-v1", "wifi|aa:bb:cc:dd:ee:ff"))
        assertEquals("cell|lte|621|30|12345|67890123", RadioHash.cellMessage("lte", "621", "30", 12345L, 67890123L))
        assertEquals("26cf73e4c1a5d3ae53cfddf4bd75c470", RadioHash.h("sense-pepper-v1", "cell|lte|621|30|12345|67890123"))
        assertEquals("h is the first 16 bytes, 32 lowercase hex characters", 32, RadioHash.h("p", "m").length)
    }

    @Test
    fun `a BSSID is lowercased and colon separated, and randomised or locally administered ones are skipped`() {
        assertEquals("wifi|00:11:22:33:44:55", RadioHash.wifiMessage("00:11:22:33:44:55"))
        assertEquals("wifi|a8:bb:cc:dd:ee:ff", RadioHash.wifiMessage("A8-BB-CC-DD-EE-FF"))
        // 0xAA has the locally administered bit (0x02) set: the worked example BSSID itself is never collected.
        assertNull(RadioHash.wifiMessage("AA:BB:CC:DD:EE:FF"))
        assertNull(RadioHash.wifiMessage("02:00:00:00:00:00"))
        assertNull(RadioHash.wifiMessage("da:a1:19:00:00:01"))
        assertNull(RadioHash.wifiMessage("00:00:00:00:00:00"))
        assertNull(RadioHash.wifiMessage("not a bssid"))
        assertNull(RadioHash.wifiMessage(null))
    }

    @Test
    fun `cells without a known cid or network are skipped, nr may have an empty area`() {
        assertNull(RadioHash.cellMessage("lte", "621", "30", 12345L, null))
        assertNull(RadioHash.cellMessage("lte", null, "30", 12345L, 1L))
        assertNull(RadioHash.cellMessage("lte", "621", "", 12345L, 1L))
        assertEquals("cell|nr|621|30||987654321", RadioHash.cellMessage("nr", "621", "30", null, 987654321L))
        assertEquals("decimal numbers", "cell|gsm|621|20|5|7", RadioHash.cellMessage("gsm", "621", "020", 5L, 7L))
    }

    // ── Bursts (contract section 4, SDK-13) ──────────────────────────────────

    private val now = 1_764_500_000_000L
    private val nowNanos = 5_000_000_000_000L

    private fun fix(ageMs: Long, mock: Boolean = false, acc: Float? = 12.34f, lat: Double = 6.640123456) =
        ObsFix(lat, 3.371181234, acc, now - ageMs, nowNanos - ageMs * 1_000_000L, mock, "fused", 41.25, 0.0f)

    @Test
    fun `readings older than 60 seconds are discarded on the device`() {
        val r = BurstAssembler.readings(listOf(fix(61_000), fix(59_000), fix(1_000)), now, nowNanos)
        assertEquals(2, r.length())
        // Measured on the monotonic clock: a fix whose wall time looks fresh but is old by elapsed time goes.
        val skewed = ObsFix(6.6, 3.3, 5f, now, nowNanos - 90_000_000_000L, false, "gps")
        assertEquals(0, BurstAssembler.readings(listOf(skewed), now, nowNanos).length())
    }

    @Test
    fun `a mocked reading carries no position at all`() {
        val r = BurstAssembler.readings(listOf(fix(1_000, mock = true)), now, nowNanos).getJSONObject(0)
        assertEquals(setOf("captured_at", "accuracy_m", "mock"), r.keys().asSequence().toSet())
        assertTrue(r.isNull("accuracy_m"))
        assertTrue(r.getBoolean("mock"))
        assertFalse(r.has("lat") || r.has("lng"))
    }

    @Test
    fun `a reading is rounded as the contract says and carries its provider and elapsed time`() {
        val r = BurstAssembler.readings(listOf(fix(1_000)), now, nowNanos).getJSONObject(0)
        assertEquals(6.640123, r.getDouble("lat"), 0.0)
        assertEquals(3.371181, r.getDouble("lng"), 0.0)
        assertEquals(12.3, r.getDouble("accuracy_m"), 0.0)
        assertEquals("fused", r.getString("provider"))
        assertEquals((nowNanos - 1_000_000_000L) / 1_000_000L, r.getLong("elapsed_ms"))
        assertFalse(r.getBoolean("mock"))
        assertTrue(BurstAssembler.readings(listOf(fix(1_000, acc = null)), now, nowNanos).getJSONObject(0).isNull("accuracy_m"))
    }

    @Test
    fun `a burst keeps at most 5 readings, the newest, oldest first`() {
        val r = BurstAssembler.readings((1..8).map { fix(it * 1_000L) }, now, nowNanos)
        assertEquals(5, r.length())
        assertEquals(com.usesense.sdk.flows.HaaBurst.isoTime(now - 5_000), r.getJSONObject(0).getString("captured_at"))
    }

    @Test
    fun `a burst with no reading is sent only with radio or activity, otherwise dropped`() {
        assertNull(BurstAssembler.burst("b1", "periodic", listOf(fix(120_000)), now, nowNanos))
        val radio = BurstAssembler.burst("b1", "periodic", emptyList(), now, nowNanos, cells = listOf(ObsCell("lte", "621", "30", 1, 2, -90, true)), pepper = "p")
        assertNotNull(radio)
        assertEquals(0, radio!!.getJSONArray("readings").length())
        assertNotNull(BurstAssembler.burst("b1", "periodic", emptyList(), now, nowNanos, activity = ObsActivity("still", 100)))
    }

    @Test
    fun `Wi-Fi is hashed, strongest first, at most 20, the connected one marked, cells at most 6`() {
        val aps = (0 until 30).map { ObsWifi("00:11:22:33:44:%02x".format(it), -90 + it) } + ObsWifi("02:11:22:33:44:55", 0)
        val w = BurstAssembler.wifi(aps, "00:11:22:33:44:1d", "pepper")
        assertEquals(20, w.length())
        assertEquals(-61, w.getJSONObject(0).getInt("rssi"))
        assertTrue(w.getJSONObject(0).getBoolean("connected"))
        assertEquals(RadioHash.h("pepper", "wifi|00:11:22:33:44:1d"), w.getJSONObject(0).getString("h"))
        for (i in 0 until w.length()) assertFalse("never an SSID", w.getJSONObject(i).has("ssid"))
        val cells = (1..9).map { ObsCell("lte", "621", "30", 1, it.toLong(), -120 + it, it == 1) } + ObsCell("lte", "621", "30", 1, null, -50, false)
        val c = BurstAssembler.cells(cells, "pepper")
        assertEquals(6, c.length())
        assertEquals(-111, c.getJSONObject(0).getInt("dbm"))
    }

    @Test
    fun `only Wi-Fi scan results seen within max(120 s, wifi_scan_min_seconds) of the burst are kept (M6)`() {
        val nowNanos = 10_000_000_000_000L
        fun ap(n: Int, ageS: Long) = ObsWifi("00:11:22:33:44:%02x".format(n), -50, nowNanos / 1000 - ageS * 1_000_000L)
        val aps = listOf(ap(1, 100), ap(2, 119), ap(3, 121), ap(4, 7200), ObsWifi("00:11:22:33:44:05", -50, 0L))
        assertEquals("a short scan interval still allows 120 s", listOf(1, 2), BurstAssembler.freshWifi(aps, nowNanos, 60).map { it.bssid.takeLast(2).toInt(16) })
        val slow = listOf(ap(1, 1700), ap(2, 1900))
        assertEquals("wifi_scan_min_seconds when longer", listOf(1), BurstAssembler.freshWifi(slow, nowNanos, 1800).map { it.bssid.takeLast(2).toInt(16) })
        assertTrue("no timestamp, or no clock: none kept", BurstAssembler.freshWifi(aps, 0L, 60).isEmpty())
    }

    @Test
    fun `readings the server would drop are not sent - over 5 min after receipt, over 15 min before collect_from (contract change b)`() {
        val now = 1_800_000_000_000L
        val from = now - 3_600_000L
        fun r(at: Long) = JSONObject().put("captured_at", com.usesense.sdk.flows.HaaBurst.isoTime(at)).put("accuracy_m", JSONObject.NULL).put("mock", true)
        fun burst(trigger: String, vararg at: Long) = JSONObject().put("burst_id", "b").put("trigger", trigger).put("readings", org.json.JSONArray().apply { at.forEach { put(r(it)) } })
        val edge = burst("periodic", now + 300_000L, now + 300_001L, from - 900_000L, from - 900_001L, now)
        val (kept, removed) = BurstAssembler.forServer(edge, now, from)
        assertEquals("exactly 5 min after and 15 min before are kept", 2, removed)
        assertEquals(3, kept!!.getJSONArray("readings").length())
        val (gone, n) = BurstAssembler.forServer(burst("periodic", from - 3_600_000L), now, from)
        assertNull("nothing left to send", gone)
        assertEquals(1, n)
        val withRadio = burst("periodic", from - 3_600_000L).put("cell", org.json.JSONArray().put(JSONObject().put("h", "x")))
        assertEquals("radio still goes", 0, BurstAssembler.forServer(withRadio, now, from).first!!.getJSONArray("readings").length())
        assertNotNull("a setup_test burst still goes, to start the window (RE-32)", BurstAssembler.forServer(burst("setup_test", from - 3_600_000L), now, from).first)
        val untouched = burst("periodic", now - 1_000L)
        assertTrue(BurstAssembler.forServer(untouched, now, from).first === untouched)
    }

    // ── Gates (SDK-19) ───────────────────────────────────────────────────────

    private val lagos: ZoneId = ZoneId.of("Africa/Lagos")

    private fun at(h: Int, m: Int = 0) = ZonedDateTime.of(2026, 12, 2, h, m, 0, 0, lagos).toInstant().toEpochMilli()

    private fun window(from: Long = at(0) - 86_400_000L, until: Long = at(0) + 3 * 86_400_000L, period: DailyPeriod? = DailyPeriod(21 * 60, 6 * 60, "Africa/Lagos")) =
        ObservationWindow(
            "w1", "https://api", "passive", "observing", from, until, until, period, ObservationGeofence(6.6, 3.3, 150f, 500f),
            Cadence(), "p", 1, true, true, true, UploadLimits(), null, collecting = true,
        )

    @Test
    fun `collection runs only between collect_from and collect_until`() {
        val w = window(from = at(12), until = at(23))
        assertFalse(ObservationGate.inCollection(w, at(11, 44)))
        assertTrue("a phone clock a little behind the server's loses nothing", ObservationGate.inCollection(w, at(11, 50)))
        assertTrue(ObservationGate.inCollection(w, at(12)))
        assertTrue("the setup test is taken whatever collect_from says", ObservationGate.setupTestAllowed(w, at(9)))
        assertFalse(ObservationGate.setupTestAllowed(w, at(23)))
        // Bug 6: 24 hours of grace past collect_until; what is read then is held on the phone.
        assertTrue(ObservationGate.inCollection(w, at(23)))
        assertTrue(ObservationGate.inGrace(w, at(23)))
        assertFalse(ObservationGate.pastCollection(w, at(23)))
        assertFalse(ObservationGate.inCollection(w, at(23) + ObservationGate.GRACE_MS))
        assertTrue(ObservationGate.pastCollection(w, at(23) + ObservationGate.GRACE_MS))
        assertFalse(ObservationGate.inCollection(w.copy(collecting = false), at(13)))
        assertFalse("the check_in route never collects", ObservationGate.inCollection(w.copy(route = "check_in"), at(13)))
    }

    @Test
    fun `periodic bursts only inside the daily period plus the margin, across midnight`() {
        val w = window()
        assertTrue(ObservationGate.inPeriod(w, at(22), lagos))
        assertTrue(ObservationGate.inPeriod(w, at(3), lagos))
        assertTrue("margin before", ObservationGate.inPeriod(w, at(20, 0), lagos))
        assertFalse(ObservationGate.inPeriod(w, at(19, 59), lagos))
        assertTrue("margin after", ObservationGate.inPeriod(w, at(6, 59), lagos))
        assertFalse(ObservationGate.inPeriod(w, at(7, 0), lagos))
        assertFalse(ObservationGate.inPeriod(w, at(13), lagos))
        assertFalse(ObservationGate.inPeriod(w.copy(cadence = Cadence(periodMarginMinutes = 0)), at(20, 30), lagos))
        assertTrue("no period: never missed", ObservationGate.inPeriod(window(period = null), at(13), lagos))
        assertTrue(ObservationGate.periodicAllowed(w, at(23), lagos))
        assertFalse(ObservationGate.periodicAllowed(w, at(13), lagos))
    }

    // ── Setup order (8.6, SDK-21, SDK-22) ────────────────────────────────────

    private fun facts(api: Int, fg: Boolean = false, precise: Boolean = false, bg: Boolean = false, consent: Boolean = true, activity: Boolean = true, notif: Boolean = true, passive: Boolean = true) =
        SetupFacts(api, passive, consent, fg, precise, bg, activity, notif)

    private fun walk(api: Int, answers: (SetupStage, SetupFacts) -> SetupFacts, start: SetupFacts, route: String = "passive", restricted: Boolean = false): List<SetupStage> {
        var f = start
        var stage = SetupFlow.first(f)
        val out = mutableListOf(stage)
        while (stage != SetupStage.DONE && out.size < 20) {
            f = answers(stage, f)
            if (stage == SetupStage.SUBMIT) f = f.copy(route = if (SetupFlow.passiveStillPossible(f)) route else "check_in", batteryRestricted = restricted)
            val next = SetupFlow.next(stage, f)
            f = f.copy(visited = f.visited + stage)
            stage = next
            out += stage
        }
        return out
    }

    private val grantAll: (SetupStage, SetupFacts) -> SetupFacts = { s, f ->
        when (s) {
            SetupStage.LOCATION -> f.copy(foregroundGranted = true, precise = true)
            SetupStage.BACKGROUND -> f.copy(backgroundGranted = true)
            else -> f
        }
    }

    @Test
    fun `Android 11 and later and Android 10, our screen, location, all the time, activity, notifications, setup, battery, test`() {
        for (api in listOf(29, 30, 34)) {
            assertEquals(
                listOf(SetupStage.EXPLAIN, SetupStage.LOCATION, SetupStage.BACKGROUND, SetupStage.ACTIVITY, SetupStage.NOTIFICATIONS, SetupStage.SUBMIT, SetupStage.BATTERY, SetupStage.TEST, SetupStage.DONE),
                walk(api, grantAll, facts(api), restricted = true),
            )
        }
    }

    @Test
    fun `Android 9 has no all-the-time step, and no notification prompt`() {
        assertEquals(
            listOf(SetupStage.EXPLAIN, SetupStage.LOCATION, SetupStage.ACTIVITY, SetupStage.SUBMIT, SetupStage.TEST, SetupStage.DONE),
            walk(28, grantAll, facts(28, notif = false)),
        )
    }

    @Test
    fun `background location refused, no loop, the setup call, then the check_in route explained`() {
        val refuseBg: (SetupStage, SetupFacts) -> SetupFacts = { s, f -> if (s == SetupStage.LOCATION) f.copy(foregroundGranted = true, precise = true) else f }
        val stages = walk(30, refuseBg, facts(30))
        assertEquals(
            listOf(SetupStage.EXPLAIN, SetupStage.LOCATION, SetupStage.BACKGROUND, SetupStage.NOTIFICATIONS, SetupStage.SUBMIT, SetupStage.CHECK_IN_ROUTE, SetupStage.DONE),
            stages,
        )
        assertEquals("each stage once", stages.size, stages.toSet().size)
        assertFalse("no setup test without the passive route", SetupRequest.willTest(facts(30, fg = true, precise = true, bg = false)))
    }

    @Test
    fun `approximate only or location refused goes to check-ins, declining our screen asks for nothing`() {
        val approx: (SetupStage, SetupFacts) -> SetupFacts = { s, f -> if (s == SetupStage.LOCATION) f.copy(foregroundGranted = true, precise = false) else f }
        assertEquals(listOf(SetupStage.EXPLAIN, SetupStage.LOCATION, SetupStage.NOTIFICATIONS, SetupStage.SUBMIT, SetupStage.CHECK_IN_ROUTE, SetupStage.DONE), walk(33, approx, facts(33)))
        assertEquals(
            listOf(SetupStage.EXPLAIN, SetupStage.NOTIFICATIONS, SetupStage.SUBMIT, SetupStage.CHECK_IN_ROUTE, SetupStage.DONE),
            walk(33, { _, f -> f }, facts(33, consent = false)),
        )
        // Not background_ready (PR-19): no explanation of background collection, no location prompt.
        assertEquals(listOf(SetupStage.NOTIFICATIONS, SetupStage.SUBMIT, SetupStage.CHECK_IN_ROUTE, SetupStage.DONE), walk(33, grantAll, facts(33, passive = false)))
    }

    @Test
    fun `granted already, the prompts are skipped, our first screen and its consent are not`() {
        assertEquals(
            listOf(SetupStage.EXPLAIN, SetupStage.ACTIVITY, SetupStage.SUBMIT, SetupStage.TEST, SetupStage.DONE),
            walk(34, grantAll, facts(34, fg = true, precise = true, bg = true, notif = false)),
        )
    }

    @Test
    fun `the server's check_in answer wins even when every permission was granted`() {
        assertEquals(SetupStage.CHECK_IN_ROUTE, SetupFlow.next(SetupStage.SUBMIT, facts(34, true, true, true).copy(route = "check_in")))
    }

    @Test
    fun `battery restriction is read from the power facts`() {
        assertTrue(SetupFlow.batteryRestricted(JSONObject().put("background_restricted", true), walkthroughOffered = false))
        assertTrue(SetupFlow.batteryRestricted(JSONObject().put("standby_bucket", "rare"), false))
        assertFalse("ordinary optimisation alone, no walkthrough", SetupFlow.batteryRestricted(JSONObject().put("ignoring_optimizations", false), false))
        assertTrue(SetupFlow.batteryRestricted(JSONObject().put("ignoring_optimizations", false), true))
        assertFalse(SetupFlow.batteryRestricted(JSONObject().put("ignoring_optimizations", true), true))
    }

    // ── Permission states (SDK-21) ───────────────────────────────────────────

    private fun perms(api: Int, granted: Set<String>, asked: Set<String> = emptySet(), forever: Set<String> = emptySet(), notifOn: Boolean = true, declared: Set<String>? = null) =
        PermissionStates.json(
            PermissionStates.Input(
                api,
                declared ?: setOf(PermissionStates.FINE, PermissionStates.COARSE, PermissionStates.BACKGROUND, PermissionStates.ACTIVITY, PermissionStates.ACTIVITY_GMS, PermissionStates.NOTIFICATIONS),
                granted, asked, forever, notifOn,
            ),
        )

    @Test
    fun `permission states map every case`() {
        val none = perms(34, emptySet())
        assertEquals("not_asked", none.getString("location"))
        assertEquals("not_asked", none.getString("background_location"))
        assertEquals("not_asked", none.getString("notifications"))
        val fgOnly = perms(34, setOf(PermissionStates.COARSE), asked = setOf(PermissionStates.FINE, PermissionStates.BACKGROUND))
        assertEquals("granted", fgOnly.getString("location"))
        assertEquals("approximate", fgOnly.getString("precision"))
        assertEquals("while_in_use", fgOnly.getString("background_location"))
        val all = perms(34, setOf(PermissionStates.FINE, PermissionStates.COARSE, PermissionStates.BACKGROUND, PermissionStates.ACTIVITY, PermissionStates.NOTIFICATIONS))
        assertEquals("precise", all.getString("precision"))
        assertEquals("granted", all.getString("background_location"))
        assertEquals("granted", all.getString("activity"))
        assertEquals("granted", all.getString("notifications"))
        val refused = perms(34, emptySet(), asked = setOf(PermissionStates.FINE, PermissionStates.ACTIVITY), forever = setOf(PermissionStates.ACTIVITY))
        assertEquals("denied", refused.getString("location"))
        assertEquals("denied", refused.getString("background_location"))
        assertEquals("permanently_denied", refused.getString("activity"))
        assertEquals("notifications granted but switched off", "denied", perms(34, setOf(PermissionStates.NOTIFICATIONS), notifOn = false).getString("notifications"))
        val removed = perms(34, setOf(PermissionStates.FINE), declared = setOf(PermissionStates.FINE))
        assertEquals("unavailable", removed.getString("background_location"))
        assertEquals("unavailable", removed.getString("activity"))
        assertEquals("unavailable", removed.getString("notifications"))
        val nine = perms(28, setOf(PermissionStates.FINE))
        assertEquals("Android 9: no separate background grant", "granted", nine.getString("background_location"))
        assertEquals("granted", nine.getString("activity"))
        assertEquals("granted", nine.getString("notifications"))
    }

    // ── Capabilities ─────────────────────────────────────────────────────────

    @Test
    fun `residency_observation_v1 is announced only with background location kept and Play services`() {
        val declared = setOf(PermissionStates.FINE, PermissionStates.BACKGROUND, PermissionStates.ACTIVITY, "android.permission.ACCESS_WIFI_STATE")
        assertEquals(
            listOf("residency_observation_v1", "radio_wifi_v1", "radio_cell_v1", "activity_v1", "pressure_v1"),
            ObservationCapabilities.of(34, declared, playServices = true, wifi = true, telephony = true, pressure = true),
        )
        assertEquals(listOf("residency_observation_v1"), ObservationCapabilities.of(34, setOf(PermissionStates.FINE, PermissionStates.BACKGROUND), true, false, false, false))
        assertTrue("removed with tools:node=remove", ObservationCapabilities.of(34, declared - PermissionStates.BACKGROUND, true, true, true, true).isEmpty())
        assertTrue("no Play services", ObservationCapabilities.of(34, declared, false, true, true, true).isEmpty())
        assertTrue("no fine location", ObservationCapabilities.of(34, declared - PermissionStates.FINE, true, true, true, true).isEmpty())
    }

    @Test
    fun `observation is announced only for a host that declared background and fine location, activity only with ACTIVITY_RECOGNITION`() {
        // B1: the SDK merges none of these; the host opts in by declaring them, on every API level.
        val fineOnly = setOf(PermissionStates.FINE, PermissionStates.COARSE)
        assertTrue("Android 9 without the host's ACCESS_BACKGROUND_LOCATION", ObservationCapabilities.of(28, fineOnly, true, true, true, true).isEmpty())
        assertTrue("Android 14 without it", ObservationCapabilities.of(34, fineOnly, true, true, true, true).isEmpty())
        assertTrue("background without fine", ObservationCapabilities.of(34, setOf(PermissionStates.COARSE, PermissionStates.BACKGROUND), true, true, true, true).isEmpty())
        val host = fineOnly + PermissionStates.BACKGROUND
        assertEquals(listOf("residency_observation_v1"), ObservationCapabilities.of(28, host, true, false, false, false))
        assertFalse("the Play services permission alone is not the host's ACTIVITY_RECOGNITION", "activity_v1" in ObservationCapabilities.of(28, host + PermissionStates.ACTIVITY_GMS, true, false, false, false))
        assertTrue("activity_v1" in ObservationCapabilities.of(28, host + PermissionStates.ACTIVITY + PermissionStates.ACTIVITY_GMS, true, false, false, false))
        assertFalse("activity_v1" in ObservationCapabilities.of(34, host, true, false, false, false))
        assertTrue("activity_v1" in ObservationCapabilities.of(34, host + PermissionStates.ACTIVITY, true, false, false, false))
        assertFalse("radio_wifi_v1 needs the host's ACCESS_WIFI_STATE", "radio_wifi_v1" in ObservationCapabilities.of(34, host, true, true, false, false))
    }

    // ── Envelope, retune, backoff, attestation text ──────────────────────────

    @Test
    fun `the envelope decodes every field`() {
        val e = ObservationEnvelope.decode(
            JSONObject("""{"ack":"b1","command":"retune","stop_reason":null,"retune":{"cadence":{"moving_seconds":120}},"prompts":[{"notification_id":"n1","title":"T"}],"integrity_nonce":{"nonce":"an_1","expires_at":"2026-12-02T10:00:00Z"},"health":"degraded","route":"passive"}"""),
        )
        assertEquals("b1", e.ack)
        assertEquals("retune", e.command)
        assertEquals("an_1", e.integrityNonce)
        assertEquals("degraded", e.health)
        assertEquals(1, e.prompts!!.getJSONArray("prompts").length())
        assertEquals("continue", ObservationEnvelope.decode(null).command)
    }

    @Test
    fun `retune applies every field present and only those`() {
        val w = window()
        val r = AddressObservation.retuned(
            w,
            JSONObject("""{"cadence":{"still_seconds":1200},"geofence":{"centre":{"lat":6.7,"lng":3.4},"radius_m":120,"outer_radius_m":400},"collect_until":"2026-12-10T05:00:00Z","daily_period":{"start":"22:00","end":"05:00"},"radio":{"wifi":false}}"""),
        )
        assertEquals(1200, r.cadence.stillSeconds)
        assertEquals(w.cadence.movingSeconds, r.cadence.movingSeconds)
        assertEquals(6.7, r.geofence!!.lat, 0.0)
        assertEquals(120f, r.geofence!!.radiusM)
        assertEquals(java.time.Instant.parse("2026-12-10T05:00:00Z").toEpochMilli(), r.collectUntilMs)
        assertEquals(22 * 60, r.dailyPeriod!!.startMin)
        assertEquals("the zone is kept", "Africa/Lagos", r.dailyPeriod!!.timeZone)
        assertFalse(r.radioWifi)
        assertTrue("absent fields stay", r.radioCell)
        assertEquals("a cadence below a minute is raised to one", 60, Cadence.decode(JSONObject().put("moving_seconds", 5)).movingSeconds)
    }

    @Test
    fun `uploads back off from 1 minute to 1 hour`() {
        assertEquals(listOf(60_000L, 120_000L, 240_000L, 480_000L, 960_000L, 1_920_000L, 3_600_000L, 3_600_000L), (1..8).map(AddressObservation::backoffMs))
        assertEquals(3_600_000L, AddressObservation.backoffMs(100))
    }

    @Test
    fun `the batch attestation string B is exactly the contract's`() {
        val body = "{\"a\":1}".toByteArray()
        val hex = java.security.MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
        assertEquals("usesense-batch-v1|b-1|w-1|41|$hex", BatchAttestation.signedText("b-1", "w-1", 41, body))
        val header = String(java.util.Base64.getDecoder().decode(BatchAttestation.header(AddressDeviceKey.Signed("kid", "c2ln"))))
        assertEquals(JSONObject().put("kind", "device_key").put("key_id", "kid").put("signature", "c2ln").toString(), header)
        val rh = java.security.MessageDigest.getInstance("SHA-256").digest("an_1|w-1|kid".toByteArray()).joinToString("") { "%02x".format(it) }
        assertEquals(rh, BatchAttestation.integrityRequestHash("an_1", "w-1", "kid"))
    }

    @Test
    fun `geofence ids round trip and others are ignored`() {
        assertEquals("w-1" to true, ObservationReceiver.windowOf(ObservationReceiver.fenceId("w-1", true)))
        assertEquals("w-1" to false, ObservationReceiver.windowOf(ObservationReceiver.fenceId("w-1", false)))
        assertNull(ObservationReceiver.windowOf("host-app-fence"))
    }
}

/** Privacy (brief, SDK-14, SDK-25): the address module's code never reads an SSID, ICCID, IMSI or phone number. */
class ObservationPrivacyTest {
    @Test
    fun `no SSID, ICCID, IMSI or phone number is read anywhere in the address module`() {
        val dir = listOf("src/main/java/com/usesense/sdk/address", "sdk/src/main/java/com/usesense/sdk/address").map { java.io.File(it) }.first { it.isDirectory }
        val forbidden = listOf(
            Regex("""\.SSID\b"""), Regex("""\bgetSSID\s*\("""), Regex("""\.ssid\b"""),
            Regex("""simSerialNumber|getSimSerialNumber"""), Regex("""subscriberId|getSubscriberId"""),
            Regex("""line1Number|getLine1Number"""), Regex("""\bgetImei\b|\.imei\b|getDeviceId\s*\("""),
        )
        val files = dir.walk().filter { it.isFile && it.name.endsWith(".kt") }.toList()
        assertTrue(files.size >= 10)
        for (f in files) {
            val code = f.readLines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }.joinToString("\n")
            for (r in forbidden) assertNull("${f.name} matches ${r.pattern}", r.find(code)?.value)
        }
    }
}
