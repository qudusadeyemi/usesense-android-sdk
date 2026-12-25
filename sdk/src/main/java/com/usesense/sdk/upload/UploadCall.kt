package com.usesense.sdk.upload

import com.usesense.sdk.InternalUseSenseApi
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response

/**
 * One send of one upload item, handed to the item's send step. The client
 * builds its request as it always has (wire formats unchanged), wraps the
 * body with [body] for real byte progress and runs it with [execute], which
 * adds the item's `Idempotency-Key` (stable across retries of the item) and
 * lets the queue cancel the transport when the watchdog fires.
 */
@InternalUseSenseApi
class UploadCall internal constructor(
    val itemId: String,
    /** Stable for the item: the same on every retry. */
    val idempotencyKey: String,
    /** 0 for the first send, then 1, 2, 3. */
    val attempt: Int,
    private val onBytes: (Long, Long) -> Unit,
    private val onChecking: () -> Unit,
) {
    @Volatile private var cancelAction: (() -> Unit)? = null
    @Volatile internal var cancelled = false
        private set

    /** Registers how to stop the transport (an OkHttp call, a connection). Runs at once if already cancelled. */
    fun onCancel(action: () -> Unit) {
        cancelAction = action
        if (cancelled) runCatching(action)
    }

    internal fun cancelTransport() {
        cancelled = true
        cancelAction?.let { runCatching(it) }
    }

    /** Reports bytes for a transport that is not OkHttp (the V4 java.net upload). */
    fun progress(sentBytes: Long, totalBytes: Long) {
        onBytes(sentBytes, totalBytes)
        if (totalBytes in 1..sentBytes) onChecking()
    }

    /** Every byte is out: the server is checking. */
    fun checking() = onChecking()

    /** [raw] with byte counting; the last byte moves the item to checking. */
    fun body(raw: RequestBody): RequestBody = CountingRequestBody(raw) { sent, total -> progress(sent, total) }

    /**
     * Runs [request] on [client] (blocking; call from Dispatchers.IO) with the
     * `Idempotency-Key` header. The queue cancels the call when the attempt
     * times out, which makes OkHttp throw an IOException here.
     */
    fun execute(client: OkHttpClient, request: Request): Response {
        // The queue owns timing (idle while sending, the item's budget): no OkHttp
        // call or read timeout may end a send while the server is checking.
        val untimed = client.newBuilder()
            .callTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS)
            .readTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS)
            .build()
        val call = untimed.newCall(request.newBuilder().header(IDEMPOTENCY_HEADER, idempotencyKey).build())
        onCancel { call.cancel() }
        return call.execute()
    }

    companion object {
        const val IDEMPOTENCY_HEADER = "Idempotency-Key"

        /** A call for code that wants the transport helpers without a queue (tests, one-off sends). */
        @JvmStatic
        @JvmOverloads
        fun standalone(
            idempotencyKey: String = java.util.UUID.randomUUID().toString(),
            onBytes: (Long, Long) -> Unit = { _, _ -> },
        ): UploadCall = UploadCall(idempotencyKey, idempotencyKey, 0, onBytes, {})
    }
}
