package com.usesense.sdk.address

import com.usesense.sdk.flows.FlowError
import com.usesense.sdk.flows.FlowsClient
import com.usesense.sdk.signals.DeviceSignalCollector
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException

/**
 * The address module's calls (16.3, 16.4, API-20), outside any Flow run.
 * Every call but the exchange carries the address token as
 * `Authorization: Bearer obs_...` (API-1); none puts it in a URL.
 */
internal class AddressClient(
    apiBaseUrl: String,
    private val httpClient: OkHttpClient = FlowsClient.defaultClient(),
) {
    private val base = apiBaseUrl.trimEnd('/')
    private val json = "application/json".toMediaType()

    private fun builder(path: String, token: String?): Request.Builder = Request.Builder()
        .url("$base$path")
        .header("User-Agent", "UseSense-Android-SDK/${DeviceSignalCollector.SDK_VERSION}")
        .apply { if (token != null) header("Authorization", "Bearer $token") }

    private fun send(request: Request): JSONObject? {
        val res = try {
            httpClient.newCall(request).execute()
        } catch (e: IOException) {
            throw FlowError(FlowError.Code.NETWORK_UNAVAILABLE, e.message ?: "Network unavailable")
        }
        res.use {
            val raw = it.body?.string().orEmpty()
            val body = runCatching { JSONObject(raw) }.getOrNull()
            if (it.isSuccessful) return body
            val code = body?.optString("code", null)
            val message = body?.optString("error", null) ?: "Request failed with status ${it.code}"
            throw when {
                // 410: an exchange code used or lapsed (API-20), or a window that has ended (16.8).
                it.code == 410 -> FlowError(FlowError.Code.TOKEN_EXPIRED, message, code ?: "gone")
                else -> FlowsClient.translate(it.code, code, message)
            }
        }
    }

    /**
     * Swaps a deep link's one-time code for a token: `{code, binding,
     * scheme}` (API-20; `scheme` is the scheme the link arrived on, and a
     * code issued under another one is refused 403 `scheme_mismatch`).
     * Repeating it with the same binding returns the same token until it
     * expires, so a lost answer does not strand the person.
     */
    fun exchange(code: String, binding: String, scheme: String?): JSONObject {
        val body = JSONObject().put("code", code).put("binding", binding).apply { scheme?.let { put("scheme", it) } }
        return send(builder("/v1/address/tokens/exchange", null).post(body.toString().toRequestBody(json)).build())
            ?: throw FlowError(FlowError.Code.UNKNOWN, "Empty exchange answer")
    }

    /**
     * A check-in out of a run, step 1: the face session,
     * `POST /v1/address/windows/:id/check-ins/init-session` with
     * `{purpose: "check_in"}`. The answer has the in-run init-session shape.
     */
    fun checkInInitSession(token: AddressToken): JSONObject {
        val window = token.windowId ?: throw FlowError(FlowError.Code.UNKNOWN, "No window to check in to")
        val body = JSONObject().put("purpose", com.usesense.sdk.flows.CheckInCapture.FACE_PURPOSE)
        return send(builder("/v1/address/windows/${enc(window)}/check-ins/init-session", token.token).post(body.toString().toRequestBody(json)).build())
            ?: throw FlowError(FlowError.Code.UNKNOWN, "Empty init-session answer")
    }

    /**
     * A check-in out of a run, step 3: `POST /v1/address/windows/:id/check-ins`
     * with `{burst, session_id, attestation?}`. Answers `{result, unit_date?, message_key}`.
     */
    fun submitCheckIn(token: AddressToken, burst: JSONObject, sessionId: String, attestation: JSONObject? = null): JSONObject {
        val window = token.windowId ?: throw FlowError(FlowError.Code.UNKNOWN, "No window to check in to")
        val body = com.usesense.sdk.flows.CheckInCapture.encodeInputs(burst, sessionId, attestation)
        return send(builder("/v1/address/windows/${enc(window)}/check-ins", token.token).post(body.toString().toRequestBody(json)).build())
            ?: throw FlowError(FlowError.Code.UNKNOWN, "Empty check-in answer")
    }

    /**
     * Registers the install's device key with the window's organisation
     * (contract, "Android device key"):
     * `POST /v1/address/windows/:id/attestation/android-device-key` with
     * `{key_id, certificate_chain}`. 200 `{registered, security_level}`; a
     * 422 `attestation_invalid` or 503 `verifier_unavailable` throws.
     */
    fun registerAndroidDeviceKey(token: AddressToken, body: JSONObject): JSONObject? {
        val window = token.windowId ?: throw FlowError(FlowError.Code.UNKNOWN, "No window")
        return send(builder("/v1/address/windows/${enc(window)}/attestation/android-device-key", token.token).post(body.toString().toRequestBody(json)).build())
    }

    /**
     * The progress object (16.4). [caps] are announced in the
     * `X-UseSense-Capabilities` header (Phase 2b contract section 6, which
     * takes it or `?caps=`), so the server can offer the door scan out of a run,
     * and the phone in `X-UseSense-Device` (`<manufacturer>/<model>`), for the
     * per-model switch (DR-7).
     */
    fun progress(
        token: AddressToken,
        caps: List<String> = emptyList(),
        device: com.usesense.sdk.flows.ClientDevice? = com.usesense.sdk.flows.ClientDevice.current(),
    ): JSONObject {
        val window = token.windowId ?: throw FlowError(FlowError.Code.UNKNOWN, "No window to show")
        val req = builder("/v1/address/windows/${enc(window)}/progress", token.token)
            .apply { if (caps.isNotEmpty()) header(CAPABILITIES_HEADER, caps.joinToString(",")) }
            .apply { device?.header()?.let { header(com.usesense.sdk.flows.ClientDevice.HEADER, it) } }
        return send(req.get().build())
            ?: throw FlowError(FlowError.Code.UNKNOWN, "Empty progress answer")
    }

    /**
     * The window's reminders waiting for this phone (SDK-37):
     * `GET /v1/address/windows/:id/prompts`, answered `{prompts: [...]}`.
     * Each is handed out once; the server marks it delivered.
     */
    fun prompts(token: AddressToken): JSONObject {
        val window = token.windowId ?: throw FlowError(FlowError.Code.UNKNOWN, "No window")
        return send(builder("/v1/address/windows/${enc(window)}/prompts", token.token).get().build()) ?: JSONObject()
    }

    /**
     * The person opened a reminder (NT-2):
     * `POST /v1/address/windows/:id/prompts/:nid/handled` with `{how}`, 204.
     * The server then cancels that message's other channels.
     */
    fun promptHandled(token: AddressToken, notificationId: String, how: String = "opened") {
        val window = token.windowId ?: return
        val body = JSONObject().put("how", how)
        send(builder("/v1/address/windows/${enc(window)}/prompts/${enc(notificationId)}/handled", token.token).post(body.toString().toRequestBody(json)).build())
    }

    /** A withdrawal from "What's collected and how to stop" (PR-4, 16.3). */
    fun withdraw(token: AddressToken, purpose: String, textVersion: String, locale: String, screenId: String) =
        consent(token, purpose, "withdrawn", textVersion, locale, screenId)

    /**
     * A consent out of a run: `POST /v1/address/windows/:id/consents` with
     * the observation token, answered 204. The body is the in-run one:
     * `{purpose, action, text_version, locale, screen_id}` (the server needs
     * the screen for a grant, PR-3).
     */
    fun consent(token: AddressToken, purpose: String, action: String, textVersion: String, locale: String, screenId: String) {
        val window = token.windowId ?: return
        val body = JSONObject()
            .put("purpose", purpose)
            .put("action", action)
            .put("text_version", textVersion)
            .put("locale", com.usesense.sdk.flows.ConsentLocale.normalize(locale))
            .put("screen_id", screenId)
        send(builder("/v1/address/windows/${enc(window)}/consents", token.token).post(body.toString().toRequestBody(json)).build())
    }

    /**
     * A door capture out of a run (Phase 2b contract section 6):
     * `POST /v1/address/windows/:id/door-captures` with the in-run answer (a
     * scan, or Phase 1 photos). 200 `{outcome, checks, message_key,
     * rescan_allowed, retries_left}`; 403 consent_required, 409
     * door_not_pending or scan_not_offered, 410 window_ended throw.
     */
    fun doorCapture(token: AddressToken, inputs: JSONObject): JSONObject {
        val window = token.windowId ?: throw FlowError(FlowError.Code.UNKNOWN, "No window")
        return send(builder("/v1/address/windows/${enc(window)}/door-captures", token.token).post(inputs.toString().toRequestBody(json)).build())
            ?: JSONObject()
    }

    /**
     * A frontage image out of a run (contract section 6):
     * `POST /v1/address/windows/:id/frontage-uploads`, multipart with the
     * JPEG in part `file` and the field `captureMethod` (`camera` or
     * `scan_keyframe`), at most [MAX_FRONTAGE_BYTES]. Answers `{document_id}`.
     */
    fun frontageUpload(token: AddressToken, bytes: ByteArray, mimeType: String, captureMethod: String): String {
        val window = token.windowId ?: throw FlowError(FlowError.Code.UNKNOWN, "No window")
        if (bytes.isEmpty() || bytes.size > MAX_FRONTAGE_BYTES) throw FlowError(FlowError.Code.INVALID_INPUT, "Image too large", "invalid_request")
        val body = okhttp3.MultipartBody.Builder()
            .setType(okhttp3.MultipartBody.FORM)
            .addFormDataPart("captureMethod", captureMethod)
            .addFormDataPart("file", "frontage.jpg", bytes.toRequestBody(mimeType.toMediaType()))
            .build()
        val res = send(builder("/v1/address/windows/${enc(window)}/frontage-uploads", token.token).post(body).build())
        return res?.optString("document_id", "")?.takeIf { it.isNotEmpty() }
            ?: throw FlowError(FlowError.Code.UNKNOWN, "No document id")
    }

    /** The customer stops the whole check (16.3): the window ends `cancelled`. */
    fun stop(token: AddressToken) {
        val window = token.windowId ?: return
        send(builder("/v1/address/windows/${enc(window)}/stop", token.token).post(JSONObject().put("reason", "customer").toString().toRequestBody(json)).build())
    }

    companion object {
        /** Contract section 6: a frontage upload is at most 4 MiB. */
        const val MAX_FRONTAGE_BYTES = 4 * 1024 * 1024

        /** Contract section 6: the capabilities on the progress read. */
        const val CAPABILITIES_HEADER = "X-UseSense-Capabilities"
    }

    private fun enc(v: String) = java.net.URLEncoder.encode(v, "UTF-8").replace("+", "%20")
}
