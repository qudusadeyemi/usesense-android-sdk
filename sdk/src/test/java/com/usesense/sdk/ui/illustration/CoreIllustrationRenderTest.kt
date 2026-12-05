package com.usesense.sdk.ui.illustration

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import com.usesense.sdk.flows.AppearanceIcons
import com.usesense.sdk.flows.AppearanceShape
import com.usesense.sdk.ui.compose.LocalFlowAppearance
import com.usesense.sdk.ui.compose.ResolvedFlowAppearance
import com.usesense.sdk.ui.compose.UseSenseDarkColors
import com.usesense.sdk.ui.compose.UseSenseLightColors
import com.usesense.sdk.ui.compose.screens.DocumentTypeSelectScreen
import com.usesense.sdk.ui.compose.screens.FacePrimerScreen
import com.usesense.sdk.ui.compose.screens.FlowErrorScreen
import com.usesense.sdk.ui.compose.screens.FlowResultKind
import com.usesense.sdk.ui.compose.screens.FlowResultScreen
import com.usesense.sdk.ui.compose.screens.IdNumberScreen
import com.usesense.sdk.ui.compose.screens.IdTypeOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Core pages draw their art in the theme's accent above the title, add
 * nothing for a screen reader, follow dark mode, and give way to a brand's
 * result image. With USESENSE_ILLUSTRATION_PNG_DIR set, the rendered pages
 * are also written there as PNGs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CoreIllustrationRenderTest {
    private class Page(val file: String, val title: String, val centred: Boolean = false, val content: @Composable () -> Unit)

    private val pages = listOf(
        Page("face_primer", "Take a selfie") { FacePrimerScreen(onStart = {}) },
        Page("doc_pick", "Pick a document") { DocumentTypeSelectScreen(listOf("Passport", "Driver's licence", "National ID card"), onContinue = {}) },
        Page("id_number", "Select an option") {
            IdNumberScreen(listOf(IdTypeOption("nin", "NIN", "11 digits", "nin", 11, true), IdTypeOption("bvn", "BVN", "11 digits", "bvn", 11, true)), onSubmit = { _, _, _ -> })
        },
        Page("result_verified", "Verification complete", centred = true) { FlowResultScreen(FlowResultKind.Success, continueText = "Done", onContinue = {}) },
        Page("error_try_again", "Unavailable", centred = true) { FlowErrorScreen("This step can't be shown right now.", retryText = "Try again", onRetry = {}) },
    )

    private fun texts(root: View): List<String> {
        fun hosts(v: View): List<ViewRootForTest> = when {
            v is ViewRootForTest -> listOf(v)
            v is ViewGroup -> (0 until v.childCount).flatMap { hosts(v.getChildAt(it)) }
            else -> emptyList()
        }
        val out = ArrayList<String>()
        fun walk(n: SemanticsNode) {
            n.config.getOrNull(SemanticsProperties.Text).orEmpty().forEach { out += it.text }
            n.children.forEach(::walk)
        }
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        hosts(root).forEach { walk(it.semanticsOwner.unmergedRootSemanticsNode) }
        return out
    }

    private fun render(title: String, dark: Boolean, content: @Composable () -> Unit): Pair<View, Bitmap> {
        RuntimeEnvironment.setQualifiers(if (dark) "+night" else "+notnight")
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent { content() }
        val root = activity.window.decorView
        val until = System.currentTimeMillis() + 10_000
        while (title !in texts(root)) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16))
            if (System.currentTimeMillis() > until) throw AssertionError("$title not laid out")
            Thread.sleep(10)
        }
        // Past the result badge's entry animation.
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(600))
        val bmp = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        return root to bmp
    }

    /** How many pixels in the art's band are exactly [argb]: the top 40%, or 20% to 55% on a centred page (above its buttons). */
    private fun countTop(bmp: Bitmap, argb: Int, centred: Boolean = false): Int {
        val top = if (centred) bmp.height / 5 else 0
        val h = if (centred) bmp.height * 7 / 20 else bmp.height * 2 / 5
        val px = IntArray(bmp.width * h).also { bmp.getPixels(it, 0, bmp.width, 0, top, bmp.width, h) }
        return px.count { it == argb }
    }

    @Test
    fun `core pages draw the art in the theme accent, silently, in light and dark`() {
        val out = System.getenv("USESENSE_ILLUSTRATION_PNG_DIR")?.let { File(it).apply { mkdirs() } }
        for (dark in listOf(false, true)) {
            val colors = if (dark) UseSenseDarkColors else UseSenseLightColors
            for (page in pages) {
                val (root, bmp) = render(page.title, dark, page.content)
                out?.let { dir ->
                    File(dir, "${page.file}_${if (dark) "dark" else "light"}.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
                assertTrue("${page.file} dark=$dark: no accent pixels", countTop(bmp, colors.primary.toArgb(), page.centred) > 200)
                // Decorative: no text node beyond the page's own copy mentions the art.
                assertTrue(texts(root).none { it in UseSenseIllustrations.NAMES })
            }
        }
    }

    @Test
    fun `a brand's result image wins over the default art`() {
        val appearance = ResolvedFlowAppearance(
            colors = UseSenseLightColors, buttonRadius = 10.dp, buttonStyle = AppearanceShape.ButtonStyle.FILLED,
            bodyFont = null, displayFont = null, backgroundImageUrl = null, logoUrl = null, logoPlacement = null, logoHeight = null,
            icons = AppearanceIcons(success = "https://example.invalid/success.png"), loader = null, isDark = false,
        )
        val (_, withBrand) = render("Verification complete", dark = false) {
            CompositionLocalProvider(LocalFlowAppearance provides appearance) { FlowResultScreen(FlowResultKind.Success) }
        }
        // The image never loads here; what matters is that our art (in the accent) is not drawn.
        assertEquals(0, countTop(withBrand, UseSenseLightColors.primary.toArgb(), centred = true))
    }

    @Test
    fun `the View twin draws the same art from the capture theme, and hides when space is tight`() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val accent = 0xFF2B6CB0.toInt()
        val view = UseSenseIllustrationView(activity).apply {
            setColors(accent = accent, paper = 0xFFFFFFFF.toInt(), ink = 0xFF111111.toInt(), muted = 0xFF777777.toInt(), dark = false)
            setIllustration(UseSenseIllustrations.VERIFIED)
        }
        assertEquals(View.VISIBLE, view.visibility)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, view.importantForAccessibility)
        val density = activity.resources.displayMetrics.density
        view.measure(View.MeasureSpec.makeMeasureSpec((390 * density).toInt(), View.MeasureSpec.AT_MOST), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        assertEquals((150 * density).toInt(), view.measuredHeight)
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        val bmp = Bitmap.createBitmap(view.measuredWidth, view.measuredHeight, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bmp))
        val px = IntArray(bmp.width * bmp.height).also { bmp.getPixels(it, 0, bmp.width, 0, 0, bmp.width, bmp.height) }
        assertTrue("accent drawn", px.count { it == accent } > 200)

        view.setIllustration(null)
        assertEquals(View.GONE, view.visibility)
        view.setIllustration("no_such_art")
        assertEquals(View.GONE, view.visibility)
    }

    @Test
    @Config(qualifiers = "w390dp-h400dp")
    fun `the View twin is left out on a very short screen`() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val view = UseSenseIllustrationView(activity).apply { setIllustration(UseSenseIllustrations.VERIFIED) }
        assertEquals(View.GONE, view.visibility)
    }
}
