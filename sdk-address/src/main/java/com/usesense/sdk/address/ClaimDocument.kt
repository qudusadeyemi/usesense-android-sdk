package com.usesense.sdk.address

import com.usesense.sdk.flows.FlowError
import org.json.JSONArray
import org.json.JSONObject

/**
 * A proof of address uploaded outside a run (SDK gaps section 3), for an
 * evidence request of kind `document` or a dispute ("That bill is mine").
 * The `address.document` consent is shown on our screen before the camera or
 * the file picker, and sent with the upload (the server records it before
 * anything is stored). No score or verdict comes back.
 */
internal object ClaimDocument {
    const val CONSENT_PURPOSE = "address.document"
    const val CONSENT_TEXT_VERSION = "address_document_v1"
    const val CONSENT_SCREEN = "address.document_upload"

    /** JPEG, PNG or PDF, at most 12 MB. */
    const val MAX_BYTES = 12 * 1024 * 1024
    val MIME_TYPES = arrayOf("image/jpeg", "image/png", "application/pdf")

    data class Consent(val textVersion: String = CONSENT_TEXT_VERSION, val locale: String, val screenId: String = CONSENT_SCREEN)

    fun fileName(mimeType: String): String = when (mimeType) {
        "image/png" -> "document.png"
        "application/pdf" -> "document.pdf"
        else -> "document.jpg"
    }

    /** A picked file's type, as the server takes it; null for one it refuses. */
    fun acceptedType(mimeType: String?): String? = when (mimeType?.lowercase()) {
        "image/jpeg", "image/jpg" -> "image/jpeg"
        "image/png" -> "image/png"
        "application/pdf" -> "application/pdf"
        else -> null
    }

    /** The type from a file name, when the platform gave none. */
    fun typeFromName(name: String?): String? = when (name?.substringAfterLast('.', "")?.lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "pdf" -> "application/pdf"
        else -> null
    }

    /** What the screen says after an upload. */
    sealed class Outcome {
        /** 201: stored and being checked. */
        object Received : Outcome()
        /** 200 failed (unreadable, incomplete): a retake is allowed. */
        data class Retake(val reason: String?) : Outcome()
        /** A refusal that ends the screen, with its copy key. */
        data class Refused(val key: String) : Outcome()
        /** A failure worth trying again. */
        data class Failed(val key: String) : Outcome()
    }

    fun outcomeOf(body: JSONObject?): Outcome =
        if (body?.optString("status") == "failed") Outcome.Retake(body.optStringOrNull("reason")) else Outcome.Received

    fun outcomeOf(e: Throwable): Outcome = when ((e as? FlowError)?.serverCode) {
        "document_not_requested" -> Outcome.Refused("address.claim.not_requested")
        "too_many_uploads" -> Outcome.Refused("address.document.too_many")
        "payload_too_large" -> Outcome.Failed("address.document.too_large")
        "unsupported_media_type" -> Outcome.Failed("address.document.wrong_type")
        else -> ClaimWindows.refusalKey(e)?.let { Outcome.Refused(it) } ?: Outcome.Failed("address.claim.failed")
    }
}

/** "Change or cancel" on a booked visit (SDK gaps section 5). */
internal object VisitChange {
    /** `{availability: {days, band}}`, days in date order. */
    fun body(days: List<String>, band: String): JSONObject =
        JSONObject().put("availability", JSONObject().put("days", JSONArray(days.distinct().sorted())).put("band", band))

    /** The copy key for a refused change or cancel. */
    fun refusalKey(e: Throwable): String = when ((e as? FlowError)?.serverCode) {
        "visit_already_booked" -> "address.visit.change.already_booked"
        "conflict" -> "address.visit.change.finished"
        "invalid_request" -> "address.visit.error.days"
        else -> "address.claim.failed"
    }
}
