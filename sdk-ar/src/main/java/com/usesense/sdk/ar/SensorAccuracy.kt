package com.usesense.sdk.ar

import android.hardware.SensorManager

/**
 * The accuracies the payload must carry (contract section 4): every heading
 * sample has an `acc_deg` and every true fix an `acc_m`, or the server
 * refuses the scan. A sample without one is not recorded.
 */
internal object SensorAccuracy {
    /**
     * The compass accuracy in degrees for a rotation-vector sample: its own
     * estimate ([estimateRad], `values[4]`, radians) when it has one, else
     * the sensor's status (HIGH 15, MEDIUM 30, LOW 45). Null, so the sample
     * is skipped, when the status is unreliable or unknown and there is no
     * estimate, and whenever the status is unreliable.
     */
    fun headingAccDeg(status: Int?, estimateRad: Float?): Double? {
        if (status != null && status <= SensorManager.SENSOR_STATUS_UNRELIABLE) return null
        if (estimateRad != null && estimateRad >= 0f && estimateRad.isFinite()) return Math.toDegrees(estimateRad.toDouble())
        return when (status) {
            SensorManager.SENSOR_STATUS_ACCURACY_HIGH -> 15.0
            SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM -> 30.0
            SensorManager.SENSOR_STATUS_ACCURACY_LOW -> 45.0
            else -> null
        }
    }

    /** A fix is kept when it is mocked (it carries no position) or has an accuracy. */
    fun keepsFix(mock: Boolean, accM: Double?): Boolean = mock || (accM != null && accM.isFinite())

    /** A heading sample is kept only with an accuracy. */
    fun keepsHeading(accDeg: Double?): Boolean = accDeg != null && accDeg.isFinite()
}
