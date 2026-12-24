package com.usesense.sdk.upload

import com.usesense.sdk.InternalUseSenseApi
import com.usesense.sdk.api.V4NetworkException
import com.usesense.sdk.flows.FlowError

/**
 * The timing rules every upload follows (SPEC section 2). One place, so the
 * queue, the tests and the screens agree.
 */
@InternalUseSenseApi
data class UploadPolicy(
    /** Retries after the first send: 3, waiting [backoffMs] before each. */
    val maxRetries: Int = 3,
    val backoffMs: List<Long> = listOf(1_000L, 2_000L, 4_000L),
    /** A 429's Retry-After is honoured up to this. */
    val retryAfterCapMs: Long = 10_000L,
    /** No bytes moving for this long while sending ends the attempt (and it is retried). Never applies while checking. */
    val idleTimeoutMs: Long = 20_000L,
    /**
     * The item's whole budget: every attempt and every wait between them,
     * paused (offline) and queued time excluded. When it runs out the item
     * fails with Try again; it is never re-sent on its own.
     */
    val totalTimeoutMs: Long = 120_000L,
    val slowHintMs: Long = 8_000L,
    val verySlowHintMs: Long = 30_000L,
    /** How often the watchdog looks. */
    val tickMs: Long = 250L,
) {
    /** The wait before retry number [attempt] (1-based), honouring a capped Retry-After. */
    fun delayBefore(attempt: Int, retryAfterMs: Long?): Long {
        if (retryAfterMs != null && retryAfterMs >= 0) return retryAfterMs.coerceAtMost(retryAfterCapMs)
        return backoffMs.getOrElse(attempt - 1) { backoffMs.lastOrNull() ?: 1_000L }
    }

    /** The wait before re-sending an `upload_in_progress` 409 (wait number [n], 1-based): 2 s, 4 s, then 8 s. */
    fun inProgressDelay(n: Int): Long = (2_000L shl (n - 1).coerceIn(0, 2))

    companion object {
        @JvmField
        val DEFAULT = UploadPolicy()

        /** Bytes per second a video upload is given at least (16 KB/s). */
        const val VIDEO_MIN_RATE_BYTES_PER_S = 16L * 1024L

        /**
         * The policy for a `video` item of [bytes]: a budget of the larger of
         * 300 s and the time 16 KB/s needs, and a 60 s idle timeout (the old
         * V4 transport allowed 300 s for the upload).
         */
        @JvmStatic
        fun forVideo(bytes: Long): UploadPolicy = UploadPolicy(
            totalTimeoutMs = maxOf(300_000L, bytes.coerceAtLeast(0) * 1_000L / VIDEO_MIN_RATE_BYTES_PER_S),
            idleTimeoutMs = 60_000L,
        )
    }
}

/** What to do after a failed send. */
@InternalUseSenseApi
sealed class UploadErrorClass {
    /** Network error with no response, 5xx or 429: try again after a wait. */
    data class Retry(val retryAfterMs: Long? = null) : UploadErrorClass()

    /** Any other refusal: no retry can change it. */
    object Fatal : UploadErrorClass()
}

/** Sorts what a send threw into retry or not (SPEC section 2, "retrying"). */
@InternalUseSenseApi
object UploadErrors {
    @JvmStatic
    fun classify(e: Throwable): UploadErrorClass = when (e) {
        is UploadRetake -> UploadErrorClass.Fatal
        // Stalled while sending: nothing came back, so it is sent again. The
        // budget running out (also while checking) is never re-sent on its own.
        is UploadTimeoutException -> if (e.idle) UploadErrorClass.Retry() else UploadErrorClass.Fatal
        is FlowError -> {
            val status = e.httpStatus
            when {
                status == null && e.code == FlowError.Code.NETWORK_UNAVAILABLE -> UploadErrorClass.Retry()
                status == 429 -> UploadErrorClass.Retry(e.retryAfterMs)
                status != null && status >= 500 -> UploadErrorClass.Retry()
                else -> UploadErrorClass.Fatal
            }
        }
        is V4NetworkException -> when {
            e.kind == V4NetworkException.Kind.HTTP && (e.httpStatus == 429 || (e.httpStatus ?: 0) >= 500) -> UploadErrorClass.Retry()
            e.kind == V4NetworkException.Kind.HTTP -> UploadErrorClass.Fatal
            else -> UploadErrorClass.Retry()
        }
        is java.io.IOException -> UploadErrorClass.Retry()
        else -> UploadErrorClass.Fatal
    }

    /**
     * The documents route's 409 `upload_in_progress`: the first send with this
     * Idempotency-Key is still running on the server. Not a failure: wait and
     * send again with the same key.
     */
    @JvmStatic
    fun isInProgress(e: Throwable): Boolean =
        e is FlowError && e.httpStatus == 409 && e.serverCode == "upload_in_progress"

    /** True when nothing came back from the server: the device may simply be offline. */
    @JvmStatic
    fun isNoResponse(e: Throwable): Boolean = when (e) {
        is FlowError -> e.httpStatus == null && e.code == FlowError.Code.NETWORK_UNAVAILABLE
        is V4NetworkException -> e.kind != V4NetworkException.Kind.HTTP
        is java.io.IOException -> true
        else -> false
    }

    /**
     * A Retry-After header in milliseconds: delta-seconds, or an HTTP date.
     * Null when absent or unreadable.
     */
    @JvmStatic
    @JvmOverloads
    fun parseRetryAfter(value: String?, nowMs: Long = System.currentTimeMillis()): Long? {
        val v = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        v.toLongOrNull()?.let { return (it * 1_000L).coerceAtLeast(0L) }
        return runCatching {
            val fmt = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
            (fmt.parse(v)!!.time - nowMs).coerceAtLeast(0L)
        }.getOrNull()
    }
}
