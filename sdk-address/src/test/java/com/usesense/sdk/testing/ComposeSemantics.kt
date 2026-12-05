package com.usesense.sdk.testing

import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull

/**
 * Reads what Compose put on screen, under Robolectric, without the
 * compose ui-test library: every semantics node under [root]'s Compose
 * hosts, unmerged.
 */
internal object ComposeSemantics {
    fun nodes(root: View): List<SemanticsNode> {
        val out = ArrayList<SemanticsNode>()
        fun walk(n: SemanticsNode) {
            out += n
            n.children.forEach(::walk)
        }
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        hosts(root).forEach { walk(it.semanticsOwner.unmergedRootSemanticsNode) }
        return out
    }

    fun texts(root: View): List<String> = nodes(root).flatMap { n ->
        n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
    }

    /** The node whose own text is exactly [text], climbing to the nearest clickable ancestor when there is one. */
    fun clickableWithText(root: View, text: String): SemanticsNode? {
        val all = nodes(root)
        val own = all.firstOrNull { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text } } ?: return null
        var n: SemanticsNode? = own
        while (n != null) {
            if (n.config.contains(androidx.compose.ui.semantics.SemanticsActions.OnClick)) return n
            n = n.parent
        }
        return own
    }

    private fun hosts(v: View): List<ViewRootForTest> = when {
        v is ViewRootForTest -> listOf(v)
        v is ViewGroup -> (0 until v.childCount).flatMap { hosts(v.getChildAt(it)) }
        else -> emptyList()
    }
}
