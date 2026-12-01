package com.usesense.sdk.ar

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** The payload text (haa-phase2b-contract.md section 4), pinned from a synthetic scan. */
class DoorScanPayloadTest {
    private val ids = mapOf("start" to "doc_s", "mid" to "doc_m", "door" to "doc_d")

    private fun pose(t: Long, x: Double, y: Double, z: Double, tracking: String = "normal", features: Int = 200, q: DoubleArray = doubleArrayOf(0.0, 0.0, 0.0, 1.0)) =
        ScanRecording.Pose(t, doubleArrayOf(x, y, z), q, tracking, features)

    private fun recording(heading: List<ScanRecording.Heading> = listOf(ScanRecording.Heading(0, 41.04, 12.0, null))) = ScanRecording(
        startedAtMs = 1796317924000L,
        durationMs = 31200,
        capability = "scan_depth",
        poses = listOf(
            pose(0, 0.0, 0.0, 0.0, features = 212),
            pose(100, 0.1, -0.0000004, -0.05, features = 180, q = doubleArrayOf(0.0, 0.1305262, 0.0, 0.9914449)),
            pose(200, 0.2, 0.0, -0.1, tracking = "limited", features = 40),
        ),
        gps = listOf(
            ScanRecording.Fix(0, 6.6401234567, 3.37121, 9.54, "fused", false),
            // The scan screen already keeps no position for a mocked fix; the payload drops one regardless.
            ScanRecording.Fix(1000, 6.7, 3.4, 3.0, "fused", true),
            ScanRecording.Fix(2000, 6.64013, 3.3712, null, "fused", false),
        ),
        heading = heading,
        pressure = listOf(ScanRecording.Pressure(0, 1009.8123)),
        planes = ScanRecording.Planes(3, 2, -1.4249),
        door = ScanRecording.Door(doubleArrayOf(3.1, -0.2, -17.6), doubleArrayOf(0.1, 0.0, 0.99), "hit_test"),
        depth = ScanRecording.Depth("depth_api", 1.3, 6.8, 0.21),
        keyframeTimes = mapOf("start" to 0L, "mid" to 100L, "door" to 200L),
        pathLengthM = 18.4,
        device = ScanRecording.Device("samsung", "SM-A035F", "Android 13"),
    )

    @Test
    fun `the payload text is pinned for a synthetic pose and GPS sequence`() {
        val text = DoorScanPayload.build(recording(), "8f14e45f-ceea-4e7a-9f3b-6b3c3f2a1d00", 0, ids)
        val golden = "{" +
            "\"kind\":\"door_scan\",\"version\":1,\"scan_id\":\"8f14e45f-ceea-4e7a-9f3b-6b3c3f2a1d00\",\"capability\":\"scan_depth\"," +
            "\"started_at\":\"2026-12-03T17:12:04.000Z\",\"duration_ms\":31200,\"world_alignment\":\"gravity\"," +
            "\"poses\":[" +
            "{\"t\":0,\"p\":[0,0,0],\"q\":[0,0,0,1],\"tracking\":\"normal\",\"features\":212}," +
            "{\"t\":100,\"p\":[0.1,0,-0.05],\"q\":[0,0.130526,0,0.991445],\"tracking\":\"normal\",\"features\":180}," +
            "{\"t\":200,\"p\":[0.2,0,-0.1],\"q\":[0,0,0,1],\"tracking\":\"limited\",\"features\":40}]," +
            "\"gps\":[" +
            "{\"t\":0,\"lat\":6.640123,\"lng\":3.37121,\"acc_m\":9.5,\"provider\":\"fused\",\"mock\":false}," +
            "{\"t\":1000,\"acc_m\":3,\"provider\":\"fused\",\"mock\":true}]," +
            "\"heading\":[{\"t\":0,\"deg\":41,\"acc_deg\":12}]," +
            "\"pressure\":[{\"t\":0,\"hpa\":1009.81}]," +
            "\"planes\":{\"horizontal\":3,\"vertical\":2,\"ground_y\":-1.425}," +
            "\"door\":{\"p\":[3.1,-0.2,-17.6],\"plane_normal\":[0.1,0,0.99],\"source\":\"hit_test\"}," +
            "\"depth\":{\"mode\":\"depth_api\",\"door_distance_m\":1.3,\"range_m\":6.8,\"planarity\":0.21}," +
            "\"keyframes\":[{\"role\":\"start\",\"t\":0,\"document_id\":\"doc_s\"},{\"role\":\"mid\",\"t\":100,\"document_id\":\"doc_m\"},{\"role\":\"door\",\"t\":200,\"document_id\":\"doc_d\"}]," +
            "\"path_length_m\":18.4,\"retry\":0," +
            "\"device\":{\"platform\":\"android\",\"manufacturer\":\"samsung\",\"model\":\"SM-A035F\",\"os\":\"Android 13\"}}"
        assertEquals(golden, text)
        // It is JSON, UTF-8 and well under 512 KiB.
        JSONObject(text)
        assertTrue(text.toByteArray(Charsets.UTF_8).size < 512 * 1024)
    }

    @Test
    fun `the same recording gives the same text (a resend is byte-identical)`() {
        assertEquals(DoorScanPayload.build(recording(), "a", 1, ids), DoorScanPayload.build(recording(), "a", 1, ids))
    }

    @Test
    fun `a mocked fix carries no position`() {
        val o = JSONObject(DoorScanPayload.build(recording(), "a", 0, ids))
        val mock = o.getJSONArray("gps").getJSONObject(1)
        assertTrue(mock.getBoolean("mock"))
        assertFalse(mock.has("lat"))
        assertFalse(mock.has("lng"))
    }

    @Test
    fun `a true fix without an accuracy is left out (the server refuses one)`() {
        val gps = JSONObject(DoorScanPayload.build(recording(), "a", 0, ids)).getJSONArray("gps")
        assertEquals(2, gps.length())
        for (i in 0 until gps.length()) {
            val f = gps.getJSONObject(i)
            assertTrue("a true fix carries acc_m", f.getBoolean("mock") || !f.isNull("acc_m"))
        }
    }

    @Test
    fun `a heading sample without a compass accuracy is left out`() {
        val rec = recording(
            listOf(
                ScanRecording.Heading(0, 41.0, null, null),
                ScanRecording.Heading(1000, 42.0, 30.0, null),
            ),
        )
        val heading = JSONObject(DoorScanPayload.build(rec, "a", 0, ids)).getJSONArray("heading")
        assertEquals(1, heading.length())
        assertEquals(1000, heading.getJSONObject(0).getLong("t"))
        assertEquals(30.0, heading.getJSONObject(0).getDouble("acc_deg"), 0.0)
    }

    @Test
    fun `exactly three keyframes in start, mid, door order, and none missing`() {
        val o = JSONObject(DoorScanPayload.build(recording(), "a", 0, ids))
        val kf = o.getJSONArray("keyframes")
        assertEquals(3, kf.length())
        assertEquals(listOf("start", "mid", "door"), (0 until 3).map { kf.getJSONObject(it).getString("role") })
        try {
            DoorScanPayload.build(recording(), "a", 0, ids - "mid")
            throw AssertionError("a scan without three keyframes must not be built")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun `retry is held to 0 to 2, and times are relative milliseconds`() {
        assertEquals(2, JSONObject(DoorScanPayload.build(recording(), "a", 9, ids)).getInt("retry"))
        val poses = JSONObject(DoorScanPayload.build(recording(), "a", 0, ids)).getJSONArray("poses")
        assertEquals(0, poses.getJSONObject(0).getLong("t"))
        assertEquals(100, poses.getJSONObject(1).getLong("t"))
    }

    @Test
    fun `at most 1,500 poses and 150 fixes are sent`() {
        val many = recording().copy(
            poses = (0 until 1_600).map { pose(it * 100L, 0.0, 0.0, 0.0) },
            gps = (0 until 200).map { ScanRecording.Fix(it * 1000L, 6.0, 3.0, 5.0, "fused", false) },
        )
        val o = JSONObject(DoorScanPayload.build(many, "a", 0, ids))
        assertEquals(1_500, o.getJSONArray("poses").length())
        assertEquals(150, o.getJSONArray("gps").length())
    }

    @Test
    fun `numbers have no exponent and no trailing zeros`() {
        assertEquals("0.000001", DoorScanPayload.fmt(1e-6, 6))
        assertEquals("0", DoorScanPayload.fmt(4e-7, 6))
        assertEquals("0", DoorScanPayload.fmt(-0.0, 6))
        assertEquals("123456.5", DoorScanPayload.fmt(123456.45, 1))
        assertEquals("null", DoorScanPayload.fmt(Double.NaN, 3))
    }

    // ── World alignment ──────────────────────────────────────────────────────

    private fun yawQuat(yawDeg: Double): DoubleArray {
        // A turn about +y by -yaw gives a forward (-z) with the yaw as a bearing.
        val b = Math.toRadians(-yawDeg)
        return doubleArrayOf(0.0, sin(b / 2), 0.0, cos(b / 2))
    }

    @Test
    fun `the camera yaw reads as a bearing, 0 along -z and 90 along +x`() {
        assertEquals(0.0, DoorScanPayload.cameraYawDeg(doubleArrayOf(0.0, 0.0, 0.0, 1.0)), 1e-9)
        assertEquals(30.0, DoorScanPayload.cameraYawDeg(yawQuat(30.0)), 1e-9)
        assertEquals(90.0, DoorScanPayload.yawDeg(1.0, 0.0), 1e-9)
    }

    @Test
    fun `with good compass samples the frame is turned to gravity_and_heading`() {
        val heading = listOf(
            ScanRecording.Heading(0, 120.0, 10.0, 30.0),
            ScanRecording.Heading(1000, 121.0, 12.0, 31.0),
            ScanRecording.Heading(2000, 300.0, 90.0, 31.0), // too inaccurate: not used
        )
        assertEquals(90.0, DoorScanPayload.headingOffsetDeg(heading)!!, 1e-9)
        val rec = recording(heading).copy(poses = listOf(pose(0, 0.0, 0.0, -1.0, q = yawQuat(30.0))))
        val o = JSONObject(DoorScanPayload.build(rec, "a", 0, ids))
        assertEquals("gravity_and_heading", o.getString("world_alignment"))
        val p = o.getJSONArray("poses").getJSONObject(0)
        val pos = p.getJSONArray("p")
        // A point 1 m along -z (yaw 0) is turned by 90 degrees: 1 m east (+x).
        assertEquals(1.0, pos.getDouble(0), 1e-6)
        assertEquals(0.0, pos.getDouble(2), 1e-6)
        val q = p.getJSONArray("q").let { a -> DoubleArray(4) { a.getDouble(it) } }
        // The camera, at yaw 30 in the ARCore frame, faces its compass bearing 120 in the turned frame.
        assertEquals(120.0, DoorScanPayload.cameraYawDeg(q), 1e-3)
        // The height is untouched.
        assertEquals(0.0, pos.getDouble(1), 1e-9)
    }

    @Test
    fun `without a usable compass the frame stays as ARCore made it (gravity)`() {
        assertNull(DoorScanPayload.headingOffsetDeg(listOf(ScanRecording.Heading(0, 10.0, 45.0, 0.0))))
        assertNull(DoorScanPayload.headingOffsetDeg(listOf(ScanRecording.Heading(0, 10.0, null, 0.0))))
        assertNull(DoorScanPayload.headingOffsetDeg(listOf(ScanRecording.Heading(0, 10.0, 5.0, null))))
        assertEquals("gravity", JSONObject(DoorScanPayload.build(recording(), "a", 0, ids)).getString("world_alignment"))
    }

    @Test
    fun `the offset is a circular mean across north`() {
        val h = listOf(ScanRecording.Heading(0, 359.0, 5.0, 0.0), ScanRecording.Heading(1, 1.0, 5.0, 0.0))
        assertTrue(abs(DoorScanPayload.headingOffsetDeg(h)!!) < 1e-9)
    }

    // ── The recording file round trip ────────────────────────────────────────

    @Test
    fun `the recording file reads back as written, and the provider builds the payload from it`() {
        val f = File.createTempFile("rec", ".json")
        try {
            recording().write(f)
            val back = ScanRecording.read(f)
            assertEquals(
                DoorScanPayload.build(recording(), "x", 0, ids),
                DoorScanPayload.build(back, "x", 0, ids),
            )
            assertEquals(DoorScanPayload.build(back, "x", 1, ids), ArDoorScanProvider().payload(f, "x", 1, ids))
        } finally {
            f.delete()
        }
    }
}
