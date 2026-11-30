package com.usesense.sdk.flows

import android.content.Context
import android.content.pm.PackageManager
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * What the Flow runner Activity announces it can render (HaA spec 8.2).
 *
 * A kind is announced only when it can actually work in this host app, so
 * that a host that cannot gets the server's fallback instead (SDK-5):
 *
 * - `location_v1`: the host declares the location permissions (the SDK
 *   does not).
 * - `address_capture_v1`: always. Typed entry needs no permission.
 * - `check_in_v1`: location as above, and a front camera for the selfie.
 * - `door_photo_v1`: location as above (each photo is tied to a burst,
 *   DR-15), and a rear camera.
 *
 * The camera permission itself is declared by the SDK's own manifest.
 */
internal object RunnerCapabilities {
    @JvmStatic
    fun of(locationSupported: Boolean, frontCamera: Boolean, rearCamera: Boolean): List<String> = buildList {
        addAll(DeviceTrustSignals.RUNNER_CAPABILITIES)
        if (locationSupported) add(LocationCapture.CAPABILITY)
        add(AddressCapture.CAPABILITY)
        if (locationSupported && frontCamera) add(CheckInCapture.CAPABILITY)
        if (locationSupported && rearCamera) add(DoorPhotoCapture.CAPABILITY)
    }

    @JvmStatic
    fun detect(context: Context): List<String> {
        val pm = context.packageManager
        return of(
            locationSupported = LocationFixer.supported(context),
            frontCamera = pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT),
            rearCamera = pm.hasSystemFeature(PackageManager.FEATURE_CAMERA),
        )
    }
}

/** A location burst as the residency engine reads it (`CheckInBurst`, residency/types.ts). */
internal object HaaBurst {
    private fun iso(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))

    @JvmStatic
    fun newId(): String = UUID.randomUUID().toString()

    /**
     * `{burst_id, readings: [{lat, lng, accuracy_m, captured_at, mock}]}`.
     *
     * Every usable reading is sent with its own mock flag: the engine counts
     * mocked readings (RE-52) and drops them itself. A reading without a
     * capture time is sent with [nowMs]. No Wi-Fi or cell lists: their
     * hashing needs the pepper from observation setup, which a foreground
     * run does not have.
     */
    @JvmStatic
    fun encode(burstId: String, readings: List<LocationReading>, nowMs: Long = System.currentTimeMillis()): JSONObject {
        val arr = JSONArray()
        for (r in readings) {
            if (!LocationCapture.isUsableFix(r.latitude, r.longitude)) continue
            val o = JSONObject()
                .put("lat", r.latitude)
                .put("lng", r.longitude)
                .put("captured_at", iso(if (r.capturedAtMs > 0L) r.capturedAtMs else nowMs))
                .put("mock", r.mock)
            val acc = r.accuracyM
            if (acc != null && !acc.isNaN() && !acc.isInfinite() && acc >= 0f) o.put("accuracy_m", acc.toDouble()) else o.put("accuracy_m", JSONObject.NULL)
            arr.put(o)
        }
        return JSONObject().put("burst_id", burstId).put("readings", arr)
    }
}

/**
 * The `check_in` kind (8.9, 10.7): a location burst, then a selfie through
 * the existing face capture, submitted together. The client never decides
 * whether the check-in counted (SDK-34): the server answers.
 */
internal object CheckInCapture {
    const val CAPABILITY = "check_in_v1"

    /** 20.1: the purpose asked at the first check-in, before any system prompt. */
    const val CONSENT_PURPOSE = "address.check_in"
    const val CONSENT_SCREEN = "check_in.intro"
    const val COPY_VERSION = "check_in.v1"

    /** SDK-32: about ten seconds of capture; the burst waits at most this long. */
    const val BURST_WAIT_MS = 15_000

    /**
     * The advance inputs after the face session completes: the server's
     * `{burst, session_id}` (engine.ts submitCheckIn, 16.3). `identity_id` is
     * added when the face capture returned one, as on a face step.
     */
    @JvmStatic
    fun encodeInputs(burst: JSONObject, sessionId: String, identityId: String?): JSONObject =
        JSONObject().put("burst", burst).put("session_id", sessionId).apply { identityId?.let { put("identity_id", it) } }
}

/**
 * The `door` photo kind (9.6, DR-15 to DR-17): one to three frontage
 * photos from the in-app camera, each tied to a location burst started at
 * the shutter.
 */
internal object DoorPhotoCapture {
    const val CAPABILITY = "door_photo_v1"

    const val CONSENT_PURPOSE = "address.door_capture"
    const val CONSENT_SCREEN = "door_capture.intro"
    const val COPY_VERSION = "door_capture.v1"

    const val MIN_PHOTOS = 1
    const val MAX_PHOTOS = 3

    /** DR-17: JPEG, 960 px on the long edge, quality 80. */
    const val MAX_EDGE = 960
    const val JPEG_QUALITY = 80

    /** DR-15: the burst for a photo is taken within this long of the shutter. */
    const val BURST_WAIT_MS = 10_000

    /** DR-16: the framing line on the camera screen. */
    @JvmStatic
    fun guidance(photoIndex: Int): String = when (photoIndex) {
        0 -> "Step back so the door and signboard fit in the frame."
        1 -> "Now one from the street or gate, with the house or shop number if there is one."
        else -> "One more from a little further back, showing the building around the door."
    }

    /** DR-16: the location accuracy shown on the camera screen. */
    @JvmStatic
    fun accuracyText(accuracyM: Float?, locating: Boolean): String = when {
        accuracyM != null && !accuracyM.isNaN() ->
            "Location accurate to about ${if (accuracyM < 1000f) "${Math.round(accuracyM)} m" else "${Math.round(accuracyM / 1000f)} km"}"
        locating -> "Finding your location"
        else -> "Location not available. You can still take the photo."
    }

    /** True once there are enough photos to send, and while another may be taken. */
    @JvmStatic
    fun canSubmit(count: Int): Boolean = count in MIN_PHOTOS..MAX_PHOTOS

    @JvmStatic
    fun canTakeAnother(count: Int): Boolean = count < MAX_PHOTOS

    /**
     * The documentType the photos are uploaded as, through the run's document
     * route: the server's store-only type for a photo of the building front
     * (hosted-document-upload.ts), never read as an ID document. The server
     * has no door-specific type.
     */
    const val DOCUMENT_TYPE = "frontage"

    /** The upload's captureMethod: the in-app camera only (DR-15). */
    const val CAPTURE_METHOD = "camera"

    /** DR-5: this SDK has no AR module, so the capture is always photos. */
    const val CAPTURE_CAPABILITY = "photo"

    /** Why no photo could be taken, sent as `camera_error`. */
    const val CAMERA_DENIED = "denied"
    const val CAMERA_UNAVAILABLE = "unavailable"

    /** One uploaded photo: its document id, the shutter time and its burst. */
    data class Photo(val documentId: String, val capturedAtMs: Long, val burst: JSONObject)

    /**
     * The inputs the door step advances with, the same on iOS and the web:
     * `{capability: "photo", photos: [{document_id, captured_at, burst}],
     * camera_error?}`. `burst` is `{burst_id, readings: [{lat, lng,
     * accuracy_m, captured_at, mock}]}` (HaaBurst). With no photo (the
     * camera could not be used) `photos` is empty and [cameraError] says why.
     */
    @JvmStatic
    fun buildInputs(photos: List<Photo>, cameraError: String? = null): JSONObject {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val arr = JSONArray()
        photos.forEach { p ->
            arr.put(
                JSONObject()
                    .put("document_id", p.documentId)
                    .put("captured_at", fmt.format(Date(p.capturedAtMs)))
                    .put("burst", p.burst),
            )
        }
        return JSONObject().put("capability", CAPTURE_CAPABILITY).put("photos", arr).apply {
            if (!cameraError.isNullOrEmpty()) put("camera_error", cameraError)
        }
    }

    /** What the server said about the photos, when it says anything (DR-16). */
    data class Outcome(val outcome: String?, val messageKey: String?, val rescanAllowed: Boolean, val checks: Map<String, String>)

    /**
     * The vision checks in the advance response, read from its `door` object
     * (`{outcome, checks, message_key, rescan_allowed}`). Null when the
     * response carries no checks: then there is nothing to show and the run
     * simply moves on. Where the server puts these is not settled yet; this
     * is the one place that reads them.
     */
    @JvmStatic
    fun decodeOutcome(response: JSONObject?): Outcome? {
        val body = response?.optJSONObject("door") ?: return null
        val checks = LinkedHashMap<String, String>()
        body.optJSONObject("checks")?.let { c -> c.keys().forEach { k -> checks[k] = c.optString(k, "") } }
        if (checks.isEmpty()) return null
        return Outcome(
            outcome = body.optString("outcome", "").takeIf { it.isNotEmpty() },
            messageKey = body.optString("message_key", "").takeIf { it.isNotEmpty() },
            rescanAllowed = body.optBoolean("rescan_allowed", false),
            checks = checks,
        )
    }

    /** DR-16: "shows what the vision check saw", in words, from the server's frontage_vision check. */
    @JvmStatic
    fun reviewText(outcome: Outcome): String {
        val vision = outcome.checks["frontage_vision"]
        return when {
            outcome.outcome == "accepted" || vision == "pass" -> "Thanks. Your photos show the front of the place."
            vision == "fail" -> "These photos do not clearly show the outside of the place. Please take them again from outside."
            outcome.rescanAllowed -> "We could not use these photos. Please take them again."
            else -> "Thanks. We have your photos."
        }
    }
}
