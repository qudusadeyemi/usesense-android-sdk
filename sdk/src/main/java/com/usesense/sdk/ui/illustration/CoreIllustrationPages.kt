package com.usesense.sdk.ui.illustration

import com.usesense.sdk.UseSenseError
import com.usesense.sdk.capture.extracheck.ExtraCheckKind
import com.usesense.sdk.ui.OutcomePages
import com.usesense.sdk.ui.PageKind
import com.usesense.sdk.ui.compose.screens.FlowResultKind
import com.usesense.sdk.ui.illustration.UseSenseIllustrations as I

/**
 * Which core page shows which illustration. Pure, so it is unit tested.
 * Camera, live capture and challenge-in-progress surfaces show none.
 * A result page's icons.success / review / notVerified image, when the
 * brand sets one, wins over the art chosen here.
 */
internal object CoreIllustrationPages {
    /** The full-screen capture pages (primer, results, errors). */
    fun forPage(kind: PageKind): String = when (kind) {
        PageKind.PRIMER -> I.FACE_INTRO
        PageKind.PRIMER_TWO -> I.WHAT_TO_EXPECT
        PageKind.CAMERA_DENIED -> I.CAMERA_ACCESS
        PageKind.CAMERA_ERROR -> I.CAMERA_STOPPED
        PageKind.OFFLINE -> I.OFFLINE
        PageKind.MIC_NEEDED -> I.MICROPHONE
        PageKind.APPROVED -> I.VERIFIED
        PageKind.REVIEW -> I.IN_REVIEW
        // The retry page is the lighting tips page ("Face a window or a lamp", then Try again).
        PageKind.REJECTED_RETRY -> I.FACE_TIPS
        PageKind.REJECTED -> I.NOT_VERIFIED
        PageKind.EXPIRED -> I.TIMED_OUT
        PageKind.ERROR -> I.TRY_AGAIN
    }

    /** The sheet that explains an extra check before it starts (over the blurred camera). */
    fun forExtraCheck(kind: ExtraCheckKind): String = when (kind) {
        ExtraCheckKind.HEAD_TURN -> I.HEAD_TURN
        ExtraCheckKind.FOLLOW_DOT -> I.FOLLOW_DOT
        ExtraCheckKind.SPEAK_DIGITS -> I.SPEAK_PHRASE
    }

    /** "Couldn't send your scan": the scan is kept and sent again. */
    const val UPLOAD_FAILED = I.TRY_AGAIN

    /** The flow result screens, when the brand sets no icons.* image. */
    fun forResult(kind: FlowResultKind): String = when (kind) {
        FlowResultKind.Success -> I.VERIFIED
        FlowResultKind.Review -> I.IN_REVIEW
        FlowResultKind.NotVerified -> I.NOT_VERIFIED
    }

    /** "A few details": only a short form, so the art never crowds the fields. */
    fun forForm(fieldCount: Int): String? = if (fieldCount in 1..MAX_FORM_FIELDS_WITH_ART) I.DETAILS else null

    const val MAX_FORM_FIELDS_WITH_ART = 3

    /** The hosted link's error screen, by the same reading of the error as the pages. */
    fun forError(error: UseSenseError?): String = forPage(OutcomePages.forError(error, beforeUpload = true))

    /** The hosted link's permission screen. */
    fun forPermission(microphone: Boolean, cameraError: Boolean): String = when {
        cameraError -> I.CAMERA_STOPPED
        microphone -> I.MICROPHONE
        else -> I.CAMERA_ACCESS
    }

    /** The hosted link's result screen, by decision. */
    fun forDecision(decision: String): String = forPage(OutcomePages.forDecision(decision, retriesLeft = 0))
}
