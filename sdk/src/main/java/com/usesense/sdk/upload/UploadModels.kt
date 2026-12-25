package com.usesense.sdk.upload

import com.usesense.sdk.InternalUseSenseApi

/**
 * What an upload item is (UPLOAD-v1, SPEC section 5). The wire name goes on
 * every upload event as `kind`, so wrappers can tell a face scan from a door
 * photo without parsing anything else.
 */
@InternalUseSenseApi
enum class UploadKind(val wire: String) {
    FACE_SCAN("face_scan"),
    DOCUMENT("document"),
    PROOF_OF_ADDRESS("proof_of_address"),
    FRONTAGE_PHOTO("frontage_photo"),
    DOOR_PHOTO("door_photo"),
    DOOR_KEYFRAME("door_keyframe"),
    VIDEO("video"),
}

/**
 * One upload item's state (SPEC section 2):
 * `Queued -> Preparing -> Sending -> Checking -> Done`, with the side states
 * [Paused] (offline), [Retrying], [NeedsRetake] (the server refused the
 * content) and [Failed] (retries spent; the run stays open).
 */
@InternalUseSenseApi
sealed class UploadState {
    object Queued : UploadState()

    /** Resize, rotate and compress. Screens show text only after a second. */
    object Preparing : UploadState()

    /** Real bytes from the transport. [totalBytes] is 0 until the body length is known. */
    data class Sending(val sentBytes: Long, val totalBytes: Long) : UploadState() {
        val fraction: Float get() = if (totalBytes <= 0) 0f else (sentBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
    }

    /** Every byte is out; the server has not answered yet. */
    object Checking : UploadState()

    object Done : UploadState()

    /** The device is offline. Resumes by itself when it is back. */
    object Paused : UploadState()

    /** Waiting before retry number [attempt] (1 to 3). */
    data class Retrying(val attempt: Int) : UploadState()

    /** The server refused the content: retake this item only. */
    data class NeedsRetake(val reason: String, val message: String?) : UploadState()

    /** Retries spent, or a refusal no retry can change. The item is kept; "Try again" sends it again. */
    data class Failed(val message: String?, val retryable: Boolean) : UploadState()

    /** The person cancelled it. */
    object Cancelled : UploadState()

    /** True while the item may still finish without the person doing anything. */
    val inFlight: Boolean
        get() = this is Queued || this is Preparing || this is Sending || this is Checking || this is Paused || this is Retrying

    val terminal: Boolean
        get() = this is Done || this is NeedsRetake || this is Failed || this is Cancelled
}

/** The slow hints (SPEC section 2): nothing moving for 8 s, then 30 s. */
@InternalUseSenseApi
enum class UploadHint { NONE, SLOW, VERY_SLOW }

/** How an item ended. */
@InternalUseSenseApi
sealed class UploadOutcome<out T> {
    data class Success<T>(val value: T) : UploadOutcome<T>()
    data class NeedsRetake(val reason: String, val message: String?) : UploadOutcome<Nothing>()

    /** [error] is the last thing the transport threw; [attempts] how many sends were made. */
    data class Failed(val error: Throwable, val attempts: Int, val retryable: Boolean) : UploadOutcome<Nothing>()
    object Cancelled : UploadOutcome<Nothing>()
}

/**
 * Thrown by a prepare or send step when the server (or the file itself)
 * refuses the content: the item goes to [UploadState.NeedsRetake] and is never
 * retried. [reason] is the server's code (`interior_image`, `too_large`, ...).
 */
@InternalUseSenseApi
class UploadRetake(val reason: String, val userMessage: String? = null) : RuntimeException(reason)

/** The watchdog stopped an attempt: no bytes moved for the idle limit, or the attempt ran past the total limit. */
@InternalUseSenseApi
class UploadTimeoutException(val idle: Boolean) :
    java.io.IOException(if (idle) "upload_idle_timeout" else "upload_total_timeout")
