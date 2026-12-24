package com.usesense.sdk.upload

import com.usesense.sdk.EventType
import com.usesense.sdk.InternalUseSenseApi
import com.usesense.sdk.UseSense

/**
 * The upload events (SPEC section 5). The face scan keeps its own
 * `UPLOAD_PROGRESS` shape (bytes_sent, bytes_total, percent) unchanged; every
 * other item adds `item_id` and `kind`. `UPLOAD_FAILED` carries
 * `{item_id, kind, reason, retryable}`.
 */
@InternalUseSenseApi
interface UploadEventSink {
    fun started(itemId: String, kind: UploadKind, total: Long)
    fun progress(itemId: String, kind: UploadKind, sent: Long, total: Long)
    fun completed(itemId: String, kind: UploadKind, total: Long)
    fun failed(itemId: String, kind: UploadKind, reason: String, retryable: Boolean)

    companion object {
        /** The SDK's event emitter (UseSense.eventEmitter). */
        val DEFAULT: UploadEventSink = EmitterSink { type, data -> UseSense.eventEmitter.emit(type, data) }

        val NONE: UploadEventSink = object : UploadEventSink {
            override fun started(itemId: String, kind: UploadKind, total: Long) = Unit
            override fun progress(itemId: String, kind: UploadKind, sent: Long, total: Long) = Unit
            override fun completed(itemId: String, kind: UploadKind, total: Long) = Unit
            override fun failed(itemId: String, kind: UploadKind, reason: String, retryable: Boolean) = Unit
        }

        /** The data map of a progress-shaped event. */
        @JvmStatic
        fun progressData(itemId: String, kind: UploadKind, sent: Long, total: Long): Map<String, Any?> = mapOf(
            "item_id" to itemId,
            "kind" to kind.wire,
            "bytes_sent" to sent,
            "bytes_total" to total,
            "percent" to UploadProgress.percent(sent, total),
        )

        @JvmStatic
        fun failedData(itemId: String, kind: UploadKind, reason: String, retryable: Boolean): Map<String, Any?> = mapOf(
            "item_id" to itemId,
            "kind" to kind.wire,
            "reason" to reason,
            "retryable" to retryable,
        )
    }
}

/** Emits through [emit]; progress only when the whole percent changes. */
@InternalUseSenseApi
class EmitterSink(emitter: (EventType, Map<String, Any?>) -> Unit) : UploadEventSink {
    /** A host listener that throws is ignored here: it must never break an upload. */
    private val emit: (EventType, Map<String, Any?>) -> Unit = { type, data -> runCatching { emitter(type, data) } }
    private val lastPercent = java.util.concurrent.ConcurrentHashMap<String, Int>()

    override fun started(itemId: String, kind: UploadKind, total: Long) {
        lastPercent.remove(itemId)
        emit(EventType.UPLOAD_STARTED, UploadEventSink.progressData(itemId, kind, 0, total))
    }

    override fun progress(itemId: String, kind: UploadKind, sent: Long, total: Long) {
        if (total <= 0) return
        val p = UploadProgress.percent(sent, total)
        if (lastPercent.put(itemId, p) == p) return
        emit(EventType.UPLOAD_PROGRESS, UploadEventSink.progressData(itemId, kind, sent, total))
    }

    override fun completed(itemId: String, kind: UploadKind, total: Long) {
        lastPercent.remove(itemId)
        emit(EventType.UPLOAD_COMPLETED, UploadEventSink.progressData(itemId, kind, total, total))
    }

    override fun failed(itemId: String, kind: UploadKind, reason: String, retryable: Boolean) {
        lastPercent.remove(itemId)
        emit(EventType.UPLOAD_FAILED, UploadEventSink.failedData(itemId, kind, reason, retryable))
    }
}
