package com.usesense.sdk.address

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.graphics.toArgb
import com.usesense.sdk.testing.ComposeSemantics
import com.usesense.sdk.ui.compose.UseSenseDarkColors
import com.usesense.sdk.ui.compose.UseSenseLightColors
import com.usesense.sdk.ui.compose.screens.HaaBody
import com.usesense.sdk.ui.compose.screens.HaaScreen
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
 * An illustrated page draws its art in the theme's accent above the heading,
 * adds nothing for a screen reader, and follows dark mode. With
 * HAA_ILLUSTRATION_PNG_DIR set, the rendered pages are also written there as PNGs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AddressIllustrationRenderTest {
    private class Page(val file: String, val illustration: String, val title: String, val body: String, val primary: String, val secondary: String? = null)

    private val pages = listOf(
        Page("setup_explain", "address", "We'll confirm where you live over a few nights", "This app collects your phone's location to confirm your home address, even when the app is closed or not in use.", "Continue", "Check in instead"),
        Page("battery", "overnight", "Keep it working overnight", "Your phone may stop this app in the background to save battery. Change this setting so your check keeps working at night.", "Done", "I can't change this"),
        Page("progress", "progress", "2 of 3 nights confirmed. Ends Friday.", "Nothing to do now. Keep your phone with you.", "Done"),
    )

    private fun render(page: Page, dark: Boolean): Pair<View, Bitmap> {
        RuntimeEnvironment.setQualifiers(if (dark) "+night" else "+notnight")
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            HaaScreen(
                screenKey = page.file,
                title = page.title,
                primaryText = page.primary,
                onPrimary = {},
                secondaryText = page.secondary,
                onSecondary = page.secondary?.let { { } },
                illustration = page.illustration,
            ) { HaaBody(page.body) }
        }
        val root = activity.window.decorView
        val until = System.currentTimeMillis() + 10_000
        while (page.title !in ComposeSemantics.texts(root)) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16))
            if (System.currentTimeMillis() > until) throw AssertionError("not laid out")
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
        val bmp = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        return root to bmp
    }

    @Test
    fun `illustrated pages draw the art in the theme accent, silently, in light and dark`() {
        val out = System.getenv("HAA_ILLUSTRATION_PNG_DIR")?.let { File(it).apply { mkdirs() } }
        for (dark in listOf(false, true)) {
            val colors = if (dark) UseSenseDarkColors else UseSenseLightColors
            for (page in pages) {
                val (root, bmp) = render(page, dark)
                // The top third holds the illustration: the accent and the page background are both there.
                val top = IntArray(bmp.width * bmp.height / 3).also { bmp.getPixels(it, 0, bmp.width, 0, 0, bmp.width, bmp.height / 3) }
                val accent = colors.primary.toArgb()
                assertTrue("${page.file} dark=$dark: no accent pixels", top.count { it == accent } > 200)
                assertTrue("${page.file} dark=$dark: background", top.count { it == colors.background.toArgb() } > top.size / 4)
                // Decorative: only the page's own texts are on the semantics tree.
                val texts = ComposeSemantics.texts(root)
                assertEquals(listOfNotNull(page.title, page.body, page.primary, page.secondary).toSet(), texts.toSet())
                out?.let { dir ->
                    File(dir, "${page.file}_${if (dark) "dark" else "light"}.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
            }
        }
    }
}
