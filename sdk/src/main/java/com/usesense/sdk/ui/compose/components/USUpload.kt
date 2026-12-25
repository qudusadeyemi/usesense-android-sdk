package com.usesense.sdk.ui.compose.components

import android.os.Build
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.usesense.sdk.flows.AppearanceLoader
import com.usesense.sdk.flows.UploadCopy
import com.usesense.sdk.upload.UploadHint
import com.usesense.sdk.upload.UploadItem
import com.usesense.sdk.upload.UploadProgress
import com.usesense.sdk.upload.UploadState
import com.usesense.sdk.ui.compose.USType
import com.usesense.sdk.ui.compose.UseSenseShape
import com.usesense.sdk.ui.compose.UseSenseTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

// The upload components (UPLOAD-v1, SPEC section 3): the thumbnail tray, the
// inline card and the loader every SDK loader shares. Colours, radius, fonts
// and loader style come from the white-label appearance through UseSenseTheme;
// words from FlowCopy.upload.

/** True when the person turned animations off (Settings, animator duration scale 0). */
@Composable
fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember {
        runCatching { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
            .getOrDefault(false)
    }
}

/**
 * The SDK loader, honouring `appearance.loader`: a custom image, or the
 * spinner, dots or bar preset. Static under reduced motion.
 */
@Composable
fun USLoader(
    modifier: Modifier = Modifier,
    size: Dp = 48.dp,
    color: Color = UseSenseTheme.colors.primary,
    loader: AppearanceLoader? = UseSenseTheme.loader,
) {
    val reduced = rememberReducedMotion()
    val imageUrl = loader?.imageUrl
    when {
        imageUrl != null -> AsyncImage(
            model = imageUrl,
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = modifier.size(size * 1.33f),
        )
        loader?.style == AppearanceLoader.Style.DOTS -> LoaderDots(modifier, size, color, reduced)
        loader?.style == AppearanceLoader.Style.BAR -> Box(modifier.width(size * 3).height(6.dp).clip(CircleShape)) {
            if (reduced) {
                Box(Modifier.fillMaxSize().background(color.copy(alpha = 0.35f)))
            } else {
                LinearProgressIndicator(color = color, trackColor = color.copy(alpha = 0.18f), modifier = Modifier.fillMaxSize())
            }
        }
        reduced -> Canvas(modifier.size(size)) {
            drawArc(color, -90f, 270f, false, style = Stroke(width = size.toPx() / 12f, cap = StrokeCap.Round))
        }
        else -> CircularProgressIndicator(color = color, strokeWidth = size / 12, modifier = modifier.size(size))
    }
}

@Composable
private fun LoaderDots(modifier: Modifier, size: Dp, color: Color, reduced: Boolean) {
    val transition = rememberInfiniteTransition(label = "us_loader_dots")
    Row(modifier.height(size), horizontalArrangement = Arrangement.spacedBy(size / 6), verticalAlignment = Alignment.CenterVertically) {
        for (i in 0 until 3) {
            val alpha = if (reduced) {
                1f
            } else {
                transition.animateFloat(
                    initialValue = 0.25f,
                    targetValue = 1f,
                    animationSpec = infiniteRepeatable(tween(600, delayMillis = i * 150, easing = LinearEasing), RepeatMode.Reverse),
                    label = "us_loader_dot_$i",
                ).value
            }
            Box(Modifier.size(size / 4).clip(CircleShape).background(color.copy(alpha = alpha)))
        }
    }
}

/**
 * Screen reader announcements and the success haptic for one item (SPEC
 * section 8): every 25% while sending, each stage change, and a light
 * haptic when it is done.
 */
@Composable
fun UploadAnnouncements(state: UploadState, copy: UploadCopy, kindNoun: String, doneText: String) {
    val view = LocalView.current
    var lastStep by remember { mutableIntStateOf(-1) }
    var lastStage by remember { mutableIntStateOf(-1) }
    LaunchedEffect(state) {
        val stage = stageIndex(state)
        val text: String? = when (state) {
            is UploadState.Sending -> {
                val step = UploadProgress.announceStep((state.fraction * 100).toInt())
                when {
                    lastStage != stage -> copy.sending(kindNoun)
                    step != lastStep && step > 0 -> "$step%"
                    else -> null
                }.also { lastStep = step }
            }
            else -> if (lastStage != stage) announcementFor(state, copy, kindNoun, doneText) else null
        }
        lastStage = stage
        if (text != null) view.announce(text)
        if (state == UploadState.Done) view.successHaptic()
    }
}

private fun stageIndex(s: UploadState): Int = when (s) {
    UploadState.Queued -> 0
    UploadState.Preparing -> 1
    is UploadState.Sending -> 2
    UploadState.Checking -> 3
    UploadState.Done -> 4
    UploadState.Paused -> 5
    is UploadState.Retrying -> 6
    is UploadState.NeedsRetake -> 7
    is UploadState.Failed -> 8
    UploadState.Cancelled -> 9
}

private fun announcementFor(s: UploadState, copy: UploadCopy, kindNoun: String, doneText: String): String? = when (s) {
    UploadState.Preparing -> copy.t("preparing")
    UploadState.Checking -> if (kindNoun == UploadCopy.DOCUMENT) copy.t("checking") else copy.t("checkingPhoto")
    UploadState.Done -> doneText
    UploadState.Paused -> copy.t("offline")
    is UploadState.NeedsRetake -> s.message ?: copy.failed(kindNoun)
    is UploadState.Failed -> copy.failed(kindNoun)
    else -> null
}

private fun View.announce(text: String) {
    @Suppress("DEPRECATION")
    runCatching { announceForAccessibility(text) }
}

private fun View.successHaptic() {
    runCatching {
        performHapticFeedback(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY)
    }
}

private val idleState: StateFlow<UploadState> = MutableStateFlow(UploadState.Queued)
private val idleHint: StateFlow<UploadHint> = MutableStateFlow(UploadHint.NONE)

// ── Thumbnail tray ────────────────────────────────────────────────────────

/** One photo in a tray: its preview and its upload (null before the upload starts). */
class UploadTrayEntry(val key: String, val preview: ImageBitmap?, val item: UploadItem<*>?)

/**
 * A row of photos taken in a row (door photos, scan keyframes). Each
 * thumbnail draws its own state; the person can keep shooting while others
 * send. A summary line sits under the row, and a retake or try-again action
 * appears for an item that needs one. [onDark] for the camera's dark chrome.
 */
@Composable
fun UploadThumbnailTray(
    entries: List<UploadTrayEntry>,
    copy: UploadCopy,
    onRetake: (index: Int) -> Unit,
    modifier: Modifier = Modifier,
    onDark: Boolean = false,
    thumbSize: Dp = 72.dp,
    kindNoun: String = UploadCopy.PHOTO,
) {
    val colors = UseSenseTheme.colors
    val states = entries.map { e -> (e.item?.state ?: idleState).collectAsState().value }
    val muted = if (onDark) Color(0xFFE0E0E0) else colors.mutedForeground
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            entries.forEachIndexed { i, e ->
                val s = states[i]
                UploadAnnouncements(s, copy, kindNoun, copy.t("added", "n" to i + 1))
                Thumb(e.preview, s, thumbSize, i, entries.size, copy, kindNoun)
            }
        }
        if (entries.isEmpty()) return@Column
        val summary = UploadProgress.summarize(states)
        Spacer(Modifier.height(8.dp))
        val sendingText = summary.sendingPercent?.let { "${summary.sending} (${it}%)" } ?: summary.sending.toString()
        Text(
            copy.t("summary", "added" to summary.added, "sending" to sendingText, "waiting" to summary.waiting),
            style = USType.body.copy(fontSize = 13.sp),
            color = muted,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (states.any { it == UploadState.Paused }) {
            Spacer(Modifier.height(4.dp))
            Text(copy.t("offline"), style = USType.body.copy(fontSize = 13.sp), color = if (onDark) Color(0xFFFFD58A) else colors.warningText)
        }
        states.forEachIndexed { i, s ->
            val item = entries[i].item
            when (s) {
                is UploadState.NeedsRetake -> ProblemRow(
                    message = s.message ?: copy.failed(kindNoun),
                    action = copy.t("retake", "n" to i + 1),
                    onAction = { onRetake(i) },
                    onDark = onDark,
                )
                is UploadState.Failed -> ProblemRow(
                    message = copy.failed(kindNoun),
                    action = if (s.retryable) copy.t("retry") else copy.t("retake", "n" to i + 1),
                    onAction = { if (s.retryable) item?.retry() else onRetake(i) },
                    onDark = onDark,
                )
                else -> Unit
            }
        }
        val hint = entries.map { (it.item?.hint ?: idleHint).collectAsState().value }.maxOrNull() ?: UploadHint.NONE
        val anySending = states.any { it is UploadState.Sending }
        SlowHint(
            hint, copy, onDark,
            onKeepWaiting = { entries.forEach { it.item?.keepWaiting() } },
            onRetry = { entries.forEach { it.item?.retryNow() } },
            canRetry = anySending,
        )
    }
}

@Composable
private fun Thumb(preview: ImageBitmap?, s: UploadState, size: Dp, index: Int, count: Int, copy: UploadCopy, kindNoun: String) {
    val colors = UseSenseTheme.colors
    val reduced = rememberReducedMotion()
    val ring = colors.primary
    val desc = "${copy.item(kindNoun)} ${index + 1} of $count. " + (thumbStatus(s, copy, kindNoun) ?: "")
    Box(
        Modifier.size(size).semantics { contentDescription = desc },
        contentAlignment = Alignment.Center,
    ) {
        if (preview != null) {
            Image(preview, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(12.dp)))
        } else {
            Box(Modifier.fillMaxSize().clip(RoundedCornerShape(12.dp)).background(colors.muted))
        }
        // A scrim so the ring reads on any photo.
        if (!s.terminal || s is UploadState.NeedsRetake || s is UploadState.Failed) {
            Box(Modifier.fillMaxSize().clip(RoundedCornerShape(12.dp)).background(Color(0x66000000)))
        }
        val badge = size * 0.5f
        when (s) {
            is UploadState.Sending -> {
                val v by animateFloatAsState(s.fraction, tween(if (reduced) 0 else 200), label = "us_thumb")
                ProgressRing(v, ring, badge)
            }
            UploadState.Preparing, UploadState.Checking, UploadState.Queued, is UploadState.Retrying -> SpinRing(ring, badge, reduced, slow = s != UploadState.Checking)
            UploadState.Paused -> ProgressRing(1f, colors.warning, badge)
            UploadState.Done -> Badge(colors.success, "\u2713", Modifier.align(Alignment.TopEnd).padding(4.dp))
            is UploadState.NeedsRetake, is UploadState.Failed -> Badge(colors.destructive, "!", Modifier.align(Alignment.TopEnd).padding(4.dp))
            UploadState.Cancelled -> Unit
        }
    }
}

private fun thumbStatus(s: UploadState, copy: UploadCopy, kindNoun: String): String? = when (s) {
    is UploadState.Sending -> "${copy.sending(kindNoun)} ${(s.fraction * 100).toInt()}%"
    UploadState.Checking -> copy.t("checkingPhoto")
    UploadState.Done -> "\u2713"
    UploadState.Paused -> copy.t("offline")
    is UploadState.NeedsRetake -> s.message ?: copy.failed(kindNoun)
    is UploadState.Failed -> copy.failed(kindNoun)
    else -> null
}

@Composable
private fun ProgressRing(fraction: Float, color: Color, size: Dp) {
    Canvas(Modifier.size(size)) {
        val stroke = size.toPx() / 9f
        val inset = stroke / 2
        val arcSize = Size(this.size.width - stroke, this.size.height - stroke)
        drawArc(Color.White.copy(alpha = 0.35f), 0f, 360f, false, topLeft = Offset(inset, inset), size = arcSize, style = Stroke(stroke))
        drawArc(color, -90f, 360f * fraction.coerceIn(0f, 1f), false, topLeft = Offset(inset, inset), size = arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
    }
}

@Composable
private fun SpinRing(color: Color, size: Dp, reduced: Boolean, slow: Boolean) {
    val angle = if (reduced) {
        0f
    } else {
        rememberInfiniteTransition(label = "us_spin").animateFloat(
            0f, 360f, infiniteRepeatable(tween(if (slow) 1600 else 900, easing = LinearEasing)), label = "us_spin_angle",
        ).value
    }
    Canvas(Modifier.size(size).rotate(angle)) {
        val stroke = size.toPx() / 9f
        drawArc(color, 0f, 90f, false, style = Stroke(stroke, cap = StrokeCap.Round))
    }
}

@Composable
private fun Badge(color: Color, glyph: String, modifier: Modifier) {
    Box(modifier.size(22.dp).clip(CircleShape).background(color), contentAlignment = Alignment.Center) {
        Text(glyph, color = Color.White, style = USType.body.copy(fontSize = 13.sp, fontWeight = FontWeight.Bold))
    }
}

@Composable
private fun ProblemRow(message: String, action: String, onAction: () -> Unit, onDark: Boolean) {
    val colors = UseSenseTheme.colors
    Spacer(Modifier.height(6.dp))
    Text(message, style = USType.body.copy(fontSize = 13.sp), color = if (onDark) Color(0xFFFFB4AB) else colors.criticalText)
    TextAction(action, onAction, if (onDark) Color.White else colors.primary)
}

@Composable
private fun TextAction(text: String, onClick: () -> Unit, color: Color) {
    Box(
        Modifier
            .defaultMinSize(minHeight = 48.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(text, style = USType.body.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold), color = color)
    }
}

/** The slow hints: "taking longer than usual", then "Keep waiting / Try again". */
@Composable
fun SlowHint(
    hint: UploadHint,
    copy: UploadCopy,
    onDark: Boolean = false,
    onKeepWaiting: () -> Unit,
    onRetry: () -> Unit,
    /** False once the body is sent (checking): the server has it, so only Keep waiting is offered. */
    canRetry: Boolean = true,
) {
    if (hint == UploadHint.NONE) return
    val colors = UseSenseTheme.colors
    val textColor = if (onDark) Color(0xFFE0E0E0) else colors.mutedForeground
    Spacer(Modifier.height(6.dp))
    Text(
        if (hint == UploadHint.SLOW) copy.t("slow") else copy.t("verySlow"),
        style = USType.body.copy(fontSize = 13.sp),
        color = textColor,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
    if (hint == UploadHint.VERY_SLOW) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            TextAction(copy.t("keepWaiting"), onKeepWaiting, if (onDark) Color.White else colors.primary)
            if (canRetry) TextAction(copy.t("retry"), onRetry, if (onDark) Color.White else colors.primary)
        }
    }
}

// ── Inline card ───────────────────────────────────────────────────────────

/**
 * One photo or file in a step (frontage photo, ID document, proof of
 * address): a preview (the image, or a PDF tile with the file name), the
 * name and size, a progress bar, "{sent} of {total}" for files over 1 MB and
 * a three-row stage list (ready, sending N%, checking). Cancel while sending
 * returns to the step with nothing lost.
 */
@Composable
fun UploadInlineCard(
    item: UploadItem<*>?,
    copy: UploadCopy,
    modifier: Modifier = Modifier,
    preview: ImageBitmap? = null,
    fileName: String? = null,
    isPdf: Boolean = false,
    sizeBytes: Long? = null,
    kindNoun: String = UploadCopy.DOCUMENT,
    /** `upload.checkingHint`, or `upload.checkingHintLong` for a proof of address PDF. */
    checkingHint: String = copy.t("checkingHint"),
    doneText: String = if (kindNoun == UploadCopy.DOCUMENT) copy.t("documentAdded") else copy.t("added", "n" to 1),
    onCancel: (() -> Unit)? = null,
    onRetake: (() -> Unit)? = null,
    retakeText: String? = null,
    /** Offer [onRetake] on a finished item too (a frontage photo can be taken again). */
    showRetakeWhenDone: Boolean = false,
) {
    val colors = UseSenseTheme.colors
    val state = (item?.state ?: idleState).collectAsState().value
    val hint = (item?.hint ?: idleHint).collectAsState().value
    val radius = UseSenseShape.buttonRadius + 4.dp
    UploadAnnouncements(state, copy, kindNoun, doneText)
    Column(
        modifier
            .fillMaxWidth()
            .border(1.dp, if (state is UploadState.NeedsRetake || state is UploadState.Failed) colors.destructive else colors.border, RoundedCornerShape(radius))
            .background(colors.card, RoundedCornerShape(radius))
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(56.dp).clip(RoundedCornerShape(10.dp)).background(colors.muted), contentAlignment = Alignment.Center) {
                when {
                    preview != null && !isPdf -> Image(preview, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    else -> Text(if (isPdf) "PDF" else "\u2022", style = USType.body.copy(fontSize = 13.sp, fontWeight = FontWeight.Bold), color = colors.primary)
                }
                if (state == UploadState.Done) Badge(colors.success, "\u2713", Modifier.align(Alignment.TopEnd).padding(2.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    fileName ?: copy.item(kindNoun).replaceFirstChar { it.uppercase() },
                    style = USType.body.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                    color = colors.foreground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val total = item?.totalBytes?.takeIf { it > 0 } ?: sizeBytes
                total?.let { Text(UploadProgress.formatBytes(it), style = USType.body.copy(fontSize = 12.sp), color = colors.mutedForeground) }
            }
            if (onCancel != null && state.inFlight) {
                TextAction(copy.t("cancel"), onCancel, colors.primary)
            }
        }
        Spacer(Modifier.height(12.dp))
        CardBar(state)
        if (state is UploadState.Sending && state.totalBytes > UploadProgress.SIZE_LINE_MIN_BYTES) {
            Spacer(Modifier.height(4.dp))
            Text(
                copy.t("sendingSize", "sent" to UploadProgress.formatBytes(state.sentBytes), "total" to UploadProgress.formatBytes(state.totalBytes)),
                style = USType.body.copy(fontSize = 12.sp),
                color = colors.mutedForeground,
            )
        }
        Spacer(Modifier.height(10.dp))
        StageList(state, copy, kindNoun, checkingHint)
        when (state) {
            UploadState.Paused -> {
                Spacer(Modifier.height(6.dp))
                Text(copy.t("offline"), style = USType.body.copy(fontSize = 13.sp), color = colors.warningText)
            }
            is UploadState.NeedsRetake -> {
                Spacer(Modifier.height(8.dp))
                Text(state.message ?: copy.failed(kindNoun), style = USType.body.copy(fontSize = 13.sp), color = colors.criticalText)
                if (onRetake != null) TextAction(retakeText ?: copy.t("retake", "n" to 1), onRetake, colors.primary)
            }
            is UploadState.Failed -> {
                Spacer(Modifier.height(8.dp))
                Text(copy.failed(kindNoun), style = USType.body.copy(fontSize = 13.sp), color = colors.criticalText)
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    if (state.retryable) TextAction(copy.t("retry"), { item?.retry() }, colors.primary)
                    if (onRetake != null) TextAction(retakeText ?: copy.t("retake", "n" to 1), onRetake, colors.primary)
                }
            }
            UploadState.Done -> if (showRetakeWhenDone && onRetake != null) {
                Spacer(Modifier.height(4.dp))
                TextAction(retakeText ?: copy.t("retake", "n" to 1), onRetake, colors.primary)
            }
            else -> SlowHint(
                hint, copy,
                onKeepWaiting = { item?.keepWaiting() },
                onRetry = { item?.retryNow() },
                canRetry = state is UploadState.Sending,
            )
        }
    }
}

@Composable
private fun CardBar(state: UploadState) {
    val colors = UseSenseTheme.colors
    val reduced = rememberReducedMotion()
    val track = colors.border
    val fill = when (state) {
        is UploadState.NeedsRetake, is UploadState.Failed -> colors.destructive
        UploadState.Paused -> colors.warning
        UploadState.Done -> colors.success
        else -> colors.primary
    }
    val target = when (state) {
        is UploadState.Sending -> state.fraction
        UploadState.Checking, UploadState.Done -> 1f
        is UploadState.NeedsRetake, is UploadState.Failed -> 1f
        else -> 0f
    }
    val v by animateFloatAsState(target, tween(if (reduced) 0 else 250), label = "us_card_bar")
    val percent = (target * 100).toInt()
    Box(
        Modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(CircleShape)
            .background(track)
            .semantics {
                progressBarRangeInfo = ProgressBarRangeInfo(target, 0f..1f)
                contentDescription = "$percent%"
            },
    ) {
        if (state == UploadState.Checking || state == UploadState.Preparing) {
            if (reduced) {
                Box(Modifier.fillMaxSize().background(fill.copy(alpha = 0.5f)))
            } else {
                LinearProgressIndicator(color = fill, trackColor = track, modifier = Modifier.fillMaxSize())
            }
        } else {
            Box(Modifier.fillMaxWidth(v).height(6.dp).background(fill))
        }
    }
}

@Composable
private fun StageList(state: UploadState, copy: UploadCopy, kindNoun: String, checkingHint: String) {
    val stage = when (state) {
        UploadState.Queued, UploadState.Preparing -> 0
        is UploadState.Sending, UploadState.Paused, is UploadState.Retrying -> 1
        UploadState.Checking -> 2
        UploadState.Done -> 3
        else -> -1
    }
    val sendingLabel = copy.sending(kindNoun) + if (state is UploadState.Sending) " ${(state.fraction * 100).toInt()}%" else ""
    val checkingLabel = if (kindNoun == UploadCopy.DOCUMENT) copy.t("checking") else copy.t("checkingPhoto")
    Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
        StageRow(copy.t("preparing"), done = stage > 0, active = stage == 0)
        StageRow(sendingLabel, done = stage > 1, active = stage == 1)
        StageRow(checkingLabel, done = stage > 2, active = stage == 2, hint = if (stage == 2) checkingHint else null)
    }
}

@Composable
private fun StageRow(text: String, done: Boolean, active: Boolean, hint: String? = null) {
    val colors = UseSenseTheme.colors
    Row(Modifier.padding(vertical = 3.dp), verticalAlignment = Alignment.Top) {
        Box(
            Modifier
                .padding(top = 3.dp)
                .size(16.dp)
                .clip(CircleShape)
                .background(if (done) colors.success else if (active) colors.primary.copy(alpha = 0.18f) else colors.muted),
            contentAlignment = Alignment.Center,
        ) {
            if (done) Text("\u2713", color = Color.White, style = USType.body.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold))
            else if (active) Box(Modifier.size(6.dp).clip(CircleShape).background(colors.primary))
        }
        Spacer(Modifier.width(10.dp))
        Column {
            Text(
                text,
                style = USType.body.copy(fontSize = 14.sp, fontWeight = if (active) FontWeight.Medium else FontWeight.Normal),
                color = if (active || done) colors.foreground else colors.mutedForeground,
            )
            hint?.let { Text(it, style = USType.body.copy(fontSize = 12.sp), color = colors.mutedForeground) }
        }
    }
}

/** A full step screen around one inline card (the Flow document, proof of address in a run). */
@Composable
fun UploadCardScreen(
    title: String,
    item: UploadItem<*>?,
    copy: UploadCopy,
    modifier: Modifier = Modifier,
    preview: ImageBitmap? = null,
    fileName: String? = null,
    isPdf: Boolean = false,
    sizeBytes: Long? = null,
    kindNoun: String = UploadCopy.DOCUMENT,
    checkingHint: String = copy.t("checkingHint"),
    onCancel: (() -> Unit)? = null,
    onRetake: (() -> Unit)? = null,
    retakeText: String? = null,
) {
    com.usesense.sdk.ui.compose.UseSenseTheme {
        val colors = UseSenseTheme.colors
        USScreenScaffold(modifier = modifier) {
            Column(Modifier.fillMaxWidth().padding(top = 24.dp)) {
                Text(title, style = USType.h2.copy(fontSize = 24.sp), color = colors.foreground)
                Spacer(Modifier.height(18.dp))
                UploadInlineCard(
                    item = item,
                    copy = copy,
                    preview = preview,
                    fileName = fileName,
                    isPdf = isPdf,
                    sizeBytes = sizeBytes,
                    kindNoun = kindNoun,
                    checkingHint = checkingHint,
                    onCancel = onCancel,
                    onRetake = onRetake,
                    retakeText = retakeText,
                )
            }
        }
    }
}
