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
    private fun send(request: Request): JSONObject = read { httpClient.newCall(request).execute() }

    /**
     * Runs [execute] and reads the answer: a FlowError for a transport fault
     * (no status) or a refusal (with [FlowError.httpStatus] and a 429's
     * Retry-After), so the upload queue can tell retryable from not.
     */
    private fun read(execute: () -> Response): JSONObject {
        val response: Response = try {
            execute()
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
            throw translate(res.code, code, message, details).apply {
                httpStatus = res.code
                if (res.code == 429 || res.code == 409) retryAfterMs = com.usesense.sdk.upload.UploadErrors.parseRetryAfter(res.header("Retry-After"))
            }
        }
    }

    /**
     * What this client declares it can render. The server decides what to send
     * from these, so a kind is only ever served to a client that announced it.
     * A client on its own declares what it always has (device_signals_v1): a
     * host driving a run without the runner Activity has no screen for an
     * extension's step. The Activity adds what its registered extensions
     * render (Human at Address, `ai.usesense:sdk-address`).
     */
    @com.usesense.sdk.InternalUseSenseApi
    var capabilities: List<String> = DeviceTrustSignals.RUNNER_CAPABILITIES

    /** The phone's maker and model, sent with the capabilities (the per-model door scan switch, DR-7). */
    internal var device: ClientDevice = ClientDevice.current()

    // GET and advance declare the capabilities: device_signals_v1 so a Device
    // Trust step is served as a device capture rather than settled from the
    // network alone, and from the runner Activity its extensions' kinds so
    // their steps are served at all. The query is a comma-separated list, the
    // body an array.
    fun get(): FlowRunView {
        // No body on a read: the device goes in its header, next to the capabilities in the query.
        val req = request("GET", "?caps=${capabilities.joinToString(",")}").let { r ->
            device.header()?.let { r.newBuilder().header(ClientDevice.HEADER, it).build() } ?: r
        }
        return FlowRunView.decode(send(req))
    }

    fun advance(inputs: JSONObject): FlowRunView = advanceWithBody(inputs).first

    /** As [advance], with the raw response for a step that reads more than the run view (door photos). */
    @com.usesense.sdk.InternalUseSenseApi
    fun advanceWithBody(inputs: JSONObject): Pair<FlowRunView, JSONObject> {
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
    @com.usesense.sdk.InternalUseSenseApi
    fun initSessionFor(toolId: String?, deviceBinding: JSONObject?, purpose: String?): CreateSessionResponse {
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
        return decodeDocument(send(request("POST", "/documents", body)))
    }

    /**
     * [uploadDocument] through the upload queue (UPLOAD-v1): the same JSON
     * body (wire format unchanged), with real byte progress and the item's
     * `Idempotency-Key`. The route ignores the key today, so the queue
     * retries it only when no response came back, or on a 5xx or 429.
     */
    @com.usesense.sdk.InternalUseSenseApi
    fun uploadDocument(
        call: com.usesense.sdk.upload.UploadCall,
        data: String,
        mimeType: String,
        side: String,
        documentType: String?,
        captureMethod: String?,
    ): UploadDocumentResponse {
        val body = JSONObject().apply {
            put("data", data)
            put("mimeType", mimeType)
            put("side", side)
            documentType?.let { put("documentType", it) }
            captureMethod?.let { put("captureMethod", it) }
        }
        val base = request("POST", "/documents", body)
        val counted = base.newBuilder().post(call.body(base.body!!)).build()
        return decodeDocument(read { call.execute(httpClient, counted) })
    }

    private fun decodeDocument(res: JSONObject): UploadDocumentResponse {
        return UploadDocumentResponse(
            documentId = res.getString("document_id"),
            status = res.getString("status"),
            reason = res.optString("reason", null),
            message = res.optString("message", null),
            vision = res.optJSONObject("vision"),
        )
    }

    // ── For the optional modules (Human at Address) ──────────────────────────

    /** The run's id. */
    @com.usesense.sdk.InternalUseSenseApi
    val runId: String get() = flowRunId

    /** The run token, for a screen that must rebuild this client after a process death (kept sealed). */
    @com.usesense.sdk.InternalUseSenseApi
    val runToken: String get() = sdkToken

    /** The API this client calls. */
    @com.usesense.sdk.InternalUseSenseApi
    val apiBase: String get() = baseUrl

    /**
     * Sends [method] to the run's route [suffix] (`/v1/sdk/flow-runs/{id}` +
     * [suffix]) with the run token, [body] as JSON and [headers]; the JSON
     * answer. A failure throws a [FlowError], as every runner call does.
     */
    @com.usesense.sdk.InternalUseSenseApi
    @JvmOverloads
    fun sendRun(method: String, suffix: String, body: JSONObject? = null, headers: Map<String, String> = emptyMap()): JSONObject =
        send(withHeaders(request(method, suffix, body), headers))

    /** As [sendRun], for a route that answers 204 with no body. */
    @com.usesense.sdk.InternalUseSenseApi
    @JvmOverloads
    fun sendRunNoContent(method: String, suffix: String, body: JSONObject? = null, headers: Map<String, String> = emptyMap()) {
        sendNoContent(withHeaders(request(method, suffix, body), headers))
    }

    private fun withHeaders(r: Request, headers: Map<String, String>): Request =
        if (headers.isEmpty()) r else r.newBuilder().apply { headers.forEach { (k, v) -> header(k, v) } }.build()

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
                .apply { httpStatus = res.code }
        }
    }

    companion object {
        /** Decodes an init-session answer; the same shape in a run and out of one. */
        @JvmStatic
        @com.usesense.sdk.InternalUseSenseApi
        fun decodeSession(responseJson: JSONObject): CreateSessionResponse {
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
