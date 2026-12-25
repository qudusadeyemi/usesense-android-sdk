package com.usesense.sdk.ui.compose.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.usesense.sdk.address.AddressIllustrations
import com.usesense.sdk.ui.compose.USType
import com.usesense.sdk.ui.compose.UseSenseTheme
import com.usesense.sdk.ui.compose.components.USButton
import com.usesense.sdk.ui.compose.components.USButtonSize
import com.usesense.sdk.ui.compose.components.USButtonVariant
import com.usesense.sdk.ui.compose.components.USScreenScaffold
import com.usesense.sdk.ui.illustration.UseSenseIllustration

/**
 * The frame of every Human at Address screen: a heading that takes focus
 * when the screen changes (so a screen reader starts at the new screen), an
 * optional notice announced as it appears, scrolling content and a pinned
 * primary button.
 *
 * [screenKey] changes when the screen does; the heading is focused then.
 * [illustration] names a decorative illustration drawn above the heading
 * (AddressIllustrations); null for none.
 */
@Composable
internal fun HaaScreen(
    screenKey: Any,
    title: String,
    primaryText: String?,
    onPrimary: () -> Unit,
    busy: Boolean = false,
    primaryEnabled: Boolean = true,
    notice: String? = null,
    backText: String? = null,
    onBack: (() -> Unit)? = null,
    secondaryText: String? = null,
    onSecondary: (() -> Unit)? = null,
    illustration: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    UseSenseTheme {
        val colors = UseSenseTheme.colors
        val focus = remember { FocusRequester() }
        LaunchedEffect(screenKey) { runCatching { focus.requestFocus() } }
        USScreenScaffold(
            footer = {
                Column {
                    if (primaryText != null) {
                        USButton(
                            text = primaryText,
                            onClick = onPrimary,
                            variant = USButtonVariant.Primary,
                            size = USButtonSize.Large,
                            loading = busy,
                            enabled = primaryEnabled && !busy,
                        )
                    }
                    if (secondaryText != null && onSecondary != null) {
                        Spacer(Modifier.height(8.dp))
                        USButton(text = secondaryText, onClick = onSecondary, variant = USButtonVariant.Ghost, enabled = !busy)
                    }
                }
            },
        ) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                if (backText != null && onBack != null) {
                    Text(
                        backText,
                        style = USType.body.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium),
                        color = colors.primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(enabled = !busy, role = Role.Button) { onBack() }
                            .padding(vertical = 8.dp, horizontal = 2.dp),
                    )
                }
                Spacer(Modifier.height(4.dp))
                AddressIllustrations.layers(illustration)?.let { UseSenseIllustration(it) }
                Text(
                    title,
                    style = USType.h2.copy(fontSize = 24.sp),
                    color = colors.foreground,
                    modifier = Modifier.focusRequester(focus).focusable().semantics { heading() },
                )
                if (notice != null) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        notice,
                        style = USType.body.copy(fontSize = 13.5.sp),
                        color = colors.criticalText,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                    )
                }
                Spacer(Modifier.height(14.dp))
                if (busy && primaryText == null) {
                    // No button to carry the busy state: the shared loader (appearance.loader.style).
                    com.usesense.sdk.ui.compose.components.USLoader(size = 32.dp)
                    Spacer(Modifier.height(14.dp))
                }
                content()
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

/** Body text under a heading. */
@Composable
internal fun HaaBody(text: String, modifier: Modifier = Modifier) {
    Text(text, style = USType.body.copy(fontSize = 15.sp), color = UseSenseTheme.colors.mutedForeground, modifier = modifier)
}

/**
 * A labelled text field with an optional nudge (a hint, never a block) and
 * an error. The label is the field's accessible name; the nudge and the
 * error are announced as they change.
 */
@Composable
internal fun HaaTextField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    nudge: String? = null,
    error: String? = null,
    counter: String? = null,
    singleLine: Boolean = true,
    keyboardType: KeyboardType = KeyboardType.Text,
    placeholder: String = "",
) {
    val colors = UseSenseTheme.colors
    var focused by remember { mutableStateOf(false) }
    val border = when {
        error != null -> colors.destructive
        focused -> colors.primary
        else -> colors.border
    }
    Column(Modifier.fillMaxWidth()) {
        Text(label, style = USType.body.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium), color = colors.foreground)
        Spacer(Modifier.height(6.dp))
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = singleLine,
            minLines = if (singleLine) 1 else 2,
            textStyle = USType.body.copy(color = colors.foreground),
            cursorBrush = SolidColor(colors.primary),
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = label }
                .onFocusChanged { focused = it.isFocused }
                .clip(RoundedCornerShape(12.dp))
                .background(colors.card)
                .border(if (focused || error != null) 2.dp else 1.dp, border, RoundedCornerShape(12.dp))
                .padding(horizontal = 14.dp, vertical = 12.dp),
            decorationBox = { inner ->
                androidx.compose.foundation.layout.Box {
                    if (value.isEmpty() && placeholder.isNotEmpty()) Text(placeholder, style = USType.body, color = colors.mutedForeground)
                    inner()
                }
            },
        )
        if (counter != null) {
            Text(counter, style = USType.body.copy(fontSize = 12.sp), color = colors.mutedForeground, modifier = Modifier.padding(top = 4.dp))
        }
        if (error != null) {
            Text(
                error,
                style = USType.body.copy(fontSize = 12.sp),
                color = colors.criticalText,
                modifier = Modifier.padding(top = 6.dp).semantics { liveRegion = LiveRegionMode.Assertive },
            )
        } else if (nudge != null) {
            Text(
                nudge,
                style = USType.body.copy(fontSize = 12.sp),
                color = colors.warningText,
                modifier = Modifier.padding(top = 6.dp).semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

/** One choice of a single-choice group: the whole row is the control, with its state announced. */
@Composable
internal fun HaaChoice(text: String, selected: Boolean, onSelect: () -> Unit, hint: String? = null) {
    val colors = UseSenseTheme.colors
    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(RoundedCornerShape(12.dp))
            .border(if (selected) 2.dp else 1.dp, if (selected) colors.primary else colors.border, RoundedCornerShape(12.dp))
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .semantics { stateDescription = if (selected) "Selected" else "Not selected" }
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (selected) "◉" else "○", color = if (selected) colors.primary else colors.mutedForeground)
            Spacer(Modifier.width(10.dp))
            Text(text, style = USType.body.copy(fontSize = 15.sp), color = colors.foreground)
        }
        if (hint != null) {
            Text(hint, style = USType.body.copy(fontSize = 12.sp), color = colors.mutedForeground, modifier = Modifier.padding(start = 26.dp, top = 2.dp))
        }
    }
}

/**
 * One choice of a multiple-choice group, or a box to tick: the whole row is
 * the control (checkbox role), with its state announced. [error] is shown
 * under it and announced.
 */
@Composable
internal fun HaaCheck(text: String, checked: Boolean, onToggle: () -> Unit, error: String? = null) {
    val colors = UseSenseTheme.colors
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(
            Modifier
                .fillMaxWidth()
                .sizeIn(minHeight = HaaMinTouchTarget)
                .clip(RoundedCornerShape(12.dp))
                .border(
                    if (checked || error != null) 2.dp else 1.dp,
                    when {
                        error != null -> colors.destructive
                        checked -> colors.primary
                        else -> colors.border
                    },
                    RoundedCornerShape(12.dp),
                )
                .toggleable(value = checked, role = Role.Checkbox, onValueChange = { onToggle() })
                .semantics { stateDescription = if (checked) "Ticked" else "Not ticked" }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(if (checked) "☑" else "☐", color = if (checked) colors.primary else colors.mutedForeground)
            Spacer(Modifier.width(10.dp))
            Text(text, style = USType.body.copy(fontSize = 15.sp), color = colors.foreground)
        }
        if (error != null) {
            Text(error, style = USType.body.copy(fontSize = 12.sp), color = colors.criticalText, modifier = Modifier.padding(top = 6.dp).semantics { liveRegion = LiveRegionMode.Assertive })
        }
    }
}

/** A small label above a group of choices, read as a heading. */
@Composable
internal fun HaaGroupLabel(text: String, hint: String? = null) {
    val colors = UseSenseTheme.colors
    Text(text, style = USType.body.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium), color = colors.foreground, modifier = Modifier.semantics { heading() })
    if (hint != null) Text(hint, style = USType.body.copy(fontSize = 12.sp), color = colors.mutedForeground, modifier = Modifier.padding(top = 2.dp))
    Spacer(Modifier.height(4.dp))
}

/** An error under a group of choices, announced. */
@Composable
internal fun HaaError(text: String?) {
    if (text == null) return
    Text(text, style = USType.body.copy(fontSize = 12.sp), color = UseSenseTheme.colors.criticalText, modifier = Modifier.padding(top = 2.dp).semantics { liveRegion = LiveRegionMode.Assertive })
}

/** A labelled row that opens something, showing its current value. */
@Composable
internal fun HaaPickerRow(label: String, value: String?, placeholder: String, onClick: () -> Unit, error: String? = null, enabled: Boolean = true) {
    val colors = UseSenseTheme.colors
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(label, style = USType.body.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium), color = colors.foreground)
        Spacer(Modifier.height(6.dp))
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(colors.card)
                .border(if (error != null) 2.dp else 1.dp, if (error != null) colors.destructive else colors.border, RoundedCornerShape(12.dp))
                .clickable(enabled = enabled, role = Role.Button, onClickLabel = "Choose $label") { onClick() }
                .semantics { contentDescription = "$label: ${value ?: "not chosen"}" }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(value ?: placeholder, style = USType.body, color = if (value != null) colors.foreground else colors.mutedForeground, modifier = Modifier.weight(1f))
            Text("▾", color = colors.mutedForeground)
        }
        if (error != null) {
            Text(error, style = USType.body.copy(fontSize = 12.sp), color = colors.criticalText, modifier = Modifier.padding(top = 6.dp).semantics { liveRegion = LiveRegionMode.Assertive })
        }
    }
}

/** A small status line, announced as it changes. */
/** The smallest touch target for a control (Android accessibility guidance, Material). */
internal val HaaMinTouchTarget = 48.dp

/**
 * A text link that acts as a button. Its touch target is at least
 * [HaaMinTouchTarget] high and wide, whatever the text size.
 */
@Composable
internal fun HaaLink(text: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .sizeIn(minWidth = HaaMinTouchTarget, minHeight = HaaMinTouchTarget)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text,
            style = USType.body.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
            color = UseSenseTheme.colors.primary,
        )
    }
}

@Composable
internal fun HaaStatus(text: String, good: Boolean = false) {
    val colors = UseSenseTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .border(1.dp, colors.border, RoundedCornerShape(12.dp))
            .background(colors.card, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(if (good) "✓" else "•", color = if (good) colors.primary else colors.mutedForeground)
        Spacer(Modifier.width(8.dp))
        Text(text, style = USType.body.copy(fontSize = 13.5.sp), color = colors.mutedForeground)
    }
}

/**
 * SDK-35: the unannounced check-in's 20-minute countdown, updated every
 * second until it runs out. Not a live region: a screen reader reads it when
 * the person moves to it, not every second.
 */
@Composable
internal fun HaaCountdown(deadlineMs: Long, now: () -> Long) {
    var t by remember(deadlineMs) { mutableStateOf(now()) }
    LaunchedEffect(deadlineMs) {
        while (t < deadlineMs) {
            kotlinx.coroutines.delay(1_000)
            t = now()
        }
    }
    Text(
        com.usesense.sdk.address.UnannouncedCheckIn.text(deadlineMs, t),
        style = USType.body.copy(fontSize = 15.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold),
        color = UseSenseTheme.colors.foreground,
    )
}
