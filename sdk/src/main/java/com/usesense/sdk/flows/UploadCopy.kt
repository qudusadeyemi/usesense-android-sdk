package com.usesense.sdk.flows

import org.json.JSONObject

/**
 * `copy.upload` (UPLOAD-v1, SPEC section 4): the words of every upload, the
 * same on iOS, Android and web. Keys are camelCase (`checkingHint`), read
 * from camelCase or snake_case; a blank or missing key keeps [DEFAULTS].
 * Placeholders: `{item}` (photo, document, scan), `{sent}`, `{total}`, `{n}`,
 * `{added}`, `{sending}`, `{waiting}`; an unknown one renders as written.
 */
data class UploadCopy(val strings: Map<String, String> = emptyMap()) {

    /** The override for [key], or null when unset or blank. */
    fun override(key: String): String? = strings[key]?.takeIf { it.isNotBlank() }

    /** The text for [key] with [vars] filled in. */
    fun t(key: String, vararg vars: Pair<String, Any?>): String {
        val raw = override(key) ?: DEFAULTS[key] ?: key
        return fill(raw, vars.toMap())
    }

    /** The item noun for [kindNoun] (`photo`, `document` or `scan`), as the operator words it. */
    fun item(kindNoun: String): String = when (kindNoun) {
        DOCUMENT -> t("itemDocument")
        SCAN -> t("itemScan")
        else -> t("itemPhoto")
    }

    fun sending(kindNoun: String): String = t("sending", "item" to item(kindNoun))
    fun failed(kindNoun: String): String = t("failed", "item" to item(kindNoun))

    companion object {
        const val PHOTO = "photo"
        const val DOCUMENT = "document"
        const val SCAN = "scan"

        /** SPEC section 4, verbatim. */
        @JvmField
        val DEFAULTS: Map<String, String> = linkedMapOf(
            "preparing" to "Getting your photo ready",
            "sending" to "Sending your {item}",
            "sendingSize" to "{sent} of {total}",
            "checking" to "Checking it can be read",
            "checkingPhoto" to "Checking your photo",
            "checkingHint" to "Usually under 10 seconds",
            "checkingHintLong" to "This can take up to 20 seconds",
            "added" to "Photo {n} added",
            "documentAdded" to "Document received",
            "slow" to "This is taking longer than usual",
            "verySlow" to "Still sending. Keep waiting, or try again on a better connection.",
            "keepWaiting" to "Keep waiting",
            "offline" to "You're offline. Your photos are saved and will send when you're back online.",
            "failed" to "Couldn't send this {item}. Your {item} is saved.",
            "retry" to "Try again",
            "retake" to "Retake photo {n}",
            "cancel" to "Cancel",
            "waiting" to "Finishing your uploads",
            "summary" to "{added} added \u00b7 {sending} sending \u00b7 {waiting} waiting",
            "itemPhoto" to "photo",
            "itemDocument" to "document",
            "itemScan" to "scan",
        )

        @JvmStatic
        fun decode(raw: JSONObject): UploadCopy {
            val out = LinkedHashMap<String, String>()
            for (k in raw.keys()) {
                if (raw.isNull(k)) continue
                val v = raw.opt(k) as? String ?: continue
                if (v.isNotEmpty()) out[CaptureCopy.camel(k)] = v
            }
            return UploadCopy(out)
        }

        /** Per key, a set (non-blank) high value wins. */
        @JvmStatic
        fun merge(high: UploadCopy?, low: UploadCopy?): UploadCopy? {
            if (high == null) return low
            if (low == null) return high
            val out = LinkedHashMap(low.strings)
            high.strings.forEach { (k, v) -> if (v.isNotBlank()) out[k] = v }
            return UploadCopy(out)
        }

        /** The copy outside a run: what the host set at UseSense.initialize, else the defaults. */
        @JvmStatic
        fun current(): UploadCopy = com.usesense.sdk.UseSense.currentConfig?.branding?.copy?.upload ?: UploadCopy()

        internal fun fill(raw: String, vars: Map<String, Any?>): String {
            var out = raw
            for ((k, v) in vars) out = out.replace("{$k}", v?.toString() ?: "")
            return out
        }
    }
}
