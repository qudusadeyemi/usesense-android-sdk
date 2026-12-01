package com.usesense.sdk.ar

import android.view.Surface

/**
 * The display's rotation, for the AR session's display geometry and the
 * keyframes. The scan screen asks for portrait, but a phone or tablet whose
 * natural orientation is landscape (or a large screen that ignores the
 * request) shows it at another rotation, so the real one is always used.
 */
internal object DisplayRotation {
    /** A `Surface.ROTATION_*` value in degrees; anything else reads as 0. */
    fun degrees(rotation: Int): Int = when (rotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    /**
     * How far to turn a back-camera image so it is upright as the person sees
     * the screen: the sensor's orientation less the display rotation.
     */
    fun keyframeRotation(sensorOrientationDeg: Int, displayRotation: Int): Int =
        ((sensorOrientationDeg - degrees(displayRotation)) % 360 + 360) % 360
}
