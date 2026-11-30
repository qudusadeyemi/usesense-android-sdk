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
     * Swaps a deep link's one-time code for an address token (API-20).
     * Repeating it returns the same token until it expires, so a lost
     * answer does not strand the person.
     */
    fun exchange(code: String): JSONObject {
        val body = JSONObject().put("code", code).put("client", JSONObject().put("sdk", "android").put("version", DeviceSignalCollector.SDK_VERSION))
        return send(builder("/v1/address/tokens/exchange", null).post(body.toString().toRequestBody(json)).build())
            ?: throw FlowError(FlowError.Code.UNKNOWN, "Empty exchange answer")
    }

    /** The progress object (16.4). */
    fun progress(token: AddressToken): JSONObject {
        val window = token.windowId ?: throw FlowError(FlowError.Code.UNKNOWN, "No window to show")
        return send(builder("/v1/address/windows/${enc(window)}/progress", token.token).get().build())
            ?: throw FlowError(FlowError.Code.UNKNOWN, "Empty progress answer")
    }

    /** A withdrawal from "What's collected and how to stop" (PR-4, 16.3). */
    fun withdraw(token: AddressToken, purpose: String, textVersion: String, locale: String) {
        val window = token.windowId ?: return
        val body = JSONObject().put("purpose", purpose).put("action", "withdrawn").put("text_version", textVersion).put("locale", locale)
        send(builder("/v1/address/windows/${enc(window)}/consents", token.token).post(body.toString().toRequestBody(json)).build())
    }

    /** The customer stops the whole check (16.3): the window ends `cancelled`. */
    fun stop(token: AddressToken) {
        val window = token.windowId ?: return
        send(builder("/v1/address/windows/${enc(window)}/stop", token.token).post(JSONObject().put("reason", "customer").toString().toRequestBody(json)).build())
    }

    private fun enc(v: String) = java.net.URLEncoder.encode(v, "UTF-8").replace("+", "%20")
}
