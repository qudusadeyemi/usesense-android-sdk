package com.usesense.sdk.ar

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * What one scan recorded on the device, in the AR session's own world frame
 * (ARCore: y up, gravity aligned, heading arbitrary). Times are milliseconds
 * from the Start tap, on the monotonic clock. This is the module's own file
 * format between the scan screen and [DoorScanPayload]; it never leaves the
 * phone.
 */
internal data class ScanRecording(
    /** Wall time of the Start tap, UTC milliseconds (`started_at`). */
    val startedAtMs: Long,
    val durationMs: Long,
    /** `scan_depth` or `scan`. */
    val capability: String,
    val poses: List<Pose>,
    val gps: List<Fix>,
    val heading: List<Heading>,
    val pressure: List<Pressure>,
    val planes: Planes,
    val door: Door,
    val depth: Depth,
    /** Keyframe times by role (`start`, `mid`, `door`). */
    val keyframeTimes: Map<String, Long>,
    val pathLengthM: Double,
    /** The phone, for the per-model switch (DR-7). */
    val device: Device,
) {
    /** `device`: the platform is always `android`; [os] is `Android <release>`. */
    data class Device(val manufacturer: String, val model: String, val os: String) {
        companion object {
            fun current(): Device = Device(
                android.os.Build.MANUFACTURER.orEmpty(),
                android.os.Build.MODEL.orEmpty(),
                "Android ${android.os.Build.VERSION.RELEASE.orEmpty()}".trim(),
            )
        }
    }

    /** A camera pose: position [p] (x, y, z) and orientation [q] (x, y, z, w). */
    data class Pose(val t: Long, val p: DoubleArray, val q: DoubleArray, val tracking: String, val features: Int)

    /** A location fix; a mocked one keeps no position ([lat] and [lng] null). */
    data class Fix(val t: Long, val lat: Double?, val lng: Double?, val accM: Double?, val provider: String, val mock: Boolean)

    /** A compass heading of the camera, and the camera's yaw in the AR frame at the same moment (for the alignment). */
    data class Heading(val t: Long, val deg: Double, val accDeg: Double?, val worldYawDeg: Double?)

    data class Pressure(val t: Long, val hpa: Double)

    data class Planes(val horizontal: Int, val vertical: Int, val groundY: Double?)

    data class Door(val p: DoubleArray, val planeNormal: DoubleArray?, val source: String)

    data class Depth(val mode: String, val doorDistanceM: Double?, val rangeM: Double?, val planarity: Double?)

    fun toJson(): JSONObject = JSONObject()
        .put("started_at_ms", startedAtMs)
        .put("duration_ms", durationMs)
        .put("capability", capability)
        .put("poses", JSONArray().apply { poses.forEach { put(JSONArray().put(it.t).put(arr(it.p)).put(arr(it.q)).put(it.tracking).put(it.features)) } })
        .put(
            "gps",
            JSONArray().apply {
                gps.forEach {
                    put(
                        JSONObject().put("t", it.t).put("lat", it.lat ?: JSONObject.NULL).put("lng", it.lng ?: JSONObject.NULL)
                            .put("acc", it.accM ?: JSONObject.NULL).put("provider", it.provider).put("mock", it.mock),
                    )
                }
            },
        )
        .put(
            "heading",
            JSONArray().apply {
                heading.forEach {
                    put(JSONObject().put("t", it.t).put("deg", it.deg).put("acc", it.accDeg ?: JSONObject.NULL).put("yaw", it.worldYawDeg ?: JSONObject.NULL))
                }
            },
        )
        .put("pressure", JSONArray().apply { pressure.forEach { put(JSONArray().put(it.t).put(it.hpa)) } })
        .put("planes", JSONObject().put("h", planes.horizontal).put("v", planes.vertical).put("ground_y", planes.groundY ?: JSONObject.NULL))
        .put("door", JSONObject().put("p", arr(door.p)).put("n", door.planeNormal?.let(::arr) ?: JSONObject.NULL).put("source", door.source))
        .put(
            "depth",
            JSONObject().put("mode", depth.mode).put("door", depth.doorDistanceM ?: JSONObject.NULL)
                .put("range", depth.rangeM ?: JSONObject.NULL).put("planarity", depth.planarity ?: JSONObject.NULL),
        )
        .put("keyframes", JSONObject().apply { keyframeTimes.forEach { (k, v) -> put(k, v) } })
        .put("path_length_m", pathLengthM)
        .put("device", JSONObject().put("manufacturer", device.manufacturer).put("model", device.model).put("os", device.os))

    fun write(file: File) {
        file.writeText(toJson().toString(), Charsets.UTF_8)
    }

    companion object {
        private fun arr(v: DoubleArray) = JSONArray().apply { v.forEach { put(it) } }
        private fun doubles(a: JSONArray) = DoubleArray(a.length()) { a.getDouble(it) }
        private fun JSONObject.dbl(k: String): Double? = if (isNull(k) || !has(k)) null else getDouble(k)

        fun read(file: File): ScanRecording = fromJson(JSONObject(file.readText(Charsets.UTF_8)))

        fun fromJson(o: JSONObject): ScanRecording {
            val poses = o.getJSONArray("poses").let { a ->
                (0 until a.length()).map { i ->
                    val e = a.getJSONArray(i)
                    Pose(e.getLong(0), doubles(e.getJSONArray(1)), doubles(e.getJSONArray(2)), e.getString(3), e.getInt(4))
                }
            }
            val gps = o.getJSONArray("gps").let { a ->
                (0 until a.length()).map { i ->
                    val e = a.getJSONObject(i)
                    Fix(e.getLong("t"), e.dbl("lat"), e.dbl("lng"), e.dbl("acc"), e.getString("provider"), e.getBoolean("mock"))
                }
            }
            val heading = o.getJSONArray("heading").let { a ->
                (0 until a.length()).map { i ->
                    val e = a.getJSONObject(i)
                    Heading(e.getLong("t"), e.getDouble("deg"), e.dbl("acc"), e.dbl("yaw"))
                }
            }
            val pressure = o.getJSONArray("pressure").let { a ->
                (0 until a.length()).map { i -> a.getJSONArray(i).let { Pressure(it.getLong(0), it.getDouble(1)) } }
            }
            val pl = o.getJSONObject("planes")
            val d = o.getJSONObject("door")
            val dp = o.getJSONObject("depth")
            val kf = o.getJSONObject("keyframes")
            return ScanRecording(
                startedAtMs = o.getLong("started_at_ms"),
                durationMs = o.getLong("duration_ms"),
                capability = o.getString("capability"),
                poses = poses,
                gps = gps,
                heading = heading,
                pressure = pressure,
                planes = Planes(pl.getInt("h"), pl.getInt("v"), pl.dbl("ground_y")),
                door = Door(doubles(d.getJSONArray("p")), if (d.isNull("n")) null else doubles(d.getJSONArray("n")), d.getString("source")),
                depth = Depth(dp.getString("mode"), dp.dbl("door"), dp.dbl("range"), dp.dbl("planarity")),
                keyframeTimes = kf.keys().asSequence().associateWith { kf.getLong(it) },
                pathLengthM = o.getDouble("path_length_m"),
                device = o.getJSONObject("device").let { Device(it.getString("manufacturer"), it.getString("model"), it.getString("os")) },
            )
        }
    }
}
