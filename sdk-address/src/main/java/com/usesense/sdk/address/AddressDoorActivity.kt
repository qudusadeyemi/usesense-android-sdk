package com.usesense.sdk.address

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.usesense.sdk.door.DoorScanRequest
import com.usesense.sdk.door.DoorScanResult
import com.usesense.sdk.flows.ConsentLocale
import com.usesense.sdk.flows.AddressUploads
import com.usesense.sdk.flows.DoorPhotoCapture
import com.usesense.sdk.flows.DoorPhotoUploads
import com.usesense.sdk.flows.DoorScanKeyframes
import com.usesense.sdk.flows.DoorScan
import com.usesense.sdk.flows.DoorScanBlock
import com.usesense.sdk.flows.FlowError
import com.usesense.sdk.flows.FrontagePhoto
import com.usesense.sdk.flows.FrontageUpload
import com.usesense.sdk.flows.KeyframeRefused
import com.usesense.sdk.flows.VisionCheck
import com.usesense.sdk.flows.DoorVision
import com.usesense.sdk.flows.HaaBurst
import com.usesense.sdk.flows.HaaRefusal
import com.usesense.sdk.flows.LocationFixer
import com.usesense.sdk.ui.compose.UseSenseTheme
import com.usesense.sdk.ui.compose.screens.DoorCaptureScreen
import com.usesense.sdk.ui.compose.screens.DoorScanActions
import com.usesense.sdk.ui.compose.screens.DoorScanScreenState
import com.usesense.sdk.ui.compose.screens.DoorScreenActions
import com.usesense.sdk.ui.compose.screens.DoorScreenState
import com.usesense.sdk.ui.compose.screens.HeldPhoto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * The door capture out of a run (Phase 2b contract section 6), opened from
 * the progress screen when the window's next action is `door_capture`: the
 * scan when sdk-ar is present and the phone can scan, else (or on any
 * failure) the Phase 1 photos. Keyframes and photos go to
 * `POST /v1/address/windows/:id/frontage-uploads`; the answer to
 * `POST /v1/address/windows/:id/door-captures`, both with the observation
 * token. Out of a run no action carries a scan block, so the DR-8 limits
 * apply and the server's `retries_left` decides whether another scan is
 * offered.
 */
internal class AddressDoorActivity : ComponentActivity() {
    private lateinit var store: AddressStore
    private val state = DoorScreenState()
    private var token: AddressToken? = null

    private val bursts = ConcurrentHashMap<String, JSONObject>()

    /** This screen's uploads (UPLOAD-v1): two at most at once, retried, paused offline. */
    private val uploads: com.usesense.sdk.upload.UploadQueue by lazy {
        com.usesense.sdk.upload.UploadQueue(lifecycleScope, connectivity = com.usesense.sdk.upload.UploadConnectivity.of(applicationContext))
    }

    /** One window image through `frontage-uploads` (multipart, as before), as one send of an upload item. */
    private fun imageUploads(kind: com.usesense.sdk.upload.UploadKind, captureMethod: String): DoorPhotoUploads {
        val t = token!!
        return DoorPhotoUploads(this, uploads, lifecycleScope, kind, { AddressCopy.current() }) { p ->
            client(t).frontageUploadWithVision(this, t, p.bytes, p.mimeType, captureMethod)
        }
    }

    /** The scan's keyframe uploads, started at the AR screen's review. */
    private var keyframeUploads: DoorPhotoUploads? = null
    private val keyframeVisions = java.util.Collections.synchronizedList(ArrayList<DoorVision>())
    private var previewFixer: LocationFixer? = null
    private var permissionFor: String? = null

    private var pending: DoorScan.Finished? = null
    private var capability: DoorScan.Capability? = null
    /** The progress view's `next_action.scan`; null means photos only (contract section 6). */
    private var block: DoorScanBlock? = null
    private var registration: kotlinx.coroutines.Deferred<AddressDeviceKey.Registration>? = null

    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        when (permissionFor.also { permissionFor = null }) {
            DoorPhotoCapture.CAPABILITY -> afterPhotoPermissions()
            DoorScan.CAPABILITY -> afterScanPermissions()
        }
    }

    private val scanDoor = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { onScanResult(it.resultCode, it.data) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = AddressStore(this)
        val window = intent.getStringExtra(EXTRA_WINDOW)
        token = (window?.let { store.tokenFor(it) } ?: store.token())?.takeIf { it.isObservation && it.windowId != null }
        if (token == null) {
            finish()
            return
        }
        state.uploadCopy = com.usesense.sdk.flows.UploadCopy.current()
        // Each photo uploads from its shutter (UPLOAD-v1), not one by one at "Use these photos".
        state.uploads = imageUploads(com.usesense.sdk.upload.UploadKind.DOOR_PHOTO, DoorPhotoCapture.CAPTURE_METHOD)
        val photoActions = DoorScreenActions(
            start = { startPhotos() },
            shutter = { capture -> takePhoto(capture) },
            review = { state.stage = DoorScreenState.Stage.REVIEW },
            another = { state.stage = DoorScreenState.Stage.CAMERA; startPreviewBurst() },
            retakeAll = {
                state.uploads?.clear()
                state.photos.forEach { bursts.remove(it.file.path); FrontagePhoto.delete(it.file) }
                state.photos.clear()
                state.notice = null
                state.stage = DoorScreenState.Stage.CAMERA
                startPreviewBurst()
            },
            send = { sendPhotos() },
            done = { finish() },
            continueWithout = { sendWithoutCamera() },
            retakeOne = { i -> retakeOne(i) },
        )
        val scanActions = DoorScanActions(
            startScan = { startScan() },
            photos = { toPhotos(null) },
            sendAgain = { pending?.let { sendScan(it) } },
            scanAgain = { launchScan() },
            done = { finish() },
        )
        setContent { UseSenseTheme { DoorCaptureScreen(state, photoActions, scanActions) } }
        block = if (!intent.getBooleanExtra(EXTRA_SCAN, false)) null else run {
            val r = DoorScanRequest.fromIntent(intent)
            DoorScanBlock(r.minPathM, r.maxPathM, r.minDurationS, r.maxDurationS, intent.getIntExtra(EXTRA_RETRIES_LEFT, 0))
        }
        if (savedInstanceState == null) offerScan()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) {
            DoorScanKeyframes.listener = null
            previewFixer?.cancel()
            state.photos.forEach { FrontagePhoto.delete(it.file) }
            pending?.discard()
        }
    }

    /** The claim a scan counts against for `retry`: this window. */
    private fun claim(): String = "window:${token?.windowId}"

    private fun client(t: AddressToken) = AddressClient(t.apiBaseUrl)

    private fun granted(p: String) =
        androidx.core.content.ContextCompat.checkSelfPermission(this, p) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private suspend fun consent(textVersion: String): Boolean {
        val t = token ?: return false
        repeat(2) {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    client(t).consent(t, DoorPhotoCapture.CONSENT_PURPOSE, "granted", textVersion, ConsentLocale.tag(), DoorPhotoCapture.CONSENT_SCREEN)
                }.isSuccess
            }
            if (ok) return true
        }
        return false
    }

    // ── Scan ──────────────────────────────────────────────────────────────────

    private fun offerScan() {
        val provider = DoorScan.provider() ?: return
        val block = block?.takeIf { it.retriesLeft > 0 } ?: return
        val scan = DoorScanScreenState()
        state.scan = scan
        val app = applicationContext
        lifecycleScope.launch {
            val cap = withContext(Dispatchers.IO) {
                runCatching { DoorScan.capability(app, provider, DoorScan.installOffered(app)) }.getOrDefault(DoorScan.Capability(DoorScan.PHOTO))
            }
            DoorScan.storeCapability(app, cap.value)
            capability = cap
            if (DoorScan.offersScan(cap, block)) {
                scan.needsDownload = cap.needsInstall
                scan.stage = DoorScanScreenState.Stage.INTRO
            } else {
                state.scan = null
            }
        }
    }

    private fun startScan() {
        val scan = state.scan ?: return
        scan.notice = null
        lifecycleScope.launch {
            if (!consent(DoorScan.COPY_VERSION)) {
                scan.notice = HaaRefusal.CONSENT_FAILED
                return@launch
            }
            // The device key is registered with the window while the person scans, so S can be signed.
            token?.let { registration = AddressProgressActivity.registerDeviceKey(store, it) }
            val missing = (listOf(android.Manifest.permission.CAMERA) + LocationFixer.requestable(this@AddressDoorActivity)).filterNot(::granted)
            if (missing.isEmpty()) afterScanPermissions() else {
                permissionFor = DoorScan.CAPABILITY
                askPermissions.launch(missing.toTypedArray())
            }
        }
    }

    private fun afterScanPermissions() {
        if (!granted(android.Manifest.permission.CAMERA)) {
            toPhotos("The scan needs the camera. You can take photos instead once the camera is allowed.")
            return
        }
        launchScan()
    }

    private fun launchScan() {
        val scan = state.scan ?: return
        val provider = DoorScan.provider() ?: return toPhotos(null)
        val install = capability?.needsInstall == true
        if (install) DoorScan.markInstallOffered(applicationContext)
        val b = block ?: return toPhotos(null)
        val intent = runCatching { provider.scanIntent(this, b.request(install)) }.getOrNull()
            ?: return toPhotos(DoorScan.fallbackText(DoorScanResult.FALLBACK_UNAVAILABLE))
        scan.stage = DoorScanScreenState.Stage.SCANNING
        listenForKeyframes(scan)
        runCatching { scanDoor.launch(intent) }.onFailure { toPhotos(DoorScan.fallbackText(DoorScanResult.FALLBACK_UNAVAILABLE)) }
    }

    private fun onScanResult(resultCode: Int, data: Intent?) {
        val scan = state.scan
        if (scan == null) {
            DoorScan.Finished.from(data, 0)?.discard()
            return
        }
        if (resultCode != Activity.RESULT_OK) {
            keyframeUploads?.clear()
            val reason = data?.getStringExtra(DoorScanResult.EXTRA_FALLBACK)
            if (reason == null) {
                scan.needsDownload = false
                capability = capability?.copy(needsInstall = false)
                scan.stage = DoorScanScreenState.Stage.INTRO
            } else {
                toPhotos(DoorScan.fallbackText(reason))
            }
            return
        }
        val finished = DoorScan.Finished.from(data, DoorScan.scansSent(applicationContext, claim())) ?: return toPhotos(DoorScan.fallbackText(DoorScanResult.FALLBACK_UNAVAILABLE))
        DoorScan.storeCapability(applicationContext, finished.capability)
        pending?.discard()
        pending = finished
        sendScan(finished)
    }

    /** Starts the keyframes' uploads as soon as the AR screen has them, while the person reviews (UPLOAD-v1). */
    private fun listenForKeyframes(scan: DoorScanScreenState) {
        keyframeUploads?.clear()
        val ku = imageUploads(com.usesense.sdk.upload.UploadKind.DOOR_KEYFRAME, DoorScan.KEYFRAME_CAPTURE_METHOD)
        keyframeUploads = ku
        scan.uploads = ku
        scan.uploadCopy = com.usesense.sdk.flows.UploadCopy.current()
        scan.keyframes = emptyList()
        DoorScanKeyframes.listener = { files ->
            lifecycleScope.launch(Dispatchers.Main) {
                if (keyframeUploads !== ku) return@launch
                val ordered = DoorScan.Finished.ROLES.mapNotNull { files[it] }
                ordered.forEach { ku.start(it) }
                scan.keyframes = ordered
            }
        }
    }

    /** One keyframe's document id: the background upload's answer when it ran, else sent now. */
    private suspend fun uploadKeyframe(file: java.io.File): String? {
        val ku = keyframeUploads ?: imageUploads(com.usesense.sdk.upload.UploadKind.DOOR_KEYFRAME, DoorScan.KEYFRAME_CAPTURE_METHOD)
            .also { keyframeUploads = it; state.scan?.uploads = it }
        state.scan?.let { if (it.keyframes.none { f -> f.path == file.path }) it.keyframes = it.keyframes + file }
        return when (val o = ku.start(file).await()) {
            is com.usesense.sdk.upload.UploadOutcome.Success -> o.value.documentId.also { o.value.vision?.let(keyframeVisions::add) }
            is com.usesense.sdk.upload.UploadOutcome.NeedsRetake ->
                throw KeyframeRefused(AddressUploads.refusalFor(o.reason) ?: VisionCheck.Refusal.BLUR_FAILED)
            else -> null
        }
    }

    private fun toPhotos(notice: String?) {
        keyframeUploads?.clear()
        pending?.discard()
        pending = null
        state.scan?.showing = false
        state.scan = null
        state.stage = DoorScreenState.Stage.INTRO
        state.notice = notice
    }

    private fun sendScan(finished: DoorScan.Finished) {
        val scan = state.scan ?: return
        val t = token ?: return
        val provider = DoorScan.provider() ?: return toPhotos(null)
        scan.stage = DoorScanScreenState.Stage.SENDING
        scan.notice = null
        val scope = AddressDeviceKey.windowScope(t.windowId ?: return)
        lifecycleScope.launch {
            AddressDeviceKey.awaitAtMost(registration)
            val prepared = DoorScan.prepare(
                finished,
                provider,
                upload = { file -> uploadKeyframe(file) },
                sign = { s -> AddressDeviceKey.sign(store, scope, s) },
            )
            if (pending !== finished) return@launch
            when (prepared) {
                is DoorScan.Prepared.Failed -> if (prepared.retryable) {
                    scan.notice = "A photo from the scan could not be sent. Check your connection and try again."
                    scan.stage = DoorScanScreenState.Stage.SEND_FAILED
                } else if (prepared.late) {
                    // Too long after the scan for its keyframes: a fresh scan (new ids) or photos.
                    pending?.discard()
                    pending = null
                    scan.notice = DoorScan.LATE_TEXT
                    scan.stage = DoorScanScreenState.Stage.INTRO
                } else {
                    toPhotos(DoorScan.fallbackText(DoorScanResult.FALLBACK_UNAVAILABLE))
                }
                is DoorScan.Prepared.Refused -> {
                    // Vision contract section 4: a new scan or photos, or (an outage) send again later.
                    scan.notice = VisionCheck.text(prepared.refusal)
                    if (prepared.refusal.retake) {
                        pending?.discard()
                        pending = null
                        keyframeVisions.clear()
                        scan.stage = DoorScanScreenState.Stage.INTRO
                    } else {
                        scan.stage = DoorScanScreenState.Stage.SEND_FAILED
                    }
                }
                is DoorScan.Prepared.Ready -> submitScan(t, scan, finished, prepared.inputs)
            }
        }
    }

    private suspend fun submitScan(t: AddressToken, scan: DoorScanScreenState, finished: DoorScan.Finished, inputs: JSONObject) {
        val body = try {
            withContext(Dispatchers.IO) { client(t).doorCapture(t, inputs) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: FlowError) {
            when {
                DoorScan.isScanNotOffered(e) -> toPhotos("Please take photos of the front instead.")
                e.code == FlowError.Code.NETWORK_UNAVAILABLE || e.code == FlowError.Code.PROVIDER_UNAVAILABLE -> {
                    scan.notice = "We could not send the scan. Check your connection and try again."
                    scan.stage = DoorScanScreenState.Stage.SEND_FAILED
                }
                e.code == FlowError.Code.INVALID_INPUT || e.serverCode == "invalid_request" -> toPhotos("We could not use the scan. Please take photos of the front instead.")
                else -> {
                    pending?.discard()
                    pending = null
                    scan.notice = outOfRunText(e)
                    scan.stage = DoorScanScreenState.Stage.INTRO
                    if (HaaRefusal.forgetsToken(e) || e.serverCode == "door_not_pending") ended(outOfRunText(e))
                }
            }
            return
        } catch (_: Throwable) {
            scan.notice = "We could not send the scan. Check your connection and try again."
            scan.stage = DoorScanScreenState.Stage.SEND_FAILED
            return
        }
        DoorScan.markSent(applicationContext, claim(), finished.scanId)
        finished.discard()
        if (pending === finished) pending = null
        val answer = DoorScan.decodeAnswer(body)
        if (answer == null) {
            finish()
            return
        }
        block = block?.copy(retriesLeft = answer.retriesLeft)
        scan.resultText = DoorScan.answerText(answer)
        scan.resultGood = answer.outcome == DoorScan.OUTCOME_ACCEPTED
        scan.seen = VisionCheck.seenLines(keyframeVisions.toList())
        keyframeVisions.clear()
        scan.canScanAgain = answer.canScanAgain
        scan.photosNext = answer.photosNext
        scan.stage = DoorScanScreenState.Stage.RESULT
    }

    /** Nothing more can be sent from here: say why and leave only Continue. */
    private fun ended(text: String) {
        val scan = state.scan ?: DoorScanScreenState().also { state.scan = it }
        scan.showing = true
        scan.resultText = text
        scan.resultGood = false
        scan.canScanAgain = false
        scan.photosNext = false
        scan.notice = null
        scan.stage = DoorScanScreenState.Stage.RESULT
    }

    // ── Photos (Phase 1 rules, out of a run) ──────────────────────────────────

    private fun startPhotos() {
        lifecycleScope.launch {
            if (!consent(DoorPhotoCapture.COPY_VERSION)) {
                state.notice = HaaRefusal.CONSENT_FAILED
                return@launch
            }
            val missing = (listOf(android.Manifest.permission.CAMERA) + LocationFixer.requestable(this@AddressDoorActivity)).filterNot(::granted)
            if (missing.isEmpty()) afterPhotoPermissions() else {
                permissionFor = DoorPhotoCapture.CAPABILITY
                state.notice = null
                askPermissions.launch(missing.toTypedArray())
            }
        }
    }

    private fun afterPhotoPermissions() {
        if (!granted(android.Manifest.permission.CAMERA)) {
            state.notice = "The photos need the camera. Tap Open camera to allow it, or allow it for this app in Settings."
            state.cameraError = DoorPhotoCapture.CAMERA_DENIED
            return
        }
        state.notice = null
        state.cameraError = null
        state.stage = DoorScreenState.Stage.CAMERA
        startPreviewBurst()
    }

    private fun startPreviewBurst() {
        previewFixer?.cancel()
        val fixer = LocationFixer(this)
        if (!fixer.currentGrant().canLocate) {
            state.locating = false
            return
        }
        previewFixer = fixer
        state.locating = true
        fixer.start(DoorPhotoCapture.BURST_WAIT_MS, null) { fix, _ ->
            if (previewFixer !== fixer) return@start
            fix?.accuracyM?.let { state.accuracyM = it }
            if (!fixer.isRunning) state.locating = false
        }
    }

    private fun takePhoto(capture: androidx.camera.core.ImageCapture) {
        if (state.shutterBusy || !state.canTakeAnother()) return
        state.shutterBusy = true
        val file = runCatching { FrontagePhoto.newCaptureFile(this, "door") }.getOrNull() ?: run {
            state.shutterBusy = false
            state.notice = "The photo could not be saved. Try again."
            return
        }
        capture.takePicture(
            androidx.camera.core.ImageCapture.OutputFileOptions.Builder(file).build(),
            androidx.core.content.ContextCompat.getMainExecutor(this),
            object : androidx.camera.core.ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: androidx.camera.core.ImageCapture.OutputFileResults) {
                    state.shutterBusy = false
                    state.photos.add(HeldPhoto(file, System.currentTimeMillis()))
                    state.notice = null
                    // Sent from the shutter (UPLOAD-v1): the person keeps shooting while it goes.
                    state.uploads?.start(file)
                    startPhotoBurst(file)
                    if (!state.canTakeAnother()) state.stage = DoorScreenState.Stage.REVIEW
                }

                override fun onError(exception: androidx.camera.core.ImageCaptureException) {
                    state.shutterBusy = false
                    FrontagePhoto.delete(file)
                    state.notice = "The photo could not be taken. Try again."
                }
            },
        )
    }

    /** DR-15: a burst started at the shutter. */
    private fun startPhotoBurst(file: java.io.File) {
        val burstId = HaaBurst.newId()
        val fixer = LocationFixer(this)
        if (!fixer.currentGrant().canLocate) {
            bursts[file.path] = HaaBurst.encode(burstId, emptyList())
            return
        }
        fixer.start(DoorPhotoCapture.BURST_WAIT_MS, null) { fix, _ -> fix?.accuracyM?.let { state.accuracyM = it } }
        lifecycleScope.launch {
            val deadline = android.os.SystemClock.elapsedRealtime() + DoorPhotoCapture.BURST_WAIT_MS + 500
            while (fixer.isRunning && android.os.SystemClock.elapsedRealtime() < deadline) kotlinx.coroutines.delay(200)
            fixer.cancel()
            bursts[file.path] = HaaBurst.encode(burstId, fixer.keptReadings)
        }
    }

    private fun sendPhotos() {
        val t = token ?: return
        if (!state.canSubmit()) {
            if (state.photos.size < state.minPhotos) state.notice = "Take at least ${state.minPhotos} photos of the front."
            return
        }
        val doorUploads = state.uploads ?: return
        state.stage = DoorScreenState.Stage.SENDING
        state.notice = null
        val held = state.photos.toList()
        lifecycleScope.launch {
            val deadline = android.os.SystemClock.elapsedRealtime() + DoorPhotoCapture.BURST_WAIT_MS + 1_000
            while (held.any { !bursts.containsKey(it.file.path) } && android.os.SystemClock.elapsedRealtime() < deadline) kotlinx.coroutines.delay(200)
            // Every photo has been sending since its shutter: wait for the rest ("Finishing your uploads").
            val outcomes = doorUploads.awaitAll(held.map { it.file })
            val copy = state.uploadCopy
            val retake = outcomes.filterIsInstance<com.usesense.sdk.upload.UploadOutcome.NeedsRetake>().firstOrNull()
            if (retake != null) {
                // A refused photo is dropped (never kept, DR-16) and the reason said; the
                // stored ones stay sent. Only the refused photos are taken again.
                held.forEachIndexed { i, p ->
                    if (outcomes[i] is com.usesense.sdk.upload.UploadOutcome.NeedsRetake) {
                        state.uploads?.drop(p.file)
                        bursts.remove(p.file.path)
                        state.photos.remove(p)
                        FrontagePhoto.delete(p.file)
                    }
                }
                state.notice = retake.message ?: copy.failed(com.usesense.sdk.flows.UploadCopy.PHOTO)
                state.stage = if (state.photos.isEmpty()) DoorScreenState.Stage.INTRO else DoorScreenState.Stage.REVIEW
                return@launch
            }
            if (outcomes.any { it !is com.usesense.sdk.upload.UploadOutcome.Success }) {
                state.notice = copy.failed(com.usesense.sdk.flows.UploadCopy.PHOTO)
                state.stage = DoorScreenState.Stage.REVIEW
                return@launch
            }
            // Every photo is stored: the local copies go now (the tray keeps its thumbnails).
            held.forEach { FrontagePhoto.delete(it.file) }
            val photos = held.mapIndexed { i, p ->
                val stored = (outcomes[i] as com.usesense.sdk.upload.UploadOutcome.Success).value
                DoorPhotoCapture.Photo(stored.documentId, p.takenAtMs, bursts[p.file.path] ?: HaaBurst.encode(HaaBurst.newId(), emptyList()))
            }
            val body = try {
                withContext(Dispatchers.IO) { client(t).doorCapture(t, DoorPhotoCapture.buildInputs(photos)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                state.notice = (e as? FlowError)?.let(::outOfRunText) ?: "We could not send the photos. Check your connection and try again."
                state.stage = DoorScreenState.Stage.REVIEW
                if (e is FlowError && (HaaRefusal.forgetsToken(e) || e.serverCode == "door_not_pending")) ended(outOfRunText(e))
                return@launch
            }
            val seenVisions = state.photos.mapNotNull { state.uploads?.item(it.file)?.value?.vision }
            state.photos.forEach { bursts.remove(it.file.path); FrontagePhoto.delete(it.file) }
            state.uploads?.clear()
            state.photos.clear()
            val outcome = DoorPhotoCapture.decodeOutcome(JSONObject().put("door", body))
            if (outcome == null) {
                finish()
                return@launch
            }
            state.resultText = if (outcome.outcome == DoorPhotoCapture.OUTCOME_RETAKE) {
                DoorPhotoCapture.reviewText(outcome)
            } else {
                DoorScan.decodeAnswer(body)?.messageKey?.let { DoorScan.messageText(it) ?: DoorScan.GENERIC_TEXT } ?: DoorPhotoCapture.reviewText(outcome)
            }
            state.seen = VisionCheck.seenLines(seenVisions)
            // DR-19: `retake` keeps the window asking for a shop front.
            state.canRetake = outcome.retake
            state.stage = DoorScreenState.Stage.RESULT
        }
    }

    /** The camera could not be used: Phase 1's answer with no photo and `camera_error`. */
    private fun sendWithoutCamera() {
        val t = token ?: return
        val reason = state.cameraError ?: return
        state.stage = DoorScreenState.Stage.SENDING
        lifecycleScope.launch {
            runCatching { withContext(Dispatchers.IO) { client(t).doorCapture(t, DoorPhotoCapture.buildInputs(emptyList(), reason)) } }
            finish()
        }
    }

    /** Takes photo [index] again (the check refused it): only that photo goes; the others stay sent. */
    private fun retakeOne(index: Int) {
        val p = state.photos.getOrNull(index) ?: return
        state.uploads?.drop(p.file)
        bursts.remove(p.file.path)
        state.photos.remove(p)
        FrontagePhoto.delete(p.file)
        state.notice = null
        state.stage = DoorScreenState.Stage.CAMERA
        startPreviewBurst()
    }

    companion object {
        const val EXTRA_WINDOW = "usesense.address.door.window"
        const val EXTRA_SCAN = "usesense.address.door.scan"
        const val EXTRA_RETRIES_LEFT = "usesense.address.door.retries_left"

        /** The door capture for [windowId]; [scan] is the progress view's `next_action.scan` (null: photos only). */
        @JvmStatic
        @JvmOverloads
        fun intent(context: Context, windowId: String?, scan: DoorScanBlock? = null): Intent =
            Intent(context, AddressDoorActivity::class.java).apply {
                windowId?.let { putExtra(EXTRA_WINDOW, it) }
                if (scan != null) {
                    scan.request().toIntentExtras(this)
                    putExtra(EXTRA_SCAN, true)
                    putExtra(EXTRA_RETRIES_LEFT, scan.retriesLeft)
                }
            }

        /** The words for a refused door capture out of a run (contract section 6). */
        @JvmStatic
        fun outOfRunText(e: FlowError): String = when (e.serverCode) {
            "door_not_pending" -> "The front of this place is already done, or not needed now."
            "window_ended" -> "This address check has ended, so nothing was sent."
            "consent_required" -> HaaRefusal.doorText("consent_required")
            else -> if (HaaRefusal.forgetsToken(e)) "This link has expired. Open the latest message from us to continue." else HaaRefusal.doorText(e.serverCode)
        }
    }
}
