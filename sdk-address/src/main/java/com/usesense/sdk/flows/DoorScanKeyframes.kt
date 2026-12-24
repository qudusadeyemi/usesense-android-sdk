package com.usesense.sdk.flows

import java.io.File

/**
 * The AR scan screen (sdk-ar) says here when its three keyframes are ready,
 * at its review stage, so the screen that launched it can upload them in
 * the background while the person reviews (UPLOAD-v1, as iOS). The files
 * are the ones the scan hands back on RESULT_OK, so an upload already done
 * is not sent again.
 */
@com.usesense.sdk.InternalUseSenseApi
object DoorScanKeyframes {
    /** Set by the launching screen before the AR screen starts; called on a background thread. */
    @Volatile
    @JvmStatic
    var listener: ((Map<String, File>) -> Unit)? = null

    /** From the AR screen: role (`start`, `mid`, `door`) to JPEG file. Missing files are left out. */
    @JvmStatic
    fun ready(files: Map<String, File?>) {
        val present = files.filterValues { it != null && it.isFile }.mapValues { it.value!! }
        if (present.isNotEmpty()) runCatching { listener?.invoke(present) }
    }
}
