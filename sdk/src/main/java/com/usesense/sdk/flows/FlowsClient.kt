package com.usesense.sdk.flows

import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import com.usesense.sdk.api.models.CreateSessionResponse
import com.usesense.sdk.signals.DeviceSignalCollector
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * HTTP client for the SDK Runner endpoint family under /v1/sdk/flow-runs.
 * Bearer auth (Authorization: Bearer <sdkToken>) so the token never lands in
 * URLs (which end up in server logs and browser history). The OkHttpClient is
 * injectable for tests — pass a client with a stubbed Dispatcher / Interceptor
 * to verify behaviour without hitting the network.
 */
class FlowsClient(
    private val flowRunId: String,
    private val sdkToken: String,
    apiBaseUrl: String = "https://api.usesense.ai",
    private val httpClient: OkHttpClient = defaultClient(),
) {

    private val baseUrl = apiBaseUrl.trimEnd('/')
    private val jsonMediaType = "application/json".toMediaType()

    private fun url(suffix: String): String = "$baseUrl/v1/sdk/flow-runs/$flowRunId$suffix"

    private fun request(method: String, suffix: String, body: JSONObject? = null): Request {
        val builder = Request.Builder()
            .url(url(suffix))
            .header("Authorization", "Bearer $sdkToken")
            // Identify the platform to the server at the first device contact
            // (init-session) so the flow capture session is scored on the Android
            // surface from creation rather than defaulting to web. Mirrors the
            // session API client's User-Agent.
            .header("User-Agent", "UseSense-Android-SDK/${DeviceSignalCollector.SDK_VERSION}")
        when (method) {
            "GET" -> builder.get()
            "POST" -> {
                val payload = (body ?: JSONObject()).toString().toRequestBody(jsonMediaType)
                builder.post(payload)
            }
            else -> error("Unsupported HTTP method: $method")
        }
        return builder.build()
    }

    /** Round-trip a request; map transport / server faults onto FlowError. */
    private fun send(request: Request): JSONObject {
        val response: Response = try {
            httpClient.newCall(request).execute()
        } catch (e: IOException) {
            throw FlowError(FlowError.Code.NETWORK_UNAVAILABLE, e.message ?: "Network unavailable")
        }
        response.use { res ->
            val raw = res.body?.string().orEmpty()
            val envelope = runCatching { JSONObject(raw) }.getOrNull()
            if (res.isSuccessful) {
                return envelope
                    ?: throw FlowError(FlowError.Code.UNKNOWN, "Empty / non-JSON success body")
            }
            val code = envelope?.optString("code", null)
            val message = envelope?.optString("error", null) ?: "Request failed with status ${res.code}"
            // 422 invalid_input — flatten details.errors into [field_key:
            // message] so the runner can highlight each offending field
            // inline instead of failing the whole run.
            val details: Map<String, String> = if (code == "invalid_input") {
                val out = mutableMapOf<String, String>()
                val errs = envelope?.optJSONObject("details")?.optJSONArray("errors")
                if (errs != null) for (i in 0 until errs.length()) {
                    val e = errs.optJSONObject(i) ?: continue
                    val k = e.optString("field_key", null) ?: continue
                    val m = e.optString("message", null) ?: continue
                    out[k] = m
                }
                out
            } else emptyMap()
            throw translate(res.code, code, message, details)
        }
    }

    /**
     * What this client declares it can render. The server decides what to send
     * from these, so a kind is only ever served to a client that announced it.
     * A client on its own declares what it always has (device_signals_v1): a
     * host driving a run without the runner Activity has no screen for a
     * location step. The Activity adds `location_v1` when it can render one.
     */
    internal var capabilities: List<String> = DeviceTrustSignals.RUNNER_CAPABILITIES

    /** The phone's maker and model, sent with the capabilities (the per-model door scan switch, DR-7). */
    internal var device: ClientDevice = ClientDevice.current()

    // GET and advance declare the capabilities: device_signals_v1 so a Device
    // Trust step is served as a device capture rather than settled from the
    // network alone, and from the runner Activity location_v1 so a location
    // step is served at all. The
    // query is a comma-separated list, the body an array.
    fun get(): FlowRunView {
        // No body on a read: the device goes in its header, next to the capabilities in the query.
        val req = request("GET", "?caps=${capabilities.joinToString(",")}").let { r ->
            device.header()?.let { r.newBuilder().header(ClientDevice.HEADER, it).build() } ?: r
        }
        return FlowRunView.decode(send(req))
    }

    fun advance(inputs: JSONObject): FlowRunView = advanceWithBody(inputs).first

    /** As [advance], with the raw response for a step that reads more than the run view (door photos). */
    internal fun advanceWithBody(inputs: JSONObject): Pair<FlowRunView, JSONObject> {
        val body = JSONObject().put("inputs", inputs).put("client", clientInfo())
        val res = send(request("POST", "/advance", body))
        return FlowRunView.decode(res) to res
    }

    /**
     * Settle a parked Device Trust step with the device's signals (no camera).
     * The nonce is the parked action's; the server rejects a stale one with
     * `nonce_mismatch` and a settled step with `device_step_not_pending`.
     */
    fun submitDeviceSignals(
        nonce: String,
        channelIntegrity: JSONObject,
    ): FlowRunView {
        val body =
            JSONObject()
                .put("nonce", nonce)
                .put("channel_integrity", channelIntegrity)
                .put("client", clientInfo())
        return FlowRunView.decode(send(request("POST", "/device-signals", body)))
    }

    private fun clientInfo(): JSONObject =
        JSONObject()
            .put("sdk", "android")
            .put("version", DeviceSignalCollector.SDK_VERSION)
            .put("capabilities", org.json.JSONArray(capabilities))
            .put("device", device.json())

    fun cancel(): FlowRunView = FlowRunView.decode(send(request("POST", "/cancel")))

    /**
     * Initialise a face-capture session for the parked Flows step. Returns a
     * `CreateSessionResponse` so the runner can hand it to the
     * UseSenseSession injection seam. The server response shape is nearly
     * identical to /v1/sessions; the only difference is `expires_at` is
     * omitted (the parent flow run owns the wall-clock), so we inject a
     * synthetic 15-minute expiry to satisfy the Moshi-generated adapter.
     */
    /**
     * Start a face capture. [deviceBinding] (see DeviceTrustSignals.deviceBinding)
     * lets the server reuse a Device Trust check from earlier in the run only
     * when it came from this device.
     */
    fun initSession(toolId: String?, deviceBinding: JSONObject? = null): CreateSessionResponse =
        initSessionFor(toolId, deviceBinding, null)

    /**
     * [initSession] with the session's `purpose` (`check_in` for a
     * check-in's selfie). Internal, so the public [initSession] keeps the
     * exact signature it shipped with: adding a parameter to it, even a
     * defaulted one, removes the JVM method compiled callers link against.
     */
    internal fun initSessionFor(toolId: String?, deviceBinding: JSONObject?, purpose: String?): CreateSessionResponse {
        val body = JSONObject().apply {
            toolId?.let { put("toolId", it) }
            // `check_in` for a check-in's selfie (haa-phase1-contract.md).
            purpose?.let { put("purpose", it) }
            // What this SDK can do, e.g. run a server step-up round.
            put("capabilities", org.json.JSONArray(com.usesense.sdk.finalization.StepUpCapability.ALL))
            deviceBinding?.let { put("device_binding", it) }
        }
        return decodeSession(send(request("POST", "/init-session", body)))
    }

    /** `message` carries the server's instruction for the reasons where our
     *  built-in copy would be wrong ('too_large', 'incomplete'): only the
     *  server knows the limit that was exceeded, or that the bytes arrived
     *  cut short. Null for every other reason, where our copy is correct. */
    data class UploadDocumentResponse(
        val documentId: String,
        val status: String,
        val reason: String?,
        val message: String?,
        /** The address vision check's answer for a frontage image (vision contract section 4); null when it did not run. */
        val vision: JSONObject? = null,
    )

    /**
     * @param captureMethod how the subject supplied the document -- "camera" for
     *   a live scan, "upload" for a file they chose. The server tailors failure
     *   guidance to it: "hold the document still and wait for the camera to
     *   focus" is the right instruction for a scan and meaningless for someone
     *   who picked an existing file. Optional; omitting it makes the server fall
     *   back to the step's configured capture methods.
     */
    fun uploadDocument(
        data: String,
        mimeType: String,
        side: String,
        documentType: String?,
        captureMethod: String? = null,
    ): UploadDocumentResponse {
        val body = JSONObject().apply {
            put("data", data)
            put("mimeType", mimeType)
            put("side", side)
            documentType?.let { put("documentType", it) }
            captureMethod?.let { put("captureMethod", it) }
        }
        val res = send(request("POST", "/documents", body))
        return UploadDocumentResponse(
            documentId = res.getString("document_id"),
            status = res.getString("status"),
            reason = res.optString("reason", null),
            message = res.optString("message", null),
            vision = res.optJSONObject("vision"),
        )
    }

    // ── Human at Address ─────────────────────────────────────────────────────

    /** Reference reads already made in this run, by path (AC-6: the data is cacheable). */
    private val referenceCache = java.util.concurrent.ConcurrentHashMap<String, JSONObject>()

    private fun referenceRead(suffix: String): JSONObject {
        referenceCache[suffix]?.let { return it }
        val body = send(request("GET", suffix))
        referenceCache[suffix] = body
        return body
    }

    /**
     * The country profile for the address screens (7.2): the SDK projection
     * at `GET /v1/sdk/flow-runs/{id}/address/profiles/{country}`.
     */
    internal fun addressProfile(country: String): JSONObject {
        require(country.matches(Regex("^[A-Za-z]{2}$"))) { "country must be an ISO 3166-1 alpha-2 code" }
        return referenceRead("/address/profiles/${country.uppercase()}")
    }

    /**
     * Regions under [parent] (level 1 when null), or a name and alias search
     * with [query]: `GET /v1/sdk/flow-runs/{id}/address/regions`.
     */
    internal fun addressRegions(country: String, parent: String?, query: String?): JSONObject {
        val q = StringBuilder("/address/regions?country=").append(enc(country.uppercase()))
        if (!parent.isNullOrBlank()) q.append("&parent=").append(enc(parent))
        if (!query.isNullOrBlank()) q.append("&q=").append(enc(query.take(100)))
        return referenceRead(q.toString())
    }

    private fun enc(v: String): String = java.net.URLEncoder.encode(v, "UTF-8").replace("+", "%20")

    /**
     * Records a grant or a withdrawal on our own explanation screen (PR-1,
     * PR-3): `POST /v1/sdk/flow-runs/{id}/address/consents`, answered 204.
     */
    internal fun recordAddressConsent(purpose: String, action: String, textVersion: String, screenId: String, locale: String) {
        val body = JSONObject()
            .put("purpose", purpose)
            .put("action", action)
            .put("text_version", textVersion)
            .put("locale", ConsentLocale.normalize(locale))
            .put("screen_id", screenId)
        sendNoContent(request("POST", "/address/consents", body))
    }

    /**
     * "This is wrong" on the run's result screen (Phase 4 contract):
     * `POST /v1/sdk/flow-runs/{id}/address/disputes` with
     * `{claim_id, explanation, statement?}`. 201 `{dispute_id, status,
     * requested_evidence, due_at}`; 409 `dispute_open` or
     * `dispute_limit_reached` throw a [FlowError] with that code.
     */
    internal fun openAddressDispute(claimId: String, explanation: String, statement: String?): JSONObject =
        send(request("POST", "/address/disputes", com.usesense.sdk.address.AddressDispute.runBody(claimId, explanation, statement)))

    /**
     * "Change or cancel" on a booked visit in the run (SDK gaps section 5):
     * `POST /v1/sdk/flow-runs/{id}/address/visits/{visitId}/availability`
     * with `{availability: {days, band}}`. 409 `visit_already_booked` throws.
     */
    internal fun changeVisit(visitId: String, days: List<String>, band: String): JSONObject =
        send(request("POST", "/address/visits/${enc(visitId)}/availability", com.usesense.sdk.address.VisitChange.body(days, band)))

    /** `POST /v1/sdk/flow-runs/{id}/address/visits/{visitId}/cancel`, the customer's cancel. */
    internal fun cancelVisit(visitId: String): JSONObject =
        send(request("POST", "/address/visits/${enc(visitId)}/cancel", JSONObject()))

    /** As [send], for a route that answers 204 with no body. */
    /** The run's id: the device key's registration scope. */
    internal val runId: String get() = flowRunId

    /** The run token, for a setup screen that must rebuild this client after a process death (kept sealed). */
    internal val runToken: String get() = sdkToken

    /** The API this client calls. */
    internal val apiBase: String get() = baseUrl

    /**
     * Registers the install's device key with the run's organisation
     * (contract, "Android device key"):
     * `POST /v1/sdk/flow-runs/:id/address/attestation/android-device-key`
     * with `{key_id, certificate_chain}`. A 422 `attestation_invalid` or a
     * 503 `verifier_unavailable` throws a [FlowError] with that code.
     */
    internal fun registerAndroidDeviceKey(body: JSONObject): JSONObject = send(request("POST", "/address/attestation/android-device-key", body))

    /**
     * The observation setup (haa-phase2-contract.md section 3):
     * `POST /v1/sdk/flow-runs/:id/observation/setup` with the run token and
     * `X-UseSense-App-Id` (the app id the server reads when the run has no
     * attested one, section 2). A 410 `window_ended` throws a [FlowError]
     * with that server code.
     */
    internal fun observationSetup(body: JSONObject, appId: String): JSONObject {
        val req = request("POST", "/observation/setup", body).newBuilder().header("X-UseSense-App-Id", appId).build()
        return send(req)
    }

    private fun sendNoContent(request: Request) {
        val response: Response = try {
            httpClient.newCall(request).execute()
        } catch (e: IOException) {
            throw FlowError(FlowError.Code.NETWORK_UNAVAILABLE, e.message ?: "Network unavailable")
        }
        response.use { res ->
            if (res.isSuccessful) return
            val envelope = runCatching { JSONObject(res.body?.string().orEmpty()) }.getOrNull()
            throw translate(res.code, envelope?.optString("code", null), envelope?.optString("error", null) ?: "Request failed with status ${res.code}")
        }
    }

    companion object {
        /** Decodes an init-session answer; the same shape in a run and out of one. */
        @JvmStatic
        internal fun decodeSession(responseJson: JSONObject): CreateSessionResponse {
            if (!responseJson.has("expires_at") || responseJson.isNull("expires_at")) {
                val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                responseJson.put("expires_at", fmt.format(Date(System.currentTimeMillis() + 15 * 60_000)))
            }
            val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
            val adapter = moshi.adapter(CreateSessionResponse::class.java)
            return adapter.fromJson(responseJson.toString())
                ?: throw FlowError(FlowError.Code.UNKNOWN, "Failed to decode init-session response")
        }

        /**
         * Every runner request is a blocking execute() on Dispatchers.IO, which
         * coroutine cancellation cannot interrupt, so the client itself must be
         * bounded end to end: a write timeout for the document upload body and a
         * whole-call ceiling so no single request can outlive [CALL_TIMEOUT_SECONDS].
         */
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()

        const val CALL_TIMEOUT_SECONDS = 90L

        /**
         * Map server HTTP/JSON error envelope to the SDK's FlowError taxonomy.
         * Kept as a static so tests verify the translation independently of I/O.
         */
        fun translate(status: Int, code: String?, message: String, details: Map<String, String> = emptyMap()): FlowError {
            return when {
                status == 401 || code == "token_expired" -> FlowError(FlowError.Code.TOKEN_EXPIRED, message, code)
                status == 403 || code == "forbidden" -> FlowError(FlowError.Code.TOKEN_INVALID, message, code)
                code == "invalid_input" -> FlowError(FlowError.Code.INVALID_INPUT, message, code, details)
                status >= 500 || code == "provider_unavailable" || code == "internal" ->
                    FlowError(FlowError.Code.PROVIDER_UNAVAILABLE, message, code)
                else -> FlowError(FlowError.Code.UNKNOWN, message, code)
            }
        }
    }
}
