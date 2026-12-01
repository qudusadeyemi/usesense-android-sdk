package com.usesense.sdk.ar

import kotlin.math.hypot

/**
 * The scan's bookkeeping, free of ARCore so it runs on the JVM (spec 9.3):
 * poses at 10 Hz with their tracking state and feature count, fixes at 1 Hz,
 * headings and pressure; the walked path; the speed for "Slow down"; how long
 * tracking has been lost; the limits (DR-8); and where keyframe 2 is taken.
 *
 * Every time is milliseconds from the Start tap on the monotonic clock. Not
 * thread safe: the scan screen calls it under one lock.
 */
internal class ScanRecorder(private val limits: Limits) {
    /** DR-8, from the action's scan block. */
    data class Limits(val minPathM: Double, val maxPathM: Double, val minDurationMs: Long, val maxDurationMs: Long)

    enum class Verdict { OK, TOO_SHORT, TOO_LONG }

    val poses = ArrayList<ScanRecording.Pose>()
    val gps = ArrayList<ScanRecording.Fix>()
    val heading = ArrayList<ScanRecording.Heading>()
    val pressure = ArrayList<ScanRecording.Pressure>()

    var pathM = 0.0
        private set

    private var lastTracked: ScanRecording.Pose? = null
    private var lostSinceMs: Long? = null
    private var lastPoseT = Long.MIN_VALUE
    private var lastGpsT = Long.MIN_VALUE
    private var lastHeadingT = Long.MIN_VALUE
    private var lastPressureT = Long.MIN_VALUE

    val mid = MidpointPicker()

    /** True when a pose at [t] is due (10 Hz). */
    fun poseDue(t: Long): Boolean = t >= 0 && (lastPoseT == Long.MIN_VALUE || t - lastPoseT >= POSE_INTERVAL_MS)

    /**
     * Adds a pose. Only steps between two `normal` poses add to the path, and
     * only their horizontal part: height jitter and lost stretches never
     * count (the progress bar pauses while tracking is lost).
     */
    fun addPose(pose: ScanRecording.Pose) {
        if (pose.t < 0 || poses.size >= DoorScanPayload.MAX_POSES) return
        lastPoseT = pose.t
        poses += pose
        if (pose.tracking == NORMAL) {
            lostSinceMs = null
            val prev = lastTracked
            if (prev != null) pathM += hypot(pose.p[0] - prev.p[0], pose.p[2] - prev.p[2])
            lastTracked = pose
        } else {
            // ARCore has no pose while tracking is paused, limited or lost: either way the path waits.
            if (lostSinceMs == null) lostSinceMs = pose.t
            // A gap in tracking breaks the path: the next tracked pose starts a new segment.
            lastTracked = null
        }
    }

    /** How long tracking has been missing (limited or lost) at [t]; 0 while tracked. */
    fun lostForMs(t: Long): Long = lostSinceMs?.let { (t - it).coerceAtLeast(0) } ?: 0

    /** Spec 9.3: after this long lost, restart or photos. */
    fun lostTooLong(t: Long): Boolean = lostForMs(t) >= LOST_LIMIT_MS

    /**
     * The walking speed over the last second, m/s (horizontal, tracked poses
     * only); 0 with too little to tell.
     */
    fun speed(): Double {
        val tracked = poses.asReversed().asSequence().takeWhile { it.tracking == NORMAL }.toList()
        if (tracked.size < 2) return 0.0
        val last = tracked.first()
        val first = tracked.lastOrNull { last.t - it.t >= SPEED_WINDOW_MS } ?: tracked.last()
        val dt = (last.t - first.t) / 1000.0
        if (dt <= 0.2) return 0.0
        var d = 0.0
        val window = tracked.filter { it.t >= first.t }.asReversed()
        for (i in 1 until window.size) d += hypot(window[i].p[0] - window[i - 1].p[0], window[i].p[2] - window[i - 1].p[2])
        return d / dt
    }

    fun tooFast(): Boolean = speed() > SLOW_DOWN_MPS

    /** 1 Hz; [fix] with t < 0 (before Start), beyond the cap, or true without an accuracy is dropped. */
    fun addFix(fix: ScanRecording.Fix): Boolean {
        // The server refuses a true fix without an accuracy (contract section 4).
        if (!SensorAccuracy.keepsFix(fix.mock, fix.accM)) return false
        if (fix.t < 0 || gps.size >= DoorScanPayload.MAX_GPS) return false
        if (lastGpsT != Long.MIN_VALUE && fix.t - lastGpsT < SENSOR_INTERVAL_MS - 100) return false
        lastGpsT = fix.t
        gps += fix
        return true
    }

    fun addHeading(h: ScanRecording.Heading): Boolean {
        // The server refuses a heading sample without an accuracy (contract section 4).
        if (!SensorAccuracy.keepsHeading(h.accDeg)) return false
        if (h.t < 0 || heading.size >= MAX_SENSOR_SAMPLES) return false
        if (lastHeadingT != Long.MIN_VALUE && h.t - lastHeadingT < SENSOR_INTERVAL_MS) return false
        lastHeadingT = h.t
        heading += h
        return true
    }

    fun addPressure(p: ScanRecording.Pressure): Boolean {
        if (p.t < 0 || pressure.size >= MAX_SENSOR_SAMPLES) return false
        if (lastPressureT != Long.MIN_VALUE && p.t - lastPressureT < SENSOR_INTERVAL_MS) return false
        lastPressureT = p.t
        pressure += p
        return true
    }

    /** DR-8 at [durationMs]: within, too short (the door tap waits) or too long (discarded). */
    fun verdict(durationMs: Long): Verdict = when {
        pathM > limits.maxPathM || durationMs > limits.maxDurationMs -> Verdict.TOO_LONG
        pathM < limits.minPathM || durationMs < limits.minDurationMs -> Verdict.TOO_SHORT
        else -> Verdict.OK
    }

    /** The progress bar, 0..1: the lesser of path and time against their minimums. */
    fun progress(durationMs: Long): Double {
        val byPath = if (limits.minPathM <= 0) 1.0 else pathM / limits.minPathM
        val byTime = if (limits.minDurationMs <= 0) 1.0 else durationMs.toDouble() / limits.minDurationMs
        return minOf(byPath, byTime).coerceIn(0.0, 1.0)
    }

    companion object {
        const val NORMAL = "normal"
        const val LIMITED = "limited"
        const val LOST = "lost"

        const val POSE_INTERVAL_MS = 100L
        const val SENSOR_INTERVAL_MS = 1_000L
        const val SPEED_WINDOW_MS = 1_000L
        const val SLOW_DOWN_MPS = 1.5
        const val LOST_LIMIT_MS = 10_000L
        const val MAX_SENSOR_SAMPLES = 150

        fun limitsOf(minPathM: Double, maxPathM: Double, minDurationS: Int, maxDurationS: Int) =
            Limits(minPathM, maxPathM, minDurationS * 1000L, maxDurationS * 1000L)
    }
}

/**
 * Keyframe 2 (spec 9.3): the frame at the midpoint of the walked path, once
 * 5 m have been walked. The final midpoint is only known at the door, so a
 * candidate frame is kept every [stepM] of path; when more than [maxKept]
 * are held, every other one is dropped and the step doubles. At the door the
 * candidate nearest half the path is used.
 */
internal class MidpointPicker(private var stepM: Double = 1.0, private val maxKept: Int = 16) {
    data class Candidate(val id: Int, val pathM: Double, val t: Long)

    private val kept = ArrayList<Candidate>()
    private var nextAtM = 0.0
    private var nextId = 0

    /** True when a candidate frame should be taken at [pathM]. */
    fun due(pathM: Double): Boolean = pathM >= nextAtM

    /** Records a taken candidate; returns the ids dropped (their files may be deleted). */
    fun add(pathM: Double, t: Long): Pair<Candidate, List<Int>> {
        val c = Candidate(nextId++, pathM, t)
        kept += c
        nextAtM = pathM + stepM
        val dropped = ArrayList<Int>()
        if (kept.size > maxKept) {
            val keep = kept.filterIndexed { i, _ -> i % 2 == 0 }
            dropped += kept.filterIndexed { i, _ -> i % 2 == 1 }.map { it.id }
            kept.clear()
            kept += keep
            stepM *= 2
            nextAtM = kept.last().pathM + stepM
        }
        return c to dropped
    }

    /** The candidate nearest half of [totalM], or null when under [minPathM] or none was taken. */
    fun pick(totalM: Double, minPathM: Double = 5.0): Candidate? {
        if (totalM < minPathM || kept.isEmpty()) return null
        return kept.minByOrNull { kotlin.math.abs(it.pathM - totalM / 2) }
    }

    fun all(): List<Candidate> = kept.toList()
}
