package com.usesense.sdk.ui.illustration

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.usesense.sdk.InternalUseSenseApi
import com.usesense.sdk.ui.compose.UseSenseColors
import com.usesense.sdk.ui.compose.UseSenseTheme

/** The five illustration tones from the resolved Compose theme (BRAND-v1: no literal colours). */
@InternalUseSenseApi
class UseSenseIllustrationPalette(
    val soft: Color,
    val paper: Color,
    val ink: Color,
    val muted: Color,
    val accent: Color,
) {
    fun of(tone: UseSenseIllustrationTone): Color = when (tone) {
        UseSenseIllustrationTone.SOFT -> soft
        UseSenseIllustrationTone.PAPER -> paper
        UseSenseIllustrationTone.INK -> ink
        UseSenseIllustrationTone.MUTED -> muted
        UseSenseIllustrationTone.ACCENT -> accent
    }

    companion object {
        fun from(colors: UseSenseColors) = UseSenseIllustrationPalette(
            soft = colors.primary.copy(
                alpha = if (colors.isDark) UseSenseIllustrations.SOFT_ALPHA_DARK else UseSenseIllustrations.SOFT_ALPHA_LIGHT,
            ),
            paper = colors.background,
            ink = colors.foreground,
            muted = colors.mutedForeground,
            accent = colors.primary,
        )
    }
}

/** The height (dp) an illustration gets on this screen and text size; 0 when it is left out. */
@InternalUseSenseApi
@Composable
fun rememberUseSenseIllustrationHeight(maxHeight: Dp = 150.dp): Int {
    val config = LocalConfiguration.current
    val fontScale = LocalDensity.current.fontScale
    return UseSenseIllustrations.heightDp(config.screenHeightDp, fontScale, maxHeight.value.toInt())
}

/** A core illustration by name (see [UseSenseIllustrations]); nothing for an unknown name. */
@InternalUseSenseApi
@Composable
fun UseSenseIllustration(name: String, modifier: Modifier = Modifier, maxHeight: Dp = 150.dp, bottomGap: Dp = 12.dp) {
    val layers = UseSenseIllustrations.core(name) ?: return
    UseSenseIllustration(layers, modifier, maxHeight, bottomGap)
}

/**
 * An illustration drawn from its paths to fit a 4:3 box centred in the
 * width, tinted from the resolved theme so it follows the brand colour and
 * light or dark mode. Round caps and joins; strokes scale with the art.
 * Decorative: no semantics, never focused. Smaller on short screens or with
 * large text and left out when space is tight ([UseSenseIllustrations.heightDp]).
 * Leaves [bottomGap] below itself when drawn, nothing when left out.
 */
@InternalUseSenseApi
@Composable
fun UseSenseIllustration(
    layers: List<UseSenseIllustrationLayer>,
    modifier: Modifier = Modifier,
    maxHeight: Dp = 150.dp,
    bottomGap: Dp = 12.dp,
) {
    val height = rememberUseSenseIllustrationHeight(maxHeight)
    if (height == 0) return
    val parsed = remember(layers) { UseSenseIllustrations.parsed(layers).map { it.path.asComposePath() to it.layer } }
    val palette = UseSenseIllustrationPalette.from(UseSenseTheme.colors)
    Box(modifier.fillMaxWidth().padding(bottom = bottomGap).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
        Canvas(Modifier.height(height.dp).aspectRatio(UseSenseIllustrations.CANVAS_WIDTH / UseSenseIllustrations.CANVAS_HEIGHT)) {
            val scale = minOf(size.width / UseSenseIllustrations.CANVAS_WIDTH, size.height / UseSenseIllustrations.CANVAS_HEIGHT)
            val dx = (size.width - UseSenseIllustrations.CANVAS_WIDTH * scale) / 2f
            val dy = (size.height - UseSenseIllustrations.CANVAS_HEIGHT * scale) / 2f
            translate(dx, dy) {
                withTransform({ scale(scale, scale, pivot = Offset.Zero) }) {
                    parsed.forEach { (path, layer) ->
                        layer.fill?.let { drawPath(path, palette.of(it), style = Fill) }
                        layer.stroke?.let {
                            // In canvas units: the transform scales the width with the art.
                            drawPath(path, palette.of(it), style = Stroke(width = layer.width, cap = StrokeCap.Round, join = StrokeJoin.Round))
                        }
                    }
                }
            }
        }
    }
}
