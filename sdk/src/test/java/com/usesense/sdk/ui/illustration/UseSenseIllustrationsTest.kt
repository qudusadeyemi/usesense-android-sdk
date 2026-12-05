package com.usesense.sdk.ui.illustration

import android.graphics.RectF
import com.usesense.sdk.UseSenseError
import com.usesense.sdk.UseSenseResult
import com.usesense.sdk.capture.extracheck.ExtraCheckKind
import com.usesense.sdk.ui.OutcomePages
import com.usesense.sdk.ui.PageKind
import com.usesense.sdk.ui.compose.UseSenseDarkColors
import com.usesense.sdk.ui.compose.UseSenseLightColors
import com.usesense.sdk.ui.compose.screens.FlowResultKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The core art parses, every name a page uses exists, each page shows the art it should, and the tones come from the theme. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UseSenseIllustrationsTest {
    private val I = UseSenseIllustrations

    @Test
    fun `the core data has the 24 illustrations and only the names the pages know`() {
        assertEquals(24, UseSenseIllustrationData.all.size)
        assertEquals(I.NAMES.toSet(), UseSenseIllustrationData.all.keys)
        assertEquals(I.NAMES.size, I.NAMES.toSet().size)
    }

    @Test
    fun `every layer uses only M L C and Z and draws something`() {
        UseSenseIllustrationData.all.forEach { (name, layers) ->
            assertTrue("$name has no layers", layers.isNotEmpty())
            layers.forEach { layer ->
                assertTrue("$name: ${layer.d}", layer.d.all { it.isDigit() || it in " .-MLCZ" })
                assertTrue("$name draws nothing", layer.fill != null || layer.stroke != null)
                if (layer.stroke != null) assertTrue("$name stroke width", layer.width > 0f)
            }
        }
    }

    @Test
    fun `every illustration parses into non-empty paths inside the canvas, cached`() {
        UseSenseIllustrationData.all.forEach { (name, layers) ->
            assertSame(layers, I.core(name))
            val parsed = I.parsed(layers)
            assertEquals(layers.size, parsed.size)
            parsed.forEach { p ->
                assertFalse("$name: ${p.layer.d}", p.path.isEmpty)
                val b = RectF().also { p.path.computeBounds(it, true) }
                assertTrue("$name out of canvas: $b", b.left >= -1f && b.top >= -1f && b.right <= 241f && b.bottom <= 181f)
            }
            assertSame(parsed, I.parsed(layers))
        }
        assertNull(I.core("no_such_page"))
        assertNull(I.core(null))
    }

    @Test
    fun `size shrinks on short screens and large text, and hides when tight`() {
        assertEquals(150, I.heightDp(800, 1f))
        assertEquals(120, I.heightDp(800, 1f, maxDp = 120))
        assertEquals(100, I.heightDp(600, 1f))
        assertEquals(100, I.heightDp(800, 1.3f))
        assertEquals(0, I.heightDp(400, 1f))
        assertEquals(0, I.heightDp(900, 2f))
    }

    @Test
    fun `tones come from the resolved theme`() {
        val light = UseSenseIllustrationPalette.from(UseSenseLightColors)
        assertEquals(UseSenseLightColors.primary, light.accent)
        assertEquals(UseSenseLightColors.primary.copy(alpha = 0.14f), light.soft)
        assertEquals(UseSenseLightColors.background, light.paper)
        assertEquals(UseSenseLightColors.foreground, light.ink)
        assertEquals(UseSenseLightColors.mutedForeground, light.muted)
        val dark = UseSenseIllustrationPalette.from(UseSenseDarkColors)
        assertEquals(UseSenseDarkColors.primary.copy(alpha = 0.20f), dark.soft)
        assertEquals(UseSenseDarkColors.background, dark.paper)

        // The View path: soft is the accent's alpha scaled, the rest pass through.
        val accent = 0xFF336699.toInt()
        assertEquals(0x24336699, I.toneArgb(UseSenseIllustrationTone.SOFT, accent, 1, 2, 3, dark = false))
        assertEquals(0x33336699, I.toneArgb(UseSenseIllustrationTone.SOFT, accent, 1, 2, 3, dark = true))
        assertEquals(accent, I.toneArgb(UseSenseIllustrationTone.ACCENT, accent, 1, 2, 3, false))
        assertEquals(1, I.toneArgb(UseSenseIllustrationTone.PAPER, accent, 1, 2, 3, false))
        assertEquals(2, I.toneArgb(UseSenseIllustrationTone.INK, accent, 1, 2, 3, false))
        assertEquals(3, I.toneArgb(UseSenseIllustrationTone.MUTED, accent, 1, 2, 3, false))
    }

    @Test
    fun `capture pages map to their illustrations, through the shared page model`() {
        val expected = mapOf(
            PageKind.PRIMER to "face_intro",
            PageKind.PRIMER_TWO to "what_to_expect",
            PageKind.CAMERA_DENIED to "camera_access",
            PageKind.CAMERA_ERROR to "camera_stopped",
            PageKind.OFFLINE to "offline",
            PageKind.MIC_NEEDED to "microphone",
            PageKind.APPROVED to "verified",
            PageKind.REVIEW to "in_review",
            PageKind.REJECTED_RETRY to "face_tips",
            PageKind.REJECTED to "not_verified",
            PageKind.EXPIRED to "timed_out",
            PageKind.ERROR to "try_again",
        )
        assertEquals(PageKind.values().toSet(), expected.keys)
        expected.forEach { (kind, name) ->
            assertEquals(kind.name, name, CoreIllustrationPages.forPage(kind))
            assertEquals(kind.name, name, OutcomePages.spec(kind, retriesLeft = 2).illustration)
        }
    }

    @Test
    fun `other core surfaces map to their illustrations`() {
        assertEquals("head_turn", CoreIllustrationPages.forExtraCheck(ExtraCheckKind.HEAD_TURN))
        assertEquals("follow_dot", CoreIllustrationPages.forExtraCheck(ExtraCheckKind.FOLLOW_DOT))
        assertEquals("speak_phrase", CoreIllustrationPages.forExtraCheck(ExtraCheckKind.SPEAK_DIGITS))
        assertEquals("try_again", CoreIllustrationPages.UPLOAD_FAILED)
        assertEquals("verified", CoreIllustrationPages.forResult(FlowResultKind.Success))
        assertEquals("in_review", CoreIllustrationPages.forResult(FlowResultKind.Review))
        assertEquals("not_verified", CoreIllustrationPages.forResult(FlowResultKind.NotVerified))
        assertEquals("details", CoreIllustrationPages.forForm(1))
        assertEquals("details", CoreIllustrationPages.forForm(3))
        assertNull(CoreIllustrationPages.forForm(4))
        assertNull(CoreIllustrationPages.forForm(0))
        assertEquals("try_again", CoreIllustrationPages.forError(null))
        assertEquals("offline", CoreIllustrationPages.forError(UseSenseError(UseSenseError.NETWORK_ERROR, message = "x")))
        assertEquals("camera_access", CoreIllustrationPages.forError(UseSenseError(UseSenseError.CAMERA_PERMISSION_DENIED, message = "x")))
        assertEquals("camera_access", CoreIllustrationPages.forPermission(microphone = false, cameraError = false))
        assertEquals("microphone", CoreIllustrationPages.forPermission(microphone = true, cameraError = false))
        assertEquals("camera_stopped", CoreIllustrationPages.forPermission(microphone = false, cameraError = true))
        assertEquals("verified", CoreIllustrationPages.forDecision(UseSenseResult.DECISION_APPROVE))
        assertEquals("in_review", CoreIllustrationPages.forDecision(UseSenseResult.DECISION_MANUAL_REVIEW))
        assertEquals("not_verified", CoreIllustrationPages.forDecision("REJECT"))
    }

    @Test
    fun `every name a page can ask for exists in the data`() {
        val used = PageKind.values().map { CoreIllustrationPages.forPage(it) } +
            ExtraCheckKind.values().map { CoreIllustrationPages.forExtraCheck(it) } +
            FlowResultKind.values().map { CoreIllustrationPages.forResult(it) } +
            listOfNotNull(CoreIllustrationPages.forForm(1)) +
            listOf(
                I.FACE_INTRO, I.DOC_PICK, I.DOC_CAPTURE, I.UPLOAD, I.ID_NUMBER, I.REGISTRY, I.GETTING_READY,
                I.WELCOME, I.TRY_AGAIN, CoreIllustrationPages.UPLOAD_FAILED,
            )
        used.forEach { assertNotNull(it, UseSenseIllustrationData.all[it]) }
    }
}
