package com.usesense.sdk.address

import com.usesense.sdk.flows.FlowsClient
import com.usesense.sdk.signals.DeviceSignalCollector
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException

/**
 * The two ingest routes (contract sections 4 and 5), with the observation
 * token as `Authorization: Bearer obs_...`. Never throws: every answer is
 * an [Answer] the caller acts on as section 4 says.
 */
internal class ObservationApi(
    apiBaseUrl: String,
    private val httpClient: OkHttpClient = FlowsClient.defaultClient(),
) {
    private val base = apiBaseUrl.trimEnd('/')

    sealed class Answer {
        data class Ok(val envelope: ObservationEnvelope) : Answer()

        /** 401 `token_expired` / `token_invalid`: keep the queue, stop uploading until a new token. */
        data class Unauthorized(val code: String?) : Answer()

        /** 410 `window_ended`: stop collection and delete the window's queue. */
        data class Gone(val code: String?) : Answer()

        /** 400 `invalid_request`: drop the batch and report it in the next `dropped`. */
        data class Invalid(val field: String?) : Answer()

        /** 413 `payload_too_large`. */
        object TooLarge : Answer()

        /** 409 `idempotency_conflict`: the batch_id is taken (another window, organisation or environment); drop that batch. */
        object Conflict : Answer()

        /** 503 `unavailable`: nothing was stored; send the same batch again after [retryAfterSeconds]. */
        data class Unavailable(val retryAfterSeconds: Long) : Answer()

        /** 429 `rate_limited`. */
        data class RateLimited(val retryAfterSeconds: Long) : Answer()

        /** 409 `capability_required` (a web client; never this SDK), 404, 5xx or the network: try again later. */
        data class Failed(val status: Int, val code: String?) : Answer()
    }

    private fun request(path: String, token: String, appId: String?): Request.Builder = Request.Builder()
        .url("$base$path")
        .header("Authorization", "Bearer $token")
        .header("User-Agent", "UseSense-Android-SDK/${DeviceSignalCollector.SDK_VERSION}")
        .apply { if (!appId.isNullOrEmpty()) header(APP_ID_HEADER, appId) }

    /** `POST /v1/address/ingest/batches`, the body gzipped, with the batch attestation header when there is one. */
    fun postBatch(token: String, appId: String?, gzBody: ByteArray, attestationHeader: String?): Answer {
        val req = request("/v1/address/ingest/batches", token, appId)
            .header("Content-Encoding", "gzip")
            .apply { if (attestationHeader != null) header(ATTESTATION_HEADER, attestationHeader) }
            .post(gzBody.toRequestBody(JSON))
            .build()
        return send(req)
    }

    /** `POST /v1/address/ingest/heartbeats` with `{window_id, sdk, heartbeat, attestation?}`. */
    fun postHeartbeat(token: String, appId: String?, body: JSONObject): Answer =
        send(request("/v1/address/ingest/heartbeats", token, appId).post(body.toString().toRequestBody(JSON)).build())

    private fun send(req: Request): Answer {
        val res = try {
            httpClient.newCall(req).execute()
        } catch (e: IOException) {
            return Answer.Failed(0, "network")
        }
        res.use {
            val body = runCatching { JSONObject(it.body?.string().orEmpty()) }.getOrNull()
            val code = body?.optStringOrNull("code")
            return when {
                it.isSuccessful -> Answer.Ok(ObservationEnvelope.decode(body))
                it.code == 401 -> Answer.Unauthorized(code)
                it.code == 410 -> Answer.Gone(code)
                it.code == 400 -> Answer.Invalid(body?.optStringOrNull("field"))
                it.code == 413 -> Answer.TooLarge
                it.code == 409 && code == "idempotency_conflict" -> Answer.Conflict
                it.code == 503 && code == "unavailable" -> Answer.Unavailable(
                    body?.optLong("retry_after", 0L)?.takeIf { s -> s > 0 }
                        ?: it.header("Retry-After")?.toLongOrNull() ?: 60L,
                )
                it.code == 429 -> Answer.RateLimited(
                    body?.optLong("retry_after", 0L)?.takeIf { s -> s > 0 }
                        ?: it.header("Retry-After")?.toLongOrNull() ?: 60L,
                )
                else -> Answer.Failed(it.code, code)
            }
        }
    }

    companion object {
        val JSON = "application/json".toMediaType()
        const val ATTESTATION_HEADER = "X-UseSense-Batch-Attestation"
        const val APP_ID_HEADER = "X-UseSense-App-Id"
    }
}

/**
 * Batch attestation (contract section 6, SDK-10): the install's Phase 1
 * device key signs
 * `B = "usesense-batch-v1|" + batch_id + "|" + window_id + "|" + seq + "|" + hex(SHA-256(body))`
 * where body is the uncompressed bytes exactly as sent. The header is base64
 * of `{kind: "device_key", key_id, signature}`. A missing signature only
 * lowers the batch's tier; it never holds up the upload (SDK-11).
 */
internal object BatchAttestation {
    const val PREFIX = "usesense-batch-v1"

    @JvmStatic
    fun sha256Hex(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @JvmStatic
    fun signedText(batchId: String, windowId: String, seq: Long, body: ByteArray): String =
        "$PREFIX|$batchId|$windowId|$seq|${sha256Hex(body)}"

    @JvmStatic
    fun header(signed: AddressDeviceKey.Signed): String {
        val json = JSONObject().put("kind", "device_key").put("key_id", signed.keyId).put("signature", signed.signature)
        return java.util.Base64.getEncoder().encodeToString(json.toString().toByteArray(Charsets.UTF_8))
    }

    /**
     * The Play Integrity `requestHash` of a heartbeat's integrity refresh:
     * lowercase hex of SHA-256 of `nonce + "|" + window_id + "|" + device_key_id`.
     */
    @JvmStatic
    fun integrityData(nonce: String, windowId: String, deviceKeyId: String): String = "$nonce|$windowId|$deviceKeyId"

    @JvmStatic
    fun integrityRequestHash(nonce: String, windowId: String, deviceKeyId: String): String =
        com.usesense.sdk.signals.PlayIntegrityNonceBinding.requestHash(integrityData(nonce, windowId, deviceKeyId))
}
