package com.usesense.sdk.flows

import org.json.JSONObject

/**
 * The phone's maker and model, sent so the server can switch the door scan
 * off per device model (DR-7, Phase 2b contract): `client.device` next to
 * `client.capabilities` in a run, and the [HEADER] on reads without a body
 * (the run view, the progress read out of a run).
 */
@com.usesense.sdk.InternalUseSenseApi
data class ClientDevice(val manufacturer: String, val model: String) {
    fun json(): JSONObject = JSONObject().put("manufacturer", manufacturer).put("model", model)

    /**
     * `<manufacturer>/<model>` as a header value: trimmed, and anything
     * outside printable ASCII (which a header cannot carry) as `?`. Null for
     * a phone that reports neither.
     */
    fun header(): String? {
        val m = clean(manufacturer)
        val d = clean(model)
        if (m.isEmpty() && d.isEmpty()) return null
        return "$m/$d"
    }

    companion object {
        const val HEADER = "X-UseSense-Device"

        fun current(): ClientDevice = ClientDevice(
            runCatching { android.os.Build.MANUFACTURER }.getOrNull().orEmpty(),
            runCatching { android.os.Build.MODEL }.getOrNull().orEmpty(),
        )

        private fun clean(v: String): String =
            v.trim().map { if (it in ' '..'~') it else '?' }.joinToString("")
    }
}
