package com.usesense.sdk.ar

import android.content.Context
import android.content.Intent
import com.usesense.sdk.door.DoorScanAvailability
import com.usesense.sdk.door.DoorScanProvider
import com.usesense.sdk.door.DoorScanRequest
import java.io.File

/**
 * The door scan for the core SDK (contract section 1): found by the core
 * through `META-INF/services` or this class name, and called through
 * [DoorScanProvider]. Keep the public no-argument constructor.
 */
class ArDoorScanProvider internal constructor(private val arCore: ArCoreGateway) : DoorScanProvider {
    constructor() : this(ArCoreGateway.Real)

    override fun availability(context: Context): DoorScanAvailability = mapAvailability(arCore.availability(context))

    override fun supportsDepth(context: Context): Boolean = runCatching { arCore.supportsDepth(context) }.getOrDefault(false)

    override fun scanIntent(context: Context, request: DoorScanRequest): Intent =
        request.toIntentExtras(Intent(context, DoorScanActivity::class.java))

    override fun payload(recording: File, scanId: String, retry: Int, keyframeDocumentIds: Map<String, String>): String =
        DoorScanPayload.build(ScanRecording.read(recording), scanId, retry, keyframeDocumentIds)

    companion object {
        /**
         * Spec 9.2 for Android, by ARCore's `ArCoreApk.Availability` name:
         * `SUPPORTED_INSTALLED` scans; `SUPPORTED_APK_TOO_OLD` and
         * `SUPPORTED_NOT_INSTALLED` need the one install offer;
         * `UNKNOWN_CHECKING` is asked again (for at most 2 s, by the core);
         * everything else (unsupported, `UNKNOWN_ERROR`, `UNKNOWN_TIMED_OUT`)
         * is photos.
         */
        @JvmStatic
        fun mapAvailability(name: String?): DoorScanAvailability = when (name) {
            "SUPPORTED_INSTALLED" -> DoorScanAvailability.READY
            "SUPPORTED_APK_TOO_OLD", "SUPPORTED_NOT_INSTALLED" -> DoorScanAvailability.NEEDS_INSTALL
            "UNKNOWN_CHECKING" -> DoorScanAvailability.CHECKING
            else -> DoorScanAvailability.UNSUPPORTED
        }
    }
}

/** ARCore's calls behind an interface, so the logic above runs on the JVM. */
internal interface ArCoreGateway {
    /** `ArCoreApk.getInstance().checkAvailability(context).name`, or null on any error. */
    fun availability(context: Context): String?

    /** `Session.isDepthModeSupported(Config.DepthMode.AUTOMATIC)` on a session opened and closed here. */
    fun supportsDepth(context: Context): Boolean

    object Real : ArCoreGateway {
        override fun availability(context: Context): String? =
            runCatching { com.google.ar.core.ArCoreApk.getInstance().checkAvailability(context).name }.getOrNull()

        override fun supportsDepth(context: Context): Boolean {
            val session = runCatching { com.google.ar.core.Session(context.applicationContext) }.getOrNull() ?: return false
            return try {
                session.isDepthModeSupported(com.google.ar.core.Config.DepthMode.AUTOMATIC)
            } catch (_: Throwable) {
                false
            } finally {
                runCatching { session.close() }
            }
        }
    }
}
