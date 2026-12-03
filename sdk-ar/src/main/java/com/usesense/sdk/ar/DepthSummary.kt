package com.usesense.sdk.ar

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The depth summary at the door (spec 9.3 Door, 9.4 `depth`), from one
 * ARCore depth image (DEPTH16, millimetres; 0 means no value):
 *
 * - `door_distance_m`: the median depth in a small window at the image
 *   centre (where the person points at the door).
 * - `range_m`: the 95th minus the 5th percentile of all valid depths. The
 *   server's `depth_parallax` check reads it (1.5 m or more: not a flat
 *   surface near the camera).
 * - `planarity`: the share (0..1) of sampled points within [PLANE_TOLERANCE_M]
 *   of the least-squares plane through them, in camera space. A screen or a
 *   printed photo is close to 1; a street scene is low.
 *
 * Null values when there are too few valid samples.
 */
internal object DepthSummary {
    data class Summary(val doorDistanceM: Double?, val rangeM: Double?, val planarity: Double?)

    const val PLANE_TOLERANCE_M = 0.05
    const val MIN_SAMPLES = 50

    /** Depths beyond this are ARCore's far noise and are not used (ARCore's documented range is up to about 8 m). */
    const val MAX_DEPTH_MM = 8_000

    /**
     * [depthMm] is row-major, [width] by [height], [rowStride] values per row.
     * [fx], [fy], [cx], [cy] are the intrinsics in this image's pixels.
     */
    fun compute(
        depthMm: ShortArray,
        width: Int,
        height: Int,
        rowStride: Int,
        fx: Double,
        fy: Double,
        cx: Double,
        cy: Double,
        grid: Int = 40,
    ): Summary {
        fun at(x: Int, y: Int): Int = depthMm[y * rowStride + x].toInt() and 0xFFFF

        // Door distance: the centre window.
        val half = maxOf(1, minOf(width, height) / 20)
        val centre = ArrayList<Int>()
        for (y in (height / 2 - half).coerceAtLeast(0) until (height / 2 + half).coerceAtMost(height)) {
            for (x in (width / 2 - half).coerceAtLeast(0) until (width / 2 + half).coerceAtMost(width)) {
                val d = at(x, y)
                if (d in 1..MAX_DEPTH_MM) centre += d
            }
        }
        val door = if (centre.size >= 4) centre.sorted()[centre.size / 2] / 1000.0 else null

        // A grid of samples for the range and the plane fit.
        val xs = ArrayList<Double>()
        val ys = ArrayList<Double>()
        val zs = ArrayList<Double>()
        val stepX = maxOf(1, width / grid)
        val stepY = maxOf(1, height / grid)
        var y = stepY / 2
        while (y < height) {
            var x = stepX / 2
            while (x < width) {
                val d = at(x, y)
                if (d in 1..MAX_DEPTH_MM) {
                    val z = d / 1000.0
                    xs += (x - cx) * z / fx
                    ys += (y - cy) * z / fy
                    zs += z
                }
                x += stepX
            }
            y += stepY
        }
        if (zs.size < MIN_SAMPLES) return Summary(door, null, null)
        val sorted = zs.sorted()
        val range = sorted[(sorted.size * 95) / 100 - 1] - sorted[(sorted.size * 5) / 100]
        return Summary(door, range, planarity(xs, ys, zs))
    }

    /**
     * `range_m` without depth (contract section 4, mode `none`): the distance
     * between the nearest and the farthest tracked plane or feature point
     * from the camera at the door keyframe; null when fewer than two.
     */
    fun featureRange(camera: DoubleArray, points: List<DoubleArray>): Double? {
        if (points.size < 2) return null
        var lo = Double.MAX_VALUE
        var hi = 0.0
        for (p in points) {
            val d = sqrt((p[0] - camera[0]) * (p[0] - camera[0]) + (p[1] - camera[1]) * (p[1] - camera[1]) + (p[2] - camera[2]) * (p[2] - camera[2]))
            if (!d.isFinite()) continue
            if (d < lo) lo = d
            if (d > hi) hi = d
        }
        return if (lo == Double.MAX_VALUE) null else hi - lo
    }

    /**
     * Fits z = a x + b y + c by least squares and returns the share of points
     * within [PLANE_TOLERANCE_M] of the plane (measured along its normal).
     */
    fun planarity(xs: List<Double>, ys: List<Double>, zs: List<Double>): Double? {
        val n = zs.size
        if (n < 3) return null
        var sxx = 0.0; var sxy = 0.0; var sx = 0.0; var syy = 0.0; var sy = 0.0
        var sxz = 0.0; var syz = 0.0; var sz = 0.0
        for (i in 0 until n) {
            val x = xs[i]; val y = ys[i]; val z = zs[i]
            sxx += x * x; sxy += x * y; sx += x; syy += y * y; sy += y
            sxz += x * z; syz += y * z; sz += z
        }
        // Normal equations [[sxx sxy sx][sxy syy sy][sx sy n]] [a b c] = [sxz syz sz].
        val m = arrayOf(
            doubleArrayOf(sxx, sxy, sx, sxz),
            doubleArrayOf(sxy, syy, sy, syz),
            doubleArrayOf(sx, sy, n.toDouble(), sz),
        )
        val sol = solve3(m) ?: return null
        val (a, b, c) = Triple(sol[0], sol[1], sol[2])
        val norm = sqrt(a * a + b * b + 1)
        var inside = 0
        for (i in 0 until n) {
            val dist = abs(a * xs[i] + b * ys[i] + c - zs[i]) / norm
            if (dist <= PLANE_TOLERANCE_M) inside++
        }
        return inside.toDouble() / n
    }

    private fun solve3(m: Array<DoubleArray>): DoubleArray? {
        for (col in 0 until 3) {
            var pivot = col
            for (r in col + 1 until 3) if (abs(m[r][col]) > abs(m[pivot][col])) pivot = r
            if (abs(m[pivot][col]) < 1e-12) return null
            val tmp = m[col]; m[col] = m[pivot]; m[pivot] = tmp
            for (r in 0 until 3) {
                if (r == col) continue
                val f = m[r][col] / m[col][col]
                for (k in col until 4) m[r][k] -= f * m[col][k]
            }
        }
        return DoubleArray(3) { m[it][3] / m[it][it] }
    }
}
