package com.usesense.sdk.address

import android.graphics.RectF
import com.usesense.sdk.flows.AddressCaptureState
import com.usesense.sdk.ui.illustration.UseSenseIllustrations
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

/** The illustration data parses, every name a page uses exists, and each page shows the art it should. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AddressIllustrationsTest {
    @Test
    fun `the data has the 19 illustrations and only the names the pages know`() {
        assertEquals(19, AddressIllustrationData.all.size)
        assertEquals(AddressIllustrations.NAMES.toSet(), AddressIllustrationData.all.keys)
    }

    @Test
    fun `every layer uses only M L C and Z and stays on the 240 by 180 canvas`() {
        AddressIllustrationData.all.forEach { (name, layers) ->
            assertTrue("$name has no layers", layers.isNotEmpty())
            layers.forEach { layer ->
                assertTrue("$name: ${layer.d}", layer.d.all { it.isDigit() || it in " .-MLCZ" })
                assertTrue("$name draws nothing", layer.fill != null || layer.stroke != null)
                if (layer.stroke != null) assertTrue("$name stroke width", layer.width > 0f)
            }
        }
    }

    @Test
    fun `every illustration parses with the core renderer into non-empty paths inside the canvas`() {
        AddressIllustrationData.all.forEach { (name, layers) ->
            assertSame(layers, AddressIllustrations.layers(name))
            val parsed = UseSenseIllustrations.parsed(layers)
            assertEquals(layers.size, parsed.size)
            parsed.forEach { p ->
                assertFalse("$name: ${p.layer.d}", p.path.isEmpty)
                val b = RectF().also { p.path.computeBounds(it, true) }
                assertTrue("$name out of canvas: $b", b.left >= -1f && b.top >= -1f && b.right <= 241f && b.bottom <= 181f)
            }
        }
        assertNull(AddressIllustrations.layers("no_such_page"))
        assertNull(AddressIllustrations.layers(null))
    }

    @Test
    fun `setup stages map to their illustrations`() {
        val expected = mapOf(
            SetupStage.EXPLAIN to "address",
            SetupStage.LOCATION to "location",
            SetupStage.BACKGROUND to "location_always",
            SetupStage.ACTIVITY to "motion",
            SetupStage.NOTIFICATIONS to "reminders",
            SetupStage.SLOT to "usual_times",
            SetupStage.SUBMIT to "setting_up",
            SetupStage.BATTERY to "overnight",
            SetupStage.TEST to "all_set",
            SetupStage.CHECK_IN_ROUTE to "check_in_instead",
            SetupStage.DONE to null,
        )
        assertEquals(SetupStage.values().toSet(), expected.keys)
        expected.forEach { (stage, name) -> assertEquals(stage.name, name, AddressIllustrations.forSetup(stage)) }
        SetupStage.values().forEach { assertEquals("error", AddressIllustrations.forSetup(it, failed = true)) }
    }

    @Test
    fun `other pages map to their illustrations, and capture surfaces to none`() {
        AddressCaptureState.Stage.values().forEach {
            assertEquals(it.name, if (it == AddressCaptureState.Stage.INTRO) "address" else null, AddressIllustrations.forAddressEntry(it))
        }
        assertEquals("check_in", AddressIllustrations.forCheckIn(intro = true))
        assertNull(AddressIllustrations.forCheckIn(intro = false))
        assertEquals("door", AddressIllustrations.forDoor(intro = true))
        assertNull(AddressIllustrations.forDoor(intro = false))
        assertEquals("visit", AddressIllustrations.forVisit(changing = false))
        assertNull(AddressIllustrations.forVisit(changing = true))
        assertEquals("bill", AddressIllustrations.BILL)

        fun progress(error: Boolean = false, collected: Boolean = false, has: Boolean = true, ended: Boolean = false, loading: Boolean = false) =
            AddressIllustrations.forProgress(error, collected, has, ended, loading)
        assertEquals("progress", progress())
        assertEquals("progress", progress(has = false, loading = true))
        assertEquals("ended", progress(ended = true))
        assertEquals("error", progress(error = true, has = false))
        assertNull(progress(collected = true))
        assertNull(progress(has = false))
    }

    @Test
    fun `every name a page can ask for exists in the data`() {
        val used = SetupStage.values().flatMap { listOf(AddressIllustrations.forSetup(it), AddressIllustrations.forSetup(it, true)) } +
            AddressCaptureState.Stage.values().map { AddressIllustrations.forAddressEntry(it) } +
            listOf(
                AddressIllustrations.forCheckIn(true), AddressIllustrations.forDoor(true), AddressIllustrations.forVisit(false),
                AddressIllustrations.BILL, AddressIllustrations.forProgress(false, false, true, true, false),
                AddressIllustrations.forProgress(false, false, true, false, false), AddressIllustrations.forProgress(true, false, false, false, false),
            )
        used.filterNotNull().forEach { assertNotNull(it, AddressIllustrationData.all[it]) }
    }
}
