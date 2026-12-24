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
    /** No bytes moving for this long ends the attempt (and it is retried). */
    val idleTimeoutMs: Long = 20_000L,
    /** One attempt never runs longer than this. */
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

    companion object {
        @JvmField
        val DEFAULT = UploadPolicy()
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
        is UploadTimeoutException -> UploadErrorClass.Retry()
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
