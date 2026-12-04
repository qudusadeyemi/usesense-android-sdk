package com.usesense.sdk.ui.illustration

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import com.usesense.sdk.InternalUseSenseApi

/**
 * The View twin of [UseSenseIllustration], for the capture pages built from
 * layouts: the same art, cache, sizing and tones. Colours come from the
 * capture theme through [setColors]; nothing is drawn until they are set.
 * Decorative (not important for accessibility); GONE when there is no art or
 * space is tight.
 */
@InternalUseSenseApi
class UseSenseIllustrationView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {
    private var parsed: List<UseSenseIllustrations.Parsed> = emptyList()
    private var accent = 0
    private var paper = 0
    private var ink = 0
    private var muted = 0
    private var dark = false
    private var colorsSet = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    /** The tallest it is drawn (dp) on a roomy screen; shorter on small screens or with large text. */
    var maxHeightDp: Int = 150
        set(value) { field = value; requestLayout() }

    /** The name of the art drawn, when set by name. */
    var illustrationName: String? = null
        private set

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isFocusable = false
        visibility = GONE
    }

    /** Shows the core illustration [name]; null or an unknown name hides the view. */
    fun setIllustration(name: String?) {
        illustrationName = name
        setLayers(UseSenseIllustrations.core(name))
    }

    /** Shows [layers] (any module's art); null hides the view. */
    fun setLayers(layers: List<UseSenseIllustrationLayer>?) {
        parsed = layers?.let { UseSenseIllustrations.parsed(it) }.orEmpty()
        visibility = if (parsed.isNotEmpty() && targetHeightDp() > 0) VISIBLE else GONE
        requestLayout()
        invalidate()
    }

    /** The theme's accent, page background, text and muted text (ARGB), and whether the page is dark. */
    fun setColors(accent: Int, paper: Int, ink: Int, muted: Int, dark: Boolean) {
        this.accent = accent; this.paper = paper; this.ink = ink; this.muted = muted; this.dark = dark
        colorsSet = true
        invalidate()
    }

    private fun targetHeightDp(): Int {
        val config = resources.configuration
        return UseSenseIllustrations.heightDp(config.screenHeightDp, config.fontScale, maxHeightDp)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val density = resources.displayMetrics.density
        val h = (targetHeightDp() * density).toInt()
        val w = (h * UseSenseIllustrations.CANVAS_WIDTH / UseSenseIllustrations.CANVAS_HEIGHT).toInt()
        setMeasuredDimension(resolveSize(w, widthMeasureSpec), resolveSize(h, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        if (parsed.isEmpty() || !colorsSet) return
        val scale = minOf(width / UseSenseIllustrations.CANVAS_WIDTH, height / UseSenseIllustrations.CANVAS_HEIGHT)
        val dx = (width - UseSenseIllustrations.CANVAS_WIDTH * scale) / 2f
        val dy = (height - UseSenseIllustrations.CANVAS_HEIGHT * scale) / 2f
        val save = canvas.save()
        canvas.translate(dx, dy)
        canvas.scale(scale, scale)
        parsed.forEach { p ->
            p.layer.fill?.let {
                paint.style = Paint.Style.FILL
                paint.color = UseSenseIllustrations.toneArgb(it, accent, paper, ink, muted, dark)
                canvas.drawPath(p.path, paint)
            }
            p.layer.stroke?.let {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = p.layer.width
                paint.color = UseSenseIllustrations.toneArgb(it, accent, paper, ink, muted, dark)
                canvas.drawPath(p.path, paint)
            }
        }
        canvas.restoreToCount(save)
    }
}
