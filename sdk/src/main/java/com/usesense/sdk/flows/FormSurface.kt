package com.usesense.sdk.flows

import android.os.Bundle

/**
 * Which step a form overlay belongs to, and what of it survives the runner
 * Activity being recreated (rotation where the lock does not apply, a window
 * resize, the system reclaiming the Activity while the camera app is open).
 */
internal object FormSurface {

    /** Identifies the step a form surface was built for. */
    @JvmStatic
    fun key(kind: String, stepId: String?): String = "$kind:$stepId"

    /**
     * True when the form on screen is this same step's and must be refreshed
     * in place (keeping what the person typed) instead of rebuilt.
     *
     * The same step is rendered again after a server `invalid_input`, and
     * when the server answers a busy run with the unchanged view. A different
     * step, including a second form or location step straight after the
     * first, always gets a fresh surface with fresh state. Without a step id
     * two steps of one kind cannot be told apart, so the form is only reused
     * for the one case that is certain: the re-render after `invalid_input`.
     */
    @JvmStatic
    fun reuses(existingKey: String?, newKey: String, hasStepId: Boolean, afterInvalidInput: Boolean): Boolean =
        existingKey != null && existingKey == newKey && (hasStepId || afterInvalidInput)
}

/** The location half of a [FormSnapshot]. */
internal data class LocationSnapshot(
    val fix: LocationFix?,
    /** `SystemClock.elapsedRealtime()` when the fix was taken. */
    val fixHeldAtMs: Long,
    val frontageDocumentId: String?,
    val preciseUpgradeOffered: Boolean,
)

/**
 * What the person has done on a form or location step, saved across a
 * recreation of the runner Activity and applied only to the same step.
 */
internal data class FormSnapshot(
    val key: String,
    val values: Map<String, String>,
    val booleans: Map<String, Boolean>,
    val location: LocationSnapshot?,
) {
    fun toBundle(): Bundle = Bundle().apply {
        putString(KEY, key)
        putBundle(VALUES, Bundle().apply { values.forEach { (k, v) -> putString(k, v) } })
        putBundle(BOOLEANS, Bundle().apply { booleans.forEach { (k, v) -> putBoolean(k, v) } })
        location?.let { loc ->
            putBundle(
                LOCATION,
                Bundle().apply {
                    loc.fix?.let { fix ->
                        putDouble(LAT, fix.latitude)
                        putDouble(LNG, fix.longitude)
                        fix.accuracyM?.let { putFloat(ACCURACY, it) }
                        putBoolean(MOCKED, fix.mocked)
                    }
                    putLong(HELD_AT, loc.fixHeldAtMs)
                    putString(FRONTAGE, loc.frontageDocumentId)
                    putBoolean(PRECISE_OFFERED, loc.preciseUpgradeOffered)
                },
            )
        }
    }

    companion object {
        private const val KEY = "key"
        private const val VALUES = "values"
        private const val BOOLEANS = "booleans"
        private const val LOCATION = "location"
        private const val LAT = "lat"
        private const val LNG = "lng"
        private const val ACCURACY = "accuracy"
        private const val MOCKED = "mocked"
        private const val HELD_AT = "held_at"
        private const val FRONTAGE = "frontage"
        private const val PRECISE_OFFERED = "precise_offered"

        fun fromBundle(bundle: Bundle?): FormSnapshot? {
            val key = bundle?.getString(KEY) ?: return null
            val values = bundle.getBundle(VALUES)
            val booleans = bundle.getBundle(BOOLEANS)
            val location = bundle.getBundle(LOCATION)?.let { loc ->
                val fix = if (loc.containsKey(LAT) && loc.containsKey(LNG)) {
                    LocationFix(
                        latitude = loc.getDouble(LAT),
                        longitude = loc.getDouble(LNG),
                        accuracyM = if (loc.containsKey(ACCURACY)) loc.getFloat(ACCURACY) else null,
                        mocked = loc.getBoolean(MOCKED),
                    )
                } else {
                    null
                }
                LocationSnapshot(
                    fix = fix,
                    fixHeldAtMs = loc.getLong(HELD_AT),
                    frontageDocumentId = loc.getString(FRONTAGE),
                    preciseUpgradeOffered = loc.getBoolean(PRECISE_OFFERED),
                )
            }
            return FormSnapshot(
                key = key,
                values = values?.keySet()?.mapNotNull { k -> values.getString(k)?.let { k to it } }?.toMap().orEmpty(),
                booleans = booleans?.keySet()?.associateWith { booleans.getBoolean(it) }.orEmpty(),
                location = location,
            )
        }
    }
}
