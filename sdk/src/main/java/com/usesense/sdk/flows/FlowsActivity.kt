package com.usesense.sdk.flows

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import androidx.core.view.setPadding
import androidx.lifecycle.lifecycleScope
import com.usesense.sdk.internal.BrandingResolver
import com.usesense.sdk.internal.ResolvedBranding
import com.usesense.sdk.SessionType
import com.usesense.sdk.UseSenseCallback
import com.usesense.sdk.BrandingConfig
import com.usesense.sdk.UseSense
import com.usesense.sdk.UseSenseConfig
import com.usesense.sdk.UseSenseEnvironment
import com.usesense.sdk.UseSenseError
import com.usesense.sdk.UseSenseResult
import com.usesense.sdk.flows.FlowError.Code
import com.usesense.sdk.signals.DeviceSignalCollector
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import com.usesense.sdk.ui.HostedPageActivity
import com.usesense.sdk.ui.compose.FlowAppearanceHost
import com.usesense.sdk.ui.compose.screens.DocumentConfirmScreen
import com.usesense.sdk.ui.compose.screens.DocumentPrimerScreen
import com.usesense.sdk.ui.compose.screens.DocumentTypeSelectScreen
import com.usesense.sdk.ui.compose.screens.FacePrimerScreen
import com.usesense.sdk.ui.compose.screens.FlowErrorScreen
import com.usesense.sdk.ui.compose.screens.FlowLoadingScreen
import com.usesense.sdk.ui.compose.screens.FlowResultKind
import com.usesense.sdk.ui.compose.screens.FlowResultScreen
import com.usesense.sdk.ui.compose.screens.FormScreen
import com.usesense.sdk.ui.compose.screens.FormState
import com.usesense.sdk.ui.compose.screens.IdNumberScreen
import com.usesense.sdk.ui.compose.screens.IdTypeOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Drives a Flow Run end to end. One state machine; one of four surfaces
 * rendered per parked action (face / document / form / consent). Mirrors the
 * iOS FlowsRunnerViewController and the web SDK's FlowRunner so subject UX is
 * identical across platforms.
 *
 * Face capture wiring lands in slice 5b-2: the existing UseSenseSession on
 * Android is currently `internal class`; opening a public injection seam is
 * the focused follow-up. Today the runner surfaces FlowError.UNSUPPORTED_ACTION
 * for face steps with a clear hint pointing at Sessions.
 */
internal class FlowsActivity : ComponentActivity() {
    private lateinit var options: RunFlowOptions
    private lateinit var callback: FlowsCallback
    private lateinit var client: FlowsClient

    private var view: FlowRunView? = null
    private lateinit var root: FrameLayout
    /** Branded full-screen loader (FlowLoadingScreen): between steps and during
     *  document upload. The message updates in place via loadingMessage. */
    private var loadingView: ComposeView? = null
    private val loadingMessage = mutableStateOf("Loading")
    private lateinit var content: LinearLayout
    private var facePrimerView: ComposeView? = null
    private var documentChromeView: ComposeView? = null
    private var documentConfirmView: ComposeView? = null
    private var formState: FormState? = null
    /** The step the form on screen belongs to (see formKeyFor). */
    private var formKey: String? = null
    private var formChromeView: ComposeView? = null
    private var idNumberChromeView: ComposeView? = null
    /** Full-screen end / unsupported-step screen, above every other surface. */
    private var statusView: ComposeView? = null
    private var finishedReporting = false

    /**
     * The unsupported_action error for the step on screen, delivered to the
     * host app once if the person leaves instead of retrying. Kinds already
     * logged, so a retry that returns the same step does not log again.
     */
    private var pendingUnsupportedError: FlowError? = null
    private val loggedUnsupportedKinds = mutableSetOf<String>()
    private val leaveUnsupportedStep = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            reportError(pendingUnsupportedError ?: FlowError(Code.UNSUPPORTED_ACTION, "Unsupported pending action"))
        }
    }
    /** Per-field server validation errors from the last advance(). Cleared on
     *  the next success so a recovered form does not show stale highlights. */
    private var fieldErrors: Map<String, String> = emptyMap()
    /** Has the info action's external URL been opened? Drives the primary CTA
     *  copy and the next tap's behaviour (advance vs. open). */
    private var infoOpenUrlPresented = false

    /** Nonce of the Device Trust step already posted, so it is sent once. */
    private var submittedDeviceNonce: String? = null

    /** Re-reads a run that has no pending action yet; bounded by FlowRunPoller. */
    private var pollJob: kotlinx.coroutines.Job? = null
    private var reloadedForDeviceNonce = false

    private val pickDocument = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            handlePickedDocument(result.data!!)
        } else {
            lifecycleScope.launch { cancelRun() }
        }
    }

    /** Result of the ML Kit Document Scanner (rear-camera capture, edge-detected
     *  and deskewed). The first scanned page is uploaded like a picked file. */
    private val scanDocument = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val uri = GmsDocumentScanningResult.fromActivityResultIntent(result.data)
                ?.pages?.firstOrNull()?.imageUri
            if (uri != null) confirmDocument(uri, CAPTURE_CAMERA) { launchDocumentScanner() } else lifecycleScope.launch { cancelRun() }
        } else {
            lifecycleScope.launch { cancelRun() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val opts = UseSenseFlows.pendingOptions
        val cb = UseSenseFlows.pendingCallback
        if (opts == null || cb == null) {
            // Activity was recreated after a process death without going through
            // UseSenseFlows.run again; safest to just finish silently.
            finish(); return
        }
        options = opts
        callback = cb
        client = FlowsClient(options.flowRunId, options.sdkToken, options.apiBaseUrl)
        client.capabilities = LocationCapture.runnerCapabilities(LocationFixer.permissionDeclared(this))

        installScaffold()
        onBackPressedDispatcher.addCallback(this, leaveUnsupportedStep)
        lifecycleScope.launch { refreshAndDrive() }
    }

    override fun onDestroy() {
        // Best-effort cleanup. If a successful result already fired, the
        // statics were cleared in reportSuccess/reportError; otherwise the host
        // app might re-launch with the same callback before they GC.
        locationFixer?.cancel()
        locationFixer = null
        super.onDestroy()
    }

    // ── White-label appearance ─────────────────────────────────────────────────

    /**
     * The merged FlowAppearance driving the runner theme, resolved fresh each
     * time a surface is rendered so it reflects the latest server branding.
     * Per field, highest first (BRAND-v1 section 2): the run options, then
     * `UseSense.initialize` (appearance, then its legacy primaryColor /
     * buttonRadius / fontFamily / logoUrl), then the dashboard (appearance, then
     * its flat primary_color / logo_url), then the built-in tokens.
     */
    private fun mergedAppearance(): FlowAppearance? = resolvedBranding().appearance

    /**
     * The run's branding resolved by the shared BrandingResolver (code over
     * dashboard, field by field; see docs/branding-precedence.md). "Code" here
     * is the per-launch run options (appearance, copy); the dashboard layer is
     * the run view's branding.
     */
    private fun resolvedBranding(): ResolvedBranding {
        val resolved = BrandingResolver.resolve(codeBranding(), view?.branding?.toServerBranding())
        brandingTrace = BrandingResolver.trace("flows", resolved, brandingTrace)
        return resolved
    }

    /**
     * The code layers: the run options over `UseSense.initialize` (BRAND-v1
     * section 2), so an integrator's init branding reaches the Flow too.
     */
    private fun codeBranding(): BrandingConfig = BrandingResolver.mergeCode(
        BrandingConfig(appearance = options.appearance, copy = options.copy),
        UseSense.currentConfig?.branding,
    ) ?: BrandingConfig()

    private var brandingTrace: String? = null

    /**
     * The org's name and logo for the Compose headers (same lockup as iOS
     * USBrandingHeader). Placement `none` hides them; no invented name.
     */
    private fun brandName(): String? = resolvedBranding().let { if (it.headerSuppressed) null else it.displayName.value }

    private fun brandLogo(): String? = resolvedBranding().let { if (it.headerSuppressed) null else it.logoUrl.value }

    /** Wrap a Compose surface in the resolved white-label appearance. */
    private fun ComposeView.themedContent(content: @Composable () -> Unit) {
        val appearance = mergedAppearance()
        setContent { FlowAppearanceHost(appearance) { content() } }
    }

    // ── White-label copy ────────────────────────────────────────────────────────

    /**
     * The merged FlowCopy driving the runner's subject-facing strings, resolved
     * fresh each time a surface is rendered so it reflects the latest server
     * branding. Per key, highest first: the run options, then
     * `UseSense.initialize`, then the dashboard (branding.copy), then built-in.
     */
    private fun mergedCopy(): FlowCopy? = resolvedBranding().copy

    // ── Driver ────────────────────────────────────────────────────────────────

    private suspend fun refreshAndDrive() {
        load()
        val v = view ?: return
        if (v.state == FlowRunState.PENDING && v.pendingAction == null) {
            advance(JSONObject())
        }
    }

    private suspend fun load() {
        showSpinner()
        try {
            val next = withContext(Dispatchers.IO) { client.get() }
            view = next
            render()
        } catch (e: FlowError) {
            reportError(e)
        } catch (e: Throwable) {
            reportError(FlowError(Code.UNKNOWN, e.message ?: "Unknown error"))
        }
    }

    private suspend fun advance(inputs: JSONObject) {
        showSpinner()
        try {
            val next = withContext(Dispatchers.IO) { client.advance(inputs) }
            view = next
            fieldErrors = emptyMap()
            render()
        } catch (e: FlowError) {
            if (e.code == Code.INVALID_INPUT) {
                // Inline per-field errors; do not terminate the run.
                fieldErrors = e.details
                render()
            } else {
                reportError(e)
            }
        } catch (e: Throwable) {
            reportError(FlowError(Code.UNKNOWN, e.message ?: "Unknown error"))
        }
    }

    private suspend fun cancelRun() {
        try {
            val next = withContext(Dispatchers.IO) { client.cancel() }
            view = next
            render()
        } catch (e: FlowError) {
            reportError(e)
        } catch (e: Throwable) {
            reportError(FlowError(Code.UNKNOWN, e.message ?: "Unknown error"))
        }
    }

    private fun render() {
        val v = view ?: return
        pollJob?.cancel()
        pollJob = null
        hideSpinner()
        removeStatusView()
        if (FlowRunSettlement.isAwaitingReview(v)) {
            // Held for a human reviewer: the person is done. Report now (once)
            // and keep the review end screen up until they close it.
            reportSuccess(FlowRunSettlement.resultFor(v), finishActivity = false)
            showReviewScreen()
            return
        }
        if (FlowRunSettlement.isSettled(v)) {
            reportSuccess(FlowRunSettlement.resultFor(v))
            return
        }
        val action = v.pendingAction
        if (action == null) {
            // Not terminal and nothing to do yet: a step is settling on the
            // server. This used to show a spinner and stop -- nothing re-read
            // the run, so the subject waited forever. Poll, bounded.
            showSpinner()
            pollUntilActionable()
            return
        }
        when (action) {
            is PendingAction.CaptureFace -> launchFaceCapture(action.toolId)
            is PendingAction.CaptureDevice -> runDeviceCheck(action)
            is PendingAction.CaptureDocument -> presentDocumentCapture(action)
            is PendingAction.CaptureForm -> installFormSurface(action.fields)
            is PendingAction.CaptureLocation -> installLocationSurface(action.spec)
            is PendingAction.CaptureIdNumber -> presentIdNumber(action.idTypes)
            is PendingAction.Info -> installInfoSurface(action.info)
            is PendingAction.RedirectToConsent -> launchConsent(action.consentUrl)
            // Unreachable (isAwaitingReview above), kept for an exhaustive when.
            is PendingAction.AwaitReview -> showReviewScreen()
            is PendingAction.Unsupported -> showUnsupportedStep(action)
        }
    }

    private fun pollUntilActionable() {
        pollJob = lifecycleScope.launch {
            try {
                val next = FlowRunPoller().pollUntil(
                    fetch = { withContext(Dispatchers.IO) { client.get() } },
                    isSettled = { FlowRunSettlement.isSettled(it) || it.pendingAction != null },
                )
                pollJob = null
                view = next
                render()
            } catch (e: CancellationException) {
                throw e
            } catch (e: FlowError) {
                reportError(e)
            } catch (e: Throwable) {
                reportError(FlowError(Code.UNKNOWN, e.message ?: "Unknown error"))
            }
        }
    }

    // ── End and unsupported-step screens ───────────────────────────────────────

    /**
     * The review end screen: the same copy keys and branding as a
     * MANUAL_REVIEW outcome. The reviewer's instructions are never shown.
     */
    private fun showReviewScreen() {
        val c = mergedCopy()
        val (title, body) = FlowRunSettlement.reviewScreenCopy(c)
        showStatusView {
            FlowResultScreen(
                kind = FlowResultKind.Review,
                continueText = text(c?.buttons?.continueLabel, "Done"),
                onContinue = { finish() },
                displayName = brandName(),
                logoUrl = brandLogo(),
                reviewTitle = title,
                reviewBody = body,
            )
        }
    }

    /**
     * A step this SDK version cannot show: a retry screen (which re-reads the
     * run) instead of nothing. unsupported_action is logged once per kind and
     * delivered to the host app once, if the person leaves rather than retries.
     */
    private fun showUnsupportedStep(action: PendingAction.Unsupported) {
        val error = FlowError(Code.UNSUPPORTED_ACTION, action.reason)
        if (loggedUnsupportedKinds.add(action.kind)) Log.w(TAG, error.toString())
        val (title, body, retry) = FlowRunSettlement.unsupportedStepCopy(mergedCopy())
        showStatusView {
            FlowErrorScreen(
                message = body,
                title = title,
                retryText = retry,
                onRetry = {
                    removeStatusView()
                    lifecycleScope.launch { load() }
                },
                displayName = brandName(),
                logoUrl = brandLogo(),
            )
        }
        // After showStatusView, which clears the previous screen's state.
        pendingUnsupportedError = error
        leaveUnsupportedStep.isEnabled = true
    }

    private fun showStatusView(screen: @Composable () -> Unit) {
        removeStatusView()
        val status = ComposeView(this).apply { themedContent(screen) }
        statusView = status
        root.addView(
            status,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    private fun removeStatusView() {
        statusView?.let { root.removeView(it) }
        statusView = null
        pendingUnsupportedError = null
        leaveUnsupportedStep.isEnabled = false
    }

    // ── Surfaces ──────────────────────────────────────────────────────────────

    /** Per-field binding holding the read function + error label so a 422
     *  invalid_input response can flip the matching error visible without
     *  rebuilding the form. */
    private data class FieldBinding(val read: () -> Any, val errorLabel: TextView)

    // ── Location surface (address ladder rung 0) ─────────────────────────────

    private var locationSpec: LocationCaptureSpec? = null
    private var locationFix: LocationFix? = null
    private var locationFixer: LocationFixer? = null
    /** The uploaded frontage photo, if the subject provided one. */
    private var frontageDocumentId: String? = null

    /** The file the camera app is writing the frontage photo into. */
    private var frontageCaptureFile: java.io.File? = null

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
        val file = frontageCaptureFile
        frontageCaptureFile = null
        if (FrontagePhoto.wasCaptured(saved, file)) {
            uploadFrontagePhoto(Uri.fromFile(file), CAPTURE_CAMERA)
        } else {
            // Backing out leaves the form exactly as it was. The subject continues.
            FrontagePhoto.clear(this)
        }
    }

    /** The gallery fallback, for a device with no camera app or a refused camera. */
    private val pickFrontagePhoto = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
        if (uri != null) uploadFrontagePhoto(uri, CAPTURE_UPLOAD)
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

    /**
     * What the person answered, read from the permissions themselves once the
     * prompt has returned. Choosing "Approximate" grants coarse and refuses
     * fine: that is a grant. With neither granted, the system saying it has no
     * rationale to show means it will not prompt again (the person chose
     * "Don't allow" twice, or dismissed the prompt on Android 11 and up), so
     * the only way left is Settings.
     */
    private fun locationGrantAfterPrompt(): LocationGrant {
        val fine = android.Manifest.permission.ACCESS_FINE_LOCATION
        val coarse = android.Manifest.permission.ACCESS_COARSE_LOCATION
        fun granted(p: String) =
            androidx.core.content.ContextCompat.checkSelfPermission(this, p) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        return LocationPermissions.grant(
            fineGranted = granted(fine),
            coarseGranted = granted(coarse),
            canAskAgain = shouldShowRequestPermissionRationale(fine) || shouldShowRequestPermissionRationale(coarse),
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

    private fun askForLocation() {
        requestLocationPermission.launch(
            arrayOf(
                android.Manifest.permission.ACCESS_FINE_LOCATION,
                android.Manifest.permission.ACCESS_COARSE_LOCATION,
            )
        )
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
            LocationAction.RETRY -> startLocationAcquisition()
        }
    }

    override fun onResume() {
        super.onResume()
        // Back from Settings: if the permission is there now, take the burst.
        if (awaitingLocationSettings && locationSpec != null) {
            awaitingLocationSettings = false
            if (LocationFixer(this).currentGrant().canLocate) startLocationAcquisition()
        }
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
        val key = formKeyFor("location")
        val existing = formState
        if (existing != null && formKey == key) {
            // Re-render after a server invalid_input on this same step.
            existing.errors.clear()
            existing.errors.putAll(fieldErrors)
            existing.isBusy = false
            return
        }
        // A form left by the step before this one: it is not ours to reuse.
        removeFormChrome()
        locationSpec = spec

        val state = FormState(spec.descriptorFields, fieldErrors)
        // Offered, never required. The continue button is not held by it.
        if (spec.requireFrontagePhoto) {
            state.secondaryAction = FormState.SecondaryAction(
                title = "Add a photo of the building",
                hint = "Optional. Helps us recognise the place later.",
            ) { launchFrontagePicker() }
        }
        formState = state
        formKey = key
        val c = mergedCopy()
        val defaultTitle = if (spec.descriptorFields.isEmpty()) "Confirm where you are" else "Where do you live?"
        val view = ComposeView(this).apply {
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

        if (LocationFixer(this).currentGrant().canLocate) {
            startLocationAcquisition()
        } else {
            showLocationState(null, LocationCaptureState.RATIONALE)
        }
    }

    /** Takes a fresh burst. The best fix so far stays until a new one arrives. */
    private fun startLocationAcquisition() {
        val spec = locationSpec ?: return
        locationFixer?.cancel()
        val fixer = LocationFixer(this)
        locationFixer = fixer
        if (locationFix == null) showLocationState(null, LocationCaptureState.ACQUIRING)
        fixer.start(spec.maxWaitMs, spec.accuracyTargetM) { fix, state ->
            // A late callback from a burst that was replaced or torn down.
            if (locationFixer !== fixer) return@start
            // A second burst that found nothing does not erase the first one's fix.
            if (fix != null || locationFix == null) {
                locationFix = fix
                showLocationState(fix, state)
            }
        }
    }

    private fun showLocationState(fix: LocationFix?, state: LocationCaptureState) {
        val form = formState ?: return
        form.statusLine = LocationCapture.statusText(state, fix?.accuracyM)
        form.statusIsGood = state == LocationCaptureState.READY || state == LocationCaptureState.APPROXIMATE
        val canAskPrecise = !preciseUpgradeOffered && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S
        form.statusAction = LocationCapture.actionFor(state, canAskPrecise)?.let { action ->
            FormState.SecondaryAction(title = action.label) { performLocationAction(action) }
        }
    }

    /** Stops the burst and forgets the step's location state. */
    private fun clearLocationState() {
        locationFixer?.cancel()
        locationFixer = null
        locationSpec = null
        locationFix = null
        frontageDocumentId = null
        awaitingLocationSettings = false
        preciseUpgradeOffered = false
    }

    /**
     * Identifies the step a form surface belongs to, so a re-render of the
     * same step refreshes it in place while a different step gets its own.
     */
    private fun formKeyFor(kind: String): String = "$kind:${view?.cursorStepId}"

    /** Camera first, since the subject is photographing the dwelling. */
    private fun launchFrontagePicker() {
        val camera = android.Manifest.permission.CAMERA
        val declared = runCatching {
            packageManager.getPackageInfo(packageName, android.content.pm.PackageManager.GET_PERMISSIONS)
                .requestedPermissions?.contains(camera)
        }.getOrNull() ?: false
        val source = FrontagePhoto.source(
            hasCameraApp = Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE).resolveActivity(packageManager) != null,
            cameraDeclared = declared,
            cameraGranted = androidx.core.content.ContextCompat.checkSelfPermission(this, camera) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED,
        )
        when (source) {
            FrontagePhoto.Source.CAMERA -> launchFrontageCamera()
            FrontagePhoto.Source.ASK_CAMERA_PERMISSION -> requestCameraForFrontage.launch(camera)
            FrontagePhoto.Source.GALLERY -> launchFrontageGallery()
        }
    }

    /** Hands the camera app a file to write the photo into. */
    private fun launchFrontageCamera() {
        val launched = runCatching {
            val file = FrontagePhoto.newCaptureFile(this)
            frontageCaptureFile = file
            takeFrontagePhoto.launch(FrontagePhoto.uriFor(this, file))
        }
        if (launched.isFailure) {
            // No camera app after all, or it refused the launch.
            frontageCaptureFile = null
            FrontagePhoto.clear(this)
            launchFrontageGallery()
        }
    }

    private fun launchFrontageGallery() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "image/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        runCatching { pickFrontagePhoto.launch(intent) }
            .onFailure { showFrontageAction("Add a photo of the building", "No camera or gallery available. You can continue without a photo.") }
    }

    /** The photo row under the status line. It never gates the continue button. */
    private fun showFrontageAction(title: String, hint: String?) {
        formState?.secondaryAction = FormState.SecondaryAction(title = title, hint = hint) { launchFrontagePicker() }
    }

    /**
     * Uploads a frontage photo and records its id for the pending submit.
     *
     * Every failure path leaves the subject able to continue. A photo that
     * will not upload is one piece of evidence lighter, never a failed step:
     * failing here would throw away a completed position capture to protect a
     * supporting artefact.
     */
    private fun uploadFrontagePhoto(uri: Uri, captureMethod: String) {
        val form = formState ?: return
        showFrontageAction("Adding your photo…", null)
        lifecycleScope.launch {
            val documentId = try {
                val upload = withContext(Dispatchers.IO) { FrontagePhoto.prepareUpload(this@FlowsActivity, uri) }
                val response = withContext(Dispatchers.IO) {
                    client.uploadDocument(
                        data = Base64.encodeToString(upload.bytes, Base64.NO_WRAP),
                        mimeType = upload.mimeType,
                        side = "single",
                        documentType = "frontage",
                        captureMethod = captureMethod,
                    )
                }
                response.documentId.takeIf { response.status != "failed" }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            } finally {
                // The capture file is only needed until the upload returns.
                withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) { FrontagePhoto.clear(this@FlowsActivity) }
            }
            // The step moved on while the photo was uploading.
            if (formState !== form) return@launch
            if (documentId != null) {
                frontageDocumentId = documentId
                showFrontageAction("Photo added", "Tap to take it again.")
            } else {
                showFrontageAction("Add a photo of the building", "That photo did not upload. You can continue without it, or try again.")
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
            return
        }
        state.errors.clear()
        state.isBusy = true

        // Whatever the position state is at this moment is what we send. We do
        // not wait for a pending fix: the subject has decided they are ready,
        // and holding them for the location provider is the blocking behaviour
        // this surface exists to avoid. A fix that arrives later simply misses
        // this submit, and the record can be upgraded afterwards.
        val inputs = LocationCapture.encodeInputs(locationFix, descriptors, spec.rung, frontageDocumentId)

        lifecycleScope.launch {
            advance(inputs)
            // The next step already put up its own form: nothing left to do.
            if (formState !== state) return@launch
            if (view?.pendingAction is PendingAction.CaptureLocation) {
                state.isBusy = false
            } else {
                removeFormChrome()
            }
        }
    }

    private fun installFormSurface(fields: List<FormField>) {
        // Re-render after a server invalid_input: refresh the existing form's
        // errors instead of re-overlaying (keeps the subject's input).
        val key = formKeyFor("form")
        val existing = formState
        if (existing != null && formKey == key) {
            existing.errors.clear()
            existing.errors.putAll(fieldErrors)
            existing.isBusy = false
            return
        }
        // A form left by the step before this one (a location step, or
        // another form): it is not ours to reuse.
        removeFormChrome()
        val state = FormState(fields, fieldErrors)
        formState = state
        formKey = key
        val c = mergedCopy()
        val view = ComposeView(this).apply {
            themedContent {
                FormScreen(
                    state = state,
                    onContinue = { submitForm() },
                    title = text(c?.form?.title, "A few details"),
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
    }

    private fun submitForm() {
        val state = formState ?: return
        // Client-side echo of the server validation; the server stays authoritative.
        val clientErrors = LinkedHashMap<String, String>()
        val values = JSONObject()
        for (field in state.fields) {
            val raw = state.raw(field)
            val err = validate(field, raw)
            if (err != null) clientErrors[field.key] = err else values.put(field.key, coerce(field, raw))
        }
        if (clientErrors.isNotEmpty()) {
            state.errors.clear()
            state.errors.putAll(clientErrors)
            return
        }
        state.errors.clear()
        state.isBusy = true
        lifecycleScope.launch {
            advance(values)
            // The next step already put up its own form: nothing left to do.
            if (formState !== state) return@launch
            // Still parked on a form -> server rejected (errors refreshed via the
            // re-render guard); otherwise the run moved on, so remove the overlay.
            if (view?.pendingAction is PendingAction.CaptureForm) {
                state.isBusy = false
            } else {
                removeFormChrome()
            }
        }
    }

    private fun presentIdNumber(idTypes: List<IdTypeSpec>) {
        val options = idTypes.map {
            IdTypeOption(
                value = it.value,
                label = it.label,
                hint = it.hint,
                field = it.field,
                maxLength = it.maxLength,
                numeric = it.numeric,
            )
        }
        val c = mergedCopy()
        val view = ComposeView(this).apply {
            themedContent {
                IdNumberScreen(
                    displayName = brandName(),
                    logoUrl = brandLogo(),
                    idTypes = options,
                    onSubmit = { idType, field, value ->
                        removeIdNumberChrome()
                        // Mirror the hosted page: advance({ id_type, [field]: value }).
                        val inputs = JSONObject().put("id_type", idType).put(field, value)
                        lifecycleScope.launch { advance(inputs) }
                    },
                    title = text(c?.idNumber?.title, "Select an option"),
                    body = text(c?.idNumber?.body, "Choose the type of ID to validate."),
                    continueText = text(c?.buttons?.continueLabel, "Continue"),
                )
            }
        }
        idNumberChromeView = view
        root.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    private fun removeIdNumberChrome() {
        idNumberChromeView?.let { root.removeView(it) }
        idNumberChromeView = null
    }

    private fun removeFormChrome() {
        formChromeView?.let { root.removeView(it) }
        formChromeView = null
        formState = null
        formKey = null
        clearLocationState()
    }

    private fun addFieldRow(field: FormField, serverError: String?): FieldBinding {
        val labelText = (field.label ?: humanise(field.key)) + if (field.required) " *" else ""
        val label = TextView(this).apply {
            text = labelText
            textSize = 14f
            setPadding(0, 12, 0, 4)
        }
        content.addView(label)

        val read: () -> Any
        when (field.type) {
            FormFieldType.SELECT, FormFieldType.COUNTRY -> {
                val items: List<Pair<String, String>> = if (field.type == FormFieldType.COUNTRY)
                    (field.allowedCountries ?: emptyList()).map { it to it }
                else
                    (field.options ?: emptyList()).map { it.value to it.label }
                val labels = listOf(field.placeholder ?: "Select…") + items.map { it.second }
                val spinner = Spinner(this).apply {
                    adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, labels)
                }
                content.addView(spinner)
                val values = listOf("") + items.map { it.first }
                (field.initial as? String)?.let { init ->
                    val idx = items.indexOfFirst { it.first == init }
                    if (idx >= 0) spinner.setSelection(idx + 1)
                }
                read = { values.getOrElse(spinner.selectedItemPosition) { "" } }
            }
            FormFieldType.CHECKBOX -> {
                val cb = CheckBox(this).apply {
                    text = field.hint ?: ""
                    isChecked = (field.initial as? Boolean) ?: false
                }
                content.addView(cb)
                read = { cb.isChecked }
            }
            else -> {
                val edit = EditText(this).apply {
                    inputType = when (field.type) {
                        FormFieldType.EMAIL  -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                        FormFieldType.TEL    -> InputType.TYPE_CLASS_PHONE
                        FormFieldType.NUMBER -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
                        FormFieldType.DATE   -> InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_DATE
                        else                 -> InputType.TYPE_CLASS_TEXT
                    }
                    hint = field.placeholder ?: ""
                    (field.initial as? String)?.let { setText(it) }
                    field.validators?.maxLength?.let { max ->
                        filters = arrayOf(android.text.InputFilter.LengthFilter(max))
                    }
                }
                content.addView(edit)
                read = { edit.text.toString() }
            }
        }

        if (!field.hint.isNullOrEmpty() && field.type != FormFieldType.CHECKBOX) {
            content.addView(TextView(this).apply {
                text = field.hint
                textSize = 12f
                setPadding(0, 4, 0, 0)
                setTextColor(Color.parseColor("#888888"))
            })
        }

        val errorLabel = TextView(this).apply {
            textSize = 12f
            setPadding(0, 4, 0, 0)
            setTextColor(Color.parseColor("#DC2626"))
            text = serverError ?: ""
            visibility = if (serverError != null) View.VISIBLE else View.GONE
        }
        content.addView(errorLabel)
        return FieldBinding(read, errorLabel)
    }

    private fun validate(field: FormField, raw: Any): String? {
        val v = field.validators
        val isBlank = (raw as? String)?.trim().isNullOrEmpty()
        if (isBlank) return if (field.required) "${field.label ?: humanise(field.key)} is required" else null
        val s = raw as? String
        if (s != null && v != null) {
            v.pattern?.let { pattern ->
                try {
                    if (!Regex(pattern).containsMatchIn(s)) {
                        return v.errorMessage ?: "${field.label ?: humanise(field.key)} is not in the expected format"
                    }
                } catch (_: Throwable) { /* trust server on bad pattern */ }
            }
            v.minLength?.let { if (s.length < it) return v.errorMessage ?: "Must be at least $it characters" }
            v.maxLength?.let { if (s.length > it) return v.errorMessage ?: "Must be at most $it characters" }
        }
        if (field.type == FormFieldType.NUMBER && s != null) {
            val n = s.toDoubleOrNull()
                ?: return v?.errorMessage ?: "${field.label ?: humanise(field.key)} must be a number"
            v?.minNumber?.let { if (n < it) return v.errorMessage ?: "Must be at least $it" }
            v?.maxNumber?.let { if (n > it) return v.errorMessage ?: "Must be at most $it" }
        }
        if (field.type == FormFieldType.DATE && s != null) {
            v?.minString?.let { if (s < it) return v.errorMessage ?: "Must be on or after $it" }
            v?.maxString?.let { if (s > it) return v.errorMessage ?: "Must be on or before $it" }
        }
        return null
    }

    private fun coerce(field: FormField, raw: Any): Any = when (field.type) {
        FormFieldType.CHECKBOX -> (raw as? Boolean) ?: false
        FormFieldType.NUMBER -> (raw as? String)?.toDoubleOrNull() ?: raw
        else -> raw
    }

    private fun installInfoSurface(info: InfoAction) {
        content.removeAllViews()
        val title = TextView(this).apply {
            text = info.title
            textSize = 22f
            setPadding(0, 0, 0, 12)
        }
        content.addView(title)
        if (!info.body.isNullOrEmpty()) {
            content.addView(TextView(this).apply {
                text = info.body
                textSize = 14f
                setPadding(0, 0, 0, 16)
                setTextColor(Color.parseColor("#555555"))
            })
        }
        for (b in info.bullets) {
            content.addView(TextView(this).apply {
                text = "${bulletGlyph(b.icon)}   ${b.text}"
                textSize = 14f
                setPadding(0, 8, 0, 0)
            })
        }
        val primaryLabel = if (infoOpenUrlPresented && info.primary.openUrl != null) "I'm back, continue" else info.primary.label
        val primaryBtn = Button(this).apply {
            text = primaryLabel
            setPadding(24, 16, 24, 16)
            setOnClickListener {
                // Open the external URL via ACTION_VIEW first; the next tap
                // advances. Custom Tabs would be smoother but adds a dep —
                // keep the SDK dependency-light for v1.
                val url = info.primary.openUrl
                if (url != null && !infoOpenUrlPresented) {
                    infoOpenUrlPresented = true
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    // Refresh the button copy when the subject returns.
                    text = "I'm back, continue"
                    return@setOnClickListener
                }
                infoOpenUrlPresented = false
                lifecycleScope.launch { advance(JSONObject()) }
            }
        }
        content.addView(primaryBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = 24 })
        info.secondary?.let { secondary ->
            content.addView(Button(this).apply {
                text = secondary.label
                setPadding(24, 16, 24, 16)
                setOnClickListener {
                    when (secondary.action) {
                        InfoSecondaryCta.Action.CANCEL -> lifecycleScope.launch { cancelRun() }
                        InfoSecondaryCta.Action.ADVANCE -> lifecycleScope.launch { advance(JSONObject()) }
                    }
                }
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = 12 })
        }
    }

    private fun bulletGlyph(icon: InfoBulletIcon?): String = when (icon) {
        // Single-char glyphs keep the SDK icon-library-free. Unknown icons fall
        // back to the default info dot per the contract — never block.
        InfoBulletIcon.CHECK -> "✓"
        InfoBulletIcon.SHIELD -> "⛨"
        InfoBulletIcon.CAMERA -> "📷"
        InfoBulletIcon.WARNING -> "!"
        InfoBulletIcon.INFO, null -> "i"
    }

    /**
     * Initialise a session via /init-session, then launch HostedPageActivity
     * with the pre-minted credentials. On success the bridged callback runs
     * on the main thread (HostedPageActivity itself dispatches that way),
     * extracts sessionId + identityId from UseSenseResult, and advances.
     *
     * Cancellation closes the capture and cancels the run (cancel webhook
     * fires server-side so the customer's backend sees a definite end).
     */
    /**
     * Device Trust with no camera: nothing to show the subject but a short
     * "checking" state. Collect the device's signals and post them with the
     * step's nonce. A stale nonce or an already-settled step re-reads the run.
     * Keyed on the nonce so a re-render never posts the same step twice.
     */
    private fun runDeviceCheck(action: PendingAction.CaptureDevice) {
        showSpinner("Checking your device")
        val nonce = action.nonce
        if (nonce == null) {
            // The server mints the nonce for a client that declared
            // device_signals_v1: re-read once to pick it up, then fail clearly.
            when (DeviceTrustSignals.onMissingNonce(reloadedForDeviceNonce)) {
                DeviceTrustSignals.MissingNonce.RELOAD -> {
                    reloadedForDeviceNonce = true
                    lifecycleScope.launch { load() }
                }
                DeviceTrustSignals.MissingNonce.FAIL ->
                    reportError(FlowError(Code.UNKNOWN, DeviceTrustSignals.MISSING_NONCE_MESSAGE))
            }
            return
        }
        if (submittedDeviceNonce == nonce) return
        submittedDeviceNonce = nonce
        lifecycleScope.launch {
            try {
                val next =
                    withContext(Dispatchers.IO) {
                        client.submitDeviceSignals(nonce, collectDeviceSignals(nonce))
                    }
                view = next
                render()
            } catch (e: FlowError) {
                if (DeviceTrustSignals.needsReload(e.serverCode)) load() else reportError(e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                reportError(FlowError(Code.UNKNOWN, e.message ?: "Device check failed"))
            }
        }
    }

    /**
     * The same channel_integrity a face upload carries, minus the capture-only
     * fields. The Play Integrity request is bounded by
     * PlayIntegrityManager.TOKEN_TIMEOUT_MS and best-effort: no token just means
     * the server scores without attestation, never a stuck step.
     */
    private suspend fun collectDeviceSignals(nonce: String): JSONObject {
        val collector = DeviceSignalCollector(applicationContext, UseSenseConfig.DEFAULT_GOOGLE_CLOUD_PROJECT_NUMBER)
        try {
            try {
                collector.requestPlayIntegrityToken(nonce)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Best-effort, as on the face path.
            }
            val telemetry = runCatching { collector.collectDeviceTelemetry() }.getOrNull()
            return DeviceTrustSignals.build(collector.collectSignals(), telemetry)
        } finally {
            collector.release()
        }
    }

    /**
     * The face init-session device binding: the fingerprint signals from the
     * same collector the Device Trust step uses, without the Play Integrity
     * request. Capped at BINDING_TIMEOUT_MS; a slow or failing collection
     * sends none.
     */
    private suspend fun collectDeviceBinding(): JSONObject? =
        withTimeoutOrNull(DeviceTrustSignals.BINDING_TIMEOUT_MS) {
            val collector = DeviceSignalCollector(applicationContext, UseSenseConfig.DEFAULT_GOOGLE_CLOUD_PROJECT_NUMBER)
            try {
                DeviceTrustSignals.deviceBinding(collector.collectSignals())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } finally {
                collector.release()
            }
        }

    private fun launchFaceCapture(toolId: String?) {
        // Hosted parity: show the face primer first ("Take a selfie" + the do's),
        // then mint the capture session on the CTA and hand off to the existing
        // capture UI. The CTA shows progress while init-session is in flight.
        val busy = mutableStateOf(false)
        val c = mergedCopy()
        val primer = ComposeView(this).apply {
            themedContent {
                FacePrimerScreen(
                    displayName = brandName(),
                    logoUrl = brandLogo(),
                    onStart = {
                        busy.value = true
                        beginFaceCapture(toolId)
                    },
                    isBusy = busy.value,
                    title = text(c?.face?.title, "Take a selfie"),
                    body = text(c?.face?.body, "A quick, secure face scan confirms you're a real, live person."),
                    startText = text(c?.face?.start, "Start face scan"),
                )
            }
        }
        facePrimerView = primer
        root.addView(
            primer,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    private fun removeFacePrimer() {
        facePrimerView?.let { root.removeView(it) }
        facePrimerView = null
    }

    private fun beginFaceCapture(toolId: String?) {
        lifecycleScope.launch {
            try {
                // Same-device proof for a Device Trust check earlier in the run (never blocks).
                val binding = withContext(Dispatchers.IO) { collectDeviceBinding() }
                val response = withContext(Dispatchers.IO) { client.initSession(toolId, binding) }
                // No version segment here: every path in UseSenseApiService
                // carries its own. Appending "/v1" produced `/v1/v1/...`,
                // which the server rejected before reading the request body --
                // and a megabyte signals upload turned that rejection into a
                // silent hang on "Finalizing Enrollment".
                val endpoint = options.apiBaseUrl.trimEnd('/')
                // Placeholder apiKey: every downstream call from the capture
                // engine authenticates with the session token / nonce set by
                // injectHostedSessionData; the api key is never read.
                //
                // Hand the resolved white-label down with it. The runner themes
                // its own screens from mergedAppearance(), but the capture
                // engine it launches is a separate Activity that resolves
                // branding from its config -- and it was being handed none, so
                // it fell back to the built-in default. A subject saw the org's
                // colour on the step primer and default blue on the consent,
                // loading and capture screens either side of it.
                //
                // primaryColor is set as well as appearance because the capture
                // screens tint from the flat EffectiveBranding field, while the
                // Compose surfaces read the appearance; passing only one leaves
                // half the screens unbranded.
                // The capture screen resolves its own branding with the same
                // resolver: the run options as code, the run view's branding as
                // the dashboard layer, so every field keeps its true source.
                // The integrator's UseSense.initialize config (guided capture,
                // result screens, classifier and so on) carries over; only the
                // credentials are the Flow's (BRAND-v1 6). Environment stays
                // AUTO: the Flow's session decides it, as before.
                val config = (UseSense.currentConfig ?: UseSenseConfig(apiKey = "flow_runner")).copy(
                    apiKey = "flow_runner",
                    environment = UseSenseEnvironment.AUTO,
                    baseUrl = endpoint,
                    branding = codeBranding(),
                    // Inside a Flow the step's own verdict is not the person's
                    // result: the Flow routes on it and ends on its own screen.
                    // Showing the capture's end page first said "We couldn't
                    // verify you", then "Under review" (A03, 2026-11-21). Web
                    // already skips it; the Flow's end screen is the only one.
                    showResultScreens = false,
                )
                val bridge = object : UseSenseCallback {
                    override fun onSuccess(result: UseSenseResult) {
                        val inputs = JSONObject().put("sessionId", result.sessionId)
                        result.identityId?.let { inputs.put("identityId", it) }
                        lifecycleScope.launch { advance(inputs) }
                    }

                    override fun onError(error: UseSenseError) {
                        reportError(FlowError(
                            faceErrorCode(error),
                            error.message ?: text(mergedCopy()?.errors?.providerUnavailable, "Face capture failed"),
                            error.serverCode,
                        ))
                    }

                    override fun onCancelled() {
                        lifecycleScope.launch { cancelRun() }
                    }
                }
                // "Try again" on the capture screen needs a clean session, not
                // the consumed one: it re-runs init-session for this step.
                val runClient = client
                val refreshSession: suspend () -> com.usesense.sdk.api.models.CreateSessionResponse = {
                    withContext(Dispatchers.IO) { runClient.initSession(toolId, collectDeviceBinding()) }
                }
                HostedPageActivity.startWithPrebuiltSession(
                    context = this@FlowsActivity,
                    config = config,
                    serverBranding = view?.branding?.toServerBranding(),
                    response = response,
                    sessionType = SessionType.ENROLLMENT,
                    callback = bridge,
                    refreshSession = refreshSession,
                )
                removeFacePrimer()
            } catch (e: FlowError) {
                removeFacePrimer()
                reportError(e)
            } catch (e: Throwable) {
                removeFacePrimer()
                reportError(FlowError(Code.UNKNOWN, e.message ?: "Unknown error"))
            }
        }
    }

    /** Offer the subject every method the operator allows. Default is both:
     *  rear-camera scan (ML Kit) and file upload. */
    private fun presentDocumentCapture(action: PendingAction.CaptureDocument) {
        val methods = action.captureMethods
        val canScan = methods.isEmpty() || methods.contains("camera")
        val canUpload = methods.isEmpty() || methods.contains("upload")
        val c = mergedCopy()

        fun showPrimer(docType: String?) {
            val primer = ComposeView(this).apply {
                themedContent {
                    DocumentPrimerScreen(
                        onPrimary = {
                            removeDocumentChrome()
                            if (canScan) launchDocumentScanner() else launchDocumentPicker()
                        },
                        documentType = docType,
                        categoryLabel = documentCategoryLabel(action.category),
                        issuingCountries = action.issuingCountries,
                        allowCamera = canScan,
                        allowUpload = canUpload,
                        onSecondary = if (canScan && canUpload) {
                            { removeDocumentChrome(); launchDocumentPicker() }
                        } else {
                            null
                        },
                        // primerTitle is optional: null keeps the computed
                        // "Get your <type> ready" default in the screen.
                        title = c?.document?.primerTitle?.takeIf { it.isNotBlank() },
                        body = text(c?.document?.primerBody, "We'll capture it and check it's clear and readable."),
                        scanText = text(c?.buttons?.scan, "Take a photo"),
                        uploadText = text(c?.buttons?.upload, "Upload a file"),
                        uploadInsteadText = text(c?.buttons?.uploadInstead, "Upload a file instead"),
                    )
                }
            }
            replaceDocumentChrome(primer)
        }

        if (action.documentTypes.isNotEmpty()) {
            val typeView = ComposeView(this).apply {
                themedContent {
                    DocumentTypeSelectScreen(
                        displayName = brandName(),
                        logoUrl = brandLogo(),
                        documentTypes = action.documentTypes,
                        onContinue = { selected -> showPrimer(selected) },
                        title = text(c?.document?.selectTitle, "Pick a document"),
                        body = text(c?.document?.selectBody, "Choose a document to verify your identity. We don't accept scans or copies."),
                        continueText = text(c?.buttons?.continueLabel, "Continue"),
                    )
                }
            }
            replaceDocumentChrome(typeView)
        } else {
            showPrimer(null)
        }
    }

    /** Hosted parity: the document chrome (type chooser + primer) is shown as a
     *  Compose overlay; the primer's CTAs are the method choice, then the existing
     *  ML Kit scan / file picker runs. */
    private fun replaceDocumentChrome(view: ComposeView) {
        removeDocumentChrome()
        documentChromeView = view
        root.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    private fun removeDocumentChrome() {
        documentChromeView?.let { root.removeView(it) }
        documentChromeView = null
    }

    private fun documentCategoryLabel(category: String): String = when (category) {
        "identity" -> "identity document"
        "proof_of_address" -> "proof of address"
        "organisation_doc" -> "organisation document"
        "tax_doc" -> "tax document"
        "invoice" -> "invoice"
        else -> "document"
    }

    /** Rear-camera document scan via ML Kit (edge detect, deskew, glare/finger
     *  detection). Falls back to the file picker if the scanner is unavailable. */
    private fun launchDocumentScanner() {
        val options = GmsDocumentScannerOptions.Builder()
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .setPageLimit(1)
            .setGalleryImportAllowed(false)
            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
            .build()
        GmsDocumentScanning.getClient(options)
            .getStartScanIntent(this)
            .addOnSuccessListener { intentSender ->
                scanDocument.launch(IntentSenderRequest.Builder(intentSender).build())
            }
            .addOnFailureListener {
                // Scanner unavailable (e.g. no Play Services): fall back to upload.
                launchDocumentPicker()
            }
    }

    private fun launchDocumentPicker() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "image/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        pickDocument.launch(Intent.createChooser(intent, "Choose a document"))
    }

    private fun handlePickedDocument(data: Intent) {
        val uri = data.data ?: return
        confirmDocument(uri, CAPTURE_UPLOAD) { launchDocumentPicker() }
    }

    /** Hosted parity: confirm the captured document (preview + Use / Retake)
     *  before uploading. Falls back to a direct upload if the preview can't be
     *  decoded. */
    private fun confirmDocument(uri: Uri, captureMethod: String, retake: () -> Unit) {
        val bitmap = try {
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
        } catch (e: Throwable) {
            null
        }
        if (bitmap == null) {
            uploadDocumentUri(uri, captureMethod)
            return
        }
        val c = mergedCopy()
        val confirmView = ComposeView(this).apply {
            themedContent {
                DocumentConfirmScreen(
                    bitmap = bitmap,
                    onUse = { removeDocumentConfirm(); uploadDocumentUri(uri, captureMethod) },
                    onRetake = { removeDocumentConfirm(); retake() },
                    onUploadInstead = { removeDocumentConfirm(); launchDocumentPicker() },
                    title = text(c?.document?.confirmTitle, "Check your document is clear"),
                    retakeText = text(c?.buttons?.retake, "Retake"),
                    useThisPhotoText = text(c?.buttons?.useThisPhoto, "Use this photo"),
                    uploadInsteadText = text(c?.buttons?.uploadInstead, "Upload a different file"),
                    checkingQualityText = text(c?.loading?.checkingQuality, "Checking image quality…"),
                )
            }
        }
        documentConfirmView = confirmView
        root.addView(
            confirmView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    private fun removeDocumentConfirm() {
        documentConfirmView?.let { root.removeView(it) }
        documentConfirmView = null
    }

    /** Upload a document (picked or scanned) and advance the run. */
    private fun uploadDocumentUri(uri: Uri, captureMethod: String) {
        // Branded upload loader (mirrors the hosted page + iOS) so the subject
        // sees progress instead of a bare spinner during the POST.
        val c = mergedCopy()
        showSpinner(text(c?.loading?.submittingDocument, "Submitting your document…"))
        lifecycleScope.launch {
            try {
                val base64 = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri).use { input ->
                        requireNotNull(input) { "Failed to open document" }
                        val bytes = input.readBytes()
                        Base64.encodeToString(bytes, Base64.NO_WRAP)
                    }
                }
                val pending = view?.pendingAction as? PendingAction.CaptureDocument
                val docType = pending?.category ?: "identity"
                val mime = contentResolver.getType(uri) ?: "image/jpeg"
                val response = withContext(Dispatchers.IO) {
                    client.uploadDocument(data = base64, mimeType = mime, side = "single", documentType = docType, captureMethod = captureMethod)
                }
                if (response.status == "failed") {
                    // 'incomplete' is neither a provider outage nor an unreadable
                    // document: the bytes arrived cut short, so the photo was fine
                    // and a retake changes nothing. Telling someone to re-shoot a
                    // good licence is what this branch used to do, via 'provider'.
                    val code = when (response.reason) {
                        "provider" -> Code.PROVIDER_UNAVAILABLE
                        else -> Code.UNKNOWN
                    }
                    val message = when (response.reason) {
                        "provider" ->
                            text(c?.errors?.providerUnavailable, "Verification is temporarily unavailable.")
                        // The server sends the instruction; only it knows the
                        // limit that was exceeded or that the transfer was cut.
                        "incomplete" -> response.message
                            ?: text(c?.errors?.documentIncomplete,
                                "That image did not upload completely. Check your connection and send it again.")
                        "too_large" -> response.message
                            ?: text(c?.errors?.documentUnreadable, "That image is too large. Please use a smaller file.")
                        else ->
                            text(c?.errors?.documentUnreadable, "We couldn't read that document. Please retake it.")
                    }
                    reportError(FlowError(code, message))
                    return@launch
                }
                advance(JSONObject().put("document_id", response.documentId))
            } catch (e: FlowError) {
                reportError(e)
            } catch (e: Throwable) {
                reportError(FlowError(Code.UNKNOWN, e.message ?: "Unknown error"))
            }
        }
    }

    private fun launchConsent(consentUrl: String) {
        content.removeAllViews()
        val title = TextView(this).apply {
            text = "Consent required"
            textSize = 22f
            setPadding(0, 0, 0, 12)
        }
        val sub = TextView(this).apply {
            text = "Open the secure consent page, grant consent, then come back and continue."
            textSize = 14f
            setPadding(0, 0, 0, 24)
        }
        val openBtn = Button(this).apply {
            text = "Open consent page"
            setOnClickListener {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(consentUrl))
                startActivity(intent)
            }
        }
        val continueBtn = Button(this).apply {
            text = "I've granted consent"
            setOnClickListener { lifecycleScope.launch { advance(JSONObject()) } }
        }
        content.addView(title)
        content.addView(sub)
        content.addView(openBtn)
        content.addView(continueBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = 16 })
    }

    // ── Scaffold ──────────────────────────────────────────────────────────────

    private fun installScaffold() {
        root = FrameLayout(this).apply {
            setBackgroundColor(Color.WHITE)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48)
        }
        val loader = ComposeView(this).apply {
            visibility = View.GONE
            // SDK-init appearance only here (server branding may not have loaded
            // yet); the per-step surfaces re-resolve with server branding folded in.
            themedContent { FlowLoadingScreen(title = loadingMessage.value, displayName = brandName(), logoUrl = brandLogo()) }
        }
        loadingView = loader
        root.addView(content, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        root.addView(loader, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        setContentView(root)
    }

    /** Show the branded loader. With no explicit message the generic loading
     *  title is used, honouring the merged-copy `loading.default` override. */
    private fun showSpinner(message: String? = null) {
        loadingMessage.value = message ?: text(mergedCopy()?.loading?.default, "Loading")
        // Re-theme on every show: the loader is built before the server's
        // branding arrives, so it used to stay DeepSense Blue for the whole run
        // (between steps too) while every other screen took the brand colour.
        loadingView?.themedContent { FlowLoadingScreen(title = loadingMessage.value, displayName = brandName(), logoUrl = brandLogo()) }
        loadingView?.visibility = View.VISIBLE
    }

    private fun hideSpinner() {
        loadingView?.visibility = View.GONE
    }

    private fun reportSuccess(result: FlowRunResult, finishActivity: Boolean = true) {
        if (finishedReporting) return
        finishedReporting = true
        UseSenseFlows.pendingOptions = null
        UseSenseFlows.pendingCallback = null
        callback.onResult(result)
        if (finishActivity) finish()
    }

    private fun reportError(error: FlowError) {
        if (finishedReporting) return
        finishedReporting = true
        UseSenseFlows.pendingOptions = null
        UseSenseFlows.pendingCallback = null
        callback.onError(error)
        finish()
    }

    companion object {
        /** How the subject supplied a document. Sent with the upload so the
         *  server can tailor failure guidance: steadiness and focus advice only
         *  makes sense for a live scan, not for a file the subject chose. */
        private const val CAPTURE_CAMERA = "camera"
        private const val CAPTURE_UPLOAD = "upload"

        private const val TAG = "UseSenseFlows"
    }
}

/** The runner-level code for a face capture failure; timeouts keep their stable code. */
internal fun faceErrorCode(error: UseSenseError): Code = when (error.code) {
    UseSenseError.CAPTURE_TIMEOUT -> Code.CAPTURE_TIMEOUT
    UseSenseError.UPLOAD_TIMEOUT, UseSenseError.FINALIZATION_TIMEOUT -> Code.UPLOAD_TIMEOUT
    else -> Code.PROVIDER_UNAVAILABLE
}

private fun humanise(s: String): String =
    s.split('_').joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }
