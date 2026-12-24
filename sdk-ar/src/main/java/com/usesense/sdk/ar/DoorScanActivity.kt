package com.usesense.sdk.ar

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.location.Location
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.ar.core.ArCoreApk
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.UnavailableUserDeclinedInstallationException
import com.usesense.sdk.door.DoorScanRequest
import com.usesense.sdk.door.DoorScanResult
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * The door scan (spec 9.3, contract section 3) on ARCore. The core SDK's
 * screen has already explained the scan, recorded the `address.door_capture`
 * consent and asked for the camera and location; this screen runs Start,
 * Walking (with its guidance), Door and Review, then hands back a recording
 * and three keyframes ([DoorScanResult]). It runs only in the foreground
 * with the screen on: leaving the app stops and discards the scan (DR-10).
 * Outside the limits (DR-8) the scan is discarded and photos are offered.
 */
class DoorScanActivity : ComponentActivity(), GLSurfaceView.Renderer {
    private enum class Stage { INSTALLING, STARTING, READY, WALKING, LOST, REVIEW, INTERRUPTED }

    private lateinit var request: DoorScanRequest
    private lateinit var dir: File

    private var session: Session? = null
    private var installRequested = false
    private var depthEnabled = false
    private var sensorRotation = 90

    /** The display's `Surface.ROTATION_*`, read on the UI thread; the GL thread applies it to the session when it changes. */
    @Volatile private var displayRotation = android.view.Surface.ROTATION_0
    @Volatile private var geometryChanged = true

    private val renderer = BackgroundRenderer()
    private lateinit var glView: GLSurfaceView
    private var viewportW = 0
    private var viewportH = 0

    private val lock = Any()
    @Volatile private var stage = Stage.STARTING
    @Volatile private var recorder: ScanRecorder? = null
    private var startElapsedMs = 0L
    private var startedAtWallMs = 0L

    /** Asked from the UI, done on the GL thread with the next frame. */
    @Volatile private var startRequested = false
    @Volatile private var doorRequested = false

    @Volatile private var latestYawDeg: Double? = null
    @Volatile private var lastTrueFix: Location? = null

    /** The rotation vector's last accuracy status (onAccuracyChanged); null until it reports one. */
    @Volatile private var compassStatus: Int? = null

    private val encoder = Executors.newSingleThreadExecutor()

    /** Keyframes and keyframe 2 candidates: shared by the GL and UI threads, under its own lock. */
    private val store = KeyframeStore(encoder)
    @Volatile private var recording: ScanRecording? = null

    // UI
    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var distance: TextView
    private lateinit var progress: ProgressBar
    private lateinit var primary: Button
    private lateinit var secondary: Button
    private lateinit var thumbs: LinearLayout
    private var lastUiMs = 0L

    // Sensors and location
    private val sensors by lazy { getSystemService(Context.SENSOR_SERVICE) as SensorManager }
    private val fused by lazy { LocationServices.getFusedLocationProviderClient(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        request = DoorScanRequest.fromIntent(intent)
        // Portrait, as the manifest also says; the real rotation is still read (some screens ignore this).
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            fallback(DoorScanResult.FALLBACK_UNAVAILABLE)
            return
        }
        dir = File(cacheDir, "usesense/door-scan/${UUID.randomUUID()}").apply { mkdirs() }
        buildUi()
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = cancel()
            },
        )
        stage = if (request.install) Stage.INSTALLING else Stage.STARTING
        render()
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing) return
        if (session == null && !openSession()) return
        try {
            session?.resume()
        } catch (_: Throwable) {
            fallback(DoorScanResult.FALLBACK_UNAVAILABLE)
            return
        }
        readDisplayRotation()
        glView.onResume()
        startSensors()
        if (stage == Stage.INSTALLING || stage == Stage.STARTING) stage = Stage.READY
        render()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        readDisplayRotation()
    }

    private fun readDisplayRotation() {
        val r = runCatching {
            if (Build.VERSION.SDK_INT >= 30) display?.rotation else @Suppress("DEPRECATION") windowManager.defaultDisplay.rotation
        }.getOrNull() ?: android.view.Surface.ROTATION_0
        if (r != displayRotation) {
            displayRotation = r
            geometryChanged = true
        }
    }

    override fun onPause() {
        super.onPause()
        if (::glView.isInitialized) glView.onPause()
        session?.pause()
        stopSensors()
        // DR-10: the scan runs only in the foreground. Leaving the app discards it.
        if (stage == Stage.WALKING || stage == Stage.LOST) interrupt()
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { session?.close() }
        session = null
        // Anything not handed back stays on the phone no longer: after the JPEGs still being written.
        if (isFinishing && recording == null && ::dir.isInitialized) {
            val d = dir
            runCatching { encoder.execute { d.deleteRecursively() } }
        }
        // Queued deletions still run; nothing new is taken.
        encoder.shutdown()
    }

    // ── Session ───────────────────────────────────────────────────────────────

    /** Installs ARCore when the core asked for the one offer, then opens the session. False when it cannot (or is waiting for the install). */
    private fun openSession(): Boolean {
        try {
            if (request.install) {
                when (ArCoreApk.getInstance().requestInstall(this, !installRequested)) {
                    ArCoreApk.InstallStatus.INSTALL_REQUESTED -> {
                        installRequested = true
                        return false
                    }
                    ArCoreApk.InstallStatus.INSTALLED -> Unit
                    else -> Unit
                }
            } else if (ArDoorScanProvider.mapAvailability(ArCoreGateway.Real.availability(this)) != com.usesense.sdk.door.DoorScanAvailability.READY) {
                fallback(DoorScanResult.FALLBACK_UNAVAILABLE)
                return false
            }
            val s = Session(this)
            val config = Config(s).apply {
                planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                focusMode = Config.FocusMode.AUTO
                lightEstimationMode = Config.LightEstimationMode.DISABLED
            }
            depthEnabled = s.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
            if (depthEnabled) config.depthMode = Config.DepthMode.AUTOMATIC
            chooseCameraConfig(s)
            s.configure(config)
            sensorRotation = sensorOrientation(s.cameraConfig)
            session = s
            return true
        } catch (_: UnavailableUserDeclinedInstallationException) {
            fallback(DoorScanResult.FALLBACK_INSTALL)
        } catch (_: com.google.ar.core.exceptions.UnavailableException) {
            fallback(if (request.install) DoorScanResult.FALLBACK_INSTALL else DoorScanResult.FALLBACK_UNAVAILABLE)
        } catch (_: Throwable) {
            fallback(DoorScanResult.FALLBACK_UNAVAILABLE)
        }
        return false
    }

    /** A CPU image of at least 960 px on the long edge where the phone offers one (the keyframe size), else the largest. */
    private fun chooseCameraConfig(s: Session) {
        val configs = runCatching { s.getSupportedCameraConfigs(CameraConfigFilter(s).setFacingDirection(CameraConfig.FacingDirection.BACK)) }.getOrNull()
            ?: return
        if (configs.isEmpty()) return
        val big = configs.filter { maxOf(it.imageSize.width, it.imageSize.height) >= KeyframeEncoder.MAX_EDGE }
        val pick = big.minByOrNull { it.imageSize.width * it.imageSize.height } ?: configs.maxByOrNull { it.imageSize.width * it.imageSize.height }
        pick?.let { runCatching { s.cameraConfig = it } }
    }

    private fun sensorOrientation(config: CameraConfig): Int = runCatching {
        (getSystemService(Context.CAMERA_SERVICE) as CameraManager).getCameraCharacteristics(config.cameraId).get(CameraCharacteristics.SENSOR_ORIENTATION)
    }.getOrNull() ?: 90

    // ── GL thread ─────────────────────────────────────────────────────────────

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        renderer.create()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportW = width
        viewportH = height
        GLES20.glViewport(0, 0, width, height)
        geometryChanged = true
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val s = session ?: return
        if (geometryChanged && viewportW > 0 && viewportH > 0) {
            // The real display rotation: the camera image, the hit test and the poses follow it.
            geometryChanged = false
            s.setDisplayGeometry(displayRotation, viewportW, viewportH)
        }
        val frame = try {
            s.setCameraTextureName(renderer.textureId)
            s.update()
        } catch (_: Throwable) {
            return
        }
        renderer.draw(frame)
        try {
            onFrame(s, frame)
        } catch (_: Throwable) {
            // A frame that could not be read is skipped; the next one is tried.
        }
    }

    private fun now(): Long = SystemClock.elapsedRealtime() - startElapsedMs

    private fun onFrame(s: Session, frame: Frame) {
        // The scan this frame belongs to: read before the recorder, so a frame of a discarded scan is refused.
        val gen = store.generation()
        val camera = frame.camera
        val tracking = when (camera.trackingState) {
            TrackingState.TRACKING -> ScanRecorder.NORMAL
            TrackingState.PAUSED -> when (camera.trackingFailureReason) {
                TrackingFailureReason.EXCESSIVE_MOTION, TrackingFailureReason.INSUFFICIENT_FEATURES, TrackingFailureReason.INSUFFICIENT_LIGHT -> ScanRecorder.LIMITED
                else -> ScanRecorder.LOST
            }
            else -> ScanRecorder.LOST
        }
        val pose = camera.displayOrientedPose
        if (tracking == ScanRecorder.NORMAL) {
            latestYawDeg = DoorScanPayload.cameraYawDeg(doubleArrayOf(pose.qx().toDouble(), pose.qy().toDouble(), pose.qz().toDouble(), pose.qw().toDouble()))
        }

        if (startRequested) {
            // The scan starts with keyframe 1: started_at is the wall clock when its camera image
            // was read. Without an image yet, Start is tried again with the next frame.
            val start = encodeFrame(frame, File(dir, "start.jpg"))
            if (start != null) {
                startRequested = false
                synchronized(lock) {
                    startElapsedMs = SystemClock.elapsedRealtime()
                    startedAtWallMs = System.currentTimeMillis()
                    recorder = ScanRecorder(ScanRecorder.limitsOf(request.minPathM, request.maxPathM, request.minDurationS, request.maxDurationS))
                }
                store.putKeyframe(gen, "start", 0L, start)
                runOnUiThread {
                    stage = Stage.WALKING
                    render()
                }
            }
        }
        val rec = recorder ?: return
        if (stage != Stage.WALKING && stage != Stage.LOST) return
        val t = now()
        // Keyframe 1 whose JPEG could not be written is taken again; the door waits for it.
        if (store.start() == KeyframeStore.Start.MISSING) takeKeyframe(gen, frame, "start", t)

        synchronized(lock) {
            if (rec.poseDue(t)) {
                val features = runCatching { frame.acquirePointCloud().use { it.ids.remaining() } }.getOrDefault(0)
                rec.addPose(
                    ScanRecording.Pose(
                        t,
                        doubleArrayOf(pose.tx().toDouble(), pose.ty().toDouble(), pose.tz().toDouble()),
                        doubleArrayOf(pose.qx().toDouble(), pose.qy().toDouble(), pose.qz().toDouble(), pose.qw().toDouble()),
                        tracking,
                        features,
                    ),
                )
                if (tracking == ScanRecorder.NORMAL && rec.mid.due(rec.pathM)) {
                    val (c, dropped) = rec.mid.add(rec.pathM, t)
                    takeCandidate(gen, frame, c.id, t)
                    store.dropCandidates(gen, dropped)
                }
            }
        }

        when (rec.verdict(t)) {
            // DR-8: beyond the maximum the scan is discarded and photos are offered.
            ScanRecorder.Verdict.TOO_LONG -> {
                runOnUiThread { fallback(DoorScanResult.FALLBACK_LIMITS) }
                return
            }
            else -> Unit
        }
        if (rec.lostTooLong(t) && stage == Stage.WALKING) runOnUiThread {
            stage = Stage.LOST
            render()
        }

        if (doorRequested) {
            doorRequested = false
            finishAtDoor(s, frame, rec, gen, t)
            return
        }

        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastUiMs >= 250) {
            lastUiMs = nowMs
            val (path, prog, verdict, fast) = synchronized(lock) { Quad(rec.pathM, rec.progress(t), rec.verdict(t), rec.tooFast()) }
            runOnUiThread { walkingUi(tracking, path, prog, verdict, fast) }
        }
    }

    private data class Quad(val path: Double, val progress: Double, val verdict: ScanRecorder.Verdict, val fast: Boolean)

    /** Door (spec 9.3): the hit test, the depth summary, keyframe 3 and the planes; then the review. */
    private fun finishAtDoor(s: Session, frame: Frame, rec: ScanRecorder, gen: Int, t: Long) {
        if (rec.verdict(t) != ScanRecorder.Verdict.OK) {
            runOnUiThread { fallback(DoorScanResult.FALLBACK_LIMITS) }
            return
        }
        // The door is offered only once keyframe 1 exists; until then the tap waits for it.
        if (store.start() != KeyframeStore.Start.READY) {
            if (store.start() == KeyframeStore.Start.MISSING) takeKeyframe(gen, frame, "start", t)
            doorRequested = true
            return
        }
        // Keyframe 3 first: without a camera image yet, the door is taken with the next frame.
        if (!store.has("door")) {
            takeKeyframe(gen, frame, "door", t)
            if (!store.has("door")) {
                doorRequested = true
                return
            }
        }
        val camPose = frame.camera.displayOrientedPose
        var door: ScanRecording.Door? = null
        if (viewportW > 0 && viewportH > 0) {
            for (hit in frame.hitTest(viewportW / 2f, viewportH / 2f)) {
                val plane = hit.trackable as? Plane ?: continue
                if (plane.type != Plane.Type.VERTICAL || !plane.isPoseInPolygon(hit.hitPose)) continue
                val hp = hit.hitPose
                val n = plane.centerPose.yAxis
                door = ScanRecording.Door(
                    doubleArrayOf(hp.tx().toDouble(), hp.ty().toDouble(), hp.tz().toDouble()),
                    doubleArrayOf(n[0].toDouble(), n[1].toDouble(), n[2].toDouble()),
                    "hit_test",
                )
                break
            }
        }
        if (door == null) {
            // No vertical plane under the centre: the door point 1.5 m ahead, level.
            val f = DoorScanPayload.rotate(
                doubleArrayOf(camPose.qx().toDouble(), camPose.qy().toDouble(), camPose.qz().toDouble(), camPose.qw().toDouble()),
                doubleArrayOf(0.0, 0.0, -1.0),
            )
            val len = kotlin.math.hypot(f[0], f[2]).takeIf { it > 1e-6 } ?: 1.0
            door = ScanRecording.Door(
                doubleArrayOf(camPose.tx() + 1.5 * f[0] / len, camPose.ty().toDouble(), camPose.tz() + 1.5 * f[2] / len),
                null,
                "fallback",
            )
        }
        val depth = if (depthEnabled) depthSummary(frame) else ScanRecording.Depth("none", null, featureRange(s, frame), null)

        var horizontal = 0
        var vertical = 0
        var groundY: Double? = null
        var groundArea = 0.0
        val meanCamY = synchronized(lock) { rec.poses.filter { it.tracking == ScanRecorder.NORMAL }.map { it.p[1] }.average().takeIf { it.isFinite() } }
        for (plane in s.getAllTrackables(Plane::class.java)) {
            if (plane.trackingState != TrackingState.TRACKING || plane.subsumedBy != null) continue
            when (plane.type) {
                Plane.Type.VERTICAL -> vertical++
                else -> {
                    horizontal++
                    if (plane.type == Plane.Type.HORIZONTAL_UPWARD_FACING) {
                        val y = plane.centerPose.ty().toDouble()
                        val area = plane.extentX.toDouble() * plane.extentZ
                        if ((meanCamY == null || y < meanCamY - 0.5) && area > groundArea) {
                            groundArea = area
                            groundY = y
                        }
                    }
                }
            }
        }

        val (path, mid, poses, gps, heading, pressure) = synchronized(lock) {
            Six(rec.pathM, rec.mid.pick(rec.pathM) ?: rec.mid.pick(rec.pathM, 0.0), rec.poses.toList(), rec.gps.toList(), rec.heading.toList(), rec.pressure.toList())
        }
        // Keyframe 2: the chosen candidate; the others are deleted.
        if (mid == null || !store.promoteMid(gen, mid.id)) {
            runOnUiThread { fallback(DoorScanResult.FALLBACK_UNAVAILABLE) }
            return
        }

        recording = ScanRecording(
            startedAtMs = startedAtWallMs,
            durationMs = t,
            capability = if (depthEnabled) "scan_depth" else "scan",
            poses = poses,
            gps = gps,
            heading = heading,
            pressure = pressure,
            planes = ScanRecording.Planes(horizontal, vertical, groundY),
            door = door,
            depth = depth,
            keyframeTimes = store.times(),
            pathLengthM = path,
            device = ScanRecording.Device.current(),
        )
        // The keyframes are final: the launching screen uploads them while the person reviews (UPLOAD-v1).
        @OptIn(com.usesense.sdk.InternalUseSenseApi::class)
        runCatching { com.usesense.sdk.flows.DoorScanKeyframes.ready(store.files()) }
        runOnUiThread {
            stage = Stage.REVIEW
            render()
        }
    }

    private data class Six(
        val path: Double,
        val mid: MidpointPicker.Candidate?,
        val poses: List<ScanRecording.Pose>,
        val gps: List<ScanRecording.Fix>,
        val heading: List<ScanRecording.Heading>,
        val pressure: List<ScanRecording.Pressure>,
    )

    private fun depthSummary(frame: Frame): ScanRecording.Depth {
        if (!depthEnabled) return ScanRecording.Depth("none", null, null, null)
        return try {
            frame.acquireDepthImage16Bits().use { img ->
                val plane = img.planes[0]
                val buf = plane.buffer.order(java.nio.ByteOrder.nativeOrder()).asShortBuffer()
                val data = ShortArray(buf.remaining()).also { buf.get(it) }
                val intr = frame.camera.imageIntrinsics
                val (fx, fy) = intr.focalLength.let { it[0].toDouble() to it[1].toDouble() }
                val (cx, cy) = intr.principalPoint.let { it[0].toDouble() to it[1].toDouble() }
                val (tw, th) = intr.imageDimensions.let { it[0].toDouble() to it[1].toDouble() }
                val sx = img.width / tw
                val sy = img.height / th
                val sum = DepthSummary.compute(data, img.width, img.height, plane.rowStride / 2, fx * sx, fy * sy, cx * sx, cy * sy)
                ScanRecording.Depth("depth_api", sum.doorDistanceM, sum.rangeM, sum.planarity)
            }
        } catch (_: Throwable) {
            ScanRecording.Depth("depth_api", null, null, null)
        }
    }

    /** Without depth: the spread of the tracked planes and feature points from the camera (contract section 4). */
    private fun featureRange(s: Session, frame: Frame): Double? = try {
        val cam = frame.camera.pose
        val points = ArrayList<DoubleArray>()
        frame.acquirePointCloud().use { pc ->
            val buf = pc.points
            while (buf.remaining() >= 4) {
                val x = buf.get(); val y = buf.get(); val z = buf.get(); buf.get()
                points += doubleArrayOf(x.toDouble(), y.toDouble(), z.toDouble())
            }
        }
        for (plane in s.getAllTrackables(Plane::class.java)) {
            if (plane.trackingState != TrackingState.TRACKING || plane.subsumedBy != null) continue
            val c = plane.centerPose
            points += doubleArrayOf(c.tx().toDouble(), c.ty().toDouble(), c.tz().toDouble())
        }
        DepthSummary.featureRange(doubleArrayOf(cam.tx().toDouble(), cam.ty().toDouble(), cam.tz().toDouble()), points)
    } catch (_: Throwable) {
        null
    }

    private fun takeKeyframe(gen: Int, frame: Frame, role: String, t: Long) {
        encodeFrame(frame, File(dir, "$role.jpg"))?.let { store.putKeyframe(gen, role, t, it) }
    }

    private fun takeCandidate(gen: Int, frame: Frame, id: Int, t: Long) {
        encodeFrame(frame, File(dir, "mid-$id.jpg"))?.let { store.putCandidate(gen, id, t, it) }
    }

    private fun encodeFrame(frame: Frame, file: File): Future<File?>? {
        val nv21 = try {
            frame.acquireCameraImage().use { KeyframeEncoder.copy(it) }
        } catch (_: Throwable) {
            return null
        }
        val rotation = DisplayRotation.keyframeRotation(sensorRotation, displayRotation)
        return runCatching {
            encoder.submit<File?> {
                runCatching { KeyframeEncoder.write(nv21, rotation, file) }
                file.takeIf { it.isFile && it.length() > 0 }
            }
        }.getOrNull()
    }

    // ── Sensors and location ──────────────────────────────────────────────────

    private val sensorListener = object : SensorEventListener {
        private val r = FloatArray(9)

        override fun onSensorChanged(event: SensorEvent) {
            val rec = recorder ?: return
            if (stage != Stage.WALKING && stage != Stage.LOST) return
            val t = event.timestamp / 1_000_000L - startElapsedMs
            when (event.sensor.type) {
                Sensor.TYPE_PRESSURE -> synchronized(lock) { rec.addPressure(ScanRecording.Pressure(t, event.values[0].toDouble())) }
                Sensor.TYPE_ROTATION_VECTOR -> {
                    SensorManager.getRotationMatrixFromVector(r, event.values)
                    // The back camera looks along the phone's -z: its bearing in east-north-up.
                    var deg = Math.toDegrees(kotlin.math.atan2(-r[2].toDouble(), -r[5].toDouble()))
                    lastTrueFix?.let { fix ->
                        deg += GeomagneticField(fix.latitude.toFloat(), fix.longitude.toFloat(), fix.altitude.toFloat(), System.currentTimeMillis()).declination
                    }
                    deg = ((deg % 360) + 360) % 360
                    // Every heading sample carries its accuracy (contract section 4): the
                    // sensor's own estimate, else its status in degrees; none, and it is skipped.
                    val status = compassStatus ?: event.accuracy
                    val acc = SensorAccuracy.headingAccDeg(status, if (event.values.size > 4) event.values[4] else null) ?: return
                    synchronized(lock) { rec.addHeading(ScanRecording.Heading(t, deg, acc, latestYawDeg)) }
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
            if (sensor?.type == Sensor.TYPE_ROTATION_VECTOR) compassStatus = accuracy
        }
    }

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            for (loc in result.locations) onFix(loc)
        }
    }

    private fun onFix(loc: Location) {
        val mock = if (Build.VERSION.SDK_INT >= 31) loc.isMock else @Suppress("DEPRECATION") loc.isFromMockProvider
        if (!mock) lastTrueFix = loc
        val rec = recorder ?: return
        if (stage != Stage.WALKING && stage != Stage.LOST) return
        val t = loc.elapsedRealtimeNanos / 1_000_000L - startElapsedMs
        val acc = if (loc.hasAccuracy()) loc.accuracy.toDouble() else null
        // A true fix without an accuracy is refused by the server: not recorded (contract section 4).
        if (!SensorAccuracy.keepsFix(mock, acc)) return
        synchronized(lock) {
            // A mocked fix carries no position (contract section 4).
            rec.addFix(ScanRecording.Fix(t, if (mock) null else loc.latitude, if (mock) null else loc.longitude, acc, "fused", mock))
        }
    }

    @SuppressLint("MissingPermission")
    private fun startSensors() {
        sensors.getDefaultSensor(Sensor.TYPE_PRESSURE)?.let { sensors.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_NORMAL) }
        sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let { sensors.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_UI) }
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return
        val req = LocationRequest.Builder(if (fine) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY, 1_000L)
            .setMinUpdateIntervalMillis(1_000L)
            .build()
        runCatching { fused.requestLocationUpdates(req, locationCallback, Looper.getMainLooper()) }
    }

    private fun stopSensors() {
        runCatching { sensors.unregisterListener(sensorListener) }
        runCatching { fused.removeLocationUpdates(locationCallback) }
    }

    // ── Stages ────────────────────────────────────────────────────────────────

    private fun start() {
        if (stage != Stage.READY) return
        startRequested = true
        primary.isEnabled = false
    }

    private fun restart() {
        discardScan()
        stage = Stage.READY
        render()
    }

    private fun interrupt() {
        discardScan()
        stage = Stage.INTERRUPTED
        render()
    }

    private fun discardScan() {
        // The recorder first, then the store's generation: a frame still being read is refused.
        synchronized(lock) { recorder = null }
        startRequested = false
        doorRequested = false
        recording = null
        store.discard()
        // And whatever else the scan wrote, after the JPEGs still being written.
        if (::dir.isInitialized) {
            val d = dir
            runCatching { encoder.execute { KeyframeStore.sweep(d, emptySet()) } }
        }
    }

    private fun useScan() {
        val rec = recording ?: return
        val all = store.files()
        val files = Finished.ROLES.associateWith { role -> all[role] }
        if (files.values.any { it == null }) {
            fallback(DoorScanResult.FALLBACK_UNAVAILABLE)
            return
        }
        val file = File(dir, "recording.json")
        runCatching { rec.write(file) }.onFailure {
            fallback(DoorScanResult.FALLBACK_UNAVAILABLE)
            return
        }
        // Only the recording and the three keyframes are handed back; any stale candidate goes.
        val keep = files.values.filterNotNull().toSet() + file
        val d = dir
        runCatching { encoder.execute { KeyframeStore.sweep(d, keep) } }
        setResult(
            RESULT_OK,
            Intent()
                .putExtra(DoorScanResult.EXTRA_RECORDING, file.path)
                .putExtra(DoorScanResult.EXTRA_KEYFRAME_START, files.getValue("start")!!.path)
                .putExtra(DoorScanResult.EXTRA_KEYFRAME_MID, files.getValue("mid")!!.path)
                .putExtra(DoorScanResult.EXTRA_KEYFRAME_DOOR, files.getValue("door")!!.path)
                .putExtra(DoorScanResult.EXTRA_CAPABILITY, rec.capability),
        )
        finish()
    }

    private object Finished {
        val ROLES = listOf("start", "mid", "door")
    }

    private fun fallback(reason: String) {
        if (isFinishing) return
        discardScan()
        if (::dir.isInitialized) dir.deleteRecursively()
        setResult(RESULT_CANCELED, Intent().putExtra(DoorScanResult.EXTRA_FALLBACK, reason))
        finish()
    }

    private fun cancel() {
        discardScan()
        if (::dir.isInitialized) dir.deleteRecursively()
        setResult(RESULT_CANCELED)
        finish()
    }

    // ── UI ────────────────────────────────────────────────────────────────────

    private fun buildUi() {
        val root = FrameLayout(this)
        glView = GLSurfaceView(this).apply {
            preserveEGLContextOnPause = true
            setEGLContextClientVersion(2)
            setEGLConfigChooser(8, 8, 8, 8, 16, 0)
            setRenderer(this@DoorScanActivity)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            setWillNotDraw(false)
            contentDescription = "Camera view"
        }
        root.addView(glView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val pad = dp(16)
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0x99000000.toInt())
            setPadding(pad, pad * 2, pad, pad)
        }
        title = text(20f, Color.WHITE)
        status = text(15f, Color.WHITE).apply { accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE }
        distance = text(14f, 0xFFE0E0E0.toInt())
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        top.addView(title)
        top.addView(status)
        top.addView(progress)
        top.addView(distance)
        root.addView(top, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0x99000000.toInt())
            setPadding(pad, pad, pad, pad * 2)
        }
        thumbs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        primary = Button(this)
        secondary = Button(this)
        bottom.addView(thumbs)
        bottom.addView(primary, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        bottom.addView(secondary, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(bottom, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        setContentView(root)
    }

    private fun text(size: Float, color: Int) = TextView(this).apply {
        textSize = size
        setTextColor(color)
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buttons(p: String?, onP: (() -> Unit)?, s: String?, onS: (() -> Unit)?) {
        primary.visibility = if (p == null) android.view.View.GONE else android.view.View.VISIBLE
        primary.text = p
        primary.isEnabled = onP != null
        primary.setOnClickListener { onP?.invoke() }
        secondary.visibility = if (s == null) android.view.View.GONE else android.view.View.VISIBLE
        secondary.text = s
        secondary.setOnClickListener { onS?.invoke() }
    }

    private fun render() {
        if (!::title.isInitialized) return
        thumbs.removeAllViews()
        progress.visibility = android.view.View.GONE
        distance.text = ""
        when (stage) {
            Stage.INSTALLING -> {
                title.text = "Getting the scan ready"
                status.text = "Your phone may ask to download Google Play Services for AR."
                buttons(null, null, "Take photos instead") { fallback(DoorScanResult.FALLBACK_PHOTOS) }
            }
            Stage.STARTING -> {
                title.text = "Getting the scan ready"
                status.text = ""
                buttons(null, null, "Take photos instead") { fallback(DoorScanResult.FALLBACK_PHOTOS) }
            }
            Stage.READY -> {
                title.text = "Start at the street or gate"
                status.text = "Stand at the street or gate, point the camera ahead and tap Start."
                buttons("Start", ::start, "Take photos instead") { fallback(DoorScanResult.FALLBACK_PHOTOS) }
            }
            Stage.WALKING -> {
                title.text = "Walk slowly to your door"
                progress.visibility = android.view.View.VISIBLE
                buttons(null, null, "Start again", ::restart)
            }
            Stage.LOST -> {
                title.text = "The camera lost its place"
                status.text = "Tracking was lost for 10 seconds. Start the scan again, or take photos instead."
                buttons("Start again", ::restart, "Take photos instead") { fallback(DoorScanResult.FALLBACK_LOST) }
            }
            Stage.INTERRUPTED -> {
                title.text = "The scan stopped"
                status.text = "The scan stops when you leave the app, so nothing was kept. Start again, or take photos instead."
                buttons("Start again", ::restart, "Take photos instead") { fallback(DoorScanResult.FALLBACK_PHOTOS) }
            }
            Stage.REVIEW -> {
                title.text = "Check your scan"
                status.text = "These three photos go with the scan."
                val files = store.files()
                for (role in Finished.ROLES) {
                    val f = files[role] ?: continue
                    val bmp = runCatching { BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = 4 }) }.getOrNull() ?: continue
                    thumbs.addView(
                        ImageView(this).apply {
                            setImageBitmap(bmp)
                            contentDescription = "Photo ${Finished.ROLES.indexOf(role) + 1} of 3"
                            adjustViewBounds = true
                        },
                        LinearLayout.LayoutParams(0, dp(120), 1f).apply { setMargins(dp(4), 0, dp(4), dp(8)) },
                    )
                }
                buttons("Use this scan", ::useScan, "Scan again", ::restart)
            }
        }
    }

    /** Walking and guidance (spec 9.3): slow down, move slowly, paused while lost, distance and the progress bar. */
    private fun walkingUi(tracking: String, path: Double, prog: Double, verdict: ScanRecorder.Verdict, fast: Boolean) {
        if (stage != Stage.WALKING) return
        status.text = when {
            tracking == ScanRecorder.LOST -> "Tracking lost. Point the camera at the way ahead and hold still."
            tracking == ScanRecorder.LIMITED -> "Move the phone slowly."
            fast -> "Slow down."
            else -> "Tracking good."
        }
        distance.text = String.format(java.util.Locale.ROOT, "%.0f m walked", path)
        // The bar waits while tracking is lost: it shows only what tracked walking added.
        if (tracking == ScanRecorder.NORMAL) progress.progress = (prog * 100).toInt()
        val atDoor = verdict == ScanRecorder.Verdict.OK
        // The door waits for keyframe 1 (taken again on the next frames when it could not be written).
        val doorAllowed = store.doorAllowed(verdict)
        title.text = if (atDoor) "Stand facing your door" else "Walk slowly to your door"
        buttons(
            if (atDoor) "This is my door" else "Keep walking",
            if (doorAllowed) ({ doorRequested = true }) else null,
            "Start again",
            ::restart,
        )
    }
}
