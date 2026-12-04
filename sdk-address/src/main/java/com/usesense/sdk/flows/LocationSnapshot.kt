package com.usesense.sdk.flows

import android.os.Bundle

/** The location half of a [LocationFormSnapshot]. */
internal data class LocationSnapshot(
    val fix: LocationFix?,
    /** `SystemClock.elapsedRealtime()` when the fix was taken. */
    val fixHeldAtMs: Long,
    val frontageDocumentId: String?,
    val preciseUpgradeOffered: Boolean,
)

/**
 * What the person has done on a location step (the descriptor form, the fix
 * in hand, the photo already uploaded), saved across a recreation of the
 * runner Activity and applied only to the same step.
 */
internal data class LocationFormSnapshot(
    val form: FormSnapshot,
    val location: LocationSnapshot,
) {
    val key: String get() = form.key

    fun toBundle(): Bundle = Bundle().apply {
        putBundle(FORM, form.toBundle())
        putBundle(
            LOCATION,
            Bundle().apply {
                location.fix?.let { fix ->
                    putDouble(LAT, fix.latitude)
                    putDouble(LNG, fix.longitude)
                    fix.accuracyM?.let { putFloat(ACCURACY, it) }
                    putBoolean(MOCKED, fix.mocked)
                }
                putLong(HELD_AT, location.fixHeldAtMs)
                putString(FRONTAGE, location.frontageDocumentId)
                putBoolean(PRECISE_OFFERED, location.preciseUpgradeOffered)
            },
        )
    }

    companion object {
        private const val FORM = "form"
        private const val LOCATION = "location"
        private const val LAT = "lat"
        private const val LNG = "lng"
        private const val ACCURACY = "accuracy"
        private const val MOCKED = "mocked"
        private const val HELD_AT = "held_at"
        private const val FRONTAGE = "frontage"
        private const val PRECISE_OFFERED = "precise_offered"

        @JvmStatic
        fun fromBundle(bundle: Bundle?): LocationFormSnapshot? {
            val form = FormSnapshot.fromBundle(bundle?.getBundle(FORM)) ?: return null
            val loc = bundle?.getBundle(LOCATION) ?: return null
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
            return LocationFormSnapshot(
                form,
                LocationSnapshot(
                    fix = fix,
                    fixHeldAtMs = loc.getLong(HELD_AT),
                    frontageDocumentId = loc.getString(FRONTAGE),
                    preciseUpgradeOffered = loc.getBoolean(PRECISE_OFFERED),
                ),
            )
        }
    }
}
