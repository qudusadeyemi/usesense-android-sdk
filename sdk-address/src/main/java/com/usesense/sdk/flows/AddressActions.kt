package com.usesense.sdk.flows

import org.json.JSONObject

/**
 * Everything a location capture step asks for.
 *
 * Every field is optional and decoding never throws: a client that meets an
 * unknown field must ignore it and render sensible defaults, because the
 * alternative on a frozen contract is a crash mid-verification.
 */
data class LocationCaptureSpec(
    val toolId: String? = null,
    /**
     * Which rung to attempt. We may achieve a lower one and report it; we must
     * never report a higher one than we performed.
     */
    val rung: CaptureRung? = null,
    /**
     * Advisory, never a gate. We take the best fix inside the wait budget and
     * report the accuracy actually achieved. Treating it as a requirement
     * would hang in exactly the markets this exists for, where positioning
     * error from wireless and cell sources runs 20 to 50 m.
     */
    val accuracyTargetM: Double? = null,
    val maxWaitMs: Int = 20_000,
    val requireFrontagePhoto: Boolean = false,
    val requireAttestation: Boolean = false,
    /** Descriptors collected alongside the position. Same shape as a form's fields. */
    val descriptorFields: List<FormField> = emptyList(),
) {
    companion object {
        fun decode(raw: JSONObject): LocationCaptureSpec {
            val arr = raw.optJSONArray("descriptorFields")
            val fields = ArrayList<FormField>(arr?.length() ?: 0)
            if (arr != null) {
                for (i in 0 until arr.length()) fields.add(FormField.decode(arr.opt(i)))
            }
            return LocationCaptureSpec(
                toolId = raw.opt("toolId") as? String,
                rung = CaptureRung.fromWire(raw.opt("locationRung") as? String),
                accuracyTargetM = (raw.opt("locationAccuracyTargetM") as? Number)?.toDouble(),
                maxWaitMs = (raw.opt("locationMaxWaitMs") as? Number)?.toInt() ?: 20_000,
                requireFrontagePhoto = raw.optBoolean("requireFrontagePhoto", false),
                requireAttestation = raw.optBoolean("requireAttestation", false),
                descriptorFields = fields,
            )
        }
    }
}

/**
 * A Human at Address pending action, decoded from the raw action the core
 * runner hands over ([PendingAction.Extension]). Each kind is only sent to a
 * client that announced its capability, so only when this module is registered.
 */
internal sealed class AddressAction {
    /**
     * Location capture. Only sent to a client the server knows can render it;
     * every other client is served an ordinary `form` capture or nothing.
     */
    data class CaptureLocation(val spec: LocationCaptureSpec) : AddressAction()

    /**
     * Address capture (Human at Address, `address_capture_v1`): the address
     * as typed, with region pickers. Only sent to a client that announced
     * the capability; others get an ordinary `form` capture.
     */
    data class CaptureAddress(val config: AddressCaptureConfig) : AddressAction()

    /**
     * Check-in (`check_in_v1`): a location burst and a selfie, submitted
     * together. Only sent to a client that announced the capability.
     */
    data class CaptureCheckIn(
        val toolId: String?,
        /**
         * `checkInConfig.attestation_nonce`: what the check-in's Play
         * Integrity attestation is made over (contract, "Attestation").
         * Single use; null for a server that sends none.
         */
        val attestationNonce: String? = null,
        /** `checkInConfig.attestation_nonce_expires_at`, UTC milliseconds; 0 when not given. */
        val attestationNonceExpiresAtMs: Long = 0L,
        /** `subject_address.area`: the claimed address's area (R12); null when not sent. */
        val subjectArea: String? = null,
        /** `subject_address.region`. */
        val subjectRegion: String? = null,
        /** `operator_name`: who asked for the check. */
        val operatorName: String? = null,
        /** `checkInConfig.unannounced` (RE-24): the 20-minute countdown applies (SDK-35). */
        val unannounced: Boolean = false,
        /** `checkInConfig.expires_at`, UTC milliseconds; 0 when not given. */
        val expiresAtMs: Long = 0L,
        /** `window_id`: the window the check-in is for. */
        val windowId: String? = null,
    ) : AddressAction()

    /**
     * Door photos (`door_photo_v1`): one to three photos of the front of the
     * place from the in-app camera. Only sent to a client that announced the
     * capability. [minPhotos] and [maxPhotos] are the action's `min_photos`
     * and `max_photos`, held to 1..3. [scan] is the optional `scan` block
     * (Phase 2b), sent only to a client that announced `door_scan_v1`.
     */
    data class CaptureDoor(
        val toolId: String?,
        val minPhotos: Int = 1,
        val maxPhotos: Int = 3,
        val scan: DoorScanBlock? = null,
    ) : AddressAction()

    /**
     * Background observation (`residency_observation_v1`, Human at Address
     * Phase 2): the setup in stages, then the run is handed back to the host
     * with state `pending` and [FlowRunResult.pendingReason]
     * `awaiting_observation`. Only sent to a client that announced the
     * capability.
     */
    data class Observation(val stepId: String?, val windowId: String?, val config: ObservationActionConfig) : AddressAction()

    /**
     * Agent visit availability (`agent_visit_v1`, Human at Address Phase 3, AV-21):
     * the days and time of day the person is usually at the address, the
     * consent to share them with the agent, and what to expect. Only sent to
     * a client that announced the capability; others get the server's form.
     */
    data class CaptureVisit(val config: VisitCaptureConfig) : AddressAction()

}

/** Decodes the Human at Address kinds out of a raw pending action. */
internal object AddressActions {
    /** The `capture` variants this module renders. */
    val CAPTURE_KINDS: Set<String> = setOf("location", "address", "check_in", "door", "observation", "visit")

    /** Top-level kinds this module renders: the observation action, should it come as its own kind. */
    val ACTION_KINDS: Set<String> = setOf("observation")

    /** The action in [raw], or null when it is not one of this module's kinds. */
    @JvmStatic
    fun decode(raw: JSONObject): AddressAction? {
        val kind = raw.optString("kind", "")
        val capture = if (kind == "capture") raw.optString("capture", "") else kind
        return when (capture) {
            "location" -> AddressAction.CaptureLocation(spec = LocationCaptureSpec.decode(raw))
            // Map search waits for a provider (AC-13): a step that offers
            // only the map is still this kind; the runner asks the server
            // for its form fallback instead (AddressCapture.formFallbackInputs).
            "address" -> AddressAction.CaptureAddress(AddressCaptureConfig.decode(raw))
            "check_in" -> {
                val cfg = raw.optJSONObject("checkInConfig")
                AddressAction.CaptureCheckIn(
                    toolId = raw.opt("toolId") as? String,
                    attestationNonce = cfg?.optStringOrNull("attestation_nonce"),
                    attestationNonceExpiresAtMs = CheckInCapture.isoMs(cfg?.optString("attestation_nonce_expires_at", "") ?: ""),
                    subjectArea = raw.optJSONObject("subject_address")?.optStringOrNull("area"),
                    subjectRegion = raw.optJSONObject("subject_address")?.optStringOrNull("region"),
                    operatorName = raw.optStringOrNull("operator_name"),
                    unannounced = cfg?.optBoolean("unannounced", false) ?: false,
                    expiresAtMs = CheckInCapture.isoMs(cfg?.optString("expires_at", "") ?: ""),
                    windowId = raw.optStringOrNull("window_id"),
                )
            }
            "door" -> {
                val max = raw.optInt("max_photos", 3).coerceIn(1, 3)
                AddressAction.CaptureDoor(
                    toolId = raw.opt("toolId") as? String,
                    minPhotos = raw.optInt("min_photos", 1).coerceIn(1, max),
                    maxPhotos = max,
                    scan = DoorScan.decodeBlock(raw.optJSONObject("scan")),
                )
            }
            // haa-phase2-contract.md section 1: `{kind: "capture", capture: "observation",
            // step_id, window_id, fallback, observationConfig}`. `fallback` is the
            // Phase 1 check_in action the server serves itself when the route is or
            // becomes check_in, so it is not read here.
            "observation" -> AddressAction.Observation(
                stepId = raw.optStringOrNull("step_id") ?: raw.optStringOrNull("stepId"),
                windowId = raw.optStringOrNull("window_id"),
                config = ObservationActionConfig.decode(raw.optJSONObject("observationConfig")),
            )
            // Phase 3 contract: the agent visit screens (agent_visit_v1).
            "visit" -> AddressAction.CaptureVisit(VisitCaptureConfig.decode(raw))
            else -> null
        }
    }

    /** As [decode], for the action the core runner handed over. */
    @JvmStatic
    fun decode(action: PendingAction.Extension): AddressAction? = decode(action.raw)

    private fun JSONObject.optStringOrNull(name: String): String? {
        if (!has(name) || isNull(name)) return null
        return optString(name, "").takeIf { it.isNotEmpty() }
    }
}
