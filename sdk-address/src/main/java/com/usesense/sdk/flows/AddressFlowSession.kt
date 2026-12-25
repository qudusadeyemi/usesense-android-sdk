package com.usesense.sdk.flows

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.lifecycleScope
import com.usesense.sdk.UseSenseResult
import com.usesense.sdk.address.AddressStepResults
import com.usesense.sdk.flows.FlowError.Code
import com.usesense.sdk.signals.DeviceSignalCollector
import com.usesense.sdk.ui.compose.screens.AddressCaptureScreen
import com.usesense.sdk.ui.compose.screens.CheckInScreen
import com.usesense.sdk.ui.compose.screens.CheckInScreenState
import com.usesense.sdk.ui.compose.screens.DoorCaptureScreen
import com.usesense.sdk.ui.compose.screens.DoorScanActions
import com.usesense.sdk.ui.compose.screens.DoorScanScreenState
import com.usesense.sdk.ui.compose.screens.DoorScreenActions
import com.usesense.sdk.ui.compose.screens.DoorScreenState
import com.usesense.sdk.ui.compose.screens.FlowResultKind
import com.usesense.sdk.ui.compose.screens.FlowResultScreen
import com.usesense.sdk.ui.compose.screens.FormScreen
import com.usesense.sdk.ui.compose.screens.FormState
import com.usesense.sdk.ui.compose.screens.HeldPhoto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.Locale

/**
 * The Human at Address screens inside the core Flow runner: the location
 * step (with its frontage photo), the address, check-in, door (photos and
 * the sdk-ar scan) and agent visit steps, the observation setup, and "This
 * is wrong" on the result. One per runner Activity, made by
 * [AddressFlowExtension] and driven through [FlowRunnerHost]; the code is
 * the runner's own, moved here from FlowsActivity unchanged in behaviour.
 */
internal class AddressFlowSession(
    private val host: FlowRunnerHost,
    savedInstanceState: Bundle?,
) : FlowRunnerExtensionSession {

    // ── The runner, as this code knew it inside FlowsActivity ────────────────

    private val activity get() = host.activity
    private val root: FrameLayout get() = host.root
    private val client: FlowsClient get() = host.client
    private val options: RunFlowOptions get() = host.options
    private var view: FlowRunView?
        get() = host.view
        set(value) { host.view = value }
    private val lifecycleScope get() = activity.lifecycleScope
    private var fieldErrors: Map<String, String>
        get() = host.fieldErrors
        set(value) { host.fieldErrors = value }
    private var invalidInputMessage: String?
        get() = host.invalidInputMessage
        set(value) { host.invalidInputMessage = value }
    private val afterInvalidInput: Boolean get() = host.afterInvalidInput
    private val packageManager get() = activity.packageManager
    private val packageName: String get() = activity.packageName
    private val applicationContext get() = activity.applicationContext
    private val onBackPressedDispatcher get() = activity.onBackPressedDispatcher

    private fun mergedCopy(): FlowCopy? = host.copy
    private fun brandName(): String? = host.brandName
    private fun brandLogo(): String? = host.brandLogo
    private fun ComposeView.themedContent(content: @Composable () -> Unit) = host.themed(this, content)
    private fun addOverlay(view: ComposeView) = host.addOverlay(view)
    private suspend fun advance(inputs: JSONObject) = host.advance(inputs)
    private suspend fun load() = host.load()
    private suspend fun cancelRun() = host.cancelRun()
    private fun render() = host.render()
    private fun showSpinner(message: String? = null) = host.showSpinner(message)
    private fun hideSpinner() = host.hideSpinner()
    private fun reportSuccess(result: FlowRunResult, finishActivity: Boolean = true) = host.reportSuccess(result, finishActivity)
    private fun reportError(error: FlowError) = host.reportError(error)
    private fun showStatusView(screen: @Composable () -> Unit) = host.showStatusView(screen)
    private fun showUnsupportedStep(action: PendingAction.Unsupported) = host.showUnsupported(action)
    private fun finish() = activity.finish()
    private fun startActivity(intent: Intent) = activity.startActivity(intent)
    private fun shouldShowRequestPermissionRationale(permission: String) = activity.shouldShowRequestPermissionRationale(permission)
    private fun launchFaceCapture(toolId: String?, purpose: String?, onCaptured: (UseSenseResult) -> Unit) =
        host.launchFaceCapture(toolId, purpose, onCaptured)
    private fun refreshForm(form: FormState) = host.refreshForm(form)
    private fun validate(field: FormField, raw: Any): String? = host.validate(field, raw)
    private fun coerce(field: FormField, raw: Any): Any = host.coerce(field, raw)

    private fun <I, O> registerForActivityResult(
        contract: androidx.activity.result.contract.ActivityResultContract<I, O>,
        callback: androidx.activity.result.ActivityResultCallback<O>,
    ) = activity.registerForActivityResult(contract, callback)

    private fun PendingAction?.address(): AddressAction? = (this as? PendingAction.Extension)?.let(AddressActions::decode)

    /** The location step's form: its own, never the core form. */
    private var formState: FormState? = null

    /** The step the location form belongs to (see FormSurface.key). */
    private var formKey: String? = null
    private var formChromeView: ComposeView? = null

    /** The location step a recreated runner was showing; applied to the same step only. */
    private var restoredLocation: LocationFormSnapshot? = null

    /** The core form and the location form, whichever is on screen. */
    private fun removeFormChrome() {
        host.removeFormChrome()
        removeLocationChrome()
    }

    private fun removeLocationChrome() {
        formChromeView?.let { root.removeView(it) }
        formChromeView = null
        formState = null
        formKey = null
        clearLocationState()
    }

    /** The restored location form if it belongs to the step with [key]; it is used once. */
    private fun takeRestoredForm(key: String): LocationFormSnapshot? {
        val snapshot = restoredLocation
        restoredLocation = null
        return snapshot?.takeIf { it.key == key }
    }

    private fun applySnapshot(snapshot: FormSnapshot, state: FormState) {
        val keys = state.fields.map { it.key }.toSet()
        snapshot.values.forEach { (k, v) -> if (k in keys) state.values[k] = v }
        snapshot.booleans.forEach { (k, v) -> if (k in keys) state.booleans[k] = v }
    }

    // ── FlowRunnerExtensionSession ───────────────────────────────────────────

    override fun render(action: PendingAction.Extension) {
        when (val a = AddressActions.decode(action)) {
            is AddressAction.CaptureLocation -> installLocationSurface(a.spec)
            is AddressAction.CaptureAddress ->
                if (AddressCapture.renderable(a.config)) installAddressSurface(a.config) else askForAddressForm()
            is AddressAction.CaptureCheckIn -> installCheckInSurface(a)
            is AddressAction.CaptureDoor -> installDoorSurface(a)
            is AddressAction.Observation -> launchObservationSetup(a)
            is AddressAction.CaptureVisit -> installVisitSurface(a)
            null -> showUnsupportedStep(PendingAction.Unsupported(action.wireKind(), "Unknown capture variant: ${action.kind}"))
        }
    }

    override fun removeChrome(keep: PendingAction?) {
        removeHaaChrome(keep.address())
        // A form step replaces a location step's form, and a photo held for it is no longer wanted.
        if (keep is PendingAction.CaptureForm) {
            removeLocationChrome()
            dropPendingFrontage()
        }
    }

    override fun showSettled(view: FlowRunView): Boolean {
        val disputable = AddressStepResults.disputable(view.stepRuns) ?: return false
        if (view.state != FlowRunState.COMPLETED) return false
        // An address step resolved review or reject: the person may say it is wrong
        // (Phase 4). Report now (once) and keep the result screen up until they close it.
        reportSuccess(FlowRunSettlement.resultFor(view), finishActivity = false)
        showAddressResultScreen(view, disputable)
        return true
    }

    override fun reviewAction(view: FlowRunView?): Pair<String, () -> Unit>? {
        val disputable = view?.let { AddressStepResults.disputable(it.stepRuns) } ?: return null
        return addressCopy().t("address.dispute.action") to { openDispute(disputable) }
    }

    override fun onStart() {
        resumeLocation()
    }

    override fun onStop() {
        // No location listener while the runner is not on screen.
        if (locationFixer?.isRunning == true) {
            locationFixer?.cancel()
            locationFixer = null
            burstPausedByStop = true
        }
        // A door preview burst only shows the accuracy: it is taken again on return.
        doorPreviewFixer?.cancel()
        doorPreviewFixer = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        frontageCaptureFile?.let { outState.putString(STATE_CAPTURE_FILE, it.path) }
        pendingFrontage?.let {
            outState.putString(STATE_PENDING_URI, it.uri.toString())
            outState.putString(STATE_PENDING_METHOD, it.method)
        }
        val address = addressController?.state
        val aKey = addressKey
        if (address != null && aKey != null) outState.putBundle(STATE_ADDRESS, address.toBundle(aKey))
        val form = formState
        val key = formKey
        if (form != null && key != null && locationSpec != null) {
            val snapshot = LocationFormSnapshot(
                FormSnapshot(key, form.values.toMap(), form.booleans.toMap()),
                LocationSnapshot(locationFix, locationFixHeldAtMs, frontageDocumentId, preciseUpgradeOffered),
            )
            outState.putBundle(STATE_LOCATION, snapshot.toBundle())
        }
    }

    override fun onDestroy(finishing: Boolean) {
        locationFixer?.cancel()
        locationFixer = null
        removeHaaChrome()
        // The run is over for this runner: no capture file is needed any more.
        // A recreation (not finishing) keeps them for the next instance.
        if (finishing) FrontagePhoto.clearStale(activity, olderThanMs = 0L)
    }

    // ── Background observation setup (Human at Address Phase 2) ─────────────

    /**
     * The setup's answer: done (hand the run back as pending,
     * awaiting_observation, SDK-39), the run to read again (the window
     * ended), or the person left on the first screen (the run is cancelled,
     * as when they leave the face capture).
     */
    private val observationSetup = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { result ->
        com.usesense.sdk.address.ObservationSetupActivity.current = null
        val v = view
        when (result.resultCode) {
            Activity.RESULT_OK -> {
                val runId = v?.id ?: options.flowRunId
                reportSuccess(FlowRunResult.pending(runId, FlowRunResult.AWAITING_OBSERVATION))
            }
            com.usesense.sdk.address.ObservationSetupActivity.RESULT_RELOAD -> lifecycleScope.launch { load() }
            else -> lifecycleScope.launch { cancelRun() }
        }
    }

    private fun launchObservationSetup(action: AddressAction.Observation) {
        showSpinner()
        com.usesense.sdk.address.ObservationSetupActivity.current =
            com.usesense.sdk.address.ObservationSetupActivity.Pending(client, options.apiBaseUrl, action.windowId, action.config)
        observationSetup.launch(com.usesense.sdk.address.ObservationSetupActivity.intent(activity))
    }


    /**
     * A completed run whose address step resolved review or reject: the
     * result, and "This is wrong" as the secondary action (Phase 4 contract).
     */
    private fun showAddressResultScreen(v: FlowRunView, disputable: com.usesense.sdk.address.AddressStepResults.Disputable) {
        val c = mergedCopy()
        val copy = addressCopy()
        val kind = when (v.outcome) {
            FlowOutcome.APPROVE -> FlowResultKind.Success
            FlowOutcome.MANUAL_REVIEW -> FlowResultKind.Review
            else -> FlowResultKind.NotVerified
        }
        showStatusView {
            FlowResultScreen(
                kind = kind,
                continueText = text(c?.buttons?.continueLabel, "Done"),
                onContinue = { finish() },
                displayName = brandName(),
                logoUrl = brandLogo(),
                successTitle = text(c?.result?.successTitle, "Verification complete"),
                successBody = text(c?.result?.successBody, "Thank you. You can close this page."),
                reviewTitle = text(c?.result?.reviewTitle, "Under review"),
                reviewBody = text(c?.result?.reviewBody, "Your details are being reviewed."),
                notVerifiedTitle = text(c?.result?.notVerifiedTitle, "Not verified"),
                notVerifiedBody = text(c?.result?.notVerifiedBody, "We could not complete your verification."),
                secondaryText = copy.t("address.dispute.action"),
                onSecondary = { openDispute(disputable) },
            )
        }
    }


    // ── Location surface (address ladder rung 0) ─────────────────────────────

    private var locationSpec: LocationCaptureSpec? = null
    private var locationFix: LocationFix? = null
    /** SystemClock.elapsedRealtime() when [locationFix] was taken. */
    private var locationFixHeldAtMs = 0L
    private var locationFixer: LocationFixer? = null
    /** False when the host app does not declare the permissions a prompt needs. */
    private var locationSupported = true
    /** The burst was stopped because the runner left the screen. */
    private var burstPausedByStop = false
    /** Continue was pressed on a stale fix: submit as soon as the new burst answers. */
    private var submitWhenLocated = false
    /** The uploaded frontage photo, if the subject provided one. */
    private var frontageDocumentId: String? = null

    /** The file the camera app is writing the frontage photo into. */
    private var frontageCaptureFile: java.io.File? = null

    /** A photo that has been taken or picked and is not uploaded yet. */
    private class PendingFrontage(val uri: Uri, val method: String)

    /**
     * Held from the moment a photo comes back until its upload returns. After
     * a recreation the result arrives before the run has been re-read, so the
     * photo waits here until the location surface is back.
     */
    private var pendingFrontage: PendingFrontage? = null
    private var frontageUploading = false
    /** True while a submit has already waited once for the frontage upload. */
    private var frontageWaited = false

    /**
     * Takes a frontage photo with the camera app and uploads it WITHOUT
     * advancing the run.
     *
     * The camera app is given a file to write to (see FrontagePhoto): launched
     * without one it returns only a thumbnail and no URI, and the photo was
     * silently dropped.
     *
     * Separate from pickDocument, which cancels the run when the subject backs
     * out and advances as soon as an upload lands. Neither is right here: the
     * photo is one input among several on the same form, and declining to take
     * it is a normal outcome rather than a cancellation.
     */
    private val takeFrontagePhoto = registerForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { saved ->
        // After a recreation this is the path restored in onCreate.
        val file = frontageCaptureFile
        frontageCaptureFile = null
        if (file != null && FrontagePhoto.wasCaptured(saved, file)) {
            deliverFrontage(Uri.fromFile(file), CAPTURE_CAMERA)
        } else {
            // Backing out leaves the form exactly as it was. The subject continues.
            FrontagePhoto.delete(file)
        }
    }

    /** The gallery fallback, for a device with no camera app or a refused camera. */
    private val pickFrontagePhoto = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
        if (uri != null) deliverFrontage(uri, CAPTURE_UPLOAD)
        // Backing out leaves the form exactly as it was. The subject continues.
    }

    /** Camera permission for the frontage photo. A refusal falls back to the gallery. */
    private val requestCameraForFrontage = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (locationSpec == null) return@registerForActivityResult
        if (granted) launchFrontageCamera() else launchFrontageGallery()
    }

    /** The person went to Settings from the blocked state; re-check on return. */
    private var awaitingLocationSettings = false

    /** The approximate-to-precise upgrade is offered once per step. */
    private var preciseUpgradeOffered = false

    /** Read just before the system prompt, to tell a dismissal from a final refusal. */
    private var rationaleBeforeAsk = false
    private var askStartedAtMs = 0L

    /**
     * Asks for location permission. Registered up front, as Android requires.
     *
     * The result is never treated as fatal: a refusal simply moves the surface
     * into the denied state, which still submits and still advances.
     */
    private val requestLocationPermission = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (locationSpec != null) onLocationGrant(locationGrantAfterPrompt())
    }

    private fun isGranted(permission: String): Boolean =
        androidx.core.content.ContextCompat.checkSelfPermission(activity, permission) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    /**
     * What the person answered, read from the permissions themselves once the
     * prompt has returned. Choosing "Approximate" grants coarse and refuses
     * fine: that is a grant. With neither granted, whether the system will
     * prompt again is worked out by LocationPermissions.canAskAgain: a prompt
     * the person dismissed without answering (Android 11 and up) is not a
     * refusal and may be asked once more; only a refusal that is final, or a
     * prompt the system did not show at all, leads to Settings.
     */
    private fun locationGrantAfterPrompt(): LocationGrant {
        val rationaleAfter = LocationFixer.requestable(activity).any { shouldShowRequestPermissionRationale(it) }
        return LocationPermissions.grant(
            fineGranted = isGranted(android.Manifest.permission.ACCESS_FINE_LOCATION),
            coarseGranted = isGranted(android.Manifest.permission.ACCESS_COARSE_LOCATION),
            canAskAgain = LocationPermissions.canAskAgain(
                rationaleBefore = rationaleBeforeAsk,
                rationaleAfter = rationaleAfter,
                promptMs = android.os.SystemClock.elapsedRealtime() - askStartedAtMs,
            ),
        )
    }

    private fun onLocationGrant(grant: LocationGrant) {
        if (grant.canLocate) {
            // A fix already on screen stays until the new burst improves on it;
            // its action (the precise upgrade just answered) does not.
            formState?.statusAction = null
            startLocationAcquisition()
        } else {
            showLocationState(null, LocationCapture.stateFor(grant))
        }
    }

    /** Asks only for what the host app declares: an undeclared permission can never be granted. */
    private fun askForLocation() {
        val permissions = LocationFixer.requestable(activity)
        if (permissions.isEmpty()) {
            showLocationState(null, LocationCaptureState.UNAVAILABLE)
            return
        }
        rationaleBeforeAsk = permissions.any { shouldShowRequestPermissionRationale(it) }
        askStartedAtMs = android.os.SystemClock.elapsedRealtime()
        requestLocationPermission.launch(permissions)
    }

    private fun performLocationAction(action: LocationAction) {
        when (action) {
            LocationAction.ASK -> askForLocation()
            LocationAction.ASK_PRECISE -> {
                preciseUpgradeOffered = true
                askForLocation()
            }
            LocationAction.OPEN_SETTINGS -> {
                awaitingLocationSettings = true
                val settings = Intent(
                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null),
                )
                runCatching { startActivity(settings) }.onFailure { awaitingLocationSettings = false }
            }
            LocationAction.RETRY -> {
                // A burst that found nothing, or one that saw a mock provider:
                // start clean rather than keep what it left.
                locationFix = null
                startLocationAcquisition()
            }
        }
    }

    override fun onResume() {
        // Back from Settings: if the permission is there now, take the burst.
        if (awaitingLocationSettings && locationSpec != null) {
            awaitingLocationSettings = false
            if (locationFixer?.isRunning != true && LocationFixer(activity).currentGrant().canLocate) {
                startLocationAcquisition()
            }
        }
    }

    private fun heldFixAgeMs(): Long = android.os.SystemClock.elapsedRealtime() - locationFixHeldAtMs

    /**
     * Back on screen. Restart a burst that onStop interrupted before it had a
     * fix, and take the fix again when the one in hand is too old to still
     * mean "here, now" (the person left the runner open and came back).
     */
    private fun resumeLocation() {
        if (locationSpec == null || formState == null) return
        val paused = burstPausedByStop
        burstPausedByStop = false
        val stale = locationFix != null && LocationCapture.isStale(heldFixAgeMs())
        if (stale) locationFix = null
        if (!stale && !(paused && locationFix == null)) return
        val grant = LocationFixer(activity).currentGrant()
        if (grant.canLocate) startLocationAcquisition() else showLocationState(null, LocationCaptureState.DENIED)
    }

    /**
     * Installs the descriptor form and acquires a position alongside it.
     *
     * The two run concurrently on purpose. Making the subject watch a spinner
     * while the platform settles wastes the time they could spend typing, and
     * the position is not required to continue: this surface never terminates
     * the step in failure. A denied permission, location switched off at the
     * system level, or a fix that never arrives all still submit the
     * descriptors and advance, at a lower rung, because a low-confidence
     * record that can be upgraded is worth more than an abandoned onboarding.
     *
     * When the app does not hold the permission yet, the surface first says
     * what the location is for and waits for the person to agree. Only then
     * is the system prompt shown.
     */
    private fun installLocationSurface(spec: LocationCaptureSpec) {
        val key = FormSurface.key("location", view?.cursorStepId)
        val existing = formState
        if (existing != null && FormSurface.reuses(formKey, key, view?.cursorStepId != null, afterInvalidInput)) {
            // The same step again: a server invalid_input, or a busy run.
            refreshForm(existing)
            return
        }
        // A form left by the step before this one (a form, or another location
        // step): not ours to reuse. This also clears that step's fix and photo.
        removeFormChrome()
        locationSpec = spec
        locationSupported = LocationFixer.supported(activity)

        val state = FormState(spec.descriptorFields, fieldErrors)
        // After a recreation: what the person had typed, the fix in hand and
        // the photo already uploaded, but only if this is the same step.
        val snapshot = takeRestoredForm(key)
        snapshot?.let { applySnapshot(it.form, state) }
        snapshot?.location?.let { loc ->
            locationFix = loc.fix
            locationFixHeldAtMs = loc.fixHeldAtMs
            frontageDocumentId = loc.frontageDocumentId
            preciseUpgradeOffered = loc.preciseUpgradeOffered
        }
        formState = state
        formKey = key
        // Offered, never required. The continue button is not held by it.
        if (spec.requireFrontagePhoto) {
            if (frontageDocumentId != null) {
                showFrontageRow("Photo added", "Tap to take it again.")
            } else {
                showFrontageRow("Add a photo of the building", "Optional. Helps us recognise the place later.")
            }
        }
        val c = mergedCopy()
        val defaultTitle = if (spec.descriptorFields.isEmpty()) "Confirm where you are" else "Where do you live?"
        val view = ComposeView(activity).apply {
            themedContent {
                FormScreen(
                    state = state,
                    onContinue = { submitLocation() },
                    title = text(c?.form?.title, defaultTitle),
                    continueText = text(c?.buttons?.continueLabel, "Continue"),
                )
            }
        }
        formChromeView = view
        root.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        val grant = LocationFixer(activity).currentGrant()
        val held = locationFix?.takeIf { grant.canLocate && !LocationCapture.isStale(heldFixAgeMs()) }
        locationFix = held
        when {
            held != null -> showLocationState(held, LocationCapture.stateForFix(held, grant))
            grant.canLocate -> startLocationAcquisition()
            // The server sent a location step to an app that cannot be asked
            // (it should not: the capability is not declared). Say so, offer nothing.
            !locationSupported -> showLocationState(null, LocationCaptureState.UNAVAILABLE)
            else -> showLocationState(null, LocationCaptureState.RATIONALE)
        }

        // A photo that came back while the runner was being recreated.
        if (spec.requireFrontagePhoto) uploadPendingFrontage() else dropPendingFrontage()
    }


    /** Takes a fresh burst. The best fix so far stays until a new one arrives. */
    private fun startLocationAcquisition() {
        val spec = locationSpec ?: return
        locationFixer?.cancel()
        val fixer = LocationFixer(activity)
        locationFixer = fixer
        burstPausedByStop = false
        if (locationFix == null) showLocationState(null, LocationCaptureState.ACQUIRING)
        fixer.start(spec.maxWaitMs, spec.accuracyTargetM) { fix, state ->
            // A late callback from a burst that was replaced or torn down.
            if (locationFixer !== fixer) return@start
            // A second burst that found nothing does not erase the first one's fix.
            if (fix != null || locationFix == null) {
                locationFix = fix
                locationFixHeldAtMs = android.os.SystemClock.elapsedRealtime()
                showLocationState(fix, state)
            }
            if (submitWhenLocated) {
                submitWhenLocated = false
                submitLocation()
            }
        }
    }

    private fun showLocationState(fix: LocationFix?, state: LocationCaptureState) {
        val form = formState ?: return
        form.statusLine = LocationCapture.statusText(state, fix?.accuracyM)
        form.statusIsGood = state == LocationCaptureState.READY || state == LocationCaptureState.APPROXIMATE
        // The precise upgrade needs the fine permission declared by the host.
        val canAskPrecise = !preciseUpgradeOffered &&
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S &&
            LocationFixer.declared(activity).first
        // No action when the app cannot be prompted: a button that does nothing is worse than none.
        val action = if (locationSupported) LocationCapture.actionFor(state, canAskPrecise) else null
        form.statusAction = action?.let {
            FormState.SecondaryAction(title = it.label) { performLocationAction(it) }
        }
    }

    /** Stops the burst and forgets the step's location state. */
    private fun clearLocationState() {
        locationFixer?.cancel()
        locationFixer = null
        locationSpec = null
        locationFix = null
        locationFixHeldAtMs = 0L
        frontageDocumentId = null
        frontageItem?.cancel()
        frontageItem = null
        frontageWaited = false
        awaitingLocationSettings = false
        preciseUpgradeOffered = false
        burstPausedByStop = false
        submitWhenLocated = false
    }

    /** Camera first, since the subject is photographing the dwelling. */
    private fun launchFrontagePicker() {
        if (frontageUploading) return
        val camera = android.Manifest.permission.CAMERA
        val declared = runCatching {
            packageManager.getPackageInfo(packageName, android.content.pm.PackageManager.GET_PERMISSIONS)
                .requestedPermissions?.contains(camera)
        }.getOrNull() ?: false
        val source = FrontagePhoto.source(
            hasCameraApp = Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE).resolveActivity(packageManager) != null,
            cameraDeclared = declared,
            cameraGranted = isGranted(camera),
        )
        when (source) {
            FrontagePhoto.Source.CAMERA -> launchFrontageCamera()
            FrontagePhoto.Source.ASK_CAMERA_PERMISSION -> requestCameraForFrontage.launch(camera)
            FrontagePhoto.Source.GALLERY -> launchFrontageGallery()
        }
    }

    /** Hands the camera app a file to write the photo into. */
    private fun launchFrontageCamera() {
        var file: java.io.File? = null
        val launched = runCatching {
            file = FrontagePhoto.newCaptureFile(activity)
            frontageCaptureFile = file
            takeFrontagePhoto.launch(FrontagePhoto.uriFor(activity, file!!))
        }
        if (launched.isFailure) {
            // No camera app after all, or it refused the launch.
            frontageCaptureFile = null
            FrontagePhoto.delete(file)
            launchFrontageGallery()
        }
    }

    private fun launchFrontageGallery() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "image/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        runCatching { pickFrontagePhoto.launch(intent) }
            .onFailure { showFrontageRow("Add a photo of the building", "No camera or gallery available. You can continue without a photo.") }
    }

    /**
     * The photo row under the status line. It never gates the continue button.
     * Not tappable while an upload is running, so two uploads cannot race.
     */
    private fun showFrontageRow(title: String, hint: String?, enabled: Boolean = true) {
        formState?.secondaryAction =
            FormState.SecondaryAction(title = title, hint = hint, enabled = enabled) { launchFrontagePicker() }
    }

    /** A photo came back. Upload it now, or hold it until the surface is there. */
    private fun deliverFrontage(uri: Uri, method: String) {
        // One photo at a time: a newer one replaces one still waiting.
        if (!frontageUploading) dropPendingFrontage()
        if (frontageUploading) {
            FrontagePhoto.delete(FrontagePhoto.captureFile(activity, uri))
            return
        }
        pendingFrontage = PendingFrontage(uri, method)
        if (formState != null && locationSpec?.requireFrontagePhoto == true) uploadPendingFrontage()
    }

    /** Forgets a held photo and removes its file (only its own). */
    private fun dropPendingFrontage() {
        pendingFrontage?.let { FrontagePhoto.delete(FrontagePhoto.captureFile(activity, it.uri)) }
        pendingFrontage = null
    }

    /** This runner's uploads (UPLOAD-v1): two at most at once, retried, paused offline. */
    private val uploads: com.usesense.sdk.upload.UploadQueue by lazy {
        com.usesense.sdk.upload.UploadQueue(lifecycleScope, connectivity = com.usesense.sdk.upload.UploadConnectivity.of(applicationContext))
    }

    private fun uploadCopy(): UploadCopy = mergedCopy()?.upload ?: UploadCopy()

    /** The frontage photo's upload, while there is one. */
    private var frontageItem: com.usesense.sdk.upload.UploadItem<FlowsClient.UploadDocumentResponse>? = null

    /**
     * Uploads the held frontage photo and records its id for the pending submit.
     * The inline card shows it (UPLOAD-v1): the photo, real bytes, then the check.
     *
     * Every failure path leaves the subject able to continue. A photo that
     * will not upload is one piece of evidence lighter, never a failed step:
     * failing here would throw away a completed position capture to protect a
     * supporting artefact. The server stores a "frontage" document and nothing
     * more: it never drives or fails the run.
     */
    private fun uploadPendingFrontage() {
        val form = formState ?: return
        val pending = pendingFrontage ?: return
        if (frontageUploading) return
        frontageUploading = true
        frontageItem?.cancel()
        val copy = uploadCopy()
        val app = applicationContext
        val item = uploads.enqueue(
            kind = com.usesense.sdk.upload.UploadKind.FRONTAGE_PHOTO,
            // Never sent raw: re-encoded from pixels at 1600 px (SPEC section 6).
            prepare = { com.usesense.sdk.upload.ImagePrep.prepareImage(app, pending.uri, com.usesense.sdk.upload.ImagePrep.Target.FRONTAGE) },
            send = { p ->
                val response = client.uploadDocument(
                    this,
                    data = Base64.encodeToString(p.bytes, Base64.NO_WRAP),
                    mimeType = p.mimeType,
                    side = "single",
                    documentType = "frontage",
                    captureMethod = pending.method,
                )
                if (response.status == "failed") throw com.usesense.sdk.upload.UploadRetake(response.reason ?: "failed", addressCopy().t("door.retake.blur_failed"))
                response
            },
            retakeOf = { e -> AddressUploads.visionRetake(e, addressCopy()) },
        )
        frontageItem = item
        val preview = com.usesense.sdk.upload.ImagePrep.thumbnail(activity, pending.uri, 192)?.asImageBitmap()
        form.upload = FormState.UploadCard(
            item = item,
            copy = copy,
            preview = preview,
            title = "Photo of the building",
            kindNoun = UploadCopy.PHOTO,
            retakeText = "Take it again",
            onRetake = { launchFrontagePicker() },
            onCancel = { item.cancel() },
        )
        form.secondaryAction = null
        lifecycleScope.launch {
            var outcome = item.await()
            // A failed send waits on the card for Try again (or a new photo); the step never does.
            while (outcome is com.usesense.sdk.upload.UploadOutcome.Failed && frontageItem === item && formState === form) {
                frontageUploading = false
                item.state.first { it !is com.usesense.sdk.upload.UploadState.Failed }
                outcome = item.await()
            }
            // This photo's upload has ended: its file, and only its file, goes.
            FrontagePhoto.delete(FrontagePhoto.captureFile(activity, pending.uri))
            if (pendingFrontage === pending) pendingFrontage = null
            if (frontageItem !== item) return@launch
            frontageUploading = false
            // The step moved on while the photo was uploading.
            if (formState !== form) return@launch
            when (outcome) {
                is com.usesense.sdk.upload.UploadOutcome.Success -> frontageDocumentId = outcome.value.documentId
                com.usesense.sdk.upload.UploadOutcome.Cancelled -> {
                    frontageItem = null
                    form.upload = null
                    showFrontageRow("Add a photo of the building", "Optional. Helps us recognise the place later.")
                }
                // A retake is drawn on the card (the reason, then Take it again).
                else -> Unit
            }
        }
    }

    private fun submitLocation() {
        val state = formState ?: return
        val spec = locationSpec ?: return
        val clientErrors = LinkedHashMap<String, String>()
        val descriptors = LinkedHashMap<String, Any>()
        for (field in state.fields) {
            val raw = state.raw(field)
            val err = validate(field, raw)
            if (err != null) clientErrors[field.key] = err else descriptors[field.key] = coerce(field, raw)
        }
        if (clientErrors.isNotEmpty()) {
            state.errors.clear()
            state.errors.putAll(clientErrors)
            state.isBusy = false
            return
        }
        state.errors.clear()
        state.notice = null
        state.isBusy = true

        // A frontage photo still sending: wait up to FRONTAGE_SUBMIT_WAIT_MS for it, saying
        // so ("Finishing your uploads"), then go on with or without it (as iOS and web).
        val inFlight = frontageItem?.takeIf { it.state.value.inFlight }
        if (inFlight != null && !frontageWaited) {
            frontageWaited = true
            state.waitingText = uploadCopy().t("waiting")
            lifecycleScope.launch {
                kotlinx.coroutines.withTimeoutOrNull(FRONTAGE_SUBMIT_WAIT_MS) { inFlight.state.first { !it.inFlight } }
                state.waitingText = null
                if (formState === state) submitLocation()
            }
            return
        }
        frontageWaited = false
        frontageItem?.value?.documentId?.let { if (frontageDocumentId == null) frontageDocumentId = it }

        // A fix held for more than two minutes no longer says where the person
        // is now. Take it again, briefly, and submit when the burst answers
        // (or after SUBMIT_REFRESH_WAIT_MS with whatever there is by then).
        if (locationFix != null && LocationCapture.isStale(heldFixAgeMs())) {
            locationFix = null
            if (LocationFixer(activity).currentGrant().canLocate) {
                submitWhenLocated = true
                startLocationAcquisition()
                lifecycleScope.launch {
                    kotlinx.coroutines.delay(SUBMIT_REFRESH_WAIT_MS)
                    if (submitWhenLocated && formState === state) {
                        submitWhenLocated = false
                        submitLocation()
                    }
                }
                return
            }
            showLocationState(null, LocationCaptureState.DENIED)
        }
        submitWhenLocated = false

        // Otherwise whatever the position state is at this moment is what we
        // send. We do not wait for a pending fix: the subject has decided they
        // are ready, and holding them for the location provider is the blocking
        // behaviour this surface exists to avoid. A fix that arrives later
        // simply misses this submit, and the record can be upgraded afterwards.
        val inputs = LocationCapture.encodeInputs(locationFix, descriptors, spec.rung, frontageDocumentId)

        lifecycleScope.launch {
            advance(inputs)
            // The next step already put up its own form: nothing left to do.
            if (formState !== state) return@launch
            if (view?.pendingAction.address() is AddressAction.CaptureLocation) {
                state.isBusy = false
            } else {
                removeFormChrome()
            }
        }
    }


    // ── Human at Address: address, check-in and door photos ─────────────────

    /** The address step on screen, and the step it belongs to. */
    private var addressController: AddressCaptureController? = null
    private var addressKey: String? = null
    private var addressView: ComposeView? = null
    /** The address step a recreated runner was showing; applied to the same step only. */
    private var restoredAddress: Bundle? = null

    private var checkInState: CheckInScreenState? = null
    private var checkInKey: String? = null
    private var checkInView: ComposeView? = null
    private var checkInFixer: LocationFixer? = null

    private var doorState: DoorScreenState? = null
    private var doorKey: String? = null
    private var doorView: ComposeView? = null
    private var doorPreviewFixer: LocationFixer? = null
    /** The burst tied to each photo, by its file path (DR-15). */
    private val doorBursts = java.util.concurrent.ConcurrentHashMap<String, JSONObject>()

    /** The vision check's answers for the scan's keyframes, in upload order (DR-16). */
    private val keyframeVisions = java.util.Collections.synchronizedList(ArrayList<DoorVision>())
    private var doorCameraAsked = false

    /** Which surface asked for permissions: CheckInCapture or DoorPhotoCapture's capability. */
    private var haaPermissionFor: String? = null

    /**
     * Location for a check-in, camera and location for door photos. Shown
     * only after our own explanation screen (PR-3). A refusal never ends
     * the step: a check-in goes on without a position, and door photos say
     * what is needed.
     */
    private val requestHaaPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val forKind = haaPermissionFor
        haaPermissionFor = null
        when (forKind) {
            CheckInCapture.CAPABILITY -> if (checkInState != null) runCheckInBurst()
            DoorPhotoCapture.CAPABILITY -> if (doorState != null) afterDoorPermissions()
            DoorScan.CAPABILITY -> if (doorState != null) afterScanPermissions()
        }
    }


    /** Removes the address, check-in, door and visit screens, except the one for [keep]'s kind. */
    private fun removeHaaChrome(keep: AddressAction? = null) {
        if (keep !is AddressAction.CaptureAddress) removeAddressChrome()
        if (keep !is AddressAction.CaptureCheckIn) removeCheckInChrome()
        if (keep !is AddressAction.CaptureDoor) removeDoorChrome()
        if (keep !is AddressAction.CaptureVisit) removeVisitChrome()
    }

    /**
     * System back on an address screen goes one screen back, as the
     * on-screen Back does (A6). On the first screen it lets the press
     * through, so leaving the step works as it always has. Enabled only
     * while an address step is on screen; it reads the stage when pressed,
     * so it never lags behind the screen.
     */
    private val addressBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            val c = addressController
            if (c != null && c.state.stage != AddressCaptureState.Stage.INTRO) {
                c.back()
                return
            }
            isEnabled = false
            onBackPressedDispatcher.onBackPressed()
            isEnabled = addressController != null
        }
    }

    private fun removeAddressChrome() {
        addressBack.isEnabled = false
        addressView?.let { root.removeView(it) }
        addressView = null
        addressController = null
        addressKey = null
    }

    private fun removeCheckInChrome() {
        checkInFixer?.cancel()
        checkInFixer = null
        checkInView?.let { root.removeView(it) }
        checkInView = null
        checkInState = null
        checkInKey = null
    }

    private fun removeDoorChrome() {
        doorPreviewFixer?.cancel()
        doorPreviewFixer = null
        doorState?.uploads?.clear()
        doorState?.scan?.uploads?.clear()
        doorState?.photos?.forEach { FrontagePhoto.delete(it.file) }
        doorView?.let { root.removeView(it) }
        doorView = null
        doorState = null
        doorKey = null
        doorBursts.clear()
        keyframeVisions.clear()
        keyframeUploads = null
        DoorScanKeyframes.listener = null
        doorCameraAsked = false
        doorScanPending?.discard()
        doorScanPending = null
        doorScanBlock = null
    }

    /**
     * Records a consent grant from our own screen and waits for the 204
     * (FS2: the server refuses a check-in or door photo with no grant on
     * file). One retry; false when it still did not go through.
     */
    private suspend fun recordConsentAwaited(purpose: String, textVersion: String, screenId: String): Boolean {
        val runClient = client
        repeat(2) {
            val ok = withContext(Dispatchers.IO) {
                runCatching { runClient.recordAddressConsent(purpose, "granted", textVersion, screenId, ConsentLocale.tag()) }.isSuccess
            }
            if (ok) return true
        }
        return false
    }

    // ── Agent visit (Human at Address Phase 3, agent_visit_v1) ──────────────────────

    private var visitState: VisitScreenState? = null
    private var visitKey: String? = null
    private var visitView: ComposeView? = null

    /** The run's copy for the address screens: `copy.capture.address` (NT-5). */
    private fun addressCopy(): com.usesense.sdk.address.AddressCopy = com.usesense.sdk.address.AddressCopy(mergedCopy()?.capture)

    private fun removeVisitChrome() {
        visitView?.let { root.removeView(it) }
        visitView = null
        visitState = null
        visitKey = null
    }

    /**
     * The visit screen (AV-21). The same step served again (the server
     * still needs something) keeps what the person chose unless the step's
     * settings changed.
     */
    private fun installVisitSurface(action: AddressAction.CaptureVisit) {
        val key = FormSurface.key("visit", view?.cursorStepId)
        val existing = visitState
        if (existing != null && visitKey == key && existing.config == action.config && !existing.booked) {
            existing.busy = false
            return
        }
        removeVisitChrome()
        removeFormChrome()
        val state = VisitScreenState(action.config)
        visitState = state
        visitKey = key
        val copy = addressCopy()
        val v = ComposeView(activity).apply {
            themedContent {
                com.usesense.sdk.ui.compose.screens.VisitScreen(
                    state,
                    copy,
                    onSubmit = { submitVisit(state, copy) },
                    onContinue = {
                        val reread = state.cancelled
                        removeVisitChrome()
                        // A cancelled visit resolves the step: read the run again.
                        if (reread) lifecycleScope.launch { load() } else render()
                    },
                    onSaveChange = { changeVisit(state, copy) },
                    onCancelVisit = { cancelVisit(state, copy) },
                )
            }
        }
        visitView = v
        addOverlay(v)
    }

    /**
     * Checks the screen, records the `address.agent_visit` consent and waits
     * for it (the contract: native clients record it first, through the
     * run's consent route), then advances with the times. The phone number
     * goes only in the advance body and is never logged. "Another way"
     * shares nothing, so no consent is recorded for it.
     */
    private fun submitVisit(state: VisitScreenState, copy: com.usesense.sdk.address.AddressCopy) {
        if (state.busy) return
        val errs = VisitCapture.errors(state, copy)
        state.errors.clear()
        state.errors.putAll(errs)
        state.notice = null
        if (errs.isNotEmpty()) return
        state.busy = true
        lifecycleScope.launch {
            if (VisitCapture.needsConsent(state)) {
                val cfg = state.config
                if (!recordConsentAwaited(cfg.consentPurpose, cfg.consentTextVersion, cfg.consentScreenId)) {
                    state.busy = false
                    state.notice = copy.t("address.visit.error.consent_failed")
                    return@launch
                }
            }
            val next = try {
                withContext(Dispatchers.IO) { client.advance(VisitCapture.encodeInputs(state)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: FlowError) {
                state.busy = false
                if (e.code == Code.INVALID_INPUT) {
                    state.errors.putAll(e.details)
                    state.notice = e.message
                } else {
                    reportError(e)
                }
                return@launch
            } catch (e: Throwable) {
                reportError(FlowError(Code.UNKNOWN, e.message ?: "Unknown error"))
                return@launch
            }
            view = next
            fieldErrors = emptyMap()
            invalidInputMessage = null
            if (visitState !== state) return@launch
            if (state.wantsVisit && next.pendingAction.address() !is AddressAction.CaptureVisit) {
                // 12.2 "Booked": what happens next, before the run moves on.
                state.busy = false
                state.visitId = next.let { AddressStepResults.visitId(it.stepRuns) }
                state.booked = true
            } else {
                render()
            }
        }
    }

    /** New times for the booked visit, under the run's token (SDK gaps section 5). */
    private fun changeVisit(state: VisitScreenState, copy: com.usesense.sdk.address.AddressCopy) {
        val visitId = state.visitId ?: return
        if (state.busy) return
        val errs = VisitCapture.changeErrors(state, copy)
        state.errors.clear()
        state.errors.putAll(errs)
        if (errs.isNotEmpty()) return
        val band = state.band ?: return
        val days = state.config.days.filter { it in state.days }
        state.busy = true
        lifecycleScope.launch {
            val ok = try {
                withContext(Dispatchers.IO) { client.changeVisit(visitId, days, band) }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                state.changeMessage = copy.t(com.usesense.sdk.address.VisitChange.refusalKey(e))
                false
            }
            state.busy = false
            if (ok) {
                state.changing = false
                state.changeMessage = copy.t("address.visit.change.saved")
            }
        }
    }

    /** The person cancels the booked visit (12.1 `cancelled`, reason customer). */
    private fun cancelVisit(state: VisitScreenState, copy: com.usesense.sdk.address.AddressCopy) {
        val visitId = state.visitId ?: return
        // Only after the inline confirmation on the same screen.
        if (state.busy || !state.confirmingCancel) return
        state.busy = true
        lifecycleScope.launch {
            val ok = try {
                withContext(Dispatchers.IO) { client.cancelVisit(visitId) }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                state.changeMessage = copy.t(com.usesense.sdk.address.VisitChange.refusalKey(e))
                false
            }
            state.busy = false
            state.confirmingCancel = false
            if (ok) {
                state.cancelled = true
                state.changing = false
                state.changeMessage = null
            }
        }
    }

    // ── "This is wrong" on the result screen (Phase 4) ───────────────────────

    /** The open picker over the result screen, while it is up. */
    private var disputeView: ComposeView? = null

    private fun openDispute(target: com.usesense.sdk.address.AddressStepResults.Disputable) {
        if (disputeView != null) return
        val state = com.usesense.sdk.address.DisputeState()
        val copy = addressCopy()
        val v = ComposeView(activity).apply {
            themedContent {
                com.usesense.sdk.ui.compose.screens.DisputeScreen(state, copy, onSend = { sendDispute(state, copy, target) }, onClose = { closeDispute() })
            }
        }
        disputeView = v
        addOverlay(v)
    }

    private fun closeDispute() {
        disputeView?.let { root.removeView(it) }
        disputeView = null
    }

    private fun sendDispute(
        state: com.usesense.sdk.address.DisputeState,
        copy: com.usesense.sdk.address.AddressCopy,
        target: com.usesense.sdk.address.AddressStepResults.Disputable,
    ) {
        if (state.busy) return
        state.problem(copy)?.let { state.error = it; return }
        val explanation = state.explanation ?: return
        state.busy = true
        state.error = null
        val runClient = client
        lifecycleScope.launch {
            val outcome = try {
                val body = withContext(Dispatchers.IO) { runClient.openAddressDispute(target.claimId, explanation, state.statement) }
                com.usesense.sdk.address.AddressDispute.Outcome.Sent(com.usesense.sdk.address.AddressDispute.decode(body).requestedEvidence.isNotEmpty())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                com.usesense.sdk.address.AddressDispute.outcomeOf(e)
            }
            state.busy = false
            val text = com.usesense.sdk.address.AddressDispute.text(outcome, copy, brandName())
            if (outcome == com.usesense.sdk.address.AddressDispute.Outcome.Failed) state.error = text else state.done = text
        }
    }

    private fun installAddressSurface(config: AddressCaptureConfig) {
        val key = FormSurface.key("address", view?.cursorStepId)
        val existing = addressController
        if (existing != null && FormSurface.reuses(addressKey, key, view?.cursorStepId != null, afterInvalidInput)) {
            // The same step again: a server invalid_input, or a busy run.
            if (afterInvalidInput) existing.state.applyServerErrors(fieldErrors, invalidInputMessage) else existing.state.isBusy = false
            return
        }
        removeAddressChrome()
        removeFormChrome()
        dropPendingFrontage()
        val state = AddressCaptureState(
            config = config,
            asksHereNow = AddressCapture.asksHereNow(config, LocationFixer.supported(activity)),
            deviceCountry = Locale.getDefault().country,
        )
        restoredAddress?.let { state.restore(it, key) }
        restoredAddress = null
        val runClient = client
        lateinit var controller: AddressCaptureController
        controller = AddressCaptureController(
            state = state,
            scope = lifecycleScope,
            readProfile = { runClient.addressProfile(it) },
            readRegions = { c, parent, q -> runClient.addressRegions(c, parent, q) },
            recordConsent = {
                runClient.recordAddressConsent(
                    "address.claim", "granted", AddressCapture.COPY_VERSION, "address_capture.intro", ConsentLocale.tag(),
                )
            },
            submit = { inputs ->
                lifecycleScope.launch {
                    advance(inputs)
                    // The same step again (invalid_input, refreshed in render) or a new one.
                    if (addressController !== controller) return@launch
                    if (view?.pendingAction.address() !is AddressAction.CaptureAddress) removeAddressChrome()
                }
            },
            io = { block -> withContext(Dispatchers.IO) { block() } },
            sdkVersion = DeviceSignalCollector.SDK_VERSION,
        )
        addressController = controller
        addressKey = key
        // Added last so it is asked first; added once.
        addressBack.remove()
        onBackPressedDispatcher.addCallback(activity, addressBack)
        addressBack.isEnabled = true
        if (state.stage == AddressCaptureState.Stage.REGIONS) controller.ensureProfile()
        val v = ComposeView(activity).apply { themedContent { AddressCaptureScreen(controller, brandName()) } }
        addressView = v
        addOverlay(v)
    }

    /** True while the form-fallback marker is out: the answer to it must not be the address step again. */
    private var addressFormAsking = false

    /**
     * A map-only address step: this SDK draws no map, so it advances the
     * parked `address` capture with exactly `{"addr_entry_mode":
     * "form_fallback"}` (contract, "The address step: asking for the form
     * fallback") and the person goes on through the server's form screens.
     * Each time the run is read and shows the address step again (before
     * the first form screen was submitted) the marker is sent again. Only
     * if the server answers the marker itself with the address step is the
     * retry screen shown, so the two can never loop.
     */
    private fun askForAddressForm() {
        removeAddressChrome()
        if (addressFormAsking) {
            showUnsupportedStep(PendingAction.Unsupported("capture:address", "This step offers map search only, and the server sent no form instead"))
            return
        }
        addressFormAsking = true
        lifecycleScope.launch {
            try {
                advance(AddressCapture.formFallbackInputs())
            } finally {
                addressFormAsking = false
            }
        }
    }

    private fun installCheckInSurface(action: AddressAction.CaptureCheckIn) {
        val key = FormSurface.key("check_in", view?.cursorStepId)
        val existing = checkInState
        if (existing != null && checkInKey == key) {
            // The server answered with the same check-in step: let the person try again.
            existing.stage = CheckInScreenState.Stage.INTRO
            existing.busy = false
            return
        }
        removeCheckInChrome()
        val state = CheckInScreenState()
        checkInState = state
        checkInKey = key
        state.countdownDeadlineMs = unannouncedDeadline(action)
        val toolId = action.toolId
        val whose = CheckInCapture.whoseLines(action.subjectArea, action.subjectRegion, action.operatorName)
        val v = ComposeView(activity).apply {
            themedContent {
                CheckInScreen(
                    state,
                    brandName(),
                    onStart = { startCheckIn(toolId) },
                    onContinue = {
                        removeCheckInChrome()
                        render()
                    },
                    whose = whose,
                )
            }
        }
        checkInView = v
        addOverlay(v)
    }

    private var checkInToolId: String? = null

    /** The device key's registration with this run's organisation (contract, "Android device key"). */
    private var deviceKeyRegistration: kotlinx.coroutines.Deferred<com.usesense.sdk.address.AddressDeviceKey.Registration>? = null

    private val deviceKeyRegistry by lazy { com.usesense.sdk.address.AddressStore(applicationContext) }

    /**
     * Starts the registration once per check-in screen; a registration that
     * already succeeded for this run is not asked again. Never blocks the
     * check-in and never fails it.
     */
    private fun startDeviceKeyRegistration() {
        // A scope already registered is answered from the store, without the network.
        if (deviceKeyRegistration?.isActive == true) return
        val c = client
        deviceKeyRegistration = com.usesense.sdk.address.AddressDeviceKey.registerAsync(
            deviceKeyRegistry,
            com.usesense.sdk.address.AddressDeviceKey.runScope(c.runId),
            { body -> c.registerAndroidDeviceKey(body) },
        )
    }

    /**
     * SDK-35: an unannounced check-in's countdown runs 20 minutes from the
     * first time this phone showed it (kept, so reopening does not restart
     * it), never past its `expires_at`. Null for any other check-in.
     */
    private fun unannouncedDeadline(action: AddressAction.CaptureCheckIn): Long? {
        if (!action.unannounced) return null
        val u = com.usesense.sdk.address.UnannouncedCheckIn
        val opened = u.openedAt(com.usesense.sdk.address.ObservationStore(applicationContext), action.windowId ?: client.runId, action.expiresAtMs, u.clock())
        return u.deadline(opened, action.expiresAtMs)
    }

    /** After our screen: the consent, then the system location prompt if one is needed. */
    private fun startCheckIn(toolId: String?) {
        val state = checkInState ?: return
        if (state.busy) return
        // SDK-35: an unannounced check-in starts only inside its countdown.
        state.countdownDeadlineMs?.let { deadline ->
            if (!com.usesense.sdk.address.UnannouncedCheckIn.inside(deadline, com.usesense.sdk.address.UnannouncedCheckIn.clock())) {
                state.notice = com.usesense.sdk.address.UnannouncedCheckIn.EXPIRED_TEXT
                return
            }
        }
        state.busy = true
        state.notice = null
        checkInToolId = toolId
        lifecycleScope.launch {
            // The grant is on file before anything else happens (FS2).
            if (!recordConsentAwaited(CheckInCapture.CONSENT_PURPOSE, CheckInCapture.COPY_VERSION, CheckInCapture.CONSENT_SCREEN)) {
                if (checkInState === state) {
                    state.busy = false
                    state.notice = HaaRefusal.CONSENT_FAILED
                }
                return@launch
            }
            if (checkInState !== state) return@launch
            val missing = LocationFixer.requestable(activity).filterNot(::isGranted)
            if (LocationFixer(activity).currentGrant().canLocate || missing.isEmpty()) {
                runCheckInBurst()
            } else {
                haaPermissionFor = CheckInCapture.CAPABILITY
                requestHaaPermissions.launch(missing.toTypedArray())
            }
        }
    }

    /** SDK-32: the burst first (at most BURST_WAIT_MS), then the selfie. */
    private fun runCheckInBurst() {
        val state = checkInState ?: return
        state.stage = CheckInScreenState.Stage.LOCATING
        state.status = LocationCapture.statusText(LocationCaptureState.ACQUIRING)
        val fixer = LocationFixer(activity)
        checkInFixer = fixer
        val burstId = HaaBurst.newId()
        // The device key is made and registered while the burst runs, so the selfie can be signed.
        startDeviceKeyRegistration()
        fixer.start(CheckInCapture.BURST_WAIT_MS, null) { fix, st -> if (checkInFixer === fixer) state.status = LocationCapture.statusText(st, fix?.accuracyM) }
        lifecycleScope.launch {
            val deadline = android.os.SystemClock.elapsedRealtime() + CheckInCapture.BURST_WAIT_MS + 500
            while (fixer.isRunning && android.os.SystemClock.elapsedRealtime() < deadline) kotlinx.coroutines.delay(200)
            if (checkInFixer !== fixer) return@launch
            fixer.cancel()
            checkInFixer = null
            val burst = HaaBurst.encode(burstId, fixer.keptReadings)
            state.status = "Next, a selfie"
            // A registration still running gets a short wait; then the selfie goes ahead regardless.
            com.usesense.sdk.address.AddressDeviceKey.awaitAtMost(deviceKeyRegistration)
            if (checkInState !== state) return@launch
            launchFaceCapture(checkInToolId, CheckInCapture.FACE_PURPOSE) { result -> submitCheckIn(state, burst, result) }
        }
    }

    /**
     * Advances with exactly `{burst, session_id}`. The server's result is in
     * `check_in` at the top level of the response: shown when present
     * (SDK-34: the server decides), and the run moves on from there.
     */
    private fun submitCheckIn(state: CheckInScreenState, burst: JSONObject, result: UseSenseResult) {
        state.stage = CheckInScreenState.Stage.SUBMITTING
        state.status = "Sending your check-in"
        lifecycleScope.launch {
            val attestation = checkInAttestation(burst, result.sessionId)
            val (next, body) = try {
                withContext(Dispatchers.IO) { client.advanceWithBody(CheckInCapture.encodeInputs(burst, result.sessionId, attestation)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: FlowError) {
                if (HaaRefusal.isRefusal(e)) {
                    refusedCheckIn(state, e.serverCode)
                    return@launch
                }
                removeCheckInChrome()
                reportError(e)
                return@launch
            } catch (e: Throwable) {
                removeCheckInChrome()
                reportError(FlowError(Code.UNKNOWN, e.message ?: "Unknown error"))
                return@launch
            }
            view = next
            fieldErrors = emptyMap()
            invalidInputMessage = null
            val outcome = CheckInCapture.decodeAdvance(body)
            if (checkInState !== state || outcome == null) {
                if (checkInState === state) removeCheckInChrome()
                render()
                return@launch
            }
            state.resultText = CheckInCapture.resultText(outcome)
            state.resultGood = CheckInCapture.isGood(outcome)
            state.busy = false
            state.stage = CheckInScreenState.Stage.RESULT
        }
    }

    /**
     * FS2: a check-in refused for this try (consent_required, session_invalid,
     * session_used, window_ended). The run is read again; if it still waits
     * on the check-in, the person stays on it with the reason and the next
     * try starts a new face session. Otherwise the run goes on as it says.
     */
    private suspend fun refusedCheckIn(state: CheckInScreenState, code: String?) {
        val fresh = runCatching { withContext(Dispatchers.IO) { client.get() } }.getOrNull()
        if (fresh != null) view = fresh
        if (checkInState !== state) return
        if (view?.pendingAction.address() is AddressAction.CaptureCheckIn) {
            state.stage = CheckInScreenState.Stage.INTRO
            state.busy = false
            state.status = null
            state.notice = HaaRefusal.checkInText(code)
        } else {
            removeCheckInChrome()
            render()
        }
    }

    /**
     * The check-in's attestation over the run's nonce (contract,
     * "Attestation"). A nonce that expired while the person was busy is
     * replaced by the newest one: the run is read again. Never blocks the
     * check-in: no nonce or no token sends it without one.
     */
    private suspend fun checkInAttestation(burst: JSONObject, sessionId: String): JSONObject? {
        val first = view?.pendingAction.address() as? AddressAction.CaptureCheckIn ?: return null
        // FS6: the re-read of an expired nonce counts against the same deadline as the token.
        return withTimeoutOrNull(CheckInAttestation.totalWaitMs) {
            var action = first
            if (action.attestationNonce != null && CheckInAttestation.isExpired(action.attestationNonceExpiresAtMs, System.currentTimeMillis())) {
                // Awaited, not joined: a blocking read that outlives the deadline is left to finish on its own.
                val read = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).async { runCatching { client.get() }.getOrNull() }
                val fresh = read.await()
                action = fresh?.pendingAction.address() as? AddressAction.CaptureCheckIn ?: return@withTimeoutOrNull null
            }
            val scope = com.usesense.sdk.address.AddressDeviceKey.runScope(client.runId)
            CheckInAttestation.attest(applicationContext, action.attestationNonce, action.attestationNonceExpiresAtMs, burst, sessionId) { d ->
                com.usesense.sdk.address.AddressDeviceKey.sign(deviceKeyRegistry, scope, d)
            }
        }
    }

    private fun installDoorSurface(action: AddressAction.CaptureDoor) {
        val key = FormSurface.key("door", view?.cursorStepId)
        if (doorState != null && doorKey == key) return
        removeDoorChrome()
        val state = DoorScreenState(action.minPhotos, action.maxPhotos)
        state.uploadCopy = uploadCopy()
        // Each photo uploads from its shutter (UPLOAD-v1), not one by one at "Use these photos".
        state.uploads = DoorPhotoUploads(activity, uploads, lifecycleScope, com.usesense.sdk.upload.UploadKind.DOOR_PHOTO, ::addressCopy) { p ->
            AddressUploads.storedOrRetake(
                client.uploadDocument(
                    this,
                    data = Base64.encodeToString(p.bytes, Base64.NO_WRAP),
                    mimeType = p.mimeType,
                    side = "single",
                    documentType = DoorPhotoCapture.DOCUMENT_TYPE,
                    captureMethod = DoorPhotoCapture.CAPTURE_METHOD,
                ),
                addressCopy(),
            )
        }
        doorState = state
        doorKey = key
        val actions = DoorScreenActions(
            start = { startDoor() },
            shutter = { capture -> takeDoorPhoto(state, capture) },
            review = { state.stage = DoorScreenState.Stage.REVIEW },
            another = { state.stage = DoorScreenState.Stage.CAMERA; startDoorPreviewBurst() },
            retakeAll = {
                state.uploads?.clear()
                state.photos.forEach { doorBursts.remove(it.file.path); FrontagePhoto.delete(it.file) }
                state.photos.clear()
                state.notice = null
                state.stage = DoorScreenState.Stage.CAMERA
                startDoorPreviewBurst()
            },
            send = { sendDoorPhotos(state) },
            done = {
                removeDoorChrome()
                render()
            },
            continueWithout = { continueDoorWithoutCamera(state) },
            retakeOne = { i -> retakeDoorPhoto(state, i) },
        )
        val scanActions = DoorScanActions(
            startScan = { startScan() },
            photos = { scanToPhotos(state, null) },
            sendAgain = { doorScanPending?.let { sendScan(state, it) } },
            scanAgain = { launchScan() },
            done = {
                removeDoorChrome()
                render()
            },
        )
        val v = ComposeView(activity).apply { themedContent { DoorCaptureScreen(state, actions, scanActions) } }
        doorView = v
        addOverlay(v)
        offerScan(state, action.scan, key)
    }

    // ── Door scan (Phase 2b): sdk-ar's AR screen, our consent, keyframes, answer ──

    /** The finished scan not yet answered: sent again (same scan_id) after a lost response. */
    private var doorScanPending: DoorScan.Finished? = null

    /** The action's `scan` block while the scan is offered. */
    private var doorScanBlock: DoorScanBlock? = null

    /** The capability decided at this prompt (DR-5). */
    private var doorScanCapability: DoorScan.Capability? = null

    private val scanDoor = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        onScanResult(result.resultCode, result.data)
    }

    /**
     * Offers the scan when the action carries a scan block with retries left
     * and sdk-ar says the phone can scan (contract sections 1 and 2): checked
     * here, at prompt time, for at most 2 seconds. Otherwise the Phase 1
     * photo screens are shown untouched.
     */
    private fun offerScan(state: DoorScreenState, block: DoorScanBlock?, key: String) {
        val provider = DoorScan.provider() ?: return
        if (block == null || block.retriesLeft <= 0) return
        val scan = DoorScanScreenState()
        state.scan = scan
        doorScanBlock = block
        val app = applicationContext
        lifecycleScope.launch {
            val cap = withContext(Dispatchers.IO) {
                runCatching { DoorScan.capability(app, provider, DoorScan.installOffered(app)) }.getOrDefault(DoorScan.Capability(DoorScan.PHOTO))
            }
            if (doorState !== state || doorKey != key) return@launch
            DoorScan.storeCapability(app, cap.value)
            doorScanCapability = cap
            if (DoorScan.offersScan(cap, block)) {
                scan.needsDownload = cap.needsInstall
                scan.stage = DoorScanScreenState.Stage.INTRO
            } else {
                state.scan = null
            }
        }
    }

    /** Our screen came first (PR-3): the consent, then the camera and location prompts, then the AR screen. */
    private fun startScan() {
        val state = doorState ?: return
        val scan = state.scan ?: return
        scan.notice = null
        lifecycleScope.launch {
            // The grant is on file before the camera prompt (contract section 3, FS2).
            if (!recordConsentAwaited(DoorPhotoCapture.CONSENT_PURPOSE, DoorScan.COPY_VERSION, DoorPhotoCapture.CONSENT_SCREEN)) {
                if (doorState === state) scan.notice = HaaRefusal.CONSENT_FAILED
                return@launch
            }
            if (doorState !== state) return@launch
            val missing = (listOf(android.Manifest.permission.CAMERA) + LocationFixer.requestable(activity)).filterNot(::isGranted)
            if (missing.isEmpty()) {
                afterScanPermissions()
            } else {
                haaPermissionFor = DoorScan.CAPABILITY
                requestHaaPermissions.launch(missing.toTypedArray())
            }
        }
    }

    private fun afterScanPermissions() {
        val state = doorState ?: return
        if (!isGranted(android.Manifest.permission.CAMERA)) {
            scanToPhotos(state, "The scan needs the camera. You can take photos instead once the camera is allowed.")
            return
        }
        launchScan()
    }

    private fun launchScan() {
        val state = doorState ?: return
        val scan = state.scan ?: return
        val provider = DoorScan.provider() ?: return scanToPhotos(state, null)
        val block = doorScanBlock ?: return scanToPhotos(state, null)
        val install = doorScanCapability?.needsInstall == true
        if (install) DoorScan.markInstallOffered(applicationContext)
        val intent = runCatching { provider.scanIntent(activity, block.request(install)) }.getOrNull()
            ?: return scanToPhotos(state, DoorScan.fallbackText(com.usesense.sdk.door.DoorScanResult.FALLBACK_UNAVAILABLE))
        scan.notice = null
        scan.stage = DoorScanScreenState.Stage.SCANNING
        listenForKeyframes(scan)
        runCatching { scanDoor.launch(intent) }.onFailure {
            scanToPhotos(state, DoorScan.fallbackText(com.usesense.sdk.door.DoorScanResult.FALLBACK_UNAVAILABLE))
        }
    }

    private fun onScanResult(resultCode: Int, data: Intent?) {
        val state = doorState
        val scan = state?.scan
        if (state == null || scan == null) {
            // The step went away while the AR screen was open: nothing is kept.
            DoorScan.Finished.from(data, 0)?.discard()
            return
        }
        if (resultCode != Activity.RESULT_OK) {
            val reason = data?.getStringExtra(com.usesense.sdk.door.DoorScanResult.EXTRA_FALLBACK)
            // Keyframes uploaded during a review the person left are not needed.
            keyframeUploads?.clear()
            if (reason == null) {
                // Back from the AR screen: the choice again.
                scan.needsDownload = false
                doorScanCapability = doorScanCapability?.copy(needsInstall = false)
                scan.stage = DoorScanScreenState.Stage.INTRO
            } else {
                scanToPhotos(state, DoorScan.fallbackText(reason))
            }
            return
        }
        val finished = DoorScan.Finished.from(data, DoorScan.scansSent(applicationContext, scanClaim()))
            ?: return scanToPhotos(state, DoorScan.fallbackText(com.usesense.sdk.door.DoorScanResult.FALLBACK_UNAVAILABLE))
        DoorScan.storeCapability(applicationContext, finished.capability)
        doorScanPending?.discard()
        doorScanPending = finished
        sendScan(state, finished)
    }

    /** Photos from here on (DR-8, contract section 7): the Phase 1 screens, with [notice] when there is one. */
    /** The claim a scan counts against for `retry`: this run. */
    private fun scanClaim(): String = "run:${client.runId}"

    private fun scanToPhotos(state: DoorScreenState, notice: String?) {
        keyframeUploads?.clear()
        doorScanPending?.discard()
        doorScanPending = null
        val scan = state.scan
        if (scan != null) scan.showing = false
        state.scan = null
        state.stage = DoorScreenState.Stage.INTRO
        state.notice = notice
    }

    /**
     * Stores the three keyframes as `frontage` documents (captureMethod
     * `scan_keyframe`), builds the payload, signs S with the run's device key
     * (contract section 5) and advances. A lost response keeps the scan, with
     * its scan_id, for "Send again".
     */
    private fun sendScan(state: DoorScreenState, finished: DoorScan.Finished) {
        val scan = state.scan ?: return
        val provider = DoorScan.provider() ?: return scanToPhotos(state, null)
        scan.stage = DoorScanScreenState.Stage.SENDING
        scan.notice = null
        val scope = com.usesense.sdk.address.AddressDeviceKey.runScope(client.runId)
        lifecycleScope.launch {
            val prepared = DoorScan.prepare(
                finished,
                provider,
                upload = { file -> uploadKeyframe(file) },
                sign = { s -> com.usesense.sdk.address.AddressDeviceKey.sign(deviceKeyRegistry, scope, s) },
            )
            if (doorState !== state || doorScanPending !== finished) return@launch
            when (prepared) {
                is DoorScan.Prepared.Failed -> if (prepared.retryable) {
                    scan.notice = "A photo from the scan could not be sent. Check your connection and try again."
                    scan.stage = DoorScanScreenState.Stage.SEND_FAILED
                } else if (prepared.late) {
                    // Too long after the scan for its keyframes: a fresh scan (new ids) or photos.
                    doorScanPending?.discard()
                    doorScanPending = null
                    scan.notice = DoorScan.LATE_TEXT
                    scan.stage = DoorScanScreenState.Stage.INTRO
                } else {
                    scanToPhotos(state, DoorScan.fallbackText(com.usesense.sdk.door.DoorScanResult.FALLBACK_UNAVAILABLE))
                }
                is DoorScan.Prepared.Refused -> refusedKeyframe(scan, prepared.refusal)
                is DoorScan.Prepared.Ready -> advanceDoorScan(state, scan, finished, prepared.inputs)
            }
        }
    }

    /**
     * A keyframe the vision check refused: a new scan, or photos instead
     * (both offered on the scan's first screen); an outage keeps the scan
     * for "Send again" later. Never a failure of the step.
     */
    private fun refusedKeyframe(scan: DoorScanScreenState, refusal: VisionCheck.Refusal) {
        scan.notice = VisionCheck.text(refusal, addressCopy())
        if (refusal.retake) {
            doorScanPending?.discard()
            doorScanPending = null
            keyframeVisions.clear()
            scan.stage = DoorScanScreenState.Stage.INTRO
        } else {
            scan.stage = DoorScanScreenState.Stage.SEND_FAILED
        }
    }

    /** The scan's keyframe uploads, started at the AR screen's review (UPLOAD-v1). */
    private var keyframeUploads: DoorPhotoUploads? = null

    private fun newKeyframeUploads(): DoorPhotoUploads =
        DoorPhotoUploads(activity, uploads, lifecycleScope, com.usesense.sdk.upload.UploadKind.DOOR_KEYFRAME, ::addressCopy) { p ->
            AddressUploads.storedOrRetake(
                client.uploadDocument(
                    this,
                    data = Base64.encodeToString(p.bytes, Base64.NO_WRAP),
                    mimeType = p.mimeType,
                    side = "single",
                    documentType = DoorPhotoCapture.DOCUMENT_TYPE,
                    captureMethod = DoorScan.KEYFRAME_CAPTURE_METHOD,
                ),
                addressCopy(),
            )
        }

    /** Starts the keyframes' uploads as soon as the AR screen has them, while the person reviews. */
    private fun listenForKeyframes(scan: DoorScanScreenState) {
        keyframeUploads?.clear()
        val ku = newKeyframeUploads()
        keyframeUploads = ku
        scan.uploads = ku
        scan.uploadCopy = uploadCopy()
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
        val ku = keyframeUploads ?: newKeyframeUploads().also { keyframeUploads = it; doorState?.scan?.uploads = it }
        doorState?.scan?.let { if (it.keyframes.none { f -> f.path == file.path }) it.keyframes = it.keyframes + file }
        return when (val o = ku.start(file).await()) {
            is com.usesense.sdk.upload.UploadOutcome.Success -> o.value.documentId.also { o.value.vision?.let(keyframeVisions::add) }
            is com.usesense.sdk.upload.UploadOutcome.NeedsRetake ->
                throw KeyframeRefused(AddressUploads.refusalFor(o.reason) ?: VisionCheck.Refusal.BLUR_FAILED)
            else -> null
        }
    }

    private suspend fun advanceDoorScan(state: DoorScreenState, scan: DoorScanScreenState, finished: DoorScan.Finished, inputs: JSONObject) {
        val (next, body) = try {
            withContext(Dispatchers.IO) { client.advanceWithBody(inputs) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: FlowError) {
            if (doorState !== state) return
            when {
                // DR-7: the scan is switched off for this phone or organisation.
                DoorScan.isScanNotOffered(e) -> scanToPhotos(state, "Please take photos of the front instead.")
                HaaRefusal.isRefusal(e) -> {
                    val fresh = runCatching { withContext(Dispatchers.IO) { client.get() } }.getOrNull()
                    if (fresh != null) view = fresh
                    if (doorState !== state) return
                    if (view?.pendingAction.address() is AddressAction.CaptureDoor) {
                        doorScanPending?.discard()
                        doorScanPending = null
                        scan.notice = HaaRefusal.doorText(e.serverCode)
                        scan.stage = DoorScanScreenState.Stage.INTRO
                    } else {
                        removeDoorChrome()
                        render()
                    }
                }
                e.code == Code.NETWORK_UNAVAILABLE || e.code == Code.PROVIDER_UNAVAILABLE -> {
                    scan.notice = "We could not send the scan. Check your connection and try again."
                    scan.stage = DoorScanScreenState.Stage.SEND_FAILED
                }
                // A scan the server could not read: photos, as for any other scan failure.
                e.code == Code.INVALID_INPUT -> scanToPhotos(state, "We could not use the scan. Please take photos of the front instead.")
                else -> {
                    removeDoorChrome()
                    reportError(e)
                }
            }
            return
        } catch (e: Throwable) {
            if (doorState !== state) return
            scan.notice = "We could not send the scan. Check your connection and try again."
            scan.stage = DoorScanScreenState.Stage.SEND_FAILED
            return
        }
        view = next
        fieldErrors = emptyMap()
        invalidInputMessage = null
        // Answered: counted for `retry`, and the files on the phone are no longer needed (DR-9).
        DoorScan.markSent(applicationContext, scanClaim(), finished.scanId)
        finished.discard()
        if (doorScanPending === finished) doorScanPending = null
        if (doorState !== state) {
            render()
            return
        }
        val answer = DoorScan.decodeAdvance(body)
        if (answer == null) {
            removeDoorChrome()
            render()
            return
        }
        val stillDoor = next.pendingAction.address() is AddressAction.CaptureDoor
        (next.pendingAction.address() as? AddressAction.CaptureDoor)?.scan?.let { doorScanBlock = it }
        scan.resultText = DoorScan.answerText(answer)
        scan.resultGood = answer.outcome == DoorScan.OUTCOME_ACCEPTED
        scan.seen = VisionCheck.seenLines(keyframeVisions.toList(), addressCopy())
        keyframeVisions.clear()
        scan.canScanAgain = answer.canScanAgain && stillDoor
        scan.photosNext = answer.photosNext && stillDoor
        scan.stage = DoorScanScreenState.Stage.RESULT
    }

    /** After our screen (PR-3): the consent, then the camera and location prompts. */
    private fun startDoor() {
        val state = doorState ?: return
        lifecycleScope.launch {
            // The grant is on file before the camera (FS2).
            if (!recordConsentAwaited(DoorPhotoCapture.CONSENT_PURPOSE, DoorPhotoCapture.COPY_VERSION, DoorPhotoCapture.CONSENT_SCREEN)) {
                if (doorState === state) state.notice = HaaRefusal.CONSENT_FAILED
                return@launch
            }
            if (doorState === state) doorAfterConsent(state)
        }
    }

    private fun doorAfterConsent(state: DoorScreenState) {
        val camera = android.Manifest.permission.CAMERA
        if (!isGranted(camera) && doorCameraAsked && !shouldShowRequestPermissionRationale(camera)) {
            // Refused for good: only Settings can change it.
            runCatching {
                startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            }
            return
        }
        val missing = (listOf(camera) + LocationFixer.requestable(activity)).filterNot(::isGranted)
        if (missing.isEmpty()) {
            afterDoorPermissions()
        } else {
            if (camera in missing) doorCameraAsked = true
            haaPermissionFor = DoorPhotoCapture.CAPABILITY
            state.notice = null
            requestHaaPermissions.launch(missing.toTypedArray())
        }
    }

    private fun afterDoorPermissions() {
        val state = doorState ?: return
        if (!isGranted(android.Manifest.permission.CAMERA)) {
            // DR-15: the in-app camera only, so there is no gallery to fall back on.
            state.notice = "The photos need the camera. Tap Open camera to allow it, or allow it for this app in Settings."
            state.cameraError = DoorPhotoCapture.CAMERA_DENIED
            return
        }
        state.notice = null
        state.cameraError = null
        state.stage = DoorScreenState.Stage.CAMERA
        startDoorPreviewBurst()
    }

    /** DR-16: the accuracy shown on the camera screen, before any photo. */
    private fun startDoorPreviewBurst() {
        val state = doorState ?: return
        doorPreviewFixer?.cancel()
        if (!LocationFixer(activity).currentGrant().canLocate) {
            state.locating = false
            return
        }
        val fixer = LocationFixer(activity)
        doorPreviewFixer = fixer
        state.locating = true
        fixer.start(DoorPhotoCapture.BURST_WAIT_MS, null) { fix, _ ->
            if (doorPreviewFixer !== fixer) return@start
            fix?.accuracyM?.let { state.accuracyM = it }
            if (!fixer.isRunning) state.locating = false
        }
    }

    private fun takeDoorPhoto(state: DoorScreenState, capture: androidx.camera.core.ImageCapture) {
        if (state.shutterBusy || !state.canTakeAnother()) return
        state.shutterBusy = true
        val file = runCatching { FrontagePhoto.newCaptureFile(activity, "door") }.getOrNull()
        if (file == null) {
            state.shutterBusy = false
            state.notice = "The photo could not be saved. Try again."
            return
        }
        val options = androidx.camera.core.ImageCapture.OutputFileOptions.Builder(file).build()
        capture.takePicture(
            options,
            androidx.core.content.ContextCompat.getMainExecutor(activity),
            object : androidx.camera.core.ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: androidx.camera.core.ImageCapture.OutputFileResults) {
                    state.shutterBusy = false
                    if (doorState !== state) {
                        FrontagePhoto.delete(file)
                        return
                    }
                    val taken = System.currentTimeMillis()
                    state.photos.add(HeldPhoto(file, taken))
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

    /** DR-15: a burst started at the shutter, so it is within 10 seconds of the photo. */
    private fun startPhotoBurst(file: java.io.File) {
        val burstId = HaaBurst.newId()
        if (!LocationFixer(activity).currentGrant().canLocate) {
            doorBursts[file.path] = HaaBurst.encode(burstId, emptyList())
            return
        }
        val fixer = LocationFixer(activity)
        val state = doorState
        fixer.start(DoorPhotoCapture.BURST_WAIT_MS, null) { fix, _ -> fix?.accuracyM?.let { state?.accuracyM = it } }
        lifecycleScope.launch {
            val deadline = android.os.SystemClock.elapsedRealtime() + DoorPhotoCapture.BURST_WAIT_MS + 500
            while (fixer.isRunning && android.os.SystemClock.elapsedRealtime() < deadline) kotlinx.coroutines.delay(200)
            fixer.cancel()
            doorBursts[file.path] = HaaBurst.encode(burstId, fixer.keptReadings)
        }
    }

    /**
     * "Use these photos": every photo has been uploading since its shutter
     * through the run's document route as a store-only `frontage` document
     * (DR-17: 960 px, quality 80, no EXIF; captureMethod `camera`). This waits
     * for the ones still sending ("Finishing your uploads"), then advances the
     * step with the document ids and bursts (DoorPhotoCapture.buildInputs).
     * A refused photo is marked for its own retake; a failed one keeps its
     * Try again. Nothing is lost and the step never fails here.
     */
    private fun sendDoorPhotos(state: DoorScreenState) {
        if (!state.canSubmit()) {
            if (state.photos.size < state.minPhotos) state.notice = "Take at least ${state.minPhotos} photos of the front."
            return
        }
        val doorUploads = state.uploads ?: return
        state.stage = DoorScreenState.Stage.SENDING
        state.notice = null
        val held = state.photos.toList()
        lifecycleScope.launch {
            // Each photo's burst ends within BURST_WAIT_MS of its shutter.
            val deadline = android.os.SystemClock.elapsedRealtime() + DoorPhotoCapture.BURST_WAIT_MS + 1_000
            while (held.any { !doorBursts.containsKey(it.file.path) } && android.os.SystemClock.elapsedRealtime() < deadline) kotlinx.coroutines.delay(200)
            val outcomes = doorUploads.awaitAll(held.map { it.file })
            if (doorState !== state) return@launch
            val copy = uploadCopy()
            val retake = outcomes.filterIsInstance<com.usesense.sdk.upload.UploadOutcome.NeedsRetake>().firstOrNull()
            if (retake != null) {
                // A refused photo is dropped (never kept, DR-16) and the reason said; the
                // stored ones stay sent. Only the refused photos are taken again.
                held.forEachIndexed { i, p ->
                    if (outcomes[i] is com.usesense.sdk.upload.UploadOutcome.NeedsRetake) {
                        state.uploads?.drop(p.file)
                        doorBursts.remove(p.file.path)
                        state.photos.remove(p)
                        FrontagePhoto.delete(p.file)
                    }
                }
                state.notice = retake.message ?: copy.failed(com.usesense.sdk.flows.UploadCopy.PHOTO)
                state.stage = if (state.photos.isEmpty()) DoorScreenState.Stage.INTRO else DoorScreenState.Stage.REVIEW
                return@launch
            }
            if (outcomes.any { it !is com.usesense.sdk.upload.UploadOutcome.Success }) {
                state.notice = copy.failed(UploadCopy.PHOTO)
                state.stage = DoorScreenState.Stage.REVIEW
                return@launch
            }
            // Every photo is stored: the local copies go now (the tray keeps its thumbnails).
            held.forEach { FrontagePhoto.delete(it.file) }
            val photos = held.mapIndexed { i, p ->
                val stored = (outcomes[i] as com.usesense.sdk.upload.UploadOutcome.Success).value
                DoorPhotoCapture.Photo(stored.documentId, p.takenAtMs, doorBursts[p.file.path] ?: HaaBurst.encode(HaaBurst.newId(), emptyList()))
            }
            advanceDoor(state, DoorPhotoCapture.buildInputs(photos))
        }
    }

    /** Takes photo [index] again (the check refused it): only that photo goes; the others stay sent. */
    private fun retakeDoorPhoto(state: DoorScreenState, index: Int) {
        val p = state.photos.getOrNull(index) ?: return
        state.uploads?.drop(p.file)
        doorBursts.remove(p.file.path)
        state.photos.remove(p)
        FrontagePhoto.delete(p.file)
        state.notice = null
        state.stage = DoorScreenState.Stage.CAMERA
        startDoorPreviewBurst()
    }

    /** The camera could not be used: the step goes on with no photo and says why. */
    private fun continueDoorWithoutCamera(state: DoorScreenState) {
        val reason = state.cameraError ?: return
        state.stage = DoorScreenState.Stage.SENDING
        state.notice = null
        lifecycleScope.launch { advanceDoor(state, DoorPhotoCapture.buildInputs(emptyList(), reason)) }
    }

    /**
     * Advances the door step. When the response carries the server's vision
     * checks they are shown first (DR-16); with none, nothing is shown and
     * the run moves on.
     */
    private suspend fun advanceDoor(state: DoorScreenState, inputs: JSONObject) {
        val (next, body) = try {
            withContext(Dispatchers.IO) { client.advanceWithBody(inputs) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: FlowError) {
            if (doorState !== state) return
            if (HaaRefusal.isRefusal(e)) {
                // FS2: refused for this try. Read the run again and stay on the step if it still waits.
                val fresh = runCatching { withContext(Dispatchers.IO) { client.get() } }.getOrNull()
                if (fresh != null) view = fresh
                if (doorState !== state) return
                if (view?.pendingAction.address() is AddressAction.CaptureDoor) {
                    state.notice = HaaRefusal.doorText(e.serverCode)
                    state.stage = if (state.photos.isEmpty()) DoorScreenState.Stage.INTRO else DoorScreenState.Stage.REVIEW
                } else {
                    removeDoorChrome()
                    render()
                }
                return
            }
            if (e.code == Code.INVALID_INPUT || e.code == Code.NETWORK_UNAVAILABLE) {
                state.notice = if (e.code == Code.INVALID_INPUT) e.message else "We could not send the photos. Check your connection and try again."
                state.stage = if (state.photos.isEmpty()) DoorScreenState.Stage.INTRO else DoorScreenState.Stage.REVIEW
            } else {
                removeDoorChrome()
                reportError(e)
            }
            return
        } catch (e: Throwable) {
            if (doorState !== state) return
            state.notice = "We could not send the photos. Check your connection and try again."
            state.stage = if (state.photos.isEmpty()) DoorScreenState.Stage.INTRO else DoorScreenState.Stage.REVIEW
            return
        }
        view = next
        fieldErrors = emptyMap()
        invalidInputMessage = null
        if (doorState !== state) {
            render()
            return
        }
        val outcome = DoorPhotoCapture.decodeOutcome(body)
        if (outcome == null) {
            removeDoorChrome()
            render()
            return
        }
        val visions = state.photos.mapNotNull { state.uploads?.item(it.file)?.value?.vision }
        state.photos.forEach { doorBursts.remove(it.file.path); FrontagePhoto.delete(it.file) }
        state.uploads?.clear()
        state.photos.clear()
        state.resultText = DoorPhotoCapture.reviewText(outcome)
        state.seen = VisionCheck.seenLines(visions, addressCopy())
        // Taking them again only means something while the step is still waiting for photos.
        state.canRetake = outcome.retake && next.pendingAction.address() is AddressAction.CaptureDoor
        state.stage = DoorScreenState.Stage.RESULT
    }


    // ── Restored state (last, so every property above is initialised first) ──

    init {
        // What a recreated runner was in the middle of: the camera app writing
        // a photo, a photo not yet uploaded, and the step the person was on.
        frontageCaptureFile = savedInstanceState?.getString(STATE_CAPTURE_FILE)?.let { java.io.File(it) }
        pendingFrontage = savedInstanceState?.getString(STATE_PENDING_URI)?.let { uri ->
            PendingFrontage(Uri.parse(uri), savedInstanceState.getString(STATE_PENDING_METHOD) ?: CAPTURE_CAMERA)
        }
        restoredLocation = LocationFormSnapshot.fromBundle(savedInstanceState?.getBundle(STATE_LOCATION))
        restoredAddress = savedInstanceState?.getBundle(STATE_ADDRESS)
        // Capture files an earlier runner left behind (never the one in use:
        // it is minutes old at most).
        FrontagePhoto.clearStale(activity, keep = frontageCaptureFile)
        // ARCore may still be checking (UNKNOWN_CHECKING): ask again for up to 2 s, then announce the scan.
        if (DoorScan.provider() != null && DoorScan.CAPABILITY !in client.capabilities) {
            val app = applicationContext
            lifecycleScope.launch {
                val can = withContext(Dispatchers.IO) { runCatching { DoorScan.announceLater(app) }.getOrDefault(false) }
                if (can) host.refreshCapabilities()
            }
        }
    }

    companion object {
        /** How the subject supplied a photo, sent with the upload. */
        private const val CAPTURE_CAMERA = "camera"
        private const val CAPTURE_UPLOAD = "upload"

        private const val STATE_CAPTURE_FILE = "usesense.flows.frontage_capture_file"
        private const val STATE_PENDING_URI = "usesense.flows.frontage_pending_uri"
        private const val STATE_PENDING_METHOD = "usesense.flows.frontage_pending_method"
        private const val STATE_LOCATION = "usesense.flows.location"
        private const val STATE_ADDRESS = "usesense.flows.address"

        /** How long Continue waits for a stale fix to be taken again. */
        private const val SUBMIT_REFRESH_WAIT_MS = 10_000L

        /** How long Continue waits for a frontage photo still uploading (as iOS and web). */
        private const val FRONTAGE_SUBMIT_WAIT_MS = 10_000L
    }
}

/** A copy override, or the built-in text when it is null or blank. */
private fun text(value: String?, default: String): String = value?.takeIf { it.isNotBlank() } ?: default
