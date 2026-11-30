package com.usesense.sdk.flows

/**
 * Location capture, address ladder rung 0.
 *
 * The contract-critical half is kept pure and free of the Android framework on
 * purpose. What goes on the wire is a frozen contract that five clients
 * implement independently (see location-capture-contract.md in the watchtower
 * repo), so payload construction is a plain function with JVM unit tests
 * rather than something buried in a location callback.
 *
 * The governing rule of this whole surface: it never terminates the step in
 * failure. A denied permission, location switched off at the system level, a
 * fix that never arrives; every one of those still submits the descriptors and
 * advances, at a lower rung. Blocking would abandon exactly the subjects the
 * capture ladder exists to include, and a low-confidence record that can be
 * upgraded is worth more than a failed onboarding.
 */

/** How a subject's position was established, strongest first. */
enum class CaptureRung(val wire: String) {
    VALIDATED_AUTOCOMPLETE("validated_autocomplete"),
    AT_THE_DOOR("at_the_door"),
    PASSIVE_INFERENCE("passive_inference"),
    WALK_TRACE("walk_trace"),
    SPOKEN_DESCRIPTION("spoken_description"),
    NEIGHBOUR_MATCH("neighbour_match"),
    AGENT_VISIT("agent_visit");

    companion object {
        /**
         * Unknown values return null rather than throwing. The server takes
         * the weaker of its own ceiling and whatever we report, so falling
         * back costs nothing and cannot overstate the evidence.
         */
        fun fromWire(value: String?): CaptureRung? = entries.firstOrNull { it.wire == value }
    }
}

/** A position fix as the device reports it: the best reading of a burst. */
internal data class LocationFix(
    val latitude: Double,
    val longitude: Double,
    /** Horizontal accuracy in metres, when the device reported one. */
    val accuracyM: Float? = null,
    /**
     * A reading in the burst came from a mock location provider. Internal
     * only: the frozen wire shape has no mock field, so a mocked fix is never
     * submitted as a position at all (see [LocationCapture.buildInputs]).
     */
    val mocked: Boolean = false,
)

/** One platform reading inside a burst, before it is reduced to a [LocationFix]. */
internal data class LocationReading(
    val latitude: Double,
    val longitude: Double,
    /** Horizontal accuracy in metres, when the device reported one. */
    val accuracyM: Float? = null,
    /** The platform flagged the reading as coming from a mock provider. */
    val mock: Boolean = false,
    /** How old the reading was when it reached us, in milliseconds. */
    val ageMs: Long = 0L,
    /** Wall-clock time of the fix (UTC milliseconds), 0 when unknown. Sent with a check-in or door burst. */
    val capturedAtMs: Long = 0L,
    /**
     * When the fix was taken on the monotonic clock
     * (Location.elapsedRealtimeNanos), 0 when unknown. A burst judges a
     * reading's age on this clock: the fix's wall time comes from the
     * provider (GPS time) and need not agree with the phone's clock.
     */
    val realtimeNanos: Long = 0L,
)

/**
 * The location burst: readings over a bounded wait, reduced on the device to
 * the single fix the frozen wire shape carries.
 *
 * The contract is "keep sampling until the accuracy target is reached or the
 * wait runs out, then return the best fix with the accuracy actually
 * achieved". So when the step names a target, only the target or the clock
 * ends the burst, and the best [MAX_FIXES] readings are kept meanwhile. With
 * no target there is nothing to wait for, and the burst ends at [MAX_FIXES]
 * readings (HaA spec 8.4: a burst is up to 5 fixes).
 */
internal object LocationBurst {
    const val MAX_FIXES = 5

    /** Readings older than this when they arrive are dropped (HaA spec SDK-13). */
    const val MAX_AGE_MS = 60_000L

    const val DEFAULT_MAX_WAIT_MS = 20_000
    private const val MIN_WAIT_MS = 1_000
    private const val MAX_WAIT_MS = 60_000

    /** A reading counts when its coordinates are usable and it is fresh. */
    @JvmStatic
    fun accepts(reading: LocationReading): Boolean =
        LocationCapture.isUsableFix(reading.latitude, reading.longitude) && reading.ageMs <= MAX_AGE_MS

    /**
     * The fix a burst yields: the reading with the smallest accuracy radius,
     * the later one on a tie. A reading without an accuracy ranks last.
     *
     * `mocked` is true when any reading in the burst was mocked, not only the
     * one chosen: a burst that saw a mock provider must not present its best
     * reading as clean. [sawMock] carries that across readings [keepBest]
     * has already dropped.
     */
    @JvmStatic
    @JvmOverloads
    fun reduce(readings: List<LocationReading>, sawMock: Boolean = false): LocationFix? {
        val usable = readings.filter(::accepts)
        var best: LocationReading? = null
        for (r in usable) {
            if (best == null || radius(r) <= radius(best)) best = r
        }
        val chosen = best ?: return null
        return LocationFix(
            latitude = chosen.latitude,
            longitude = chosen.longitude,
            accuracyM = chosen.accuracyM,
            mocked = sawMock || usable.any { it.mock },
        )
    }

    /**
     * The [MAX_FIXES] most accurate usable readings, in arrival order, so a
     * long burst that is still waiting for its target holds a bounded list.
     */
    @JvmStatic
    fun keepBest(readings: List<LocationReading>): List<LocationReading> {
        val usable = readings.filter(::accepts)
        if (usable.size <= MAX_FIXES) return usable
        // Later readings win ties, as in reduce.
        val keep = usable.withIndex()
            .sortedWith(compareBy<IndexedValue<LocationReading>> { radius(it.value) }.thenByDescending { it.index })
            .take(MAX_FIXES)
            .map { it.index }
            .toSet()
        return usable.filterIndexed { i, _ -> i in keep }
    }

    /**
     * True once no further reading is needed. With a target, only meeting it
     * completes the burst (the clock is the caller's). Without one, the burst
     * is complete at [MAX_FIXES] readings.
     */
    @JvmStatic
    fun isComplete(readings: List<LocationReading>, accuracyTargetM: Double?): Boolean {
        val usable = readings.filter(::accepts)
        if (accuracyTargetM == null || accuracyTargetM.isNaN() || accuracyTargetM <= 0.0) {
            return usable.size >= MAX_FIXES
        }
        return usable.any { radius(it) <= accuracyTargetM }
    }

    /** The wait the step asked for, kept inside sane bounds. */
    @JvmStatic
    fun waitMs(requested: Int): Int =
        if (requested <= 0) DEFAULT_MAX_WAIT_MS else requested.coerceIn(MIN_WAIT_MS, MAX_WAIT_MS)

    private fun radius(r: LocationReading): Double {
        val a = r.accuracyM
        return if (a == null || a.isNaN() || a < 0f) Double.POSITIVE_INFINITY else a.toDouble()
    }
}

/**
 * What the surface knows about the position, for the status line.
 *
 * [RATIONALE] is the state before the system prompt: the surface says why it
 * wants the location and waits for the person to agree. [APPROXIMATE] is a
 * position taken under an approximate-only grant: a real fix, submitted with
 * the accuracy the device reported, never treated as a refusal. [BLOCKED] is
 * a refusal the system will not prompt for again, so only Settings can
 * change it. [UNCONFIRMED] is a burst that saw a mock location provider: no
 * position is submitted for it. No state stops the person from continuing.
 */
internal enum class LocationCaptureState {
    IDLE, RATIONALE, ACQUIRING, READY, APPROXIMATE, DENIED, BLOCKED, UNAVAILABLE, UNCONFIRMED
}

/** The one thing the person can do about the current state, if anything. */
internal enum class LocationAction(val label: String) {
    /** Show the system location prompt. */
    ASK("Share my location"),

    /** The prompt will not show again: open this app's page in Settings. */
    OPEN_SETTINGS("Open Settings"),

    /** Ask to upgrade an approximate grant to a precise one. */
    ASK_PRECISE("Use precise location"),

    /** Take the burst again, for example after switching location on. */
    RETRY("Try again"),
}

/**
 * What the person's answer to the location prompt allows.
 *
 * Since Android 12 the prompt offers "Approximate" next to "Precise", so a
 * grant of the coarse permission alone is an ordinary answer. It still yields
 * a position, so it must never be read as a refusal.
 */
internal enum class LocationGrant {
    /** Fine location granted. */
    PRECISE,

    /** Only coarse location granted. A position is still available. */
    APPROXIMATE,

    /** Refused, and the system will show the prompt again if we ask. */
    DENIED,

    /** Refused, and the system will not show the prompt again. Only Settings can change it. */
    PERMANENTLY_DENIED;

    /** True when a position can be read at all. */
    val canLocate: Boolean get() = this == PRECISE || this == APPROXIMATE
}

internal object LocationPermissions {
    const val GPS = "gps"
    const val NETWORK = "network"
    const val FUSED = "fused"

    /** First Android release where a coarse-only app may listen to any provider. */
    private const val API_S = 31

    /**
     * A prompt that returns faster than this was never shown: the system
     * answered for the person.
     */
    const val PROMPT_NOT_SHOWN_MS = 350L

    /**
     * Whether the runner can run a location step in this app, from what the
     * app's merged manifest declares. The SDK declares neither permission.
     *
     * Coarse (alone or with fine) always works. Fine alone works below
     * Android 12; from Android 12 the system does not reliably show a prompt
     * for fine without coarse, so that app is treated as not supporting
     * location rather than offered a button that does nothing, unless it
     * already holds a grant ([alreadyGranted]) and needs no prompt at all.
     */
    @JvmStatic
    @JvmOverloads
    fun supported(
        fineDeclared: Boolean,
        coarseDeclared: Boolean,
        sdkInt: Int,
        alreadyGranted: Boolean = false,
    ): Boolean = when {
        !fineDeclared && !coarseDeclared -> false
        coarseDeclared -> true
        else -> sdkInt < API_S || alreadyGranted
    }

    /**
     * Whether the system will show the prompt if we ask again, with neither
     * permission granted.
     *
     * `shouldShowRequestPermissionRationale` alone cannot tell: it is false
     * both when the person has refused for good and when they have never
     * refused. So it is read before and after the prompt:
     *
     * - true after: refused once, the prompt will show again.
     * - true before, false after: this answer was the final refusal.
     * - false before and after, and the prompt returned at once: it was
     *   never shown, the refusal was already final.
     * - false before and after, and the prompt took a while: the person
     *   dismissed it without answering (Android 11 and up). Not a refusal,
     *   so one more ask is allowed; if that one returns at once, it is final.
     */
    @JvmStatic
    fun canAskAgain(rationaleBefore: Boolean, rationaleAfter: Boolean, promptMs: Long): Boolean = when {
        rationaleAfter -> true
        rationaleBefore -> false
        else -> promptMs >= PROMPT_NOT_SHOWN_MS
    }

    /**
     * Maps the two runtime grants onto a [LocationGrant]. [canAskAgain] (see
     * the function of that name) only matters when neither was granted.
     */
    @JvmStatic
    fun grant(fineGranted: Boolean, coarseGranted: Boolean, canAskAgain: Boolean): LocationGrant = when {
        fineGranted -> LocationGrant.PRECISE
        coarseGranted -> LocationGrant.APPROXIMATE
        canAskAgain -> LocationGrant.DENIED
        else -> LocationGrant.PERMANENTLY_DENIED
    }

    /**
     * The platform providers to listen to, in order, for a grant.
     *
     * Before Android 12 the GPS provider needs the fine permission: asking it
     * for updates with only coarse throws a SecurityException, which is how an
     * approximate grant used to end up reported as denied. So an approximate
     * grant listens to the network provider there, and from Android 12, where
     * the platform coarsens every provider for a coarse-only app, to the
     * network, fused and GPS providers.
     */
    @JvmStatic
    fun providers(grant: LocationGrant, enabled: Collection<String>, sdkInt: Int): List<String> {
        val candidates = when (grant) {
            LocationGrant.PRECISE -> listOf(GPS, NETWORK)
            LocationGrant.APPROXIMATE -> if (sdkInt >= API_S) listOf(NETWORK, FUSED, GPS) else listOf(NETWORK)
            LocationGrant.DENIED, LocationGrant.PERMANENTLY_DENIED -> emptyList()
        }
        return candidates.filter { it in enabled }
    }
}

internal object LocationCapture {

    /**
     * The capability string that tells the server this client renders the
     * `location` capture kind. The server sends the kind only to a client that
     * declares it; without it the location burst is skipped (HaA spec 8.2).
     */
    const val CAPABILITY = "location_v1"

    /**
     * The capabilities the Flow runner Activity declares. `location_v1` is
     * added only when the host app declares the location permissions (see
     * [LocationPermissions.supported]): the SDK does not declare them, so an
     * app that has not opted in never announces the kind and the server skips
     * the location step. A bare [FlowsClient] never declares it: only the
     * Activity can render the step.
     */
    @JvmStatic
    fun runnerCapabilities(locationSupported: Boolean): List<String> =
        if (locationSupported) {
            DeviceTrustSignals.RUNNER_CAPABILITIES + CAPABILITY
        } else {
            DeviceTrustSignals.RUNNER_CAPABILITIES
        }

    /** A held fix older than this is taken again before it is submitted. */
    const val MAX_HELD_FIX_AGE_MS = 120_000L

    /** True when a fix has been held too long to still mean "here, now". */
    @JvmStatic
    fun isStale(heldForMs: Long): Boolean = heldForMs > MAX_HELD_FIX_AGE_MS

    /**
     * Keys this client writes itself. A descriptor field with one of these
     * keys (or a near-miss of one) is dropped, always, so a typed value can
     * never stand in for a coordinate, the rung or the photo id, and a
     * no-fix submit can never carry a "latitude" someone typed.
     */
    val RESERVED_KEYS: Set<String> = setOf(
        "latitude", "longitude", "accuracy_m", "attested", "rung", "frontage_document_id",
        "lat", "lng", "accuracyM",
    )

    /**
     * The message for a server `invalid_input` that names no field on the
     * form: errors keyed by something the form does not show, or no keyed
     * error at all. Null when every error has a field to sit under.
     */
    @JvmStatic
    fun unplacedError(errors: Map<String, String>, fieldKeys: Collection<String>, message: String?): String? {
        val unplaced = errors.filterKeys { it !in fieldKeys }.values.filter { it.isNotBlank() }.distinct()
        return when {
            unplaced.isNotEmpty() -> unplaced.joinToString(" ")
            errors.isEmpty() -> message?.takeIf { it.isNotBlank() }
            else -> null
        }
    }

    /**
     * A fix is usable only if both coordinates are in range and it is not null
     * island.
     *
     * `0, 0` means the device failed and reported zeroes. Submitting it would
     * mint a Place in the Gulf of Guinea inside a registry shared across every
     * customer, and a poisoned Place propagates to every future subject who
     * resolves onto it. The server rejects it too; catching it here saves a
     * pointless round trip and lets the subject retry.
     */
    @JvmStatic
    fun isUsableFix(latitude: Double, longitude: Double): Boolean {
        if (latitude.isNaN() || longitude.isNaN()) return false
        if (latitude.isInfinite() || longitude.isInfinite()) return false
        if (latitude < -90.0 || latitude > 90.0) return false
        if (longitude < -180.0 || longitude > 180.0) return false
        if (latitude == 0.0 && longitude == 0.0) return false
        return true
    }

    /**
     * Builds the exact `inputs` payload for an advance call.
     *
     * Rules enforced here rather than trusted to the caller:
     *
     * - No fix means no coordinates at all and the rung drops to
     *   `spoken_description`, because the descriptors are still worth having
     *   and the rung says precisely what this evidence is.
     * - A mocked fix is no fix. The wire shape has no mock field, so the only
     *   way not to pass a mocked position off as a real one is not to send it.
     * - The rung is what was performed, not what was asked for. A device fix
     *   is `at_the_door`; a step that asked for anything stronger or
     *   different (an agent visit, a walk trace) does not get it echoed back.
     *   Only a step that asked for `spoken_description` gets that.
     * - `attested` is always false. Nothing on this client is hardware
     *   attested, so it never claims to be, like the iOS and web clients.
     * - Descriptor keys in [RESERVED_KEYS] are dropped.
     */
    @JvmStatic
    @JvmOverloads
    fun buildInputs(
        fix: LocationFix?,
        descriptors: Map<String, Any>,
        requestedRung: CaptureRung?,
        frontageDocumentId: String? = null,
    ): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        for ((k, v) in descriptors) if (k !in RESERVED_KEYS) out[k] = v
        if (!frontageDocumentId.isNullOrEmpty()) {
            out["frontage_document_id"] = frontageDocumentId
        }

        if (fix == null || fix.mocked || !isUsableFix(fix.latitude, fix.longitude)) {
            out["rung"] = CaptureRung.SPOKEN_DESCRIPTION.wire
            return out
        }

        out["latitude"] = fix.latitude
        out["longitude"] = fix.longitude
        fix.accuracyM
            ?.takeIf { !it.isNaN() && !it.isInfinite() && it >= 0f }
            ?.let { out["accuracy_m"] = Math.round(it) }
        out["attested"] = false
        out["rung"] = performedRung(requestedRung).wire
        return out
    }

    /** The rung a device fix reports: never above what this client performed. */
    @JvmStatic
    fun performedRung(requestedRung: CaptureRung?): CaptureRung =
        if (requestedRung == CaptureRung.SPOKEN_DESCRIPTION) CaptureRung.SPOKEN_DESCRIPTION else CaptureRung.AT_THE_DOOR

    /**
     * [buildInputs] as the JSON object sent under `inputs` on advance. The
     * only keys this client ever adds to the descriptors are `latitude`,
     * `longitude`, `accuracy_m`, `attested`, `rung` and
     * `frontage_document_id`. The shape is frozen: nothing may be added,
     * renamed or retyped here.
     */
    @JvmStatic
    fun encodeInputs(
        fix: LocationFix?,
        descriptors: Map<String, Any>,
        requestedRung: CaptureRung?,
        frontageDocumentId: String? = null,
    ): org.json.JSONObject {
        val inputs = org.json.JSONObject()
        for ((k, v) in buildInputs(fix, descriptors, requestedRung, frontageDocumentId)) inputs.put(k, v)
        return inputs
    }

    /** The surface state for a fix in hand, under the current grant. */
    @JvmStatic
    fun stateForFix(fix: LocationFix, grant: LocationGrant): LocationCaptureState = when {
        fix.mocked -> LocationCaptureState.UNCONFIRMED
        grant == LocationGrant.APPROXIMATE -> LocationCaptureState.APPROXIMATE
        else -> LocationCaptureState.READY
    }

    /** The surface state for the answer to a location prompt, before any reading. */
    @JvmStatic
    fun stateFor(grant: LocationGrant): LocationCaptureState = when (grant) {
        LocationGrant.PRECISE, LocationGrant.APPROXIMATE -> LocationCaptureState.ACQUIRING
        LocationGrant.DENIED -> LocationCaptureState.DENIED
        LocationGrant.PERMANENTLY_DENIED -> LocationCaptureState.BLOCKED
    }

    /**
     * What the status line offers for a state.
     *
     * [canAskPrecise] is true while an upgrade from approximate to precise is
     * worth offering: the platform has an upgrade prompt (Android 12 and up)
     * and it has not been offered on this step yet.
     */
    @JvmStatic
    fun actionFor(state: LocationCaptureState, canAskPrecise: Boolean = false): LocationAction? = when (state) {
        LocationCaptureState.RATIONALE, LocationCaptureState.DENIED -> LocationAction.ASK
        LocationCaptureState.BLOCKED -> LocationAction.OPEN_SETTINGS
        LocationCaptureState.APPROXIMATE -> if (canAskPrecise) LocationAction.ASK_PRECISE else null
        LocationCaptureState.UNAVAILABLE, LocationCaptureState.UNCONFIRMED -> LocationAction.RETRY
        LocationCaptureState.IDLE, LocationCaptureState.ACQUIRING, LocationCaptureState.READY -> null
    }

    /**
     * Human status text for each state.
     *
     * The rationale is shown before the system prompt and says what the
     * location is for (confirming the address), that it is read once, and
     * that it is not tracked. The denied, blocked and unavailable strings all
     * say the subject can continue, because they can. Telling them otherwise
     * is how a recoverable moment becomes an abandoned onboarding.
     */
    @JvmStatic
    @JvmOverloads
    fun statusText(state: LocationCaptureState, accuracyM: Float? = null): String? = when (state) {
        LocationCaptureState.IDLE -> null
        LocationCaptureState.RATIONALE ->
            "To confirm this address we check where you are once, right now. " +
                "Your location is not tracked afterwards."
        LocationCaptureState.ACQUIRING -> "Finding your location…"
        LocationCaptureState.READY ->
            if (accuracyM != null && !accuracyM.isNaN()) {
                "Location found, accurate to about ${distanceText(accuracyM)}"
            } else {
                "Location found"
            }
        LocationCaptureState.APPROXIMATE ->
            if (accuracyM != null && !accuracyM.isNaN()) {
                "Approximate location found, accurate to about ${distanceText(accuracyM)}"
            } else {
                "Approximate location found"
            }
        LocationCaptureState.DENIED ->
            "Location was not shared. You can still continue without it."
        LocationCaptureState.BLOCKED ->
            "Location is turned off for this app. Turn it on in Settings, or you can still continue without it."
        LocationCaptureState.UNAVAILABLE ->
            "We could not get your location. You can still continue below."
        LocationCaptureState.UNCONFIRMED ->
            "We could not confirm your location on this device. You can still continue below."
    }

    /** Metres below one kilometre, whole kilometres above: an approximate fix is often 2 km wide. */
    private fun distanceText(metres: Float): String =
        if (metres < 1000f) "${Math.round(metres)} m" else "${Math.round(metres / 1000f)} km"
}
