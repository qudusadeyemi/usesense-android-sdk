package com.usesense.sdk.ar

import android.content.Context
import com.usesense.sdk.door.DoorScanAvailability
import com.usesense.sdk.door.DoorScanProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ServiceLoader

/**
 * The scan session's rules that do not need ARCore (spec 9.3, DR-8):
 * sampling, path, guidance, lost tracking, limits, keyframe 2, the depth
 * summary, ARCore's availability mapping and the module's discovery entry.
 */
class ScanSessionLogicTest {
    private val limits = ScanRecorder.limitsOf(5.0, 150.0, 15, 120)

    private fun pose(t: Long, x: Double, z: Double, tracking: String = ScanRecorder.NORMAL, y: Double = 0.0) =
        ScanRecording.Pose(t, doubleArrayOf(x, y, z), doubleArrayOf(0.0, 0.0, 0.0, 1.0), tracking, 100)

    // ── Sampling ─────────────────────────────────────────────────────────────

    @Test
    fun `poses are due at 10 Hz and sensors are kept at 1 Hz`() {
        val r = ScanRecorder(limits)
        assertTrue(r.poseDue(0))
        r.addPose(pose(0, 0.0, 0.0))
        assertFalse(r.poseDue(50))
        assertTrue(r.poseDue(100))
        assertTrue(r.addFix(ScanRecording.Fix(0, 6.0, 3.0, 5.0, "fused", false)))
        assertFalse("a second fix within the second is not kept", r.addFix(ScanRecording.Fix(400, 6.0, 3.0, 5.0, "fused", false)))
        assertTrue(r.addFix(ScanRecording.Fix(1000, 6.0, 3.0, 5.0, "fused", false)))
        assertTrue(r.addPressure(ScanRecording.Pressure(0, 1000.0)))
        assertFalse(r.addPressure(ScanRecording.Pressure(500, 1000.0)))
        assertTrue(r.addHeading(ScanRecording.Heading(0, 10.0, 5.0, 0.0)))
        assertFalse(r.addHeading(ScanRecording.Heading(999, 10.0, 5.0, 0.0)))
    }

    @Test
    fun `samples from before Start are not kept, and the caps hold`() {
        val r = ScanRecorder(limits)
        assertFalse(r.addFix(ScanRecording.Fix(-200, 6.0, 3.0, 5.0, "fused", false)))
        r.addPose(pose(-5, 0.0, 0.0))
        assertEquals(0, r.poses.size)
        repeat(1_600) { r.addPose(pose(it * 100L, 0.0, 0.0)) }
        assertEquals(DoorScanPayload.MAX_POSES, r.poses.size)
        repeat(200) { r.addFix(ScanRecording.Fix(it * 1000L, 6.0, 3.0, 5.0, "fused", false)) }
        assertEquals(DoorScanPayload.MAX_GPS, r.gps.size)
    }

    @Test
    fun `the compass status maps to degrees, and an unreliable or unknown one gives none`() {
        assertEquals(15.0, SensorAccuracy.headingAccDeg(android.hardware.SensorManager.SENSOR_STATUS_ACCURACY_HIGH, null)!!, 0.0)
        assertEquals(30.0, SensorAccuracy.headingAccDeg(android.hardware.SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM, null)!!, 0.0)
        assertEquals(45.0, SensorAccuracy.headingAccDeg(android.hardware.SensorManager.SENSOR_STATUS_ACCURACY_LOW, null)!!, 0.0)
        assertNull(SensorAccuracy.headingAccDeg(android.hardware.SensorManager.SENSOR_STATUS_UNRELIABLE, null))
        assertNull(SensorAccuracy.headingAccDeg(android.hardware.SensorManager.SENSOR_STATUS_NO_CONTACT, null))
        assertNull(SensorAccuracy.headingAccDeg(null, null))
        // The rotation vector's own estimate (radians) wins when it has one, unless the status is unreliable.
        assertEquals(10.0, SensorAccuracy.headingAccDeg(android.hardware.SensorManager.SENSOR_STATUS_ACCURACY_LOW, Math.toRadians(10.0).toFloat())!!, 1e-4)
        assertEquals(10.0, SensorAccuracy.headingAccDeg(null, Math.toRadians(10.0).toFloat())!!, 1e-4)
        assertEquals(15.0, SensorAccuracy.headingAccDeg(android.hardware.SensorManager.SENSOR_STATUS_ACCURACY_HIGH, -1f)!!, 0.0)
        assertNull(SensorAccuracy.headingAccDeg(android.hardware.SensorManager.SENSOR_STATUS_UNRELIABLE, Math.toRadians(10.0).toFloat()))
    }

    @Test
    fun `a heading without an accuracy and a true fix without one are not recorded`() {
        val r = ScanRecorder(limits)
        assertFalse(r.addHeading(ScanRecording.Heading(0, 10.0, null, 0.0)))
        assertFalse(r.addFix(ScanRecording.Fix(0, 6.0, 3.0, null, "fused", false)))
        // A mocked fix carries no position, and is kept with or without an accuracy.
        assertTrue(r.addFix(ScanRecording.Fix(0, null, null, null, "fused", true)))
        assertTrue(r.addHeading(ScanRecording.Heading(0, 10.0, 15.0, 0.0)))
        assertEquals(1, r.heading.size)
        assertEquals(1, r.gps.size)
    }

    // ── Display rotation ─────────────────────────────────────────────────────

    @Test
    fun `the keyframe turns by the sensor orientation less the display rotation`() {
        // The usual back camera (sensor at 90): upright in portrait, level in landscape.
        assertEquals(90, DisplayRotation.keyframeRotation(90, android.view.Surface.ROTATION_0))
        assertEquals(0, DisplayRotation.keyframeRotation(90, android.view.Surface.ROTATION_90))
        assertEquals(270, DisplayRotation.keyframeRotation(90, android.view.Surface.ROTATION_180))
        assertEquals(180, DisplayRotation.keyframeRotation(90, android.view.Surface.ROTATION_270))
        // A sensor mounted the other way (270).
        assertEquals(270, DisplayRotation.keyframeRotation(270, android.view.Surface.ROTATION_0))
        assertEquals(180, DisplayRotation.keyframeRotation(270, android.view.Surface.ROTATION_90))
        assertEquals(0, DisplayRotation.degrees(android.view.Surface.ROTATION_0))
        assertEquals(270, DisplayRotation.degrees(android.view.Surface.ROTATION_270))
        // An unknown value is read as the natural orientation.
        assertEquals(0, DisplayRotation.degrees(7))
    }

    // ── Path and guidance ────────────────────────────────────────────────────

    @Test
    fun `only tracked horizontal steps add to the path, and a gap starts a new segment`() {
        val r = ScanRecorder(limits)
        r.addPose(pose(0, 0.0, 0.0))
        r.addPose(pose(100, 0.0, -1.0, y = 0.5))
        assertEquals("height is not path", 1.0, r.pathM, 1e-9)
        r.addPose(pose(200, 0.0, -5.0, tracking = ScanRecorder.LOST))
        r.addPose(pose(300, 0.0, -9.0))
        assertEquals("the lost stretch does not count", 1.0, r.pathM, 1e-9)
        r.addPose(pose(400, 3.0, -13.0))
        assertEquals(6.0, r.pathM, 1e-9)
    }

    @Test
    fun `slow down above 1_5 m per second`() {
        val slow = ScanRecorder(limits)
        (0..10).forEach { slow.addPose(pose(it * 100L, 0.0, -it * 0.1)) } // 1 m/s
        assertEquals(1.0, slow.speed(), 1e-6)
        assertFalse(slow.tooFast())
        val fast = ScanRecorder(limits)
        (0..10).forEach { fast.addPose(pose(it * 100L, 0.0, -it * 0.2)) } // 2 m/s
        assertTrue(fast.tooFast())
    }

    @Test
    fun `after 10 seconds without tracking the scan offers restart or photos`() {
        val r = ScanRecorder(limits)
        r.addPose(pose(0, 0.0, 0.0))
        r.addPose(pose(100, 0.0, 0.0, tracking = ScanRecorder.LOST))
        assertFalse(r.lostTooLong(9_000))
        r.addPose(pose(5_000, 0.0, 0.0, tracking = ScanRecorder.LIMITED))
        assertEquals("limited keeps the clock running: ARCore has no pose", 9_900, r.lostForMs(10_000))
        assertTrue(r.lostTooLong(10_100))
        r.addPose(pose(10_200, 0.0, 0.0))
        assertEquals(0, r.lostForMs(10_300))
    }

    // ── Limits (DR-8) ────────────────────────────────────────────────────────

    @Test
    fun `the door waits until 5 m and 15 s, and beyond 150 m or 120 s the scan is discarded`() {
        val r = ScanRecorder(limits)
        r.addPose(pose(0, 0.0, 0.0))
        r.addPose(pose(100, 0.0, -6.0))
        assertEquals(ScanRecorder.Verdict.TOO_SHORT, r.verdict(10_000))
        assertEquals(ScanRecorder.Verdict.OK, r.verdict(15_000))
        assertEquals(ScanRecorder.Verdict.TOO_LONG, r.verdict(120_001))
        r.addPose(pose(200, 0.0, -160.0))
        assertEquals(ScanRecorder.Verdict.TOO_LONG, r.verdict(30_000))
    }

    @Test
    fun `the limits come from the action's scan block`() {
        val tight = ScanRecorder(ScanRecorder.limitsOf(10.0, 20.0, 20, 30))
        tight.addPose(pose(0, 0.0, 0.0))
        tight.addPose(pose(100, 0.0, -8.0))
        assertEquals(ScanRecorder.Verdict.TOO_SHORT, tight.verdict(25_000))
        tight.addPose(pose(200, 0.0, -12.0))
        assertEquals(ScanRecorder.Verdict.OK, tight.verdict(25_000))
        assertEquals(ScanRecorder.Verdict.TOO_LONG, tight.verdict(31_000))
    }

    @Test
    fun `the progress bar is the lesser of path and time against their minimums`() {
        val r = ScanRecorder(limits)
        r.addPose(pose(0, 0.0, 0.0))
        r.addPose(pose(100, 0.0, -2.5))
        assertEquals(0.5, r.progress(15_000), 1e-9)
        assertEquals(0.2, r.progress(3_000), 1e-9)
        assertEquals(1.0, ScanRecorder(limits).apply { addPose(pose(0, 0.0, 0.0)); addPose(pose(100, 0.0, -50.0)) }.progress(60_000), 1e-9)
    }

    // ── Keyframe 2 ───────────────────────────────────────────────────────────

    @Test
    fun `keyframe 2 is the candidate nearest the midpoint of the path`() {
        val m = MidpointPicker()
        var path = 0.0
        while (path <= 20.0) {
            if (m.due(path)) m.add(path, (path * 1000).toLong())
            path += 0.25
        }
        assertEquals(10.0, m.pick(20.0)!!.pathM, 1.0)
        assertNull("under 5 m there is no midpoint keyframe", m.pick(4.0))
    }

    @Test
    fun `candidates are thinned so a long walk keeps at most 16`() {
        val m = MidpointPicker()
        val dropped = ArrayList<Int>()
        var path = 0.0
        while (path <= 150.0) {
            if (m.due(path)) dropped += m.add(path, 0).second
            path += 0.5
        }
        assertTrue(m.all().size <= 16)
        assertTrue(dropped.isNotEmpty())
        assertTrue(dropped.none { d -> m.all().any { it.id == d } })
        assertEquals(75.0, m.pick(150.0)!!.pathM, 150.0 / 16)
    }

    // ── Depth summary ────────────────────────────────────────────────────────

    @Test
    fun `a flat surface close to the camera is planar with a short range`() {
        val w = 160
        val h = 120
        val flat = ShortArray(w * h) { 600 }
        val s = DepthSummary.compute(flat, w, h, w, 120.0, 120.0, 80.0, 60.0)
        assertEquals(0.6, s.doorDistanceM!!, 1e-9)
        assertEquals(0.0, s.rangeM!!, 1e-9)
        assertEquals(1.0, s.planarity!!, 1e-9)
    }

    @Test
    fun `a street scene has range and little planarity`() {
        val w = 160
        val h = 120
        val rnd = java.util.Random(7)
        val scene = ShortArray(w * h) { i ->
            val x = i % w
            val y = i / w
            (if (x < w / 3) 1500 else if (y > h / 2) 3000 + rnd.nextInt(2000) else 6000 + rnd.nextInt(1500)).toShort()
        }
        val s = DepthSummary.compute(scene, w, h, w, 120.0, 120.0, 80.0, 60.0)
        assertTrue("range ${s.rangeM}", s.rangeM!! >= 1.5)
        assertTrue("planarity ${s.planarity}", s.planarity!! < 0.5)
        assertNotNull(s.doorDistanceM)
    }

    @Test
    fun `without depth the range is the spread of tracked planes and points from the camera, null under two`() {
        val cam = doubleArrayOf(0.0, 1.5, 0.0)
        val pts = listOf(doubleArrayOf(0.0, 1.5, -1.0), doubleArrayOf(3.0, 1.5, -4.0), doubleArrayOf(0.0, 0.0, -2.0))
        assertEquals(4.0, DepthSummary.featureRange(cam, pts)!!, 1e-9)
        assertNull(DepthSummary.featureRange(cam, pts.take(1)))
        assertNull(DepthSummary.featureRange(cam, emptyList()))
    }

    @Test
    fun `too few valid depths give nulls`() {
        val s = DepthSummary.compute(ShortArray(100), 10, 10, 10, 10.0, 10.0, 5.0, 5.0)
        assertNull(s.doorDistanceM)
        assertNull(s.rangeM)
        assertNull(s.planarity)
    }

    // ── Keyframes ────────────────────────────────────────────────────────────

    @Test
    fun `keyframes are 960 px on the long edge, never enlarged`() {
        assertEquals(960 to 720, KeyframeEncoder.scaled(1920, 1440))
        assertEquals(540 to 960, KeyframeEncoder.scaled(1080, 1920))
        assertEquals(640 to 480, KeyframeEncoder.scaled(640, 480))
        assertEquals(80, KeyframeEncoder.QUALITY)
    }

    // ── Capability (spec 9.2, contract section 1) ────────────────────────────

    @Test
    fun `ARCore availability maps to the door capability check`() {
        assertEquals(DoorScanAvailability.READY, ArDoorScanProvider.mapAvailability("SUPPORTED_INSTALLED"))
        assertEquals(DoorScanAvailability.NEEDS_INSTALL, ArDoorScanProvider.mapAvailability("SUPPORTED_APK_TOO_OLD"))
        assertEquals(DoorScanAvailability.NEEDS_INSTALL, ArDoorScanProvider.mapAvailability("SUPPORTED_NOT_INSTALLED"))
        assertEquals(DoorScanAvailability.CHECKING, ArDoorScanProvider.mapAvailability("UNKNOWN_CHECKING"))
        listOf("UNKNOWN_ERROR", "UNKNOWN_TIMED_OUT", "UNSUPPORTED_DEVICE_NOT_CAPABLE", null).forEach {
            assertEquals(DoorScanAvailability.UNSUPPORTED, ArDoorScanProvider.mapAvailability(it))
        }
        // Every ARCore value is mapped on purpose.
        assertEquals(
            setOf("UNKNOWN_ERROR", "UNKNOWN_CHECKING", "UNKNOWN_TIMED_OUT", "UNSUPPORTED_DEVICE_NOT_CAPABLE", "SUPPORTED_NOT_INSTALLED", "SUPPORTED_APK_TOO_OLD", "SUPPORTED_INSTALLED"),
            com.google.ar.core.ArCoreApk.Availability.values().map { it.name }.toSet(),
        )
    }

    private class FakeArCore(private val name: String?, private val depth: Boolean = false, private val throws: Boolean = false) : ArCoreGateway {
        override fun availability(context: Context): String? = name
        override fun supportsDepth(context: Context): Boolean = if (throws) error("no session") else depth
    }

    @Test
    fun `the provider reads ARCore through the gateway, and a depth check that fails is no depth`() {
        val ctx = io.mockk.mockk<Context>(relaxed = true)
        assertEquals(DoorScanAvailability.READY, ArDoorScanProvider(FakeArCore("SUPPORTED_INSTALLED")).availability(ctx))
        assertTrue(ArDoorScanProvider(FakeArCore("SUPPORTED_INSTALLED", depth = true)).supportsDepth(ctx))
        assertFalse(ArDoorScanProvider(FakeArCore("SUPPORTED_INSTALLED", throws = true)).supportsDepth(ctx))
        assertEquals(DoorScanAvailability.UNSUPPORTED, ArDoorScanProvider(FakeArCore(null)).availability(ctx))
    }

    // ── Discovery (contract section 1) ───────────────────────────────────────

    @Test
    fun `the module registers its provider for ServiceLoader and under the known class name`() {
        val found = ServiceLoader.load(DoorScanProvider::class.java).toList()
        assertEquals(listOf(ArDoorScanProvider::class.java), found.map { it.javaClass })
        val byName = Class.forName(DoorScanProvider.IMPLEMENTATION).getDeclaredConstructor().newInstance()
        assertTrue(byName is ArDoorScanProvider)
    }
}
