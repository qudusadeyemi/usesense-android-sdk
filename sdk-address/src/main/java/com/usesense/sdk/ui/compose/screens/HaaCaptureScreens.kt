package com.usesense.sdk.ui.compose.screens

import android.graphics.BitmapFactory
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.usesense.sdk.address.AddressIllustrations
import com.usesense.sdk.flows.DoorPhotoCapture
import com.usesense.sdk.ui.compose.USType
import java.io.File

/** Where a check-in is, for its screen. */
internal class CheckInScreenState {
    enum class Stage { INTRO, LOCATING, SUBMITTING, RESULT }

    var stage by mutableStateOf(Stage.INTRO)
    var status by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
    /** The server's result in words, on the RESULT stage. */
    var resultText by mutableStateOf<String?>(null)
    var resultGood by mutableStateOf(false)
    /** A refused try or a consent that did not save, said on the screen (FS2). */
    var notice by mutableStateOf<String?>(null)
    /** An unannounced check-in (SDK-35): when its 20-minute countdown ends; null otherwise. */
    var countdownDeadlineMs by mutableStateOf<Long?>(null)
}

/**
 * The check-in (8.9): our explanation first (PR-3), then the location burst,
 * then the selfie on the existing face screens. The result is the server's.
 */
@Composable
internal fun CheckInScreen(
    state: CheckInScreenState,
    displayName: String?,
    onStart: () -> Unit,
    onContinue: () -> Unit = {},
    /** CheckInCapture.whoseLines: whose address and who asked, when the server says (R12). */
    whose: List<String> = emptyList(),
) {
    HaaScreen(
        screenKey = state.stage,
        illustration = AddressIllustrations.forCheckIn(state.stage == CheckInScreenState.Stage.INTRO),
        title = when (state.stage) {
            CheckInScreenState.Stage.INTRO -> "Check in"
            CheckInScreenState.Stage.LOCATING -> "Checking where you are"
            CheckInScreenState.Stage.SUBMITTING -> "Sending your check-in"
            CheckInScreenState.Stage.RESULT -> "Your check-in"
        },
        primaryText = when (state.stage) {
            CheckInScreenState.Stage.INTRO -> "Start check-in"
            CheckInScreenState.Stage.RESULT -> "Continue"
            else -> null
        },
        onPrimary = if (state.stage == CheckInScreenState.Stage.RESULT) onContinue else onStart,
        busy = state.busy,
        notice = state.notice,
    ) {
        when (state.stage) {
            CheckInScreenState.Stage.INTRO -> {
                state.countdownDeadlineMs?.let { deadline ->
                    HaaCountdown(deadline) { com.usesense.sdk.address.UnannouncedCheckIn.clock() }
                    Spacer(Modifier.height(10.dp))
                }
                if (whose.isNotEmpty()) {
                    whose.forEach { HaaBody(it) }
                    Spacer(Modifier.height(10.dp))
                }
                HaaBody("A check-in takes about twenty seconds. We check your location once, then take a selfie to confirm it is you.")
                Spacer(Modifier.height(10.dp))
                HaaBody("${displayName ?: "We"} use this to confirm the address. Your location is read only now, never in the background.")
                Spacer(Modifier.height(10.dp))
                HaaBody("Next, your phone may ask to share your location and use the camera.")
            }
            CheckInScreenState.Stage.RESULT -> state.resultText?.let { HaaStatus(it, good = state.resultGood) }
            else -> state.status?.let { HaaStatus(it) }
        }
    }
}

/** A door photo held on the device until it is sent. */
internal class HeldPhoto(val file: File, val takenAtMs: Long)

/** Where a door capture is, for its screens. */
internal class DoorScreenState(
    /** The action's `min_photos` and `max_photos`. */
    val minPhotos: Int = DoorPhotoCapture.MIN_PHOTOS,
    val maxPhotos: Int = DoorPhotoCapture.MAX_PHOTOS,
) {
    enum class Stage { INTRO, CAMERA, REVIEW, SENDING, RESULT }

    fun canTakeAnother(): Boolean = DoorPhotoCapture.canTakeAnother(photos.size, maxPhotos)
    fun canSubmit(): Boolean = DoorPhotoCapture.canSubmit(photos.size, minPhotos, maxPhotos)

    var stage by mutableStateOf(Stage.INTRO)
    val photos = mutableStateListOf<HeldPhoto>()
    var accuracyM by mutableStateOf<Float?>(null)
    var locating by mutableStateOf(false)
    var shutterBusy by mutableStateOf(false)
    var notice by mutableStateOf<String?>(null)
    var resultText by mutableStateOf<String?>(null)
    var canRetake by mutableStateOf(false)
    /** DR-16: what the vision check saw, in plain words; empty when it did not run. */
    var seen by mutableStateOf<List<String>>(emptyList())
    /** Why the camera cannot be used (`camera_error`), once it is known. */
    var cameraError by mutableStateOf<String?>(null)

    /** The door scan (Phase 2b), when it is offered; null keeps the Phase 1 photo screens as they are. */
    var scan by mutableStateOf<DoorScanScreenState?>(null)

    /** Each photo's upload, started on the shutter (UPLOAD-v1); null until the first photo. */
    var uploads by mutableStateOf<com.usesense.sdk.flows.DoorPhotoUploads?>(null)

    /** The upload words (copy.upload). */
    var uploadCopy by mutableStateOf(com.usesense.sdk.flows.UploadCopy())

    /** The tray entries for the photos held, in order. */
    fun trayEntries(): List<com.usesense.sdk.ui.compose.components.UploadTrayEntry> = photos.map { p ->
        com.usesense.sdk.ui.compose.components.UploadTrayEntry(p.file.path, uploads?.previews?.get(p.file.path), uploads?.items?.get(p.file.path))
    }
}

/** Where a door scan is, for its screens (spec 9.3; the AR screens themselves are in sdk-ar). */
internal class DoorScanScreenState {
    enum class Stage { CHECKING, INTRO, SCANNING, SENDING, SEND_FAILED, RESULT }

    var stage by mutableStateOf(Stage.CHECKING)

    /** False once the person goes to photos: the photo screens take over. */
    var showing by mutableStateOf(true)

    /** ARCore must be installed first: the scan is offered once behind "needs a short download". */
    var needsDownload by mutableStateOf(false)
    var notice by mutableStateOf<String?>(null)
    var resultText by mutableStateOf<String?>(null)
    var resultGood by mutableStateOf(false)
    var canScanAgain by mutableStateOf(false)
    /** DR-16: what the vision check saw in the keyframes; empty when it did not run. */
    var seen by mutableStateOf<List<String>>(emptyList())
    var photosNext by mutableStateOf(false)

    /** The keyframes uploading in the background (UPLOAD-v1), for the sending screen's tray. */
    var keyframes by mutableStateOf<List<File>>(emptyList())
    var uploads by mutableStateOf<com.usesense.sdk.flows.DoorPhotoUploads?>(null)
    var uploadCopy by mutableStateOf(com.usesense.sdk.flows.UploadCopy())
}

/** What the scan screens can ask the runner to do. */
internal class DoorScanActions(
    val startScan: () -> Unit,
    val photos: () -> Unit,
    val sendAgain: () -> Unit,
    val scanAgain: () -> Unit,
    val done: () -> Unit,
)

/** The scan when it is offered and chosen, else the Phase 1 photo screens unchanged. */
@Composable
internal fun DoorCaptureScreen(state: DoorScreenState, actions: DoorScreenActions, scanActions: DoorScanActions) {
    val scan = state.scan
    if (scan != null && scan.showing) DoorScanScreen(scan, scanActions) else DoorPhotoScreen(state, actions)
}

@Composable
internal fun DoorScanScreen(state: DoorScanScreenState, actions: DoorScanActions) {
    HaaScreen(
        screenKey = state.stage,
        illustration = AddressIllustrations.forDoor(state.stage == DoorScanScreenState.Stage.INTRO),
        title = when (state.stage) {
            DoorScanScreenState.Stage.CHECKING -> "Front of the place"
            DoorScanScreenState.Stage.INTRO -> "Scan the way to your door"
            DoorScanScreenState.Stage.SCANNING -> "Scanning"
            DoorScanScreenState.Stage.SENDING -> state.uploadCopy.sending(com.usesense.sdk.flows.UploadCopy.SCAN)
            DoorScanScreenState.Stage.SEND_FAILED -> "Your scan is not sent yet"
            DoorScanScreenState.Stage.RESULT -> "Your scan"
        },
        primaryText = when (state.stage) {
            DoorScanScreenState.Stage.INTRO -> if (state.needsDownload) "Download and start" else "Start the scan"
            DoorScanScreenState.Stage.SEND_FAILED -> "Send again"
            DoorScanScreenState.Stage.RESULT -> when {
                state.canScanAgain -> "Scan again"
                state.photosNext -> "Take photos"
                else -> "Continue"
            }
            else -> null
        },
        onPrimary = when (state.stage) {
            DoorScanScreenState.Stage.INTRO -> actions.startScan
            DoorScanScreenState.Stage.SEND_FAILED -> actions.sendAgain
            DoorScanScreenState.Stage.RESULT -> when {
                state.canScanAgain -> actions.scanAgain
                state.photosNext -> actions.photos
                else -> actions.done
            }
            else -> ({})
        },
        busy = state.stage == DoorScanScreenState.Stage.CHECKING || state.stage == DoorScanScreenState.Stage.SENDING ||
            state.stage == DoorScanScreenState.Stage.SCANNING,
        notice = state.notice,
        secondaryText = when {
            state.stage == DoorScanScreenState.Stage.INTRO || state.stage == DoorScanScreenState.Stage.SEND_FAILED -> "Take photos instead"
            state.stage == DoorScanScreenState.Stage.RESULT && state.canScanAgain -> "Take photos instead"
            else -> null
        },
        onSecondary = actions.photos,
    ) {
        when (state.stage) {
            DoorScanScreenState.Stage.INTRO -> {
                com.usesense.sdk.flows.DoorScan.INTRO_TEXT.forEachIndexed { i, line ->
                    if (i > 0) Spacer(Modifier.height(10.dp))
                    HaaBody(line)
                }
                if (state.needsDownload) {
                    Spacer(Modifier.height(10.dp))
                    HaaBody("The scan needs a short download (Google Play Services for AR). You can take photos instead.")
                }
            }
            DoorScanScreenState.Stage.RESULT -> {
                state.resultText?.let { HaaStatus(it, good = state.resultGood) }
                Seen(state.seen)
            }
            DoorScanScreenState.Stage.CHECKING -> HaaBody("Checking what this phone can do.")
            DoorScanScreenState.Stage.SENDING, DoorScanScreenState.Stage.SEND_FAILED -> {
                val up = state.uploads
                if (up != null && state.keyframes.isNotEmpty()) {
                    com.usesense.sdk.ui.compose.components.UploadThumbnailTray(
                        entries = state.keyframes.map { f ->
                            com.usesense.sdk.ui.compose.components.UploadTrayEntry(f.path, up.previews[f.path], up.items[f.path])
                        },
                        copy = state.uploadCopy,
                        onRetake = { actions.scanAgain() },
                        kindNoun = com.usesense.sdk.flows.UploadCopy.SCAN,
                    )
                }
            }
            else -> Unit
        }
    }
}

/** What the door screens can ask the runner to do. */
internal class DoorScreenActions(
    val start: () -> Unit,
    val shutter: (ImageCapture) -> Unit,
    val review: () -> Unit,
    val another: () -> Unit,
    val retakeAll: () -> Unit,
    val send: () -> Unit,
    val done: () -> Unit,
    /** Goes on with no photo when the camera cannot be used, saying why. */
    val continueWithout: () -> Unit = {},
    /** Takes photo [index] again (a photo the check refused): only that one. */
    val retakeOne: (Int) -> Unit = {},
)

/**
 * Frontage photos (9.6): the in-app camera only, no gallery (DR-15), with
 * the framing line and the location accuracy on the camera screen (DR-16),
 * and the server's reading of the photos on the result screen.
 */
@Composable
internal fun DoorPhotoScreen(state: DoorScreenState, actions: DoorScreenActions) {
    when (state.stage) {
        DoorScreenState.Stage.CAMERA -> DoorCamera(state, actions)
        else -> HaaScreen(
            screenKey = state.stage,
            illustration = AddressIllustrations.forDoor(state.stage == DoorScreenState.Stage.INTRO),
            title = when (state.stage) {
                DoorScreenState.Stage.INTRO -> "Photos of the front"
                DoorScreenState.Stage.REVIEW -> "Check your photos"
                DoorScreenState.Stage.SENDING -> state.uploadCopy.t("waiting")
                else -> "Photos sent"
            },
            primaryText = when (state.stage) {
                DoorScreenState.Stage.INTRO -> "Open camera"
                DoorScreenState.Stage.REVIEW -> "Use these photos"
                DoorScreenState.Stage.SENDING -> "Use these photos"
                else -> if (state.canRetake) "Take them again" else "Continue"
            },
            onPrimary = when (state.stage) {
                DoorScreenState.Stage.INTRO -> actions.start
                DoorScreenState.Stage.RESULT -> if (state.canRetake) actions.retakeAll else actions.done
                else -> actions.send
            },
            busy = state.stage == DoorScreenState.Stage.SENDING,
            notice = state.notice,
            secondaryText = when {
                state.stage == DoorScreenState.Stage.REVIEW && state.canTakeAnother() -> "Take another photo"
                state.stage == DoorScreenState.Stage.REVIEW -> "Take them again"
                state.stage == DoorScreenState.Stage.INTRO && state.cameraError != null -> "Continue without photos"
                else -> null
            },
            onSecondary = when {
                state.stage == DoorScreenState.Stage.INTRO -> actions.continueWithout
                state.stage == DoorScreenState.Stage.REVIEW && state.canTakeAnother() -> actions.another
                state.stage == DoorScreenState.Stage.REVIEW -> actions.retakeAll
                else -> actions.done
            },
        ) {
            when (state.stage) {
                DoorScreenState.Stage.INTRO -> {
                    DoorPhotoCapture.INTRO_TEXT.forEachIndexed { i, line ->
                        if (i > 0) Spacer(Modifier.height(10.dp))
                        HaaBody(line)
                    }
                }
                DoorScreenState.Stage.REVIEW, DoorScreenState.Stage.SENDING -> {
                    // Each photo draws its own upload (UPLOAD-v1): ring, tick or retake.
                    com.usesense.sdk.ui.compose.components.UploadThumbnailTray(
                        entries = state.trayEntries(),
                        copy = state.uploadCopy,
                        onRetake = actions.retakeOne,
                        thumbSize = 96.dp,
                    )
                    Spacer(Modifier.height(10.dp))
                    HaaBody("${state.photos.size} of up to ${state.maxPhotos} photos.")
                }
                else -> {
                    state.resultText?.let { HaaStatus(it, good = !state.canRetake) }
                    Seen(state.seen)
                }
            }
        }
    }
}

/** DR-16: what the check saw, each line as the server's answer allows (blurring only when it said so). */
@Composable
private fun Seen(lines: List<String>) {
    if (lines.isEmpty()) return
    Spacer(Modifier.height(10.dp))
    lines.forEach { HaaBody(it) }
}

@Composable
private fun DoorCamera(state: DoorScreenState, actions: DoorScreenActions) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val capture = remember {
        ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .build()
    }
    val preview = remember { Preview.Builder().build() }
    DisposableEffect(owner) {
        val future = ProcessCameraProvider.getInstance(context)
        var provider: ProcessCameraProvider? = null
        future.addListener({
            provider = runCatching { future.get() }.getOrNull()
            runCatching { provider?.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture) }
                .onFailure {
                    state.notice = "The camera could not start. Close other camera apps and try again."
                    state.cameraError = DoorPhotoCapture.CAMERA_UNAVAILABLE
                    state.stage = if (state.photos.isEmpty()) DoorScreenState.Stage.INTRO else DoorScreenState.Stage.REVIEW
                }
        }, ContextCompat.getMainExecutor(context))
        onDispose { runCatching { provider?.unbind(preview, capture) } }
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { ctx -> PreviewView(ctx).also { preview.setSurfaceProvider(it.surfaceProvider) } },
            modifier = Modifier.fillMaxSize().semantics { contentDescription = "Camera view" },
        )
        Column(Modifier.fillMaxWidth().align(Alignment.TopCenter).background(Color(0x99000000)).padding(16.dp)) {
            Text(
                DoorPhotoCapture.guidance(state.photos.size),
                style = USType.body.copy(fontSize = 16.sp),
                color = Color.White,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            Spacer(Modifier.height(6.dp))
            Text(
                DoorPhotoCapture.accuracyText(state.accuracyM, state.locating),
                style = USType.body.copy(fontSize = 13.sp),
                color = Color(0xFFE0E0E0),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            state.notice?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, style = USType.body.copy(fontSize = 13.sp), color = Color(0xFFFFB4AB))
            }
        }
        Column(Modifier.fillMaxWidth().align(Alignment.BottomCenter).background(Color(0x99000000)).padding(16.dp)) {
            if (state.photos.isNotEmpty()) {
                // The photos already taken keep sending while the next is framed.
                com.usesense.sdk.ui.compose.components.UploadThumbnailTray(
                    entries = state.trayEntries(),
                    copy = state.uploadCopy,
                    onRetake = actions.retakeOne,
                    onDark = true,
                    thumbSize = 56.dp,
                )
                Spacer(Modifier.height(10.dp))
            }
            Text(
                "Photo ${state.photos.size + 1} of up to ${state.maxPhotos}",
                style = USType.body.copy(fontSize = 13.sp),
                color = Color.White,
            )
            Spacer(Modifier.height(8.dp))
            com.usesense.sdk.ui.compose.components.USButton(
                text = "Take photo",
                onClick = { actions.shutter(capture) },
                loading = state.shutterBusy,
                enabled = !state.shutterBusy,
            )
            if (state.photos.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                com.usesense.sdk.ui.compose.components.USButton(
                    text = "Review photos",
                    onClick = actions.review,
                    variant = com.usesense.sdk.ui.compose.components.USButtonVariant.Secondary,
                    enabled = !state.shutterBusy,
                )
            }
        }
    }
}
