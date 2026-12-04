package com.usesense.sdk.ui.compose.screens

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
import androidx.compose.ui.unit.dp
import com.usesense.sdk.address.AddressIllustrationData
import com.usesense.sdk.address.AddressIllustrationTone
import com.usesense.sdk.address.AddressIllustrations
import com.usesense.sdk.ui.compose.UseSenseColors
import com.usesense.sdk.ui.compose.UseSenseTheme

/** The five illustration tones, from the resolved theme (BRAND-v1: no literal colours). */
internal class AddressIllustrationPalette(
    val soft: Color,
    val paper: Color,
    val ink: Color,
    val muted: Color,
    val accent: Color,
) {
    fun of(tone: AddressIllustrationTone): Color = when (tone) {
        AddressIllustrationTone.SOFT -> soft
        AddressIllustrationTone.PAPER -> paper
        AddressIllustrationTone.INK -> ink
        AddressIllustrationTone.MUTED -> muted
        AddressIllustrationTone.ACCENT -> accent
    }

    companion object {
        const val SOFT_ALPHA_LIGHT = 0.14f
        const val SOFT_ALPHA_DARK = 0.20f

        fun from(colors: UseSenseColors) = AddressIllustrationPalette(
            soft = colors.primary.copy(alpha = if (colors.isDark) SOFT_ALPHA_DARK else SOFT_ALPHA_LIGHT),
            paper = colors.background,
            ink = colors.foreground,
            muted = colors.mutedForeground,
            accent = colors.primary,
        )
    }
}

/**
 * A Human at Address illustration, drawn from its paths to fit a 4:3 box
 * centred on the page, tinted from the resolved theme so it follows the
 * brand colour and light or dark mode. Decorative: no semantics, never
 * focused. Smaller on short screens or with large text, and left out when
 * space is tight ([AddressIllustrations.heightDp]). Leaves 12dp below itself
 * when drawn, nothing when left out.
 */
@Composable
internal fun AddressIllustration(name: String, modifier: Modifier = Modifier) {
    val layers = remember(name) { AddressIllustrations.layers(name)?.map { it.path.asComposePath() to it.layer } } ?: return
    val config = LocalConfiguration.current
    val fontScale = LocalDensity.current.fontScale
    val height = AddressIllustrations.heightDp(config.screenHeightDp, fontScale)
    if (height == 0) return
    val palette = AddressIllustrationPalette.from(UseSenseTheme.colors)
    Box(modifier.fillMaxWidth().padding(bottom = 12.dp).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
        Canvas(Modifier.height(height.dp).aspectRatio(AddressIllustrationData.WIDTH / AddressIllustrationData.HEIGHT)) {
            val scale = minOf(size.width / AddressIllustrationData.WIDTH, size.height / AddressIllustrationData.HEIGHT)
            val dx = (size.width - AddressIllustrationData.WIDTH * scale) / 2f
            val dy = (size.height - AddressIllustrationData.HEIGHT * scale) / 2f
            translate(dx, dy) {
                withTransform({ scale(scale, scale, pivot = Offset.Zero) }) {
                    layers.forEach { (path, layer) ->
                        layer.fill?.let { drawPath(path, palette.of(it), style = Fill) }
                        layer.stroke?.let {
                            // Drawn in canvas units: the transform scales the width with the art.
                            drawPath(path, palette.of(it), style = Stroke(width = layer.width, cap = StrokeCap.Round, join = StrokeJoin.Round))
                        }
                    }
                }
            }
        }
    }
}
