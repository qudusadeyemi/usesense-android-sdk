package com.usesense.sdk.ar

import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * The scan answer's payload text (haa-phase2b-contract.md section 4, spec
 * 9.4), written by hand so the text is exactly the same every time it is
 * built from the same recording: fields in the contract's order, no
 * exponents, coordinates (x, y, z, quaternions, lat, lng) to 6 decimals,
 * accuracies to 1 decimal, other metres to 3, pressure to 2. A number is
 * written with its trailing zeros dropped (`3.1`, `0`, `-17.6`).
 *
 * The world frame: ARCore aligns y with gravity but leaves the heading
 * arbitrary. When compass samples with an accuracy of 30 degrees or better
 * were taken while the camera was tracked, the poses, the door point and the
 * door plane normal are turned about y so that -z points north and +x east
 * (ARKit's `gravityAndHeading` convention) and `world_alignment` is
 * `gravity_and_heading`; otherwise the frame is left as ARCore made it and
 * `world_alignment` is `gravity`.
 */
internal object DoorScanPayload {
    const val MAX_POSES = 1_500
    const val MAX_GPS = 150

    /** A compass sample counts for the alignment only when its accuracy is at least this good. */
    const val ALIGN_MAX_ACC_DEG = 30.0

    fun build(rec: ScanRecording, scanId: String, retry: Int, documentIds: Map<String, String>): String {
        require(documentIds.keys.containsAll(ROLES)) { "three keyframes are required" }
        val offset = headingOffsetDeg(rec.heading)
        val rot = offset?.let { Math.toRadians(it) }
        val w = Json()
        w.obj {
            field("kind") { str("door_scan") }
            field("version") { raw("1") }
            field("scan_id") { str(scanId) }
            field("capability") { str(rec.capability) }
            field("started_at") { str(iso(rec.startedAtMs)) }
            field("duration_ms") { raw(rec.durationMs.toString()) }
            field("world_alignment") { str(if (rot != null) "gravity_and_heading" else "gravity") }
            field("poses") {
                arr(rec.poses.take(MAX_POSES)) { p ->
                    val pos = rotateVec(p.p, rot)
                    val q = rotateQuat(p.q, rot)
                    obj {
                        field("t") { raw(p.t.toString()) }
                        field("p") { nums(pos, 6) }
                        field("q") { nums(q, 6) }
                        field("tracking") { str(p.tracking) }
                        field("features") { raw(p.features.toString()) }
                    }
                }
            }
            field("gps") {
                // A true fix without an accuracy is refused by the server: never sent.
                arr(rec.gps.filter { SensorAccuracy.keepsFix(it.mock, it.accM) }.take(MAX_GPS)) { f ->
                    obj {
                        field("t") { raw(f.t.toString()) }
                        // A mocked fix carries no position (contract section 4).
                        if (!f.mock && f.lat != null && f.lng != null) {
                            field("lat") { num(f.lat, 6) }
                            field("lng") { num(f.lng, 6) }
                        }
                        field("acc_m") { numOrNull(f.accM, 1) }
                        field("provider") { str(f.provider) }
                        field("mock") { raw(f.mock.toString()) }
                    }
                }
            }
            field("heading") {
                // Likewise a heading sample without a compass accuracy.
                arr(rec.heading.filter { SensorAccuracy.keepsHeading(it.accDeg) }) { h ->
                    obj {
                        field("t") { raw(h.t.toString()) }
                        field("deg") { num(h.deg, 1) }
                        field("acc_deg") { num(h.accDeg!!, 1) }
                    }
                }
            }
            field("pressure") {
                arr(rec.pressure) { p ->
                    obj {
                        field("t") { raw(p.t.toString()) }
                        field("hpa") { num(p.hpa, 2) }
                    }
                }
            }
            field("planes") {
                obj {
                    field("horizontal") { raw(rec.planes.horizontal.toString()) }
                    field("vertical") { raw(rec.planes.vertical.toString()) }
                    field("ground_y") { numOrNull(rec.planes.groundY, 3) }
                }
            }
            field("door") {
                obj {
                    field("p") { nums(rotateVec(rec.door.p, rot), 6) }
                    field("plane_normal") { val n = rec.door.planeNormal; if (n == null) raw("null") else nums(rotateVec(n, rot), 6) }
                    field("source") { str(rec.door.source) }
                }
            }
            field("depth") {
                obj {
                    field("mode") { str(rec.depth.mode) }
                    field("door_distance_m") { numOrNull(rec.depth.doorDistanceM, 3) }
                    field("range_m") { numOrNull(rec.depth.rangeM, 3) }
                    field("planarity") { numOrNull(rec.depth.planarity, 3) }
                }
            }
            field("keyframes") {
                arr(ROLES) { role ->
                    obj {
                        field("role") { str(role) }
                        field("t") { raw((rec.keyframeTimes[role] ?: 0L).toString()) }
                        field("document_id") { str(documentIds.getValue(role)) }
                    }
                }
            }
            field("path_length_m") { num(rec.pathLengthM, 3) }
            field("retry") { raw(retry.coerceIn(0, 2).toString()) }
            field("device") {
                obj {
                    field("platform") { str("android") }
                    field("manufacturer") { str(rec.device.manufacturer) }
                    field("model") { str(rec.device.model) }
                    field("os") { str(rec.device.os) }
                }
            }
        }
        return w.toString()
    }

    val ROLES = listOf("start", "mid", "door")

    // ── World alignment ──────────────────────────────────────────────────────

    /**
     * The angle (degrees) to turn the ARCore frame about y so a camera yaw
     * reads as its compass heading: the circular mean of `deg - worldYaw` over
     * the samples with both and an accuracy of [ALIGN_MAX_ACC_DEG] or better.
     * Null with none.
     */
    fun headingOffsetDeg(samples: List<ScanRecording.Heading>): Double? {
        var s = 0.0
        var c = 0.0
        var n = 0
        for (h in samples) {
            val yaw = h.worldYawDeg ?: continue
            val acc = h.accDeg ?: continue
            if (acc > ALIGN_MAX_ACC_DEG || !h.deg.isFinite() || !yaw.isFinite()) continue
            val d = Math.toRadians(h.deg - yaw)
            s += sin(d)
            c += cos(d)
            n++
        }
        if (n == 0 || (s == 0.0 && c == 0.0)) return null
        return Math.toDegrees(atan2(s, c))
    }

    /**
     * The yaw of a direction in the AR frame, as a compass bearing: 0 along
     * -z, 90 along +x. Used with the camera's forward vector (-z of the camera).
     */
    fun yawDeg(x: Double, z: Double): Double = Math.toDegrees(atan2(x, -z))

    /** The camera's forward (-z) as a yaw, from its orientation quaternion (x, y, z, w). */
    fun cameraYawDeg(q: DoubleArray): Double {
        val f = rotate(q, doubleArrayOf(0.0, 0.0, -1.0))
        return yawDeg(f[0], f[2])
    }

    /** Turns [v] so its yaw grows by [a] radians (about y); unchanged when [a] is null. */
    fun rotateVec(v: DoubleArray, a: Double?): DoubleArray {
        if (a == null) return v
        val ca = cos(a)
        val sa = sin(a)
        return doubleArrayOf(v[0] * ca - v[2] * sa, v[1], v[2] * ca + v[0] * sa)
    }

    /** The same turn applied to an orientation: q' = r * q with r about y by -a. */
    fun rotateQuat(q: DoubleArray, a: Double?): DoubleArray {
        if (a == null) return q
        val ry = sin(-a / 2)
        val rw = cos(-a / 2)
        val (x, y, z, w) = listOf(q[0], q[1], q[2], q[3])
        return doubleArrayOf(
            rw * x + ry * z,
            rw * y + ry * w,
            rw * z - ry * x,
            rw * w - ry * y,
        )
    }

    /** [v] turned by the unit quaternion [q] (x, y, z, w). */
    fun rotate(q: DoubleArray, v: DoubleArray): DoubleArray {
        val (qx, qy, qz, qw) = listOf(q[0], q[1], q[2], q[3])
        // t = 2 * cross(q.xyz, v); v' = v + w * t + cross(q.xyz, t)
        val tx = 2 * (qy * v[2] - qz * v[1])
        val ty = 2 * (qz * v[0] - qx * v[2])
        val tz = 2 * (qx * v[1] - qy * v[0])
        return doubleArrayOf(
            v[0] + qw * tx + (qy * tz - qz * ty),
            v[1] + qw * ty + (qz * tx - qx * tz),
            v[2] + qw * tz + (qx * ty - qy * tx),
        )
    }

    // ── Text ─────────────────────────────────────────────────────────────────

    fun iso(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))

    /** [v] rounded half up to [scale] decimals, without trailing zeros or an exponent. */
    fun fmt(v: Double, scale: Int): String {
        if (!v.isFinite()) return "null"
        val bd = BigDecimal.valueOf(v).setScale(scale, RoundingMode.HALF_UP).stripTrailingZeros()
        val s = if (bd.signum() == 0) "0" else bd.toPlainString()
        return s
    }

    /** A small writer for the payload: no reflection, fixed order. */
    class Json {
        private val sb = StringBuilder()
        private val first = ArrayDeque<Boolean>()

        fun obj(body: Json.() -> Unit) {
            sb.append('{')
            first.addLast(true)
            body()
            first.removeLast()
            sb.append('}')
        }

        fun field(name: String, value: Json.() -> Unit) {
            comma()
            quote(name)
            sb.append(':')
            value()
        }

        fun <T> arr(items: List<T>, each: Json.(T) -> Unit) {
            sb.append('[')
            items.forEachIndexed { i, it ->
                if (i > 0) sb.append(',')
                each(it)
            }
            sb.append(']')
        }

        fun nums(v: DoubleArray, scale: Int) {
            sb.append('[')
            v.forEachIndexed { i, d ->
                if (i > 0) sb.append(',')
                sb.append(fmt(d, scale))
            }
            sb.append(']')
        }

        fun num(v: Double, scale: Int) {
            sb.append(fmt(v, scale))
        }

        fun numOrNull(v: Double?, scale: Int) {
            sb.append(if (v == null) "null" else fmt(v, scale))
        }

        fun str(v: String) = quote(v)

        fun raw(v: String) {
            sb.append(v)
        }

        private fun comma() {
            if (first.last()) {
                first.removeLast()
                first.addLast(false)
            } else {
                sb.append(',')
            }
        }

        private fun quote(v: String) {
            sb.append('"')
            for (ch in v) {
                when {
                    ch == '"' -> sb.append("\\\"")
                    ch == '\\' -> sb.append("\\\\")
                    ch < ' ' -> sb.append(String.format(Locale.ROOT, "\\u%04x", ch.code))
                    else -> sb.append(ch)
                }
            }
            sb.append('"')
        }

        override fun toString(): String = sb.toString()
    }
}
