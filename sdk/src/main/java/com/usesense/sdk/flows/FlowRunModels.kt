package com.usesense.sdk.flows

import org.json.JSONException
import org.json.JSONObject

/** Server-driven Flow Run state. */
enum class FlowRunState(val wire: String) {
    PENDING("pending"),
    IN_PROGRESS("in_progress"),
    STALLED("stalled"),
    AWAITING_REVIEW("awaiting_review"),
    COMPLETED("completed"),
    ERRORED("errored"),
    ABANDONED("abandoned"),
    CANCELLED("cancelled");

    companion object {
        fun fromWire(s: String): FlowRunState = values().firstOrNull { it.wire == s } ?: PENDING
    }
}

enum class FlowOutcome(val wire: String) {
    APPROVE("APPROVE"),
    REJECT("REJECT"),
    MANUAL_REVIEW("MANUAL_REVIEW");

    companion object {
        fun fromWire(s: String?): FlowOutcome? = values().firstOrNull { it.wire == s }
    }
}

/**
 * Per-field type the SDK uses to choose the right native input control.
 * Mirrors modules/flows/types.ts in usesense-watchtower — keep both in sync.
 */
enum class FormFieldType(val wire: String) {
    TEXT("text"), EMAIL("email"), TEL("tel"), NUMBER("number"),
    DATE("date"), SELECT("select"), CHECKBOX("checkbox"), COUNTRY("country");
    companion object {
        fun fromWire(s: String?): FormFieldType = values().firstOrNull { it.wire == s } ?: TEXT
    }
}

/**
 * One typed input on a form-capture step. A plain string on the wire becomes
 * a default text field; an object payload carries the full per-field metadata
 * so the runner can render the right input primitive, run the validators, and
 * surface inline errors.
 */
data class FormField(
    val key: String,
    val type: FormFieldType = FormFieldType.TEXT,
    val label: String? = null,
    val hint: String? = null,
    val placeholder: String? = null,
    val required: Boolean = true,
    /** Raw initial value: String / Boolean / Number depending on type. */
    val initial: Any? = null,
    val validators: Validators? = null,
    val options: List<Option>? = null,
    val allowedCountries: List<String>? = null,
) {
    data class Validators(
        val pattern: String? = null,
        val minLength: Int? = null,
        val maxLength: Int? = null,
        val minNumber: Double? = null,
        val maxNumber: Double? = null,
        val minString: String? = null,
        val maxString: String? = null,
        val errorMessage: String? = null,
    )

    data class Option(val value: String, val label: String)

    companion object {
        fun decode(any: Any?): FormField {
            if (any is String) return FormField(key = any)
            val raw = any as? JSONObject ?: return FormField(key = "")
            val type = FormFieldType.fromWire(raw.optString("type", "text"))
            val validators = raw.optJSONObject("validators")?.let { v ->
                Validators(
                    pattern = v.optStringOrNull("pattern"),
                    minLength = v.optIntOrNull("min_length"),
                    maxLength = v.optIntOrNull("max_length"),
                    minNumber = v.opt("min").asDoubleOrNull(),
                    maxNumber = v.opt("max").asDoubleOrNull(),
                    minString = (v.opt("min") as? String),
                    maxString = (v.opt("max") as? String),
                    errorMessage = v.optStringOrNull("error_message"),
                )
            }
            val options = raw.optJSONArray("options")?.let { arr ->
                val out = ArrayList<Option>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val v = o.optStringOrNull("value") ?: continue
                    val l = o.optStringOrNull("label") ?: continue
                    out.add(Option(v, l))
                }
                out
            }
            return FormField(
                key = raw.optString("key", ""),
                type = type,
                label = raw.optStringOrNull("label"),
                hint = raw.optStringOrNull("hint"),
                placeholder = raw.optStringOrNull("placeholder"),
                required = if (raw.has("required")) raw.optBoolean("required", true) else true,
                initial = if (raw.has("initial")) raw.opt("initial") else null,
                validators = validators,
                options = options,
                allowedCountries = raw.optJSONArray("allowed_countries").toStringList().ifEmpty { null },
            )
        }
    }
}

enum class InfoBulletIcon(val wire: String) {
    CHECK("check"), SHIELD("shield"), CAMERA("camera"), WARNING("warning"), INFO("info");
    companion object {
        fun fromWire(s: String?): InfoBulletIcon? = values().firstOrNull { it.wire == s }
    }
}

data class InfoBullet(val icon: InfoBulletIcon?, val text: String)

data class InfoCta(
    val label: String,
    /** When set, the SDK opens this URL in a Chrome Custom Tab (or ACTION_VIEW
     *  fallback) and advances the run after the subject returns. */
    val openUrl: String?,
)

data class InfoSecondaryCta(val label: String, val action: Action) {
    enum class Action(val wire: String) {
        CANCEL("cancel"), ADVANCE("advance");
        companion object {
            fun fromWire(s: String?): Action? = values().firstOrNull { it.wire == s }
        }
    }
}

/**
 * Server-driven info screen. Subsumes `redirect_to_consent` for downgrade-safe
 * shapes (see action-contract.mdx). Unknown bullet icons render as the
 * default info glyph; never block on them.
 */
data class InfoAction(
    val title: String,
    val body: String?,
    val imageUrl: String?,
    val bullets: List<InfoBullet>,
    val primary: InfoCta,
    val secondary: InfoSecondaryCta?,
) {
    companion object {
        fun decode(raw: JSONObject): InfoAction {
            val title = raw.optString("title", "")
            val primaryRaw = raw.optJSONObject("primary_cta")
                ?: throw FlowError(FlowError.Code.UNSUPPORTED_ACTION, "info.primary_cta missing")
            val primary = InfoCta(
                label = primaryRaw.optString("label", ""),
                openUrl = primaryRaw.optString("open_url", "").takeIf { it.isNotEmpty() },
            )
            val secondary = raw.optJSONObject("secondary_cta")?.let { s ->
                val action = InfoSecondaryCta.Action.fromWire(s.optString("action", "")) ?: return@let null
                InfoSecondaryCta(label = s.optString("label", ""), action = action)
            }
            val bulletsArr = raw.optJSONArray("bullets")
            val bullets = ArrayList<InfoBullet>(bulletsArr?.length() ?: 0)
            if (bulletsArr != null) for (i in 0 until bulletsArr.length()) {
                val b = bulletsArr.optJSONObject(i) ?: continue
                val text = b.optString("text", "")
                if (text.isEmpty()) continue
                bullets.add(InfoBullet(icon = InfoBulletIcon.fromWire(b.optString("icon", null)), text = text))
            }
            return InfoAction(
                title = title,
                body = raw.optString("body", "").takeIf { it.isNotEmpty() },
                imageUrl = raw.optString("image_url", "").takeIf { it.isNotEmpty() },
                bullets = bullets,
                primary = primary,
                secondary = secondary,
            )
        }
    }
}

/** One ID-type option for the id_number capture step (e.g. NIN / BVN). */
data class IdTypeSpec(
    val value: String,
    val label: String,
    val hint: String?,
    val field: String,
    val maxLength: Int?,
    val numeric: Boolean,
) {
    companion object {
        fun decode(raw: JSONObject): IdTypeSpec? {
            val value = raw.opt("value") as? String ?: return null
            val label = raw.opt("label") as? String ?: return null
            val field = raw.opt("field") as? String ?: return null
            return IdTypeSpec(
                value = value,
                label = label,
                hint = raw.opt("hint") as? String,
                field = field,
                maxLength = if (raw.has("maxLength")) raw.optInt("maxLength") else null,
                numeric = raw.optBoolean("numeric", false),
            )
        }
    }
}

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
 * The action the server parked at. The runner reads it and renders the
 * matching native surface. A kind this SDK version does not know decodes as
 * [Unsupported] (the runner shows a retry screen and reports
 * FlowError.UNSUPPORTED_ACTION once) instead of failing the whole run view.
 * See `guides/flows/action-contract` in the API docs.
 */
sealed class PendingAction {
    data class CaptureFace(val toolId: String?) : PendingAction()
    data class CaptureDocument(
        val category: String,
        val documentTypes: List<String>,
        val issuingCountries: List<String>,
        /** "rear" (default) or "front". */
        val camera: String?,
        /** Allowed methods, operator-configurable per step. Defaults to both. */
        val captureMethods: List<String>,
    ) : PendingAction()
    data class CaptureForm(val fields: List<FormField>) : PendingAction()
    /**
     * Location capture. Only sent to a client the server knows can render it;
     * every other client is served an ordinary `form` capture or nothing.
     */
    data class CaptureLocation(val spec: LocationCaptureSpec) : PendingAction()
    data class CaptureIdNumber(val idTypes: List<IdTypeSpec>) : PendingAction()

    /**
     * Address capture (Human at Address, `address_capture_v1`): the address
     * as typed, with region pickers. Only sent to a client that announced
     * the capability; others get an ordinary `form` capture.
     */
    data class CaptureAddress(val config: AddressCaptureConfig) : PendingAction()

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
    ) : PendingAction()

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
    ) : PendingAction()

    /**
     * Background observation (`residency_observation_v1`, Human at Address
     * Phase 2): the setup in stages, then the run is handed back to the host
     * with state `pending` and [FlowRunResult.pendingReason]
     * `awaiting_observation`. Only sent to a client that announced the
     * capability.
     */
    data class Observation(val stepId: String?, val windowId: String?, val config: ObservationActionConfig) : PendingAction()

    /**
     * Agent visit availability (`agent_visit_v1`, Human at Address Phase 3, AV-21):
     * the days and time of day the person is usually at the address, the
     * consent to share them with the agent, and what to expect. Only sent to
     * a client that announced the capability; others get the server's form.
     */
    data class CaptureVisit(val config: VisitCaptureConfig) : PendingAction()

    /** Device Trust with no camera: post the device's signals with [nonce]. */
    data class CaptureDevice(val toolId: String?, val nonce: String?) : PendingAction()
    data class Info(val info: InfoAction) : PendingAction()
    data class RedirectToConsent(val consentUrl: String) : PendingAction()

    /**
     * The run is held for a human reviewer (run state `awaiting_review`).
     * Nothing is left for the person to do: the runner shows the review end
     * screen and reports the result. [instructions] is the operator's note to
     * the reviewer; it is kept for the host app but never shown to the person.
     */
    data class AwaitReview(val stepId: String?, val instructions: String?) : PendingAction()

    /**
     * A pending action this SDK version cannot render: an unknown kind, an
     * unknown capture variant, or a malformed known shape. [kind] is the wire
     * kind (plus the capture variant, e.g. `capture:selfie_video`); [reason]
     * says what was not understood.
     */
    data class Unsupported(val kind: String, val reason: String) : PendingAction()

    companion object {
        /**
         * Decodes the wire format. Never throws for an action shape the SDK
         * does not implement: those decode as [Unsupported] so a
         * version-skewed runner can still load the run view, show a retry
         * screen and report the problem once.
         */
        fun decode(raw: JSONObject): PendingAction = try {
            decodeKnown(raw)
        } catch (e: FlowError) {
            if (e.code != FlowError.Code.UNSUPPORTED_ACTION) throw e
            Unsupported(kind = raw.optString("kind", ""), reason = e.message ?: "Unsupported action")
        }

        /**
         * `{kind: "capture", capture: "observation", step_id, window_id,
         * fallback, observationConfig}` (haa-phase2-contract.md section 1).
         * `fallback` is the Phase 1 check_in action the server serves itself
         * when the route is or becomes check_in, so it is not read here.
         */
        private fun observation(raw: JSONObject): Observation = Observation(
            stepId = raw.optStringOrNull("step_id") ?: raw.optStringOrNull("stepId"),
            windowId = raw.optStringOrNull("window_id"),
            config = ObservationActionConfig.decode(raw.optJSONObject("observationConfig")),
        )

        private fun decodeKnown(raw: JSONObject): PendingAction {
            val kind = raw.optString("kind", "")
            return when (kind) {
                "capture" -> when (val capture = raw.optString("capture", "")) {
                    "face" -> CaptureFace(toolId = raw.opt("toolId") as? String)
                    "device" -> CaptureDevice(
                        toolId = raw.opt("toolId") as? String,
                        nonce = raw.optStringOrNull("nonce"),
                    )
                    "document" -> CaptureDocument(
                        category = raw.optString("documentCategory", "identity"),
                        documentTypes = raw.optJSONArray("documentTypes").toStringList(),
                        issuingCountries = raw.optJSONArray("issuingCountries").toStringList(),
                        camera = raw.opt("camera") as? String,
                        captureMethods = raw.optJSONArray("captureMethods").toStringList()
                            .ifEmpty { listOf("camera", "upload") },
                    )
                    "form" -> {
                        val arr = raw.optJSONArray("fields")
                        val fields = ArrayList<FormField>(arr?.length() ?: 0)
                        if (arr != null) {
                            for (i in 0 until arr.length()) fields.add(FormField.decode(arr.opt(i)))
                        }
                        CaptureForm(fields = fields)
                    }
                    "location" -> CaptureLocation(spec = LocationCaptureSpec.decode(raw))
                    // Map search waits for a provider (AC-13): a step that offers
                    // only the map is still this kind; the runner asks the server
                    // for its form fallback instead (AddressCapture.formFallbackInputs).
                    "address" -> CaptureAddress(AddressCaptureConfig.decode(raw))
                    "check_in" -> {
                        val cfg = raw.optJSONObject("checkInConfig")
                        CaptureCheckIn(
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
                        CaptureDoor(
                            toolId = raw.opt("toolId") as? String,
                            minPhotos = raw.optInt("min_photos", 1).coerceIn(1, max),
                            maxPhotos = max,
                            scan = DoorScan.decodeBlock(raw.optJSONObject("scan")),
                        )
                    }
                    "id_number" -> {
                        val arr = raw.optJSONArray("idTypes")
                        val types = ArrayList<IdTypeSpec>(arr?.length() ?: 0)
                        if (arr != null) {
                            for (i in 0 until arr.length()) {
                                (arr.opt(i) as? JSONObject)?.let { obj -> IdTypeSpec.decode(obj)?.let(types::add) }
                            }
                        }
                        CaptureIdNumber(idTypes = types)
                    }
                    // haa-phase2-contract.md section 1: the canonical shape of the observation action.
                    "observation" -> observation(raw)
                    // Phase 3 contract: the agent visit screens (agent_visit_v1).
                    "visit" -> CaptureVisit(VisitCaptureConfig.decode(raw))
                    else -> Unsupported(kind = "capture:$capture", reason = "Unknown capture variant: $capture")
                }
                "info" -> Info(InfoAction.decode(raw))
                "redirect_to_consent" -> RedirectToConsent(consentUrl = raw.optString("consentUrl"))
                "await_review" -> AwaitReview(
                    stepId = raw.optStringOrNull("stepId"),
                    instructions = raw.optStringOrNull("instructions"),
                )
                else -> Unsupported(kind = kind, reason = "Unknown pendingAction.kind: $kind")
            }
        }
    }
}

internal fun org.json.JSONArray?.toStringList(): List<String> {
    if (this == null) return emptyList()
    val out = ArrayList<String>(length())
    for (i in 0 until length()) out.add(optString(i))
    return out
}

private fun JSONObject.optStringOrNull(name: String): String? {
    if (!has(name) || isNull(name)) return null
    return optString(name, "").takeIf { it.isNotEmpty() }
}
private fun JSONObject.optIntOrNull(name: String): Int? {
    if (!has(name) || isNull(name)) return null
    return optInt(name).takeIf { has(name) }
}
private fun Any?.asDoubleOrNull(): Double? = when (this) {
    is Number -> toDouble()
    is String -> toDoubleOrNull()
    else -> null
}


/** Server-shaped view returned by GET / POST advance. */
data class FlowRunView(
    val id: String,
    val state: FlowRunState,
    val outcome: FlowOutcome?,
    val cursorStepId: String?,
    val environment: String,
    val pendingAction: PendingAction?,
    val branding: Branding?,
) {
    /**
     * The dashboard's branding for this run. Every field is null when the
     * dashboard never set it (no invented defaults: those belong to the SDK's
     * built-in layer, see BrandingResolver).
     */
    data class Branding(
        val displayName: String?,
        val logoUrl: String?,
        val primaryColor: String?,
        val redirectUrl: String?,
        /**
         * Operator-configured white-label appearance (Phase 1c). Optional; when
         * present it carries the full FlowAppearance contract delivered under the
         * branding payload's `appearance` object. Merged below the SDK-init
         * appearance (and SDK-init legacy fields: code beats the dashboard) and
         * above this payload's own flat primaryColor field.
         */
        val appearance: FlowAppearance? = null,
        /**
         * Operator-configured white-label copy (Phase 2). Optional; when present
         * it carries the full FlowCopy contract delivered under the branding
         * payload's `copy` object. Merged below the SDK-init copy and above the
         * built-in defaults.
         */
        val copy: FlowCopy? = null,
    ) {
        fun toServerBranding(): com.usesense.sdk.ServerBranding = com.usesense.sdk.ServerBranding(
            displayName = displayName,
            logoUrl = logoUrl,
            primaryColor = primaryColor,
            redirectUrl = redirectUrl,
            appearance = appearance,
            copy = copy,
        )
    }

    /**
     * The newest address step of the run that resolved `review` or `reject`
     * and names its claim (from the view's `stepRuns`): what "This is wrong"
     * disputes (Phase 4 contract). Null when there is none or the server
     * sent no step runs. Not part of equals.
     */
    internal var addressDisputable: com.usesense.sdk.address.AddressStepResults.Disputable? = null

    /** The run's agent visit (`signals.address.visit.id` of its step), for "Change or cancel". Not part of equals. */
    internal var addressVisitId: String? = null

    companion object {
        fun decode(json: JSONObject): FlowRunView {
            val run = json.optJSONObject("flowRun")
                ?: throw FlowError(FlowError.Code.UNKNOWN, "Malformed flow run view")
            val pendingActionJson = run.optJSONObject("pendingAction")
            val brandingJson = json.optJSONObject("branding")
            return FlowRunView(
                id = run.getString("id"),
                state = FlowRunState.fromWire(run.optString("state")),
                outcome = FlowOutcome.fromWire(run.optString("outcome", null)),
                cursorStepId = run.optString("cursorStepId", null),
                environment = run.optString("environment", "production"),
                pendingAction = pendingActionJson?.let { PendingAction.decode(it) },
                branding = brandingJson?.let {
                    Branding(
                        displayName = it.optStringOrNull("display_name"),
                        logoUrl = it.optStringOrNull("logo_url"),
                        primaryColor = it.optStringOrNull("primary_color"),
                        redirectUrl = it.optStringOrNull("redirect_url"),
                        appearance = it.optJSONObject("appearance")?.let(FlowAppearance::decode),
                        copy = it.optJSONObject("copy")?.let(FlowCopy::decode),
                    )
                },
            ).apply {
                addressDisputable = com.usesense.sdk.address.AddressStepResults.disputable(json.optJSONArray("stepRuns"))
                addressVisitId = com.usesense.sdk.address.AddressStepResults.visitId(json.optJSONArray("stepRuns"))
            }
        }
    }
}

/**
 * Result delivered to the host app's callback when the runner is done with
 * the run: a terminal state, or [FlowRunState.AWAITING_REVIEW] when the run is
 * held for a human reviewer (the person is done; the final decision arrives
 * later by webhook, `flow_run.completed`).
 */
data class FlowRunResult(
    val flowRunId: String,
    val state: FlowRunState,
    val outcome: FlowOutcome?,
) {
    /**
     * Why a run handed back in state PENDING is waiting:
     * [AWAITING_OBSERVATION] after the address observation setup (Human at
     * Address, SDK-39): the phone now confirms the address over a few
     * nights, or the person checks in, and the decision arrives later by
     * webhook. Null otherwise. Not part of equals, so existing comparisons
     * are unchanged.
     */
    var pendingReason: String? = null
        internal set

    companion object {
        const val AWAITING_OBSERVATION = "awaiting_observation"
    }
}

/** Options for `UseSenseFlows.run(...)`. */
data class RunFlowOptions(
    val flowRunId: String,
    val sdkToken: String,
    val apiBaseUrl: String = "https://api.usesense.ai",
    /**
     * Optional SDK-init white-label appearance (Phase 1c). Merged above the
     * server-delivered appearance and the legacy primaryColor when resolving the
     * runner theme. Null = inherit from server / built-in tokens.
     */
    val appearance: FlowAppearance? = null,
    /**
     * Optional SDK-init white-label copy (Phase 2). Merged above the
     * server-delivered copy when resolving subject-facing strings. Null = inherit
     * from server / built-in defaults.
     */
    val copy: FlowCopy? = null,
)

/** Host-app callback (no Kotlin sealed Result quirks — explicit success / failure / cancel). */
interface FlowsCallback {
    fun onResult(result: FlowRunResult)
    fun onError(error: FlowError)
}
