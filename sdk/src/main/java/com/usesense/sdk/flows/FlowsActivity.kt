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
import com.usesense.sdk.ui.compose.screens.AddressCaptureScreen
import com.usesense.sdk.ui.compose.screens.CheckInScreen
import com.usesense.sdk.ui.compose.screens.CheckInScreenState
import com.usesense.sdk.ui.compose.screens.DoorCaptureScreen
import com.usesense.sdk.ui.compose.screens.DoorScanActions
import com.usesense.sdk.ui.compose.screens.DoorScanScreenState
import com.usesense.sdk.ui.compose.screens.DoorScreenActions
import com.usesense.sdk.ui.compose.screens.DoorScreenState
import com.usesense.sdk.ui.compose.screens.HeldPhoto
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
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
    /** The step the form on screen belongs to (see FormSurface.key). */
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
    /** The message of the last invalid_input, for an error no field can show. */
    private var invalidInputMessage: String? = null
    /** True only while render() runs for an invalid_input on the current step. */
    private var afterInvalidInput = false
    /** The form a recreated runner was showing; applied to the same step only. */
    private var restoredForm: FormSnapshot? = null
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
            // UseSenseFlows.run again; safest to just finish silently. The host's
            // callback lived in the process that died, so there is nothing left
            // to report to: the host sees the runner close with no onResult or
            // onError (documented in the README, "Run a Flow"). The run itself
            // is untouched on the server and can be resumed with a new call.
            // Any photo the dead runner was waiting for can no longer be used.
            FrontagePhoto.clearStale(this, olderThanMs = 0L)
            finish(); return
        }
        options = opts
        callback = cb
        client = FlowsClient(options.flowRunId, options.sdkToken, options.apiBaseUrl)
        // Only this Activity can render a location step, and only when the
        // host app declares the location permissions (the SDK does not). The
        // Human at Address kinds are announced on the same terms (RunnerCapabilities).
        client.capabilities = RunnerCapabilities.detect(this)
        // ARCore may still be checking (UNKNOWN_CHECKING): ask again for up to 2 s, then announce the scan.
        if (DoorScan.provider() != null && DoorScan.CAPABILITY !in client.capabilities) {
            val app = applicationContext
            lifecycleScope.launch {
                val can = withContext(Dispatchers.IO) { runCatching { DoorScan.announceLater(app) }.getOrDefault(false) }
                if (can) client.capabilities = RunnerCapabilities.detect(this@FlowsActivity)
            }
        }

        // What a recreated runner was in the middle of: the camera app writing
        // a photo, a photo not yet uploaded, and the form the person was on.
        frontageCaptureFile = savedInstanceState?.getString(STATE_CAPTURE_FILE)?.let { java.io.File(it) }
        pendingFrontage = savedInstanceState?.getString(STATE_PENDING_URI)?.let { uri ->
            PendingFrontage(Uri.parse(uri), savedInstanceState.getString(STATE_PENDING_METHOD) ?: CAPTURE_CAMERA)
        }
        restoredForm = FormSnapshot.fromBundle(savedInstanceState?.getBundle(STATE_FORM))
        restoredAddress = savedInstanceState?.getBundle(STATE_ADDRESS)
        // Capture files an earlier runner left behind (never the one in use:
        // it is minutes old at most).
        FrontagePhoto.clearStale(this, keep = frontageCaptureFile)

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
        removeHaaChrome()
        // The run is over for this runner: no capture file is needed any more.
        // A recreation (not finishing) keeps them for the next instance.
        if (isFinishing) FrontagePhoto.clearStale(this, olderThanMs = 0L)
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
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
        if (form != null && key != null) {
            val location = locationSpec?.let {
                LocationSnapshot(locationFix, locationFixHeldAtMs, frontageDocumentId, preciseUpgradeOffered)
            }
            outState.putBundle(
                STATE_FORM,
                FormSnapshot(key, form.values.toMap(), form.booleans.toMap(), location).toBundle(),
            )
        }
    }

    override fun onStart() {
        super.onStart()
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
        super.onStop()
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
            invalidInputMessage = null
            render()
        } catch (e: FlowError) {
            if (e.code == Code.INVALID_INPUT) {
                // Inline per-field errors; do not terminate the run.
                fieldErrors = e.details
                invalidInputMessage = e.message
                afterInvalidInput = true
                try {
                    render()
                } finally {
                    afterInvalidInput = false
                }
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
            val disputable = v.addressDisputable
            if (v.state == FlowRunState.COMPLETED && disputable != null) {
                // An address step resolved review or reject: the person may say it is wrong
                // (Phase 4). Report now (once) and keep the result screen up until they close it.
                reportSuccess(FlowRunSettlement.resultFor(v), finishActivity = false)
                showAddressResultScreen(v, disputable)
                return
            }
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
        // A Human at Address screen left by the step before this one.
        removeHaaChrome(keep = action)
        when (action) {
            is PendingAction.CaptureFace -> launchFaceCapture(action.toolId)
            is PendingAction.CaptureDevice -> runDeviceCheck(action)
            is PendingAction.CaptureDocument -> presentDocumentCapture(action)
            is PendingAction.CaptureForm -> installFormSurface(action.fields)
            is PendingAction.CaptureLocation -> installLocationSurface(action.spec)
            is PendingAction.CaptureIdNumber -> presentIdNumber(action.idTypes)
            is PendingAction.CaptureAddress ->
                if (AddressCapture.renderable(action.config)) installAddressSurface(action.config) else askForAddressForm()
            is PendingAction.CaptureCheckIn -> installCheckInSurface(action)
            is PendingAction.CaptureDoor -> installDoorSurface(action)
            is PendingAction.Observation -> launchObservationSetup(action)
            is PendingAction.CaptureVisit -> installVisitSurface(action)
            is PendingAction.Info -> installInfoSurface(action.info)
            is PendingAction.RedirectToConsent -> launchConsent(action.consentUrl)
            // Unreachable (isAwaitingReview above), kept for an exhaustive when.
            is PendingAction.AwaitReview -> showReviewScreen()
            is PendingAction.Unsupported -> showUnsupportedStep(action)
        }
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
            RESULT_OK -> {
                val runId = v?.id ?: options.flowRunId
                reportSuccess(FlowRunResult(runId, FlowRunState.PENDING, null).apply { pendingReason = FlowRunResult.AWAITING_OBSERVATION })
            }
            com.usesense.sdk.address.ObservationSetupActivity.RESULT_RELOAD -> lifecycleScope.launch { load() }
            else -> lifecycleScope.launch { cancelRun() }
        }
    }

    private fun launchObservationSetup(action: PendingAction.Observation) {
        showSpinner()
        com.usesense.sdk.address.ObservationSetupActivity.current =
            com.usesense.sdk.address.ObservationSetupActivity.Pending(client, options.apiBaseUrl, action.windowId, action.config)
        observationSetup.launch(com.usesense.sdk.address.ObservationSetupActivity.intent(this))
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
        val disputable = view?.addressDisputable
        val copy = addressCopy()
        showStatusView {
            FlowResultScreen(
                kind = FlowResultKind.Review,
                continueText = text(c?.buttons?.continueLabel, "Done"),
                onContinue = { finish() },
                displayName = brandName(),
                logoUrl = brandLogo(),
                reviewTitle = title,
                reviewBody = body,
                secondaryText = disputable?.let { copy.t("address.dispute.action") },
                onSecondary = disputable?.let { d -> { openDispute(d) } },
            )
        }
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
        androidx.core.content.ContextCompat.checkSelfPermission(this, permission) ==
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
        val rationaleAfter = LocationFixer.requestable(this).any { shouldShowRequestPermissionRationale(it) }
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
        val permissions = LocationFixer.requestable(this)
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
        super.onResume()
        // Back from Settings: if the permission is there now, take the burst.
        if (awaitingLocationSettings && locationSpec != null) {
            awaitingLocationSettings = false
            if (locationFixer?.isRunning != true && LocationFixer(this).currentGrant().canLocate) {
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
        val grant = LocationFixer(this).currentGrant()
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
        locationSupported = LocationFixer.supported(this)

        val state = FormState(spec.descriptorFields, fieldErrors)
        // After a recreation: what the person had typed, the fix in hand and
        // the photo already uploaded, but only if this is the same step.
        val snapshot = takeRestoredForm(key)
        snapshot?.let { applySnapshot(it, state) }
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

        val grant = LocationFixer(this).currentGrant()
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

    /** The restored form if it belongs to the step with [key]; it is used once. */
    private fun takeRestoredForm(key: String): FormSnapshot? {
        val snapshot = restoredForm
        restoredForm = null
        return snapshot?.takeIf { it.key == key }
    }

    private fun applySnapshot(snapshot: FormSnapshot, state: FormState) {
        val keys = state.fields.map { it.key }.toSet()
        snapshot.values.forEach { (k, v) -> if (k in keys) state.values[k] = v }
        snapshot.booleans.forEach { (k, v) -> if (k in keys) state.booleans[k] = v }
    }

    /** The same step rendered again: keep the form, refresh what the server said. */
    private fun refreshForm(form: FormState) {
        form.errors.clear()
        form.errors.putAll(fieldErrors)
        form.isBusy = false
        // An error no field on the form can show would otherwise be invisible:
        // the person presses Continue and nothing appears to happen.
        form.notice = if (afterInvalidInput) {
            LocationCapture.unplacedError(fieldErrors, form.fields.map { it.key }, invalidInputMessage)
        } else {
            null
        }
    }

    /** Takes a fresh burst. The best fix so far stays until a new one arrives. */
    private fun startLocationAcquisition() {
        val spec = locationSpec ?: return
        locationFixer?.cancel()
        val fixer = LocationFixer(this)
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
            LocationFixer.declared(this).first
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
            file = FrontagePhoto.newCaptureFile(this)
            frontageCaptureFile = file
            takeFrontagePhoto.launch(FrontagePhoto.uriFor(this, file!!))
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
            FrontagePhoto.delete(FrontagePhoto.captureFile(this, uri))
            return
        }
        pendingFrontage = PendingFrontage(uri, method)
        if (formState != null && locationSpec?.requireFrontagePhoto == true) uploadPendingFrontage()
    }

    /** Forgets a held photo and removes its file (only its own). */
    private fun dropPendingFrontage() {
        pendingFrontage?.let { FrontagePhoto.delete(FrontagePhoto.captureFile(this, it.uri)) }
        pendingFrontage = null
    }

    /**
     * Uploads the held frontage photo and records its id for the pending submit.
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
        showFrontageRow("Adding your photo…", null, enabled = false)
        lifecycleScope.launch {
            var refusal: VisionCheck.Refusal? = null
            val documentId = try {
                // Null: not an image, or too large even re-encoded. Never sent raw.
                val upload = withContext(Dispatchers.IO) { FrontagePhoto.prepareUpload(this@FlowsActivity, pending.uri) }
                if (upload == null) {
                    null
                } else {
                    val response = withContext(Dispatchers.IO) {
                        client.uploadDocument(
                            data = Base64.encodeToString(upload.bytes, Base64.NO_WRAP),
                            mimeType = upload.mimeType,
                            side = "single",
                            documentType = "frontage",
                            captureMethod = pending.method,
                        )
                    }
                    response.documentId.takeIf { response.status != "failed" }
                }
            } catch (e: CancellationException) {
                // The runner is being recreated or closed. The photo stays held
                // (and saved in the instance state) so the next instance uploads it.
                throw e
            } catch (e: Throwable) {
                // Vision contract section 4: a refusal says why; the step is never failed by it.
                refusal = VisionCheck.refusalOf(e)
                null
            }
            // This photo's upload has returned: its file, and only its file, goes.
            FrontagePhoto.delete(FrontagePhoto.captureFile(this@FlowsActivity, pending.uri))
            if (pendingFrontage === pending) pendingFrontage = null
            frontageUploading = false
            // The step moved on while the photo was uploading.
            if (formState !== form) return@launch
            if (documentId != null) {
                frontageDocumentId = documentId
                showFrontageRow("Photo added", "Tap to take it again.")
            } else {
                val why = refusal?.let { VisionCheck.text(it, com.usesense.sdk.address.AddressCopy(mergedCopy()?.capture)) }
                showFrontageRow("Add a photo of the building", why?.let { "$it You can also continue without it." } ?: "That photo did not upload. You can continue without it, or try again.")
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

        // A fix held for more than two minutes no longer says where the person
        // is now. Take it again, briefly, and submit when the burst answers
        // (or after SUBMIT_REFRESH_WAIT_MS with whatever there is by then).
        if (locationFix != null && LocationCapture.isStale(heldFixAgeMs())) {
            locationFix = null
            if (LocationFixer(this).currentGrant().canLocate) {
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
        val key = FormSurface.key("form", view?.cursorStepId)
        val existing = formState
        if (existing != null && FormSurface.reuses(formKey, key, view?.cursorStepId != null, afterInvalidInput)) {
            refreshForm(existing)
            return
        }
        // A form left by the step before this one (a location step, or
        // another form): it is not ours to reuse.
        removeFormChrome()
        // A photo held for a location step that is no longer the step.
        dropPendingFrontage()
        val state = FormState(fields, fieldErrors)
        takeRestoredForm(key)?.let { applySnapshot(it, state) }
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

    /** What a finished face capture does on a face step: advance with the session. */
    private fun advanceWithFace(result: UseSenseResult) {
        val inputs = JSONObject().put("sessionId", result.sessionId)
        result.identityId?.let { inputs.put("identityId", it) }
        lifecycleScope.launch { advance(inputs) }
    }

    private fun launchFaceCapture(toolId: String?, purpose: String? = null, onCaptured: (UseSenseResult) -> Unit = ::advanceWithFace) {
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
                        beginFaceCapture(toolId, purpose, onCaptured)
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

    private fun beginFaceCapture(toolId: String?, purpose: String?, onCaptured: (UseSenseResult) -> Unit) {
        lifecycleScope.launch {
            try {
                // Same-device proof for a Device Trust check earlier in the run (never blocks).
                val binding = withContext(Dispatchers.IO) { collectDeviceBinding() }
                val response = withContext(Dispatchers.IO) { client.initSessionFor(toolId, binding, purpose) }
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
                        onCaptured(result)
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
                    withContext(Dispatchers.IO) { runClient.initSessionFor(toolId, collectDeviceBinding(), purpose) }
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

    /** Photos already stored, by local path: a retry does not upload them twice. */
    private val doorDocumentIds = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** The vision check's answer for each stored photo, by file path (DR-16). */
    private val doorVisions = java.util.concurrent.ConcurrentHashMap<String, DoorVision>()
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

    private fun addOverlay(view: ComposeView) {
        root.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    /** Removes the address, check-in and door screens, except the one for [keep]'s kind. */
    private fun removeHaaChrome(keep: PendingAction? = null) {
        if (keep !is PendingAction.CaptureAddress) removeAddressChrome()
        if (keep !is PendingAction.CaptureCheckIn) removeCheckInChrome()
        if (keep !is PendingAction.CaptureDoor) removeDoorChrome()
        if (keep !is PendingAction.CaptureVisit) removeVisitChrome()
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
        doorState?.photos?.forEach { FrontagePhoto.delete(it.file) }
        doorView?.let { root.removeView(it) }
        doorView = null
        doorState = null
        doorKey = null
        doorBursts.clear()
        doorDocumentIds.clear()
        doorVisions.clear()
        keyframeVisions.clear()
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
    private fun installVisitSurface(action: PendingAction.CaptureVisit) {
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
        val v = ComposeView(this).apply {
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
            if (state.wantsVisit && next.pendingAction !is PendingAction.CaptureVisit) {
                // 12.2 "Booked": what happens next, before the run moves on.
                state.busy = false
                state.visitId = next.addressVisitId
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
        val v = ComposeView(this).apply {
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
            asksHereNow = AddressCapture.asksHereNow(config, LocationFixer.supported(this)),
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
                    if (view?.pendingAction !is PendingAction.CaptureAddress) removeAddressChrome()
                }
            },
            io = { block -> withContext(Dispatchers.IO) { block() } },
            sdkVersion = DeviceSignalCollector.SDK_VERSION,
        )
        addressController = controller
        addressKey = key
        // Added last so it is asked first; added once.
        addressBack.remove()
        onBackPressedDispatcher.addCallback(this, addressBack)
        addressBack.isEnabled = true
        if (state.stage == AddressCaptureState.Stage.REGIONS) controller.ensureProfile()
        val v = ComposeView(this).apply { themedContent { AddressCaptureScreen(controller, brandName()) } }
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

    private fun installCheckInSurface(action: PendingAction.CaptureCheckIn) {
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
        val v = ComposeView(this).apply {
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
    private fun unannouncedDeadline(action: PendingAction.CaptureCheckIn): Long? {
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
            val missing = LocationFixer.requestable(this@FlowsActivity).filterNot(::isGranted)
            if (LocationFixer(this@FlowsActivity).currentGrant().canLocate || missing.isEmpty()) {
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
        val fixer = LocationFixer(this)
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
        if (view?.pendingAction is PendingAction.CaptureCheckIn) {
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
        val first = view?.pendingAction as? PendingAction.CaptureCheckIn ?: return null
        // FS6: the re-read of an expired nonce counts against the same deadline as the token.
        return withTimeoutOrNull(CheckInAttestation.totalWaitMs) {
            var action = first
            if (action.attestationNonce != null && CheckInAttestation.isExpired(action.attestationNonceExpiresAtMs, System.currentTimeMillis())) {
                // Awaited, not joined: a blocking read that outlives the deadline is left to finish on its own.
                val read = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).async { runCatching { client.get() }.getOrNull() }
                val fresh = read.await()
                action = fresh?.pendingAction as? PendingAction.CaptureCheckIn ?: return@withTimeoutOrNull null
            }
            val scope = com.usesense.sdk.address.AddressDeviceKey.runScope(client.runId)
            CheckInAttestation.attest(applicationContext, action.attestationNonce, action.attestationNonceExpiresAtMs, burst, sessionId) { d ->
                com.usesense.sdk.address.AddressDeviceKey.sign(deviceKeyRegistry, scope, d)
            }
        }
    }

    private fun installDoorSurface(action: PendingAction.CaptureDoor) {
        val key = FormSurface.key("door", view?.cursorStepId)
        if (doorState != null && doorKey == key) return
        removeDoorChrome()
        val state = DoorScreenState(action.minPhotos, action.maxPhotos)
        doorState = state
        doorKey = key
        val actions = DoorScreenActions(
            start = { startDoor() },
            shutter = { capture -> takeDoorPhoto(state, capture) },
            review = { state.stage = DoorScreenState.Stage.REVIEW },
            another = { state.stage = DoorScreenState.Stage.CAMERA; startDoorPreviewBurst() },
            retakeAll = {
                state.photos.forEach { doorBursts.remove(it.file.path); doorDocumentIds.remove(it.file.path); FrontagePhoto.delete(it.file) }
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
        val v = ComposeView(this).apply { themedContent { DoorCaptureScreen(state, actions, scanActions) } }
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
            val missing = (listOf(android.Manifest.permission.CAMERA) + LocationFixer.requestable(this@FlowsActivity)).filterNot(::isGranted)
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
        val intent = runCatching { provider.scanIntent(this, block.request(install)) }.getOrNull()
            ?: return scanToPhotos(state, DoorScan.fallbackText(com.usesense.sdk.door.DoorScanResult.FALLBACK_UNAVAILABLE))
        scan.notice = null
        scan.stage = DoorScanScreenState.Stage.SCANNING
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

    private suspend fun uploadKeyframe(file: java.io.File): String? = when (val up = FrontageUpload.of { storeKeyframe(file) }) {
        is FrontageUpload.Stored -> up.documentId.also { up.vision?.let(keyframeVisions::add) }
        is FrontageUpload.Refused -> throw KeyframeRefused(up.refusal)
        FrontageUpload.Failed -> null
    }

    private suspend fun storeKeyframe(file: java.io.File): FrontageUpload.Stored? = run {
        withContext(Dispatchers.IO) {
            val upload = FrontagePhoto.prepareUpload(this@FlowsActivity, Uri.fromFile(file), DoorPhotoCapture.MAX_EDGE, DoorPhotoCapture.JPEG_QUALITY)
                ?: return@withContext null
            val res = client.uploadDocument(
                data = Base64.encodeToString(upload.bytes, Base64.NO_WRAP),
                mimeType = upload.mimeType,
                side = "single",
                documentType = DoorPhotoCapture.DOCUMENT_TYPE,
                captureMethod = DoorScan.KEYFRAME_CAPTURE_METHOD,
            )
            res.documentId.takeIf { res.status != "failed" && it.isNotEmpty() }?.let { FrontageUpload.Stored(it, DoorVision.decode(res.vision)) }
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
                    if (view?.pendingAction is PendingAction.CaptureDoor) {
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
        val stillDoor = next.pendingAction is PendingAction.CaptureDoor
        (next.pendingAction as? PendingAction.CaptureDoor)?.scan?.let { doorScanBlock = it }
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
        val missing = (listOf(camera) + LocationFixer.requestable(this)).filterNot(::isGranted)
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
        if (!LocationFixer(this).currentGrant().canLocate) {
            state.locating = false
            return
        }
        val fixer = LocationFixer(this)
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
        val file = runCatching { FrontagePhoto.newCaptureFile(this, "door") }.getOrNull()
        if (file == null) {
            state.shutterBusy = false
            state.notice = "The photo could not be saved. Try again."
            return
        }
        val options = androidx.camera.core.ImageCapture.OutputFileOptions.Builder(file).build()
        capture.takePicture(
            options,
            androidx.core.content.ContextCompat.getMainExecutor(this),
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
        if (!LocationFixer(this).currentGrant().canLocate) {
            doorBursts[file.path] = HaaBurst.encode(burstId, emptyList())
            return
        }
        val fixer = LocationFixer(this)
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
     * Uploads each photo through the run's document route as a store-only
     * `frontage` document (DR-17: 960 px, quality 80, no EXIF; captureMethod
     * `camera`), deletes each local copy once it is stored, then advances the
     * step with the document ids and bursts (DoorPhotoCapture.buildInputs).
     * A photo already stored is not sent again on a retry.
     */
    private fun sendDoorPhotos(state: DoorScreenState) {
        if (!state.canSubmit()) {
            if (state.photos.size < state.minPhotos) state.notice = "Take at least ${state.minPhotos} photos of the front."
            return
        }
        state.stage = DoorScreenState.Stage.SENDING
        state.notice = null
        val held = state.photos.toList()
        lifecycleScope.launch {
            // Each photo's burst ends within BURST_WAIT_MS of its shutter.
            val deadline = android.os.SystemClock.elapsedRealtime() + DoorPhotoCapture.BURST_WAIT_MS + 1_000
            while (held.any { !doorBursts.containsKey(it.file.path) } && android.os.SystemClock.elapsedRealtime() < deadline) kotlinx.coroutines.delay(200)
            val photos = ArrayList<DoorPhotoCapture.Photo>()
            for (p in held) {
                var documentId = doorDocumentIds[p.file.path]
                if (documentId == null) {
                    when (val up = uploadDoorPhoto(p)) {
                        is FrontageUpload.Stored -> {
                            documentId = up.documentId
                            up.vision?.let { doorVisions[p.file.path] = it }
                        }
                        is FrontageUpload.Refused -> {
                            if (doorState !== state) return@launch
                            refusedDoorPhoto(state, p, up.refusal)
                            return@launch
                        }
                        FrontageUpload.Failed -> {
                            if (doorState !== state) return@launch
                            state.notice = "A photo could not be sent. Check your connection and try again, or take it again."
                            state.stage = DoorScreenState.Stage.REVIEW
                            return@launch
                        }
                    }
                    doorDocumentIds[p.file.path] = documentId
                    // Stored: the local copy is no longer needed.
                    FrontagePhoto.delete(p.file)
                }
                photos.add(DoorPhotoCapture.Photo(documentId, p.takenAtMs, doorBursts[p.file.path] ?: HaaBurst.encode(HaaBurst.newId(), emptyList())))
            }
            advanceDoor(state, DoorPhotoCapture.buildInputs(photos))
        }
    }

    /** One photo, downscaled and stored, with the vision check's answer; or why not. */
    private suspend fun uploadDoorPhoto(p: HeldPhoto): FrontageUpload = FrontageUpload.of {
        withContext(Dispatchers.IO) {
            val upload = FrontagePhoto.prepareUpload(this@FlowsActivity, Uri.fromFile(p.file), DoorPhotoCapture.MAX_EDGE, DoorPhotoCapture.JPEG_QUALITY)
                ?: return@withContext null
            val res = client.uploadDocument(
                data = Base64.encodeToString(upload.bytes, Base64.NO_WRAP),
                mimeType = upload.mimeType,
                side = "single",
                documentType = DoorPhotoCapture.DOCUMENT_TYPE,
                captureMethod = DoorPhotoCapture.CAPTURE_METHOD,
            )
            res.documentId.takeIf { res.status != "failed" && it.isNotEmpty() }?.let { FrontageUpload.Stored(it, DoorVision.decode(res.vision)) }
        }
    }

    /**
     * The vision check refused a photo (vision contract section 4): an image
     * it could not make private, or of the inside, is dropped and taken
     * again; an outage keeps every photo for "Use these photos" later. Never
     * a failure of the step.
     */
    private fun refusedDoorPhoto(state: DoorScreenState, p: HeldPhoto, refusal: VisionCheck.Refusal) {
        state.notice = VisionCheck.text(refusal, addressCopy())
        if (refusal.retake) {
            state.photos.remove(p)
            doorBursts.remove(p.file.path)
            FrontagePhoto.delete(p.file)
        }
        state.stage = if (state.photos.isEmpty()) DoorScreenState.Stage.INTRO else DoorScreenState.Stage.REVIEW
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
                if (view?.pendingAction is PendingAction.CaptureDoor) {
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
        val visions = state.photos.mapNotNull { doorVisions[it.file.path] }
        state.photos.forEach { doorBursts.remove(it.file.path); doorDocumentIds.remove(it.file.path); doorVisions.remove(it.file.path) }
        state.photos.clear()
        state.resultText = DoorPhotoCapture.reviewText(outcome)
        state.seen = VisionCheck.seenLines(visions, addressCopy())
        // Taking them again only means something while the step is still waiting for photos.
        state.canRetake = outcome.retake && next.pendingAction is PendingAction.CaptureDoor
        state.stage = DoorScreenState.Stage.RESULT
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

        private const val STATE_CAPTURE_FILE = "usesense.flows.frontage_capture_file"
        private const val STATE_PENDING_URI = "usesense.flows.frontage_pending_uri"
        private const val STATE_PENDING_METHOD = "usesense.flows.frontage_pending_method"
        private const val STATE_FORM = "usesense.flows.form"
        private const val STATE_ADDRESS = "usesense.flows.address"

        /** How long Continue waits for a stale fix to be taken again. */
        private const val SUBMIT_REFRESH_WAIT_MS = 10_000L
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
