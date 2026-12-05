package com.usesense.sdk.address

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.semantics.SemanticsActions
import com.usesense.sdk.testing.ComposeSemantics
import com.usesense.sdk.ui.compose.UseSenseTheme
import com.usesense.sdk.ui.compose.screens.HaaLink
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The progress screen's links are real touch targets (A13): at least 48 dp each way. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HaaLinkTest {

    @Test
    fun `a progress screen link is at least 48 dp high and wide, and acts as a button (A13)`() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        var clicked = 0
        activity.setContent { UseSenseTheme { Column { HaaLink("Stop") { clicked++ }; HaaLink("What's collected and how to stop") {} } } }
        val density = activity.resources.displayMetrics.density
        val min = 48 * density - 0.5f
        val until = System.currentTimeMillis() + 10_000
        while (ComposeSemantics.clickableWithText(activity.window.decorView, "Stop")?.size?.height ?: 0 == 0) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16))
            if (System.currentTimeMillis() > until) throw AssertionError("not laid out")
            Thread.sleep(10)
        }
        for (label in listOf("Stop", "What's collected and how to stop")) {
            val node = ComposeSemantics.clickableWithText(activity.window.decorView, label)
            assertNotNull(label, node)
            assertTrue("$label is clickable", node!!.config.contains(SemanticsActions.OnClick))
            assertTrue("$label is ${node.size.height}px high, needs ${min}px", node.size.height >= min)
            assertTrue("$label is ${node.size.width}px wide, needs ${min}px", node.size.width >= min)
        }
    }
}
