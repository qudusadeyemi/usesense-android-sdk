package com.usesense.sdk.flows

import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import kotlinx.coroutines.async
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
 * - `door_scan_v1` (Phase 2b): as `door_photo_v1`, and the optional
 *   `ai.usesense:sdk-ar` module is present and the phone can scan (DoorScan).
 * - `agent_visit_v1` (Phase 3, AV-21; `visit_v1` is the Phase 2 observation
 *   capability, never announced for these screens): always. The availability screen needs no
 *   permission or hardware.
 * - `residency_observation_v1` (Phase 2), with `radio_wifi_v1`,
 *   `radio_cell_v1`, `activity_v1` and `pressure_v1` when the phone has
 *   them: location as above, ACCESS_BACKGROUND_LOCATION declared by the
 *   host app (the SDK declares none), and Play services
 *   (ObservationCapabilities).
 *
 * The camera permission itself is declared by the SDK's own manifest.
 */
internal object RunnerCapabilities {
    @JvmStatic
    @JvmOverloads
    fun of(
        locationSupported: Boolean,
        frontCamera: Boolean,
        rearCamera: Boolean,
        observation: List<String> = emptyList(),
        doorScan: Boolean = false,
    ): List<String> = buildList {
        addAll(DeviceTrustSignals.RUNNER_CAPABILITIES)
        if (locationSupported) add(LocationCapture.CAPABILITY)
        add(AddressCapture.CAPABILITY)
        add(VisitCapture.CAPABILITY)
        if (locationSupported && frontCamera) add(CheckInCapture.CAPABILITY)
        if (locationSupported && rearCamera) add(DoorPhotoCapture.CAPABILITY)
        // Phase 2b: only with the sdk-ar module and a phone that can scan, next to (never instead of) photos.
        if (locationSupported && rearCamera && doorScan) add(DoorScan.CAPABILITY)
        // Background observation (Phase 2): only with location, and only what the phone has (ObservationCapabilities).
        if (locationSupported) addAll(observation)
    }

    @JvmStatic
    fun detect(context: Context): List<String> {
        val pm = context.packageManager
        return of(
            locationSupported = LocationFixer.supported(context),
            frontCamera = pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT),
            rearCamera = pm.hasSystemFeature(PackageManager.FEATURE_CAMERA),
            observation = com.usesense.sdk.address.ObservationCapabilities.detect(context),
            doorScan = DoorScan.announces(context),
        )
    }
}

/**
 * The `locale` of a consent record. The server takes plain BCP 47 tags only
 * (privacy/consent.ts: up to three subtags of 2 to 8 characters), so the
 * extensions a phone may carry (`-u-ca-gregory`, `-u-nu-latn`, `-x-...`)
 * are stripped first. Every consent the SDK sends goes through here.
 */
internal object ConsentLocale {
    @JvmStatic
    fun tag(locale: Locale = Locale.getDefault()): String = locale.stripExtensions().toLanguageTag()

    /** [tag] for a tag already in hand. */
    @JvmStatic
    fun normalize(tag: String): String = tag(Locale.forLanguageTag(tag))
}

/** A location burst as the residency engine reads it (`CheckInBurst`, residency/types.ts). */
internal object HaaBurst {
    private fun iso(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))

    @JvmStatic
    fun newId(): String = UUID.randomUUID().toString()

    /** Contract: a reading captured more than this before the burst ended is dropped. */
    const val MAX_READING_AGE_MS = 60_000L

    /** Contract: a position within this many degrees of 0,0 is dropped. */
    const val NULL_ISLAND_DEGREES = 0.0001

    /**
     * True when a reading may go in a check-in or door burst (the shared
     * burst rules of haa-phase1-contract.md): finite, in-range coordinates
     * not within [NULL_ISLAND_DEGREES] of 0,0, a known capture time, and
     * captured at most [MAX_READING_AGE_MS] before the burst ended. A reading
     * with no capture time cannot be shown to meet the age rule, so it goes.
     *
     * The age is measured on one clock. When the reading and the end both
     * carry the monotonic time ([LocationReading.realtimeNanos],
     * [endedAtRealtimeNanos]) that is used, since a fix's wall time is the
     * provider's (GPS) and the phone's clock may differ from it. Otherwise
     * the two wall times are compared.
     */
    @JvmStatic
    @JvmOverloads
    fun isUsable(r: LocationReading, endedAtMs: Long, endedAtRealtimeNanos: Long = 0L): Boolean {
        val lat = r.latitude
        val lng = r.longitude
        if (lat.isNaN() || lng.isNaN() || lat.isInfinite() || lng.isInfinite()) return false
        if (lat < -90.0 || lat > 90.0 || lng < -180.0 || lng > 180.0) return false
        if (Math.abs(lat) < NULL_ISLAND_DEGREES && Math.abs(lng) < NULL_ISLAND_DEGREES) return false
        if (r.capturedAtMs <= 0L) return false
        if (r.realtimeNanos > 0L && endedAtRealtimeNanos > 0L) {
            val ageMs = (endedAtRealtimeNanos - r.realtimeNanos) / 1_000_000L
            return ageMs <= MAX_READING_AGE_MS
        }
        return endedAtMs - r.capturedAtMs <= MAX_READING_AGE_MS
    }

    /**
     * `{burst_id, readings: [{lat, lng, accuracy_m, captured_at, mock}]}`.
     *
     * Readings that fail [isUsable] are dropped; with none left the burst is
     * still sent, as `{burst_id, readings: []}`. `accuracy_m` is null when the
     * platform gave none or a negative, NaN or infinite value. Every reading
     * carries the platform's own mock flag (Android isMock /
     * isFromMockProvider): the server decides what a mocked reading means
     * (SDK-34, RE-52). [endedAtMs] and [endedAtRealtimeNanos] are when the
     * burst ended, on the wall and the monotonic clock. No Wi-Fi or cell
     * lists, no `attested`: the server sets the attestation tier.
     */
    @JvmStatic
    fun encode(
        burstId: String,
        readings: List<LocationReading>,
        endedAtMs: Long = System.currentTimeMillis(),
        endedAtRealtimeNanos: Long = SystemClock.elapsedRealtimeNanos(),
    ): JSONObject {
        val arr = JSONArray()
        for (r in readings.filter { isUsable(it, endedAtMs, endedAtRealtimeNanos) }.sortedBy { it.capturedAtMs }) {
            val o = JSONObject()
                .put("lat", round6(r.latitude))
                .put("lng", round6(r.longitude))
            val acc = r.accuracyM
            if (acc != null && !acc.isNaN() && !acc.isInfinite() && acc >= 0f) o.put("accuracy_m", round1(acc)) else o.put("accuracy_m", JSONObject.NULL)
            o.put("captured_at", iso(r.capturedAtMs)).put("mock", r.mock)
            arr.put(o)
        }
        return JSONObject().put("burst_id", burstId).put("readings", arr)
    }

    /**
     * Contract ("Attestation"): lat and lng are sent rounded to 6 decimals and
     * accuracy_m to 1, so what the server parses formats back to the same
     * text in R. Half up, on the decimal value (a Float accuracy is read
     * through its shortest decimal form, never its binary expansion).
     */
    @JvmStatic
    fun round6(v: Double): Double = java.math.BigDecimal.valueOf(v).setScale(6, java.math.RoundingMode.HALF_UP).toDouble()

    @JvmStatic
    fun round1(v: Float): Double = java.math.BigDecimal(v.toString()).setScale(1, java.math.RoundingMode.HALF_UP).toDouble()

    /** ISO 8601 UTC, as every contract timestamp. */
    @JvmStatic
    fun isoTime(ms: Long): String = iso(ms)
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

    /** Contract: the check-in burst runs for up to 20 seconds. */
    const val BURST_WAIT_MS = 20_000

    /** The face init-session `purpose`, in a run and out of one. */
    const val FACE_PURPOSE = "check_in"

    /**
     * The check-in submission, in a run (advance inputs) and out of one
     * (`POST /v1/address/windows/:id/check-ins`): exactly
     * `{"burst": <burst>, "session_id": "<face session id>"}`.
     */
    @JvmStatic
    @JvmOverloads
    fun encodeInputs(burst: JSONObject, sessionId: String, attestation: JSONObject? = null): JSONObject =
        JSONObject().put("burst", burst).put("session_id", sessionId).apply { attestation?.let { put("attestation", it) } }

    /**
     * What `POST /v1/address/windows/:id/check-ins/init-session` adds to the
     * face session: the window's environment (required; the face capture
     * runs in it, A15) and the attestation nonce bound to that session.
     */
    data class OutOfRunSession(val environment: String?, val attestationNonce: String?, val attestationNonceExpiresAtMs: Long)

    @JvmStatic
    fun decodeOutOfRunSession(o: JSONObject): OutOfRunSession = OutOfRunSession(
        environment = o.optString("environment", "").takeIf { it == "sandbox" || it == "production" },
        attestationNonce = o.optString("attestation_nonce", "").takeIf { it.isNotEmpty() && !o.isNull("attestation_nonce") },
        attestationNonceExpiresAtMs = isoMs(o.optString("attestation_nonce_expires_at", "")),
    )

    /** The face capture's environment for the init-session's `environment`; null when it is missing or unknown (never AUTO). */
    @JvmStatic
    fun environmentOf(environment: String?): com.usesense.sdk.UseSenseEnvironment? = when (environment) {
        "sandbox" -> com.usesense.sdk.UseSenseEnvironment.SANDBOX
        "production" -> com.usesense.sdk.UseSenseEnvironment.PRODUCTION
        else -> null
    }

    internal fun isoMs(v: String): Long = if (v.isEmpty()) 0L else runCatching { java.time.Instant.parse(v).toEpochMilli() }.getOrNull()
        ?: runCatching { java.time.OffsetDateTime.parse(v).toInstant().toEpochMilli() }.getOrDefault(0L)

    /**
     * Whose address a check-in is about and who asked (R12), as the
     * progress screen and both check-in explanations say it: "Address:
     * Ikeja, Lagos" and "Checked for: Acme Bank". A missing part is left
     * out; with neither there are no lines.
     */
    @JvmStatic
    fun whoseLines(area: String?, region: String?, operatorName: String?): List<String> {
        val place = listOfNotNull(area?.takeIf { it.isNotBlank() }, region?.takeIf { it.isNotBlank() }).joinToString(", ").ifBlank { null }
        return listOfNotNull(place?.let { "Address: $it" }, operatorName?.takeIf { it.isNotBlank() }?.let { "Checked for: $it" })
    }

    /** The server's check-in result: `{result, unit_date?, message_key}`. */
    data class Result(val result: String, val unitDate: String?, val messageKey: String?)

    /** A result object, or null when there is none (or no `result` in it). */
    @JvmStatic
    fun decodeResult(o: JSONObject?): Result? {
        val result = o?.optString("result", "")?.takeIf { it.isNotEmpty() } ?: return null
        return Result(
            result = result,
            unitDate = o.optString("unit_date", "").takeIf { it.isNotEmpty() && !o.isNull("unit_date") },
            messageKey = o.optString("message_key", "").takeIf { it.isNotEmpty() },
        )
    }

    /** In a run: the `check_in` object at the top level of the advance response. */
    @JvmStatic
    fun decodeAdvance(response: JSONObject?): Result? = decodeResult(response?.optJSONObject("check_in"))

    /** `check_in.recorded`: kept, at the place, but not one more night or day (RE-21). */
    const val RECORDED_TEXT = "Thanks. Your check-in is recorded. It does not add to the count: that comes from your phone's location readings."

    /** True when the server counted it, or had already counted that day. */
    @JvmStatic
    fun isGood(r: Result): Boolean = r.result == "counted" || r.result == "duplicate_date"

    /**
     * What the person reads. The server decides (SDK-34); the words follow
     * its message_key (residency/check-in.ts), then its result.
     */
    @JvmStatic
    fun resultText(r: Result): String = when (r.messageKey) {
        "check_in.counted" -> "Thanks. Your check-in counted."
        "check_in.already_counted" -> "Thanks. We already have a check-in for this day, so this one is recorded only."
        // RE-21: on a check counted from the phone's readings, a check-in is kept but adds nothing to the count.
        "check_in.recorded" -> RECORDED_TEXT
        "check_in.face_failed" -> "We could not confirm it was you. Please try again in good light."
        "check_in.out_of_slot" -> "This check-in was outside the time it was due, so it did not count."
        "check_in.not_at_place" -> "Your location did not match the address, so this check-in did not count."
        "check_in.no_location" -> "We could not find your location, so this check-in did not count. Turn on location and try again."
        "check_in.location_too_coarse" -> "Your location was not precise enough. Turn on precise location and try again."
        "check_in.outside_region" -> "Your location was outside the area of the address, so this check-in did not count."
        "check_in.pending" -> "Thanks. We have your check-in."
        else -> when (r.result) {
            "counted" -> "Thanks. Your check-in counted."
            "duplicate_date" -> "Thanks. We already have a check-in for this day."
            "face_failed" -> "We could not confirm it was you. Please try again in good light."
            "not_at_place" -> "Your location did not match the address, so this check-in did not count."
            "out_of_slot" -> "This check-in was outside the time it was due, so it did not count."
            else -> "Thanks. We have your check-in."
        }
    }
}

/**
 * A check-in's platform attestation (contract, "Attestation", decided D1).
 * The server alone sets the tier from it; nothing here can refuse a
 * check-in, so when no token can be had the check-in goes without one.
 *
 * Attested data `D = "<nonce>|<burst_id>|<session_id>|<hex(SHA-256(R))>"`
 * (UTF-8, the exact strings sent in the same request; R is the readings
 * text, [readingsText]), `H = SHA-256(D)`. So the attestation covers the
 * burst's readings too. Play Integrity
 * Standard `requestHash` = lowercase hex of H; the Classic API's `nonce` =
 * base64url of H without padding is the fallback. This is the binding the
 * Device Trust step already uses (PlayIntegrityNonceBinding) applied to D.
 */
internal object CheckInAttestation {
    const val KIND = "play_integrity"

    /** How long the Standard request may take before the Classic one is tried. */
    const val STANDARD_WAIT_MS = 8_000L

    /** The most the whole attestation may hold up a check-in. */
    const val TOTAL_WAIT_MS = 15_000L

    /** [TOTAL_WAIT_MS]; tests shorten it. */
    @Volatile internal var totalWaitMs: Long = TOTAL_WAIT_MS

    /**
     * R: one line per reading of [burst], in the order sent, joined with
     * "\n" (no trailing newline): `<lat 6dp>,<lng 6dp>,<accuracy_m 1dp or
     * empty>,<captured_at as sent>,<mock 1 | 0 | empty>`. Numbers are
     * formatted with Locale.ROOT ("." separator, no grouping, no exponent).
     * No readings give "".
     */
    @JvmStatic
    fun readingsText(burst: JSONObject): String {
        val arr = burst.optJSONArray("readings") ?: return ""
        val lines = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val r = arr.optJSONObject(i) ?: continue
            val lat = String.format(Locale.ROOT, "%.6f", r.getDouble("lat"))
            val lng = String.format(Locale.ROOT, "%.6f", r.getDouble("lng"))
            val acc = if (r.has("accuracy_m") && !r.isNull("accuracy_m")) String.format(Locale.ROOT, "%.1f", r.getDouble("accuracy_m")) else ""
            val at = r.optString("captured_at", "")
            val mock = if (r.has("mock") && !r.isNull("mock")) (if (r.getBoolean("mock")) "1" else "0") else ""
            lines += "$lat,$lng,$acc,$at,$mock"
        }
        return lines.joinToString("\n")
    }

    /** Lowercase hex of SHA-256 of [text] in UTF-8. */
    @JvmStatic
    fun sha256Hex(text: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /** `D = "<nonce>|<burst_id>|<session_id>|<hex(SHA-256(R))>"`. */
    @JvmStatic
    fun attestedData(nonce: String, burst: JSONObject, sessionId: String): String =
        "$nonce|${burst.optString("burst_id", "")}|$sessionId|${sha256Hex(readingsText(burst))}"

    /** Standard API requestHash: lowercase hex of SHA-256(D), 64 characters. */
    @JvmStatic
    fun requestHash(nonce: String, burst: JSONObject, sessionId: String): String =
        com.usesense.sdk.signals.PlayIntegrityNonceBinding.requestHash(attestedData(nonce, burst, sessionId))

    /** Classic API nonce: base64url of SHA-256(D) without padding. */
    @JvmStatic
    fun classicNonce(nonce: String, burst: JSONObject, sessionId: String): String =
        com.usesense.sdk.signals.PlayIntegrityNonceBinding.classicNonce(attestedData(nonce, burst, sessionId))

    /**
     * `{kind: "play_integrity", nonce, token, package_name}`, plus
     * `device_key_id` and `device_signature` when the install's registered
     * device key signed D ([device]; contract, "Android device key").
     */
    @JvmStatic
    @JvmOverloads
    fun encode(nonce: String, token: String, packageName: String, device: com.usesense.sdk.address.AddressDeviceKey.Signed? = null): JSONObject =
        JSONObject().put("kind", KIND).put("nonce", nonce).put("token", token).put("package_name", packageName).apply {
            if (device != null) {
                put("device_key_id", device.keyId)
                put("device_signature", device.signature)
            }
        }

    /**
     * Gets a Play Integrity token over D: Standard with requestHash first,
     * then Classic with the base64url nonce (the Device Trust collector's
     * nonce-bound request). Null when there is none. Tests replace it.
     */
    @Volatile
    internal var tokenSource: suspend (Context, String) -> String? = { context, data -> playIntegrityToken(context, data) }

    private val warmUp = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    private suspend fun playIntegrityToken(context: Context, data: String): String? {
        val project = com.usesense.sdk.UseSense.currentConfig?.googleCloudProjectNumber
            ?: com.usesense.sdk.UseSenseConfig.DEFAULT_GOOGLE_CLOUD_PROJECT_NUMBER
        val collector = com.usesense.sdk.signals.DeviceSignalCollector(context.applicationContext, project)
        return try {
            val r = collector.requestNonceBoundPlayIntegrityToken(warmUp, data, STANDARD_WAIT_MS)
            if (r.hasToken) collector.integrityToken else null
        } finally {
            runCatching { collector.release() }
        }
    }

    /**
     * The `attestation` input for this check-in, or null to send it without
     * one: no nonce, a nonce already expired at [nowMs] (the caller reads a
     * newer one where it can), or no token within [TOTAL_WAIT_MS]. With a
     * token, [deviceSigner] is asked to sign D with the install's device key
     * (it returns null when the key is not registered); a missing or failed
     * signature only leaves the device fields out. Never throws.
     */
    suspend fun attest(
        context: Context,
        nonce: String?,
        nonceExpiresAtMs: Long,
        burst: JSONObject,
        sessionId: String,
        nowMs: Long = System.currentTimeMillis(),
        deviceSigner: (suspend (String) -> com.usesense.sdk.address.AddressDeviceKey.Signed?)? = null,
    ): JSONObject? {
        if (nonce.isNullOrEmpty() || isExpired(nonceExpiresAtMs, nowMs)) return null
        val burstId = burst.optString("burst_id", "").takeIf { it.isNotEmpty() } ?: return null
        val data = attestedData(nonce, burst, sessionId)
        return kotlinx.coroutines.coroutineScope {
            // Signed while the token is fetched, so the signature adds no wait of its own.
            val signing = deviceSigner?.let { sign ->
                async {
                    try {
                        kotlinx.coroutines.withTimeoutOrNull(com.usesense.sdk.address.AddressDeviceKey.SIGN_WAIT_MS) { sign(data) }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        null
                    }
                }
            }
            val token = try {
                kotlinx.coroutines.withTimeoutOrNull(totalWaitMs) { tokenSource(context, data) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }?.takeIf { it.isNotEmpty() }
            if (token == null) {
                signing?.cancel()
                return@coroutineScope null
            }
            encode(nonce, token, context.packageName, signing?.await())
        }
    }

    @JvmStatic
    fun isExpired(expiresAtMs: Long, nowMs: Long): Boolean = expiresAtMs in 1..nowMs
}

/**
 * A check-in or door step the server refused for this try only (contract,
 * "Refusals of a check-in"): nothing was recorded and the person may try
 * again. The run is not ended: it is read again and the step stays, with
 * the words below (FS2). Out of a run the same codes, plus the
 * init-session's limits, get their own words and never cost the token
 * (FS3).
 */
internal object HaaRefusal {
    val CODES = setOf("consent_required", "session_invalid", "session_used", "window_ended")

    @JvmStatic
    fun isRefusal(e: FlowError): Boolean = e.serverCode in CODES

    @JvmStatic
    fun checkInText(code: String?): String = when (code) {
        "consent_required" -> "We do not have your permission for check-ins. Start the check-in again to give it."
        "session_invalid" -> "Your selfie took too long to reach us. Please take the check-in again."
        "session_used" -> "That selfie was already used for a check-in. Please take the check-in again with a new selfie."
        "window_ended" -> "This address check has ended, so this check-in was not taken."
        else -> "This check-in did not go through. Please try again."
    }

    @JvmStatic
    fun doorText(code: String?): String = when (code) {
        "consent_required" -> "We do not have your permission for photos of the front. Start again to give it."
        "window_ended" -> "This address check has ended, so these photos were not taken."
        else -> "These photos did not go through. Please try again."
    }

    /** Out of a run: the check-in route and its init-session. Null when [code] is not one of these. */
    @JvmStatic
    fun outOfRunText(code: String?): String? = when (code) {
        "consent_required", "session_invalid", "session_used", "window_ended" -> checkInText(code)
        "rate_limited" -> "You have started as many check-ins as allowed today. Please try again tomorrow."
        "window_not_ready" -> "Your address check has not started yet. Please try again later."
        else -> null
    }

    /**
     * Out of a run, whether an error means the window token is gone: only a
     * 401 (token_invalid or token_expired), another token_ code, or an ended
     * window. A 403 consent_required, a refused check-in or a network error
     * never costs the person their token.
     */
    @JvmStatic
    fun forgetsToken(e: FlowError): Boolean {
        val code = e.serverCode
        if (code != null) return code.startsWith("token_") || code == "window_ended"
        return e.code == FlowError.Code.TOKEN_EXPIRED
    }

    /** The consent grant is awaited before the step goes on; one retry, then this inline message. */
    const val CONSENT_FAILED = "We could not save your permission. Check your connection and try again."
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
    /** v2: no claim that photos are blurred (no blur service exists, R13). */
    const val COPY_VERSION = "door_capture.v2"

    /**
     * The words on our door screen before any system prompt (PR-3), the copy
     * [COPY_VERSION] names. No line may say the photos are blurred or
     * otherwise altered until a blur service exists (contract, R13).
     */
    val INTRO_TEXT: List<String> = listOf(
        "Take one to three photos of the front of the place from outside: the door, the gate or the shop front, and any sign or number.",
        "Only the camera in this app is used, and we check your location as each photo is taken. The photos are kept as they are taken, so avoid people and number plates where you can.",
        "Next, your phone may ask to use the camera and your location.",
    )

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
    fun canSubmit(count: Int, min: Int = MIN_PHOTOS, max: Int = MAX_PHOTOS): Boolean = count in min..max

    @JvmStatic
    fun canTakeAnother(count: Int, max: Int = MAX_PHOTOS): Boolean = count < max

    /**
     * The documentType the photos are uploaded as, through the run's document
     * route: the server's store-only type for a photo of the building front
     * (hosted-document-upload.ts), never read as an ID document. The server
     * has no door-specific type.
     */
    const val DOCUMENT_TYPE = "frontage"

    /** The upload's captureMethod: the in-app camera only (DR-15). */
    const val CAPTURE_METHOD = "camera"

    /** DR-5: a photo answer always says `photo` (a scan answer is DoorScan's). */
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
    data class Outcome(val outcome: String?, val messageKey: String?, val rescanAllowed: Boolean, val checks: Map<String, String>) {
        /** Photos may be taken again: the server allows it, or asks for them (`retake`). */
        val retake: Boolean get() = rescanAllowed || outcome == OUTCOME_RETAKE
    }

    /** The door outcome when a shop's photos show no shop front (DR-19). */
    const val OUTCOME_RETAKE = "retake"
    const val SHOP_FRONT_KEY = "door.retake.shop_front"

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
        if (checks.isEmpty() && body.optString("outcome") != OUTCOME_RETAKE) return null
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
        // DR-19: a shop's photos without the shop front; the step keeps asking.
        if (outcome.outcome == OUTCOME_RETAKE) return VisionCheck.messageText(outcome.messageKey ?: SHOP_FRONT_KEY) ?: VisionCheck.messageText(SHOP_FRONT_KEY)!!
        outcome.messageKey?.let { VisionCheck.messageText(it) }?.let { return it }
        return when {
            outcome.outcome == "accepted" || vision == "pass" -> "Thanks. Your photos show the front of the place."
            vision == "fail" -> "These photos do not clearly show the outside of the place. Please take them again from outside."
            outcome.rescanAllowed -> "We could not use these photos. Please take them again."
            else -> "Thanks. We have your photos."
        }
    }
}
