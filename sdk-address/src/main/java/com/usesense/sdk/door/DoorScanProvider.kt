package com.usesense.sdk.door

import android.content.Context
import android.content.Intent
import java.io.File

/**
 * The door scan hook (Human at Address Phase 2b, contract section 1).
 *
 * The core SDK never links ARCore. The optional module `ai.usesense:sdk-ar`
 * implements this interface and the core finds it at runtime (a
 * `META-INF/services` entry, else the class named [IMPLEMENTATION]). Without
 * the module the core reports the door capability `photo` and offers photos.
 *
 * This is a contract between the two UseSense modules, not an API for host
 * apps: a host only adds the dependency.
 */
interface DoorScanProvider {
    /**
     * Whether this phone can scan, without blocking: ARCore's availability as
     * it stands now. [DoorScanAvailability.CHECKING] while ARCore is still
     * finding out; the caller asks again and gives up after 2 seconds.
     */
    fun availability(context: Context): DoorScanAvailability

    /**
     * True when the scan would have a depth source (ARCore Depth API,
     * `Session.isDepthModeSupported(AUTOMATIC)`). Called off the main thread,
     * only when [availability] is [DoorScanAvailability.READY]; may open and
     * close an AR session. False on any error.
     */
    fun supportsDepth(context: Context): Boolean

    /** The scan screen for [request]. It answers through [DoorScanResult]. */
    fun scanIntent(context: Context, request: DoorScanRequest): Intent

    /**
     * The scan answer's payload text (contract section 4) for a finished
     * recording ([DoorScanResult.EXTRA_RECORDING]), with the stored keyframes'
     * document ids by role (`start`, `mid`, `door`). The same inputs give the
     * same text, so a resend after a lost response is byte-identical.
     */
    fun payload(recording: File, scanId: String, retry: Int, keyframeDocumentIds: Map<String, String>): String

    companion object {
        /** The implementation's class name, looked up when no service entry is found. */
        const val IMPLEMENTATION = "com.usesense.sdk.ar.ArDoorScanProvider"
    }
}

/** ARCore availability as the door step reads it (spec 9.2, DR-5). */
enum class DoorScanAvailability {
    /** ARCore is installed and supported (`SUPPORTED_INSTALLED`). */
    READY,

    /** Supported, but ARCore needs installing or updating first (`SUPPORTED_NOT_INSTALLED`, `SUPPORTED_APK_TOO_OLD`). */
    NEEDS_INSTALL,

    /** Still checking (`UNKNOWN_CHECKING`). */
    CHECKING,

    /** Anything else. */
    UNSUPPORTED,
}

/**
 * What the scan screen needs: the limits from the action's `scan` block
 * (DR-8) and whether ARCore must be installed first (offered once).
 */
data class DoorScanRequest(
    val minPathM: Double = 5.0,
    val maxPathM: Double = 150.0,
    val minDurationS: Int = 15,
    val maxDurationS: Int = 120,
    val install: Boolean = false,
) {
    fun toIntentExtras(intent: Intent): Intent = intent
        .putExtra(EXTRA_MIN_PATH_M, minPathM)
        .putExtra(EXTRA_MAX_PATH_M, maxPathM)
        .putExtra(EXTRA_MIN_DURATION_S, minDurationS)
        .putExtra(EXTRA_MAX_DURATION_S, maxDurationS)
        .putExtra(EXTRA_INSTALL, install)

    companion object {
        const val EXTRA_MIN_PATH_M = "usesense.door_scan.min_path_m"
        const val EXTRA_MAX_PATH_M = "usesense.door_scan.max_path_m"
        const val EXTRA_MIN_DURATION_S = "usesense.door_scan.min_duration_s"
        const val EXTRA_MAX_DURATION_S = "usesense.door_scan.max_duration_s"
        const val EXTRA_INSTALL = "usesense.door_scan.install"

        @JvmStatic
        fun fromIntent(intent: Intent): DoorScanRequest = DoorScanRequest(
            minPathM = intent.getDoubleExtra(EXTRA_MIN_PATH_M, 5.0),
            maxPathM = intent.getDoubleExtra(EXTRA_MAX_PATH_M, 150.0),
            minDurationS = intent.getIntExtra(EXTRA_MIN_DURATION_S, 15),
            maxDurationS = intent.getIntExtra(EXTRA_MAX_DURATION_S, 120),
            install = intent.getBooleanExtra(EXTRA_INSTALL, false),
        )
    }
}

/**
 * How the scan screen answers. `RESULT_OK` carries a finished scan: the
 * recording, the three keyframe JPEGs (960 px long edge, quality 80, no EXIF)
 * and the capability the session ran with. Anything else means photos, with
 * [EXTRA_FALLBACK] saying why (absent when the person simply went back).
 */
object DoorScanResult {
    const val EXTRA_RECORDING = "usesense.door_scan.recording"
    const val EXTRA_KEYFRAME_START = "usesense.door_scan.keyframe.start"
    const val EXTRA_KEYFRAME_MID = "usesense.door_scan.keyframe.mid"
    const val EXTRA_KEYFRAME_DOOR = "usesense.door_scan.keyframe.door"
    const val EXTRA_CAPABILITY = "usesense.door_scan.capability"
    const val EXTRA_FALLBACK = "usesense.door_scan.fallback"

    /** The person chose photos. */
    const val FALLBACK_PHOTOS = "photos"

    /** The scan ended outside the limits (DR-8) and was discarded. */
    const val FALLBACK_LIMITS = "limits"

    /** ARCore was not installed (declined or failed). */
    const val FALLBACK_INSTALL = "install"

    /** The AR session could not run (no camera permission, unsupported, an error). */
    const val FALLBACK_UNAVAILABLE = "unavailable"

    /** Tracking stayed lost and the person chose photos. */
    const val FALLBACK_LOST = "lost"
}
