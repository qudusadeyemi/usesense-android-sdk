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

    private fun send(request: Request): JSONObject? = read { httpClient.newCall(request).execute() }

    /** As [send], through an upload item's call (byte progress, Idempotency-Key, cancellable). */
    private fun send(call: com.usesense.sdk.upload.UploadCall, request: Request): JSONObject? {
        val counted = request.newBuilder().method(request.method, request.body?.let(call::body)).build()
        return read { call.execute(httpClient, counted) }
    }

    private fun read(execute: () -> okhttp3.Response): JSONObject? {
        val res = try {
            execute()
        } catch (e: IOException) {
            throw FlowError(FlowError.Code.NETWORK_UNAVAILABLE, e.message ?: "Network unavailable")
        }
        res.use {
            val raw = it.body?.string().orEmpty()
            val body = runCatching { JSONObject(raw) }.getOrNull()
            if (it.isSuccessful) return body
            val code = body?.optString("code", null)
            val message = body?.optString("error", null) ?: "Request failed with status ${it.code}"
            val error = when {
                // 410: an exchange code used or lapsed (API-20), or a window that has ended (16.8).
                it.code == 410 -> FlowError(FlowError.Code.TOKEN_EXPIRED, message, code ?: "gone")
                // 400 invalid_request names its `field` (the visit booking's availability or contact_phone).
                code == "invalid_request" -> FlowError(FlowError.Code.INVALID_INPUT, message, code, fieldErrors(code, body))
                else -> FlowsClient.translate(it.code, code, message, fieldErrors(code, body))
            }
            error.httpStatus = it.code
            if (it.code == 429) error.retryAfterMs = com.usesense.sdk.upload.UploadErrors.parseRetryAfter(it.header("Retry-After"))
            throw error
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

    /**
     * Hosted push: this phone's FCM token, registered for the window's
     * person (`PUT /v1/address/windows/:id/push-token`, 204). The
     * organisation's own Firebase service account sends.
     */
    fun registerPush(token: AddressToken, fcmToken: String) {
        val window = token.windowId ?: return
        val body = JSONObject().put("platform", "android").put("token", fcmToken)
        send(builder("/v1/address/windows/${enc(window)}/push-token", token.token).put(body.toString().toRequestBody(json)).build())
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
    fun frontageUpload(token: AddressToken, bytes: ByteArray, mimeType: String, captureMethod: String): String =
        frontageUploadWithVision(token, bytes, mimeType, captureMethod).documentId

    /**
     * [frontageUpload] with the vision check's answer (`{document_id, vision?}`,
     * vision contract section 4). 422 `not_checked:frontage_blur` or
     * `interior_image` and 503 `vision_unavailable` throw with that code.
     */
    fun frontageUploadWithVision(token: AddressToken, bytes: ByteArray, mimeType: String, captureMethod: String): com.usesense.sdk.flows.FrontageUpload.Stored =
        frontageUploadWithVision(null, token, bytes, mimeType, captureMethod)

    /** [frontageUploadWithVision] as one send of an upload item ([call]); the wire format is unchanged. */
    fun frontageUploadWithVision(call: com.usesense.sdk.upload.UploadCall?, token: AddressToken, bytes: ByteArray, mimeType: String, captureMethod: String): com.usesense.sdk.flows.FrontageUpload.Stored {
        val window = token.windowId ?: throw FlowError(FlowError.Code.UNKNOWN, "No window")
        if (bytes.isEmpty() || bytes.size > MAX_FRONTAGE_BYTES) throw FlowError(FlowError.Code.INVALID_INPUT, "Image too large", "invalid_request")
        val body = okhttp3.MultipartBody.Builder()
            .setType(okhttp3.MultipartBody.FORM)
            .addFormDataPart("captureMethod", captureMethod)
            .addFormDataPart("file", "frontage.jpg", bytes.toRequestBody(mimeType.toMediaType()))
            .build()
        val req = builder("/v1/address/windows/${enc(window)}/frontage-uploads", token.token).post(body).build()
        val res = if (call != null) send(call, req) else send(req)
        val id = res?.optString("document_id", "")?.takeIf { it.isNotEmpty() }
            ?: throw FlowError(FlowError.Code.UNKNOWN, "No document id")
        return com.usesense.sdk.flows.FrontageUpload.Stored(id, com.usesense.sdk.flows.DoorVision.decode(res.optJSONObject("vision")))
    }

    /** The customer stops the whole check (16.3): the window ends `cancelled`. */
    fun stop(token: AddressToken) {
        val window = token.windowId ?: return
        send(builder("/v1/address/windows/${enc(window)}/stop", token.token).post(JSONObject().put("reason", "customer").toString().toRequestBody(json)).build())
    }

    // ── The claim routes (16.9, API-11): an address token for one claim ─────

    private fun claimPath(token: AddressToken, suffix: String): String {
        val claim = token.claimId ?: throw FlowError(FlowError.Code.UNKNOWN, "No claim")
        return "/v1/address/claims/${enc(claim)}$suffix"
    }

    private fun postClaim(token: AddressToken, suffix: String, body: JSONObject): JSONObject? =
        send(builder(claimPath(token, suffix), token.token).post(body.toString().toRequestBody(json)).build())

    /**
     * "This is wrong" from a message's deep link (Phase 4 contract):
     * `POST /v1/address/claims/{id}/disputes` with `{explanation,
     * statement?}`. Only a token issued for a dispute is accepted (401
     * otherwise); 409 `dispute_open` or `dispute_limit_reached` throw.
     */
    fun openDispute(token: AddressToken, explanation: String, statement: String?): JSONObject? =
        postClaim(token, "/disputes", AddressDispute.linkBody(explanation, statement))

    /**
     * NT-MOVE-CHECK's answer (MN-9): `POST /v1/address/claims/{id}/answers`
     * with `{question: "move_check", answer}`, 204. 422
     * `question_not_open` when nothing is waiting.
     */
    fun answerMoveCheck(token: AddressToken, answer: String) {
        require(answer in ClaimPrompt.MOVE_ANSWERS) { "unknown answer" }
        postClaim(token, "/answers", JSONObject().put("question", "move_check").put("answer", answer))
    }

    /**
     * "Which is right?" (TL-16, an evidence request of kind `which_is_right`):
     * `POST /v1/address/claims/{id}/answers` with `{question: "bill_home", answer}`, 204.
     */
    fun answerBillHome(token: AddressToken, answer: String) {
        require(answer in ClaimPrompt.BILL_HOME_ANSWERS) { "unknown answer" }
        postClaim(token, "/answers", JSONObject().put("question", "bill_home").put("answer", answer))
    }

    /**
     * A proof of address outside a run (SDK gaps section 3):
     * `POST /v1/address/claims/{id}/documents`, multipart `file`,
     * `captureMethod` and the `address.document` consent parts. 201
     * `{document_id, status: "received"}`, or 200 `{status: "failed", reason}`
     * for a retake. The length is known, so Content-Length is sent.
     */
    fun uploadClaimDocument(token: AddressToken, bytes: ByteArray, mimeType: String, captureMethod: String, consent: ClaimDocument.Consent): JSONObject =
        uploadClaimDocument(null, token, bytes, mimeType, captureMethod, consent)

    /** [uploadClaimDocument] as one send of an upload item ([call]); the wire format is unchanged. */
    fun uploadClaimDocument(call: com.usesense.sdk.upload.UploadCall?, token: AddressToken, bytes: ByteArray, mimeType: String, captureMethod: String, consent: ClaimDocument.Consent): JSONObject {
        if (bytes.isEmpty() || bytes.size > ClaimDocument.MAX_BYTES) throw FlowError(FlowError.Code.INVALID_INPUT, "File too large", "payload_too_large")
        val body = okhttp3.MultipartBody.Builder()
            .setType(okhttp3.MultipartBody.FORM)
            .addFormDataPart("captureMethod", captureMethod)
            .addFormDataPart("consent_purpose", ClaimDocument.CONSENT_PURPOSE)
            .addFormDataPart("consent_text_version", consent.textVersion)
            .addFormDataPart("consent_locale", consent.locale)
            .addFormDataPart("consent_screen_id", consent.screenId)
            .addFormDataPart("file", ClaimDocument.fileName(mimeType), bytes.toRequestBody(mimeType.toMediaType()))
            .build()
        val req = builder(claimPath(token, "/documents"), token.token).post(body).build()
        return (if (call != null) send(call, req) else send(req)) ?: JSONObject()
    }

    /**
     * An agent visit booked from a link (section 5, "Booking from a link"):
     * `POST /v1/address/claims/{id}/visits` with `{availability, contact_phone?,
     * directions?, consent}` and one `Idempotency-Key` per answer. 201 (200 on
     * a replay) `{visit_id, status, availability, can_change, ...}`; 409
     * `visit_not_requested`, 409 `conflict` (a visit is already open), 400
     * `invalid_request` (`field`), 422 `not_in_region` throw.
     */
    fun bookVisit(token: AddressToken, body: JSONObject, idempotencyKey: String): JSONObject =
        send(builder(claimPath(token, "/visits"), token.token).header("Idempotency-Key", idempotencyKey).post(body.toString().toRequestBody(json)).build())
            ?: throw FlowError(FlowError.Code.UNKNOWN, "Empty visit answer")

    /** `GET /v1/address/claims/{id}/visits/current`: `{visit_id, status, availability, can_change}`; 404 `not_found` when none. */
    fun currentVisit(token: AddressToken): JSONObject =
        send(builder(claimPath(token, "/visits/current"), token.token).get().build())
            ?: throw FlowError(FlowError.Code.UNKNOWN, "Empty visit answer")

    /**
     * "Change or cancel" on a booked visit, from a link (SDK gaps section 5):
     * `POST /v1/address/claims/{id}/visits/{visitId}/availability` with
     * `{availability: {days, band}}`. 409 `visit_already_booked` once the provider has it.
     */
    fun changeVisit(token: AddressToken, visitId: String, days: List<String>, band: String): JSONObject? =
        postClaim(token, "/visits/${enc(visitId)}/availability", VisitChange.body(days, band))

    /** `POST /v1/address/claims/{id}/visits/{visitId}/cancel`. */
    fun cancelVisit(token: AddressToken, visitId: String): JSONObject? =
        postClaim(token, "/visits/${enc(visitId)}/cancel", JSONObject())

    /**
     * The refresh window a customer starts from NT-REFRESH (MN-5, MN-6):
     * `POST /v1/address/claims/{id}/windows` with the observation setup's
     * body. Answers as the setup does, with `observation_token`.
     */
    fun refreshWindow(token: AddressToken, setup: JSONObject): JSONObject =
        postClaim(token, "/windows", setup) ?: throw FlowError(FlowError.Code.UNKNOWN, "Empty window answer")

    /**
     * A claim-level check-in window for an evidence request or a dispute
     * (16.9): `POST /v1/address/claims/{id}/check-ins` with the setup's
     * body. Answers as the setup does; the check-in itself then goes to the
     * window's own check-ins route.
     */
    fun claimCheckIns(token: AddressToken, setup: JSONObject): JSONObject =
        postClaim(token, "/check-ins", setup) ?: throw FlowError(FlowError.Code.UNKNOWN, "Empty window answer")

    /**
     * Re-entering the address (API-11): `POST /v1/address/claims/{id}/recapture`
     * with the address capture's own inputs, plus `setup` when a window may
     * be opened. 201 a new claim, 200 a replay.
     */
    fun recapture(token: AddressToken, body: JSONObject): JSONObject =
        postClaim(token, "/recapture", body) ?: throw FlowError(FlowError.Code.UNKNOWN, "Empty recapture answer")

    /**
     * The country profile for the re-entry screens, under the claim's
     * address token: `GET /v1/address/claims/{id}/profiles/{country}`, the
     * body of the run's own reference read. Not in the server contract yet:
     * today the reference routes take an API key or a run token only, so the
     * server must add this pair under the address token for re-entry to
     * reach its region lists.
     */
    fun claimProfile(token: AddressToken, country: String): JSONObject {
        require(country.matches(Regex("^[A-Za-z]{2}$"))) { "country must be an ISO 3166-1 alpha-2 code" }
        return send(builder(claimPath(token, "/profiles/${country.uppercase()}"), token.token).get().build()) ?: JSONObject()
    }

    /** The region lists for the re-entry screens: `GET /v1/address/claims/{id}/regions?country=&parent=&q=`, as [claimProfile]. */
    fun claimRegions(token: AddressToken, country: String, parent: String?, query: String?): JSONObject {
        val q = StringBuilder("/regions?country=").append(enc(country.uppercase()))
        if (!parent.isNullOrBlank()) q.append("&parent=").append(enc(parent))
        if (!query.isNullOrBlank()) q.append("&q=").append(enc(query.take(100)))
        return send(builder(claimPath(token, q.toString()), token.token).get().build()) ?: JSONObject()
    }

    companion object {
        /** 422 `invalid_input`: `details.errors[{field_key, message}]` by field, as the run's advance reads them. */
        internal fun fieldErrors(code: String?, body: JSONObject?): Map<String, String> {
            if (code != "invalid_input" && code != "invalid_request") return emptyMap()
            val out = LinkedHashMap<String, String>()
            val errs = body?.optJSONObject("details")?.optJSONArray("errors")
            if (errs != null) for (i in 0 until errs.length()) {
                val e = errs.optJSONObject(i) ?: continue
                val k = e.optStringOrNull("field_key") ?: continue
                out[k] = e.optStringOrNull("message") ?: continue
            }
            // A single `field` (400 invalid_input on the dispute and answer routes).
            if (out.isEmpty()) body?.optStringOrNull("field")?.let { f -> out[f] = body.optStringOrNull("error") ?: "" }
            return out
        }

        /** Contract section 6: a frontage upload is at most 4 MiB. */
        const val MAX_FRONTAGE_BYTES = 4 * 1024 * 1024

        /** Contract section 6: the capabilities on the progress read. */
        const val CAPABILITIES_HEADER = "X-UseSense-Capabilities"
    }

    private fun enc(v: String) = java.net.URLEncoder.encode(v, "UTF-8").replace("+", "%20")
}
