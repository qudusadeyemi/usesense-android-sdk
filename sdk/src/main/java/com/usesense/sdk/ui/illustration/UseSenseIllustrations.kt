package com.usesense.sdk.ui.illustration

import android.graphics.Path
import androidx.core.graphics.PathParser
import com.usesense.sdk.InternalUseSenseApi
import java.util.IdentityHashMap

/**
 * The illustration renderer's shared parts: the core art's names, the
 * parsed-path cache (any module's layers), the sizing rule and the tones.
 * Drawn by [UseSenseIllustration] (Compose) and [UseSenseIllustrationView] (Views).
 */
@InternalUseSenseApi
object UseSenseIllustrations {
    const val CANVAS_WIDTH = 240f
    const val CANVAS_HEIGHT = 180f

    /** Soft is the accent at this alpha: 14% on a light page, 20% on a dark one. */
    const val SOFT_ALPHA_LIGHT = 0.14f
    const val SOFT_ALPHA_DARK = 0.20f

    const val FACE_INTRO = "face_intro"
    const val FACE_TIPS = "face_tips"
    const val CAMERA_ACCESS = "camera_access"
    const val MICROPHONE = "microphone"
    const val HEAD_TURN = "head_turn"
    const val FOLLOW_DOT = "follow_dot"
    const val SPEAK_PHRASE = "speak_phrase"
    const val GETTING_READY = "getting_ready"
    const val DOC_PICK = "doc_pick"
    const val DOC_CAPTURE = "doc_capture"
    const val DOC_CHECK = "doc_check"
    const val UPLOAD = "upload"
    const val ID_NUMBER = "id_number"
    const val REGISTRY = "registry"
    const val WELCOME = "welcome"
    const val WHAT_TO_EXPECT = "what_to_expect"
    const val DETAILS = "details"
    const val VERIFIED = "verified"
    const val IN_REVIEW = "in_review"
    const val NOT_VERIFIED = "not_verified"
    const val OFFLINE = "offline"
    const val TIMED_OUT = "timed_out"
    const val CAMERA_STOPPED = "camera_stopped"
    const val TRY_AGAIN = "try_again"

    /** Every core name; each must exist in the generated core data. */
    val NAMES = listOf(
        FACE_INTRO, FACE_TIPS, CAMERA_ACCESS, MICROPHONE, HEAD_TURN, FOLLOW_DOT, SPEAK_PHRASE, GETTING_READY,
        DOC_PICK, DOC_CAPTURE, DOC_CHECK, UPLOAD, ID_NUMBER, REGISTRY, WELCOME, WHAT_TO_EXPECT, DETAILS,
        VERIFIED, IN_REVIEW, NOT_VERIFIED, OFFLINE, TIMED_OUT, CAMERA_STOPPED, TRY_AGAIN,
    )

    /** The core art for [name], or null when there is none. */
    fun core(name: String?): List<UseSenseIllustrationLayer>? = name?.let { UseSenseIllustrationData.all[it] }

    /** A layer with its path parsed once. */
    class Parsed(val path: Path, val layer: UseSenseIllustrationLayer)

    // Keyed by the layer list itself: the generated maps hold one list per illustration for the process.
    private val cache = IdentityHashMap<List<UseSenseIllustrationLayer>, List<Parsed>>()

    /** [layers] parsed into paths, cached. Callers must not mutate the returned paths. */
    fun parsed(layers: List<UseSenseIllustrationLayer>): List<Parsed> {
        synchronized(cache) { cache[layers]?.let { return it } }
        val parsed = layers.map { Parsed(PathParser.createPathFromPathData(it.d), it) }
        synchronized(cache) { return cache.getOrPut(layers) { parsed } }
    }

    /**
     * How tall an illustration is drawn (dp), or 0 to leave it out: full size
     * on a normal phone, smaller on a short screen or with large text, and
     * none when space is tight, so text and buttons never lose room to it.
     */
    fun heightDp(screenHeightDp: Int, fontScale: Float, maxDp: Int = 150): Int = when {
        screenHeightDp < 480 || fontScale >= 1.75f -> 0
        screenHeightDp < 640 || fontScale >= 1.3f -> minOf(100, maxDp)
        else -> maxDp
    }

    /** A tone's colour (ARGB) from the theme's accent, page, text and muted text. */
    fun toneArgb(tone: UseSenseIllustrationTone, accent: Int, paper: Int, ink: Int, muted: Int, dark: Boolean): Int = when (tone) {
        UseSenseIllustrationTone.SOFT -> withAlpha(accent, if (dark) SOFT_ALPHA_DARK else SOFT_ALPHA_LIGHT)
        UseSenseIllustrationTone.PAPER -> paper
        UseSenseIllustrationTone.INK -> ink
        UseSenseIllustrationTone.MUTED -> muted
        UseSenseIllustrationTone.ACCENT -> accent
    }

    private fun withAlpha(argb: Int, alpha: Float): Int {
        val a = ((argb ushr 24) and 0xFF) * alpha
        return (Math.round(a) shl 24) or (argb and 0x00FFFFFF)
    }
}
