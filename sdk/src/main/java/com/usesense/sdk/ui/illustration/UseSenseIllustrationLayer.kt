package com.usesense.sdk.ui.illustration

import com.usesense.sdk.InternalUseSenseApi

/**
 * One layer of a UseSense illustration: an absolute path using only M, L, C
 * and Z on a 240 x 180 canvas, filled and/or stroked in a theme tone.
 * The art is generated (ops/haa-illustrations); the modules hold only data.
 */
@InternalUseSenseApi
data class UseSenseIllustrationLayer(
    val d: String,
    val fill: UseSenseIllustrationTone?,
    val stroke: UseSenseIllustrationTone?,
    val width: Float,
)

/** The five tones an illustration is drawn in; each comes from the resolved theme, never a literal colour. */
@InternalUseSenseApi
enum class UseSenseIllustrationTone { SOFT, PAPER, INK, MUTED, ACCENT }
