package com.usesense.sdk.upload

import com.usesense.sdk.InternalUseSenseApi
import kotlin.math.exp

/** Pure progress arithmetic shared by the screens, the events and the tests. */
@InternalUseSenseApi
object UploadProgress {
    /** Whole percent, 0..100. */
    @JvmStatic
    fun percent(sent: Long, total: Long): Int =
        if (total <= 0) 0 else ((sent.coerceIn(0, total) * 100) / total).toInt()

    /** Bytes show as "{sent} of {total}" only for files over 1 MB (SPEC section 3, inline card). */
    const val SIZE_LINE_MIN_BYTES = 1_000_000L

    /** 1.2 MB, 340 KB, 900 B: decimal units, one decimal place under 10. */
    @JvmStatic
    fun formatBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0)
        return when {
            b >= 1_000_000 -> one(b / 1_000_000.0) + " MB"
            b >= 1_000 -> "${Math.round(b / 1_000.0)} KB"
            else -> "$b B"
        }
    }

    private fun one(v: Double): String =
        if (v < 10) String.format(java.util.Locale.US, "%.1f", v) else Math.round(v).toString()

    /**
     * The 25% steps a screen reader hears (SPEC section 8): 0, 25, 50, 75, 100.
     * Returns the step [percent] has reached.
     */
    @JvmStatic
    fun announceStep(percent: Int): Int = (percent.coerceIn(0, 100) / 25) * 25

    // ── The capture sheet (SPEC section 3) ──────────────────────────────────

    /** Bytes map onto 0..[SHEET_SEND_END] while sending. */
    const val SHEET_SEND_END = 0.85f

    /** Checking eases from [SHEET_SEND_END] toward this by time, never reaching it. */
    const val SHEET_CHECK_CAP = 0.97f

    /** Time constant of the checking ease. */
    const val SHEET_CHECK_TAU_MS = 4_000f

    /** The sheet bar while sending [fraction] (0..1) of the bytes. */
    @JvmStatic
    fun sheetSending(fraction: Float): Float = fraction.coerceIn(0f, 1f) * SHEET_SEND_END

    /** The sheet bar [msSinceChecking] after the last byte went out. */
    @JvmStatic
    fun sheetChecking(msSinceChecking: Long): Float {
        val t = msSinceChecking.coerceAtLeast(0).toFloat()
        val v = SHEET_CHECK_CAP - (SHEET_CHECK_CAP - SHEET_SEND_END) * exp(-t / SHEET_CHECK_TAU_MS)
        return v.coerceIn(SHEET_SEND_END, SHEET_CHECK_CAP - 0.001f)
    }

    // ── The tray's summary line ─────────────────────────────────────────────

    /** Counts for "{added} added · {sending} sending · {waiting} waiting". */
    data class Summary(val added: Int, val sending: Int, val waiting: Int, val sendingPercent: Int?, val problems: Int)

    @JvmStatic
    fun summarize(states: List<UploadState>): Summary {
        var added = 0
        var sending = 0
        var waiting = 0
        var problems = 0
        var sent = 0f
        for (s in states) when (s) {
            UploadState.Done -> added++
            is UploadState.Sending -> { sending++; sent += s.fraction }
            UploadState.Checking, UploadState.Preparing -> { sending++; sent += if (s == UploadState.Checking) 1f else 0f }
            UploadState.Queued, UploadState.Paused, is UploadState.Retrying -> waiting++
            is UploadState.NeedsRetake, is UploadState.Failed -> problems++
            UploadState.Cancelled -> Unit
        }
        val pct = if (sending > 0) Math.round(sent / sending * 100) else null
        return Summary(added, sending, waiting, pct, problems)
    }
}
