package com.usesense.sdk.address

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.flow.first
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.usesense.sdk.flows.FlowError
import com.usesense.sdk.ui.compose.USType
import com.usesense.sdk.ui.compose.UseSenseTheme
import com.usesense.sdk.ui.compose.screens.HaaBody
import com.usesense.sdk.ui.compose.screens.HaaLink
import com.usesense.sdk.ui.compose.screens.HaaScreen
import com.usesense.sdk.ui.compose.screens.HaaStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat

/** What the progress screen shows. */
internal class ProgressScreenState {
    var loading by mutableStateOf(true)
    var progress by mutableStateOf<ProgressView?>(null)
    var error by mutableStateOf<String?>(null)
    var canRetry by mutableStateOf(false)
    var showCollected by mutableStateOf(false)
    var confirmStop by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var remindersOffer by mutableStateOf(false)
    var notice by mutableStateOf<String?>(null)
    val withdrawn = mutableStateListOf<String>()
    /** The out-of-run check-in, while one is under way: what it is doing, in words. */
    var checkInStatus by mutableStateOf<String?>(null)
    /** The server's answer to the last check-in, in words. */
    var checkInResult by mutableStateOf<String?>(null)
    var checkInGood by mutableStateOf(false)
    /**
     * A link opened a different address check than the one this phone
     * follows: what the person is asked before switching (A3).
     */
    var switchOffer by mutableStateOf<SwitchOffer?>(null)
    /** Opened from an unannounced check-in's prompt (SDK-35): when its 20-minute countdown ends. */
    var unannouncedDeadlineMs by mutableStateOf<Long?>(null)

    // ── A claim message with no window open (NT-11; Phases 4 and 5) ──
    /** What the link's message asks, while no window is on show. */
    var claimPrompt by mutableStateOf<ClaimPrompt?>(null)
    /** The outcome of the last claim action, in words. */
    var claimMessage by mutableStateOf<String?>(null)
    var claimMessageGood by mutableStateOf(false)
    /** Nothing more is asked of the person on this claim screen. */
    var claimDone by mutableStateOf(false)
    /** "This is wrong" from the link, while its picker is up. */
    var dispute by mutableStateOf<DisputeState?>(null)
    /** The address re-entry (API-11), while its screens are up. */
    var recapture by mutableStateOf<com.usesense.sdk.flows.AddressCaptureController?>(null)
    /** The person passed the re-entry's first screen: the `address.claim` grant it asks for (SDK gaps section 4). */
    var recaptureConsented by mutableStateOf(false)
    /** A document upload outside a run, while its screen is up. */
    var document by mutableStateOf<DocumentUploadState?>(null)
    /** The agent visit screens from a link (availability, then Booked, Change or cancel), while up. */
    var visit by mutableStateOf<com.usesense.sdk.flows.VisitScreenState?>(null)
}

/** The document upload screen's state (SDK gaps section 3). */
internal class DocumentUploadState {
    var agreed by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    /** A photo waiting for "Use this photo" or "Retake". */
    var preview by mutableStateOf<Pair<android.graphics.Bitmap, Uri>?>(null)
    var previewMethod: String = "camera"

    /** The document uploading (UPLOAD-v1): the inline card replaces this screen while set. */
    var upload by mutableStateOf<com.usesense.sdk.upload.UploadItem<*>?>(null)
    var uploadPreview by mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
    var uploadName by mutableStateOf<String?>(null)
    var uploadSize by mutableStateOf<Long?>(null)
    var uploadIsPdf by mutableStateOf(false)
}

/** The other check a link opened, in short: whose address and who asked (R12). Null parts were not sent. */
internal data class SwitchOffer(
    val place: String?,
    val operator: String?,
    val currentPlace: String?,
    /** When each check ends (UTC ms, 0 unknown): names them apart when the places read the same. */
    val endsAtMs: Long = 0,
    val currentEndsAtMs: Long = 0,
) {
    fun text(zone: java.util.TimeZone = java.util.TimeZone.getDefault(), locale: java.util.Locale = java.util.Locale.UK): String {
        val same = place == currentPlace && endsAtMs > 0 && currentEndsAtMs > 0 && endsAtMs != currentEndsAtMs
        fun ends(ms: Long): String? = if (same) "ending ${java.text.SimpleDateFormat("d MMM", locale).apply { timeZone = zone }.format(java.util.Date(ms))}" else null
        val other = listOfNotNull(place?.let { "for $it" }, operator?.let { "asked for by $it" }, ends(endsAtMs)).joinToString(", ")
        val head = if (other.isEmpty()) "This link is for a different address check." else "This link is for a different address check, $other."
        val current = listOfNotNull(currentPlace?.let { "for $it" }, ends(currentEndsAtMs)).joinToString(", ")
        val now = if (current.isEmpty()) "This phone is already following another address check." else "This phone is following the check $current."
        return "$head $now Open the new one? The other check keeps running."
    }
}

/**
 * What outlives one instance of the screen in this process (A8): the state
 * on screen and an out-of-run check-in under way. A check-in's selfie runs
 * in another activity; if this one is destroyed meanwhile, its answer still
 * lands here and the new instance shows it.
 */
internal class ProgressSession {
    val state = ProgressScreenState()
    /** The link and reminders of a check offered but not yet switched to (A3, FS7). */
    @Volatile var pendingLink: AddressDeepLink? = null
    @Volatile var pendingPrompts: List<LocalPrompt> = emptyList()
}

/**
 * The progress screen (SDK-36, 16.4): opened from a deep link, a
 * notification or the host's `AddressCheck.open`. Swaps a link's one-time
 * code for the address token first (API-20). Not exported: only this app's
 * own code starts it.
 */
internal class AddressProgressActivity : ComponentActivity() {
    private lateinit var session: ProgressSession
    private val state: ProgressScreenState get() = session.state
    private lateinit var store: AddressStore

    /** POST_NOTIFICATIONS, asked only after our own explanation (PR-3). */
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        state.remindersOffer = false
        reschedule()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = AddressStore(this)
        // A recreated screen keeps the session of the one it replaces (A8);
        // a fresh one starts clean and forgets a claim token left behind.
        val kept = retained
        session = if (savedInstanceState != null && kept != null) kept else ProgressSession()
        retained = session
        if (savedInstanceState == null) {
            store.saveClaimToken(null)
            store.savePendingToken(null)
        }
        setContent { UseSenseTheme { ProgressScreen() } }
        onBackPressedDispatcher.addCallback(this, claimBack)
        // The code is used once, here, and not kept in the saved state.
        val link = AddressDeepLink.parse(intent.getStringExtra(EXTRA_LINK)?.let(Uri::parse), AddressCheck.deepLinkScheme)
            ?: notificationTap(intent)
        val api = intent.getStringExtra(EXTRA_API) ?: AddressDefaults.API_BASE_URL
        intent.removeExtra(EXTRA_LINK)
        unannouncedDeadline(intent)?.let { state.unannouncedDeadlineMs = it }
        if (savedInstanceState == null) {
            lifecycleScope.launch { start(link, api) }
        } else if (state.loading && state.checkInStatus == null) {
            lifecycleScope.launch { load() }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) {
            closeCallback?.let { cb ->
                closeCallback = null
                runCatching { cb.onClosed(AddressCheck.status(applicationContext)) }
            }
        }
        if (isFinishing && retained === session) {
            retained = null
            // The claim token and an unconfirmed switch are for this screen only.
            store.saveClaimToken(null)
            store.savePendingToken(null)
        }
    }

    /** A tap on one of our notifications: its window, and its id to mark handled (NT-2). */
    /**
     * SDK-35: a tap on the unannounced check-in's prompt starts its
     * 20-minute countdown, kept from the first time it was opened and never
     * past the prompt's expiry. Null for any other way in.
     */
    private fun unannouncedDeadline(intent: Intent): Long? {
        if (intent.getStringExtra(AddressNotifications.EXTRA_TEMPLATE) != UnannouncedCheckIn.PROMPT_TEMPLATE) return null
        val w = intent.getStringExtra(AddressNotifications.EXTRA_WINDOW) ?: store.token()?.windowId ?: return null
        val expires = intent.getLongExtra(AddressNotifications.EXTRA_EXPIRES, 0L)
        val opened = UnannouncedCheckIn.openedAt(ObservationStore(applicationContext), w, expires, UnannouncedCheckIn.clock())
        return UnannouncedCheckIn.deadline(opened, expires)
    }

    private fun notificationTap(intent: Intent): AddressDeepLink? {
        AddressPush.tapLink(intent)?.let { return it }
        val n = intent.getStringExtra(AddressNotifications.EXTRA_NOTIFICATION)
        val w = intent.getStringExtra(AddressNotifications.EXTRA_WINDOW)
        if (n == null && w == null) return null
        return AddressDeepLink(n, intent.getStringExtra(AddressNotifications.EXTRA_ACTION), w, null, null)
    }

    private suspend fun start(link: AddressDeepLink?, api: String) {
        state.loading = true
        state.error = null
        val linkWindow = link?.windowId
        // A native SDK that already holds the window's token ignores the link's code.
        if (linkWindow != null && store.tokenFor(linkWindow) != null) {
            store.setCurrent(linkWindow)
            markHandled(link)
            load()
            return
        }
        val code = link?.exchangeCode
        if (code != null) {
            val body = try {
                withContext(Dispatchers.IO) { AddressClient(api).exchange(code, store.bindingId(), link.scheme) }
            } catch (e: FlowError) {
                if (e.serverCode == "scheme_mismatch") {
                    // The code was issued under another app's scheme; it stays unused.
                    fail("This link is not for this app. Open it from the app that sent it.", retry = false)
                    return
                }
                val expired = e.serverCode == "code_invalid" || e.serverCode == "gone"
                fail(
                    if (expired) {
                        "This link has expired or has already been used. Open your latest message, or ask for a new link."
                    } else {
                        "We could not open this link. Check your connection and try again."
                    },
                    retry = !expired,
                    retryLink = link,
                    api = api,
                )
                return
            }
            val token = AddressToken.fromExchange(body, api, link.windowId, link.claimId)
            if (token == null) {
                fail("Something went wrong opening this link. Please try again.", retry = false)
                return
            }
            if (!token.isObservation || token.windowId == null) {
                // An address token is for a claim prompt; it never replaces a window's token.
                store.saveClaimToken(token)
                val prompt = ClaimPrompt.of(link.action, body, link)
                if (prompt != null) {
                    state.claimPrompt = prompt
                    state.loading = false
                    state.error = null
                    if (prompt.requested?.closed == true && prompt.kind == ClaimPrompt.Kind.EVIDENCE) {
                        // The request was fulfilled, lapsed or cancelled: nothing more is needed.
                        state.claimMessage = copy.t("address.claim.nothing_needed")
                        state.claimMessageGood = true
                        state.claimDone = true
                    } else if (prompt.kind == ClaimPrompt.Kind.EVIDENCE && prompt.requested?.kind == "agent_visit") {
                        // The visit screens open at once: Booked when a visit exists, else the times.
                        openVisit(prompt.requested)
                    }
                    // NT-REFRESH: the check-in window is opened at once (MN-5); the person checks in from progress.
                    if (prompt.kind == ClaimPrompt.Kind.REFRESH) openClaimWindow(viaCheckIns = false)
                    return
                }
            } else {
                val held = store.token()
                if (held != null && held.windowId != token.windowId) {
                    // Never replace the check this phone follows without the person saying so (A3).
                    pendingLink = link
                    offerSwitch(token, held, body)
                    return
                }
                store.saveToken(token)
                runCatching { AddressObservation.tokenRenewed(applicationContext, token.windowId) }
                AddressNotifications.schedule(applicationContext, store, LocalPrompt.decodeList(body, System.currentTimeMillis(), token.windowId))
            }
        }
        markHandled(link)
        load()
    }

    /**
     * Holds the new window's token (sealed, not yet kept), reads its
     * progress only to say whose address and who asked, and asks the person.
     * The check on screen meanwhile is the one this phone already follows.
     */
    private suspend fun offerSwitch(token: AddressToken, held: AddressToken, exchangeBody: org.json.JSONObject) {
        store.savePendingToken(token)
        pendingPrompts = LocalPrompt.decodeList(exchangeBody, System.currentTimeMillis(), token.windowId)
        val client = AddressClient(token.apiBaseUrl)
        val theirs = withContext(Dispatchers.IO) { runCatching { ProgressView.decode(client.progress(token)) }.getOrNull() }
        val ours = withContext(Dispatchers.IO) { runCatching { ProgressView.decode(AddressClient(held.apiBaseUrl).progress(held)) }.getOrNull() }
        state.switchOffer = SwitchOffer(theirs?.place(), theirs?.operatorName, ours?.place(), theirs?.endsAtMs ?: 0, ours?.endsAtMs ?: 0)
        load()
    }

    /**
     * Reminders that came with a link for a check not yet switched to, and
     * the link. Kept in the session, so a recreated screen still has them
     * when the person answers the switch question (FS7).
     */
    private var pendingPrompts: List<LocalPrompt>
        get() = session.pendingPrompts
        set(v) { session.pendingPrompts = v }
    private var pendingLink: AddressDeepLink?
        get() = session.pendingLink
        set(v) { session.pendingLink = v }

    /** The person chose to open the link's check: its token is kept and becomes current; the other stays. */
    private fun acceptSwitch() {
        val token = store.pendingToken()
        state.switchOffer = null
        store.savePendingToken(null)
        if (token != null) {
            store.saveToken(token)
            AddressNotifications.schedule(applicationContext, store, pendingPrompts)
            markHandled(pendingLink)
        }
        pendingPrompts = emptyList()
        pendingLink = null
        state.loading = true
        lifecycleScope.launch { load() }
    }

    /** The person kept the check this phone follows: the link's token is dropped. */
    private fun declineSwitch() {
        state.switchOffer = null
        store.savePendingToken(null)
        pendingPrompts = emptyList()
        pendingLink = null
    }

    /** NT-2: tells the server the person opened this message, so its other channels stop. Best effort. */
    private fun markHandled(link: AddressDeepLink?) {
        val n = link?.notificationId ?: return
        val w = link.windowId ?: store.token()?.windowId ?: return
        val token = store.tokenFor(w) ?: return
        workScope.launch(Dispatchers.IO) { runCatching { AddressClient(token.apiBaseUrl).promptHandled(token, n) } }
    }

    private var retryLink: AddressDeepLink? = null
    private var retryApi: String = AddressDefaults.API_BASE_URL

    private fun fail(message: String, retry: Boolean, retryLink: AddressDeepLink? = null, api: String = AddressDefaults.API_BASE_URL) {
        state.loading = false
        state.error = message
        state.canRetry = retry
        this.retryLink = retryLink
        retryApi = api
    }

    private suspend fun load() = loadInto(applicationContext, store, state)

    // ── A claim message with no window open (Phases 4 and 5) ─────────────────

    private val copy: AddressCopy get() = AddressCopy.current()

    /**
     * System back closes the re-entry (one screen at a time) or the
     * dispute picker first; otherwise it leaves as it always has.
     */
    private val claimBack = object : androidx.activity.OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            val r = state.recapture
            when {
                r != null && !r.state.isBusy -> if (r.state.stage == com.usesense.sdk.flows.AddressCaptureState.Stage.INTRO) state.recapture = null else r.back()
                r != null -> Unit
                state.dispute != null -> if (state.dispute?.busy != true) state.dispute = null
                state.visit != null -> state.visit?.let { v ->
                    if (v.busy) Unit
                    else if (v.confirmingCancel) v.confirmingCancel = false
                    else if (v.changing) v.changing = false
                    else state.visit = null
                }
                state.document != null -> if (state.document?.busy != true) {
                    if (state.document?.preview != null) state.document?.preview = null else state.document = null
                }
                else -> {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        }
    }

    private fun claimRefused(e: Throwable) {
        state.busy = false
        state.claimMessage = copy.t(ClaimWindows.refusalKey(e) ?: "address.claim.failed", "operator" to state.claimPrompt?.operator)
        state.claimMessageGood = false
        if (ClaimWindows.refusalKey(e) != null) state.claimDone = true
    }

    /**
     * Opens the claim's window and runs it as any check-in window:
     * `POST /v1/address/claims/{id}/windows` for a monitoring refresh
     * (NT-REFRESH, "Yes, still here"), `.../check-ins` for an evidence request
     * or a dispute. The observation token it returns becomes the window's
     * token here; the progress screen then offers the check-in. [quiet]: a
     * refusal keeps what is on screen (after "Yes, still here" on a question
     * no monitoring task asked, there is no refresh to open).
     */
    private fun openClaimWindow(viaCheckIns: Boolean, quiet: Boolean = false) {
        val token = store.claimToken() ?: return claimRefused(FlowError(FlowError.Code.TOKEN_EXPIRED, "No token", "token_expired"))
        if (state.busy) return
        state.busy = true
        if (!quiet) state.claimMessage = if (viaCheckIns) null else copy.t("address.refresh.starting")
        state.claimMessageGood = false
        lifecycleScope.launch {
            val answer = try {
                withContext(Dispatchers.IO) {
                    val body = ClaimWindows.setupBody(applicationContext)
                    val client = AddressClient(token.apiBaseUrl)
                    if (viaCheckIns) client.claimCheckIns(token, body) else client.refreshWindow(token, body)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (quiet) {
                    state.busy = false
                    state.claimDone = true
                } else {
                    claimRefused(e)
                }
                return@launch
            }
            val window = ClaimWindows.tokenFrom(answer, token.apiBaseUrl, token.claimId)
            if (window == null) {
                state.busy = false
                state.claimMessage = copy.t("address.claim.failed")
                return@launch
            }
            adoptWindow(window, answer, notice = null)
        }
    }

    /** The window a claim opened becomes the one on show; its progress is read and the check-in offered. */
    private suspend fun adoptWindow(window: AddressToken, answer: org.json.JSONObject?, notice: String?) {
        withContext(Dispatchers.IO) { store.saveToken(window) }
        AddressNotifications.schedule(applicationContext, store, setupPrompts(answer, window.windowId, System.currentTimeMillis()))
        state.busy = false
        state.claimPrompt = null
        state.claimMessage = null
        state.notice = notice
        state.loading = true
        load()
    }

    /** NT-MOVE-CHECK's answer (MN-9, MN-10, MN-11), posted once the person picks it on screen. */
    private fun answerMove(answer: String) {
        val token = store.claimToken() ?: return claimRefused(FlowError(FlowError.Code.TOKEN_EXPIRED, "No token", "token_expired"))
        if (state.busy) return
        state.busy = true
        state.claimMessage = null
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { AddressClient(token.apiBaseUrl).answerMoveCheck(token, answer) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                return@launch claimRefused(e)
            }
            state.busy = false
            when (answer) {
                "only_away" -> {
                    state.claimMessage = copy.t("address.move.thanks_away")
                    state.claimMessageGood = true
                    state.claimDone = true
                }
                "still_here" -> {
                    // MN-11: one check-in is asked for; the refresh window opens now when monitoring asked.
                    state.claimMessage = copy.t("address.move.thanks_here")
                    state.claimMessageGood = true
                    openClaimWindow(viaCheckIns = false, quiet = true)
                }
                else -> startRecapture()
            }
        }
    }

    /** "This is wrong" from the link: the picker, sent with the claim's address token. */
    private fun sendLinkDispute(d: DisputeState) {
        val token = store.claimToken() ?: return claimRefused(FlowError(FlowError.Code.TOKEN_EXPIRED, "No token", "token_expired"))
        if (d.busy) return
        d.problem(copy)?.let { d.error = it; return }
        val explanation = d.explanation ?: return
        d.busy = true
        d.error = null
        lifecycleScope.launch {
            val outcome = try {
                val body = withContext(Dispatchers.IO) { AddressClient(token.apiBaseUrl).openDispute(token, explanation, d.statement) }
                AddressDispute.Outcome.Sent(AddressDispute.decode(body).requestedEvidence.isNotEmpty())
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                AddressDispute.outcomeOf(e)
            }
            d.busy = false
            val text = AddressDispute.text(outcome, copy, state.claimPrompt?.operator)
            if (outcome == AddressDispute.Outcome.Failed) d.error = text else d.done = text
        }
    }

    /** "Which is right?" (TL-16): the answer, posted once the person picks it. */
    private fun answerBillHome(answer: String) {
        val token = store.claimToken() ?: return claimRefused(FlowError(FlowError.Code.TOKEN_EXPIRED, "No token", "token_expired"))
        if (state.busy) return
        state.busy = true
        state.claimMessage = null
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { AddressClient(token.apiBaseUrl).answerBillHome(token, answer) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                return@launch claimRefused(e)
            }
            state.busy = false
            state.claimMessage = copy.t("address.evidence.answered")
            state.claimMessageGood = true
            state.claimDone = true
        }
    }

    // ── An agent visit from a link (section 5, "Booking from a link") ──

    /** The screen's settings outside a run: the next 4 working days and the three bands; the phone is asked only if the server holds none. */
    private fun linkVisitConfig() = com.usesense.sdk.flows.VisitCaptureConfig(
        toolId = "residency_agent_visit",
        days = com.usesense.sdk.flows.VisitCapture.nextWorkingDays(),
    )

    private fun nothingNeeded() {
        state.visit = null
        state.claimMessage = copy.t("address.claim.nothing_needed")
        state.claimMessageGood = true
        state.claimDone = true
    }

    /**
     * Opens the visit screens: Booked from `GET .../visits/current` when the
     * claim has a visit (the answer's `visit_id`, or the link's `v=`), else the
     * availability screen.
     */
    private fun openVisit(r: ClaimPrompt.Requested?) {
        if (r?.closed == true) return nothingNeeded()
        val v = com.usesense.sdk.flows.VisitScreenState(linkVisitConfig())
        if (r?.visitId == null) {
            state.visit = v
            return
        }
        loadCurrentVisit(v, fallbackToTimes = true)
    }

    private fun loadCurrentVisit(v: com.usesense.sdk.flows.VisitScreenState, fallbackToTimes: Boolean) {
        val token = store.claimToken() ?: return claimRefused(FlowError(FlowError.Code.TOKEN_EXPIRED, "No token", "token_expired"))
        v.busy = true
        v.booked = true
        state.visit = v
        lifecycleScope.launch {
            val current = try {
                withContext(Dispatchers.IO) { AddressClient(token.apiBaseUrl).currentVisit(token) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                v.busy = false
                if ((e as? FlowError)?.serverCode == "not_found" && fallbackToTimes) {
                    // No visit yet after all: the times.
                    v.booked = false
                } else {
                    state.visit = null
                    claimRefused(e)
                }
                return@launch
            }
            applyVisit(v, current)
        }
    }

    /** A visit answer (`{visit_id, status, availability, can_change}`) on the Booked screen. */
    private fun applyVisit(v: com.usesense.sdk.flows.VisitScreenState, body: org.json.JSONObject) {
        v.busy = false
        v.visitId = body.optStringOrNull("visit_id")
        v.canChange = body.optBoolean("can_change", false)
        v.cancelled = body.optStringOrNull("status") == "cancelled"
        body.optJSONObject("availability")?.let { a ->
            v.band = a.optStringOrNull("band")
            v.days.clear()
            a.optJSONArray("days")?.let { arr -> for (i in 0 until arr.length()) arr.optString(i, "").takeIf { it in v.config.days }?.let(v.days::add) }
        }
        v.booked = true
    }

    /** The times and the consent, with one Idempotency-Key per answer. The phone number goes only in the body and is never logged. */
    private fun bookVisit(v: com.usesense.sdk.flows.VisitScreenState) {
        val token = store.claimToken() ?: return claimRefused(FlowError(FlowError.Code.TOKEN_EXPIRED, "No token", "token_expired"))
        if (v.busy) return
        val errs = com.usesense.sdk.flows.VisitCapture.errors(v, copy)
        v.errors.clear()
        v.errors.putAll(errs)
        v.notice = null
        if (errs.isNotEmpty()) return
        val body = com.usesense.sdk.flows.VisitCapture.bookingBody(v, com.usesense.sdk.flows.ConsentLocale.tag())
        val key = com.usesense.sdk.flows.VisitCapture.idempotencyKey(v, body)
        v.busy = true
        lifecycleScope.launch {
            val answer = try {
                withContext(Dispatchers.IO) { AddressClient(token.apiBaseUrl).bookVisit(token, body, key) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                v.busy = false
                val fe = e as? FlowError
                when {
                    fe?.serverCode == "visit_not_requested" -> nothingNeeded()
                    // A visit of this claim is already open: show it.
                    fe?.serverCode == "conflict" -> loadCurrentVisit(v, fallbackToTimes = false)
                    fe?.serverCode == "not_in_region" -> v.notice = copy.t("address.visit.not_in_region")
                    fe?.serverCode == "consent_required" -> v.errors[com.usesense.sdk.flows.VisitCapture.CONSENT] = copy.t("address.visit.error.consent")
                    fe?.serverCode == "invalid_request" && "contact_phone" in fe.details -> {
                        v.phoneAsked = true
                        v.errors[com.usesense.sdk.flows.VisitCapture.PHONE] = copy.t("address.visit.error.phone")
                    }
                    fe?.serverCode == "invalid_request" -> v.errors[com.usesense.sdk.flows.VisitCapture.DAYS] = copy.t("address.visit.error.days")
                    ClaimWindows.refusalKey(e) != null -> {
                        state.visit = null
                        claimRefused(e)
                    }
                    else -> v.notice = copy.t("address.claim.failed")
                }
                return@launch
            }
            applyVisit(v, answer)
        }
    }

    private fun closeVisit(v: com.usesense.sdk.flows.VisitScreenState) {
        state.visit = null
        state.claimMessage = if (v.cancelled) copy.t("address.visit.change.cancelled") else copy.t("address.visit.booked_title")
        state.claimMessageGood = true
        state.claimDone = true
    }

    /** New times under the claim's token, only while `can_change`. */
    private fun changeLinkVisit(v: com.usesense.sdk.flows.VisitScreenState) {
        val token = store.claimToken() ?: return
        val visitId = v.visitId ?: return
        if (v.busy || !v.canChange) return
        val errs = com.usesense.sdk.flows.VisitCapture.changeErrors(v, copy)
        v.errors.clear()
        v.errors.putAll(errs)
        if (errs.isNotEmpty()) return
        val band = v.band ?: return
        val days = v.config.days.filter { it in v.days }
        v.busy = true
        lifecycleScope.launch {
            try {
                val body = withContext(Dispatchers.IO) { AddressClient(token.apiBaseUrl).changeVisit(token, visitId, days, band) }
                v.busy = false
                v.changing = false
                v.changeMessage = copy.t("address.visit.change.saved")
                body?.let { b -> if (b.has("can_change")) v.canChange = b.optBoolean("can_change") }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                v.busy = false
                if ((e as? FlowError)?.serverCode == "visit_already_booked") v.canChange = false
                v.changeMessage = copy.t(VisitChange.refusalKey(e))
            }
        }
    }

    /** The cancel, only after the inline confirmation on the same screen. */
    private fun cancelLinkVisit(v: com.usesense.sdk.flows.VisitScreenState) {
        val token = store.claimToken() ?: return
        val visitId = v.visitId ?: return
        if (v.busy || !v.confirmingCancel) return
        v.busy = true
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { AddressClient(token.apiBaseUrl).cancelVisit(token, visitId) }
                v.cancelled = true
                v.changing = false
                v.changeMessage = null
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                v.changeMessage = copy.t(VisitChange.refusalKey(e))
            }
            v.busy = false
            v.confirmingCancel = false
        }
    }

    // ── A document outside a run (SDK gaps section 3) ──

    /** The ML Kit document scanner, as the run's document step uses; its first page is the photo. */
    private val scanClaimDocument = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val uri = if (result.resultCode == RESULT_OK) {
            com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult.fromActivityResultIntent(result.data)?.pages?.firstOrNull()?.imageUri
        } else null
        if (uri != null) documentChosen(uri, "camera")
    }

    /** A file: a photo or a PDF. */
    private val pickClaimDocument = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data
        if (result.resultCode == RESULT_OK && uri != null) documentChosen(uri, "upload")
    }

    /** Our screen first (the consent), then the camera or the picker. */
    private fun documentStart(camera: Boolean) {
        val d = state.document ?: return
        if (!d.agreed) {
            d.error = copy.t("address.document.error.consent", "operator" to state.claimPrompt?.operator)
            return
        }
        d.error = null
        if (!camera) return launchClaimDocumentPicker()
        val options = com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.Builder()
            .setScannerMode(com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .setPageLimit(1)
            .setGalleryImportAllowed(false)
            .setResultFormats(com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
            .build()
        runCatching {
            com.google.mlkit.vision.documentscanner.GmsDocumentScanning.getClient(options).getStartScanIntent(this)
                .addOnSuccessListener { scanClaimDocument.launch(androidx.activity.result.IntentSenderRequest.Builder(it).build()) }
                // No scanner (no Play services): the file picker instead.
                .addOnFailureListener { launchClaimDocumentPicker() }
        }.onFailure { launchClaimDocumentPicker() }
    }

    private fun launchClaimDocumentPicker() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, ClaimDocument.MIME_TYPES)
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        runCatching { pickClaimDocument.launch(Intent.createChooser(intent, copy.t("address.document.upload"))) }
    }

    /** A photo is shown first (the run's confirm screen); a PDF, or a photo that cannot be shown, is sent. */
    private fun documentChosen(uri: Uri, method: String) {
        val d = state.document ?: return
        val bitmap = runCatching { contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it) } }.getOrNull()
        if (bitmap == null) return uploadClaimDocument(uri, method)
        d.previewMethod = method
        d.preview = bitmap to uri
    }

    /** This screen's uploads (UPLOAD-v1): retried, paused offline, one Idempotency-Key per document. */
    private val uploads: com.usesense.sdk.upload.UploadQueue by lazy {
        com.usesense.sdk.upload.UploadQueue(lifecycleScope, connectivity = com.usesense.sdk.upload.UploadConnectivity.of(applicationContext))
    }

    /**
     * Sends the proof of address through the upload queue with the inline
     * card: a photo re-encoded at 2000 px, a PDF as it is (12 MB cap). A
     * network or 5xx failure keeps the card with Try again; an unreadable
     * document asks for another; a refusal ends the screen as before.
     */
    private fun uploadClaimDocument(uri: Uri, method: String) {
        val d = state.document ?: return
        val token = store.claimToken() ?: return claimRefused(FlowError(FlowError.Code.TOKEN_EXPIRED, "No token", "token_expired"))
        d.preview = null
        d.error = null
        val app = applicationContext
        val mime = ClaimDocument.acceptedType(contentResolver.getType(uri)) ?: ClaimDocument.typeFromName(uri.lastPathSegment)
        if (mime == null) {
            d.error = copy.t("address.document.wrong_type")
            return
        }
        val (name, size) = com.usesense.sdk.upload.ImagePrep.describe(app, uri)
        val isPdf = mime == "application/pdf"
        val consent = ClaimDocument.Consent(locale = com.usesense.sdk.flows.ConsentLocale.tag())
        val item = uploads.enqueue(
            kind = com.usesense.sdk.upload.UploadKind.PROOF_OF_ADDRESS,
            prepare = {
                com.usesense.sdk.upload.ImagePrep.prepareDocument(
                    app, uri, mime, name, com.usesense.sdk.upload.ImagePrep.Target.PROOF_OF_ADDRESS, keepPdf = true,
                )
            },
            send = { p ->
                val body = AddressClient(token.apiBaseUrl).uploadClaimDocument(this, token, p.bytes, p.mimeType, method, consent)
                val outcome = ClaimDocument.outcomeOf(body)
                if (outcome is ClaimDocument.Outcome.Retake) {
                    throw com.usesense.sdk.upload.UploadRetake(outcome.reason ?: "failed", copy.t("address.document.retake"))
                }
                outcome
            },
        )
        d.upload = item
        d.uploadName = name
        d.uploadSize = size
        d.uploadIsPdf = isPdf
        d.uploadPreview = if (isPdf) null else com.usesense.sdk.upload.ImagePrep.thumbnail(app, uri, 256)?.asImageBitmap()
        d.busy = true
        lifecycleScope.launch {
            var outcome = item.await()
            // A send that failed for the network or the server waits on the card for Try again.
            while (outcome is com.usesense.sdk.upload.UploadOutcome.Failed && outcome.retryable && state.document === d && d.upload === item) {
                item.state.first { it !is com.usesense.sdk.upload.UploadState.Failed }
                outcome = item.await()
            }
            if (state.document !== d || d.upload !== item) return@launch
            d.busy = false
            val result: ClaimDocument.Outcome? = when (outcome) {
                is com.usesense.sdk.upload.UploadOutcome.Success -> outcome.value
                is com.usesense.sdk.upload.UploadOutcome.Failed -> ClaimDocument.outcomeOf(outcome.error)
                is com.usesense.sdk.upload.UploadOutcome.NeedsRetake -> ClaimDocument.Outcome.Retake(outcome.reason)
                com.usesense.sdk.upload.UploadOutcome.Cancelled -> null
            }
            d.upload = null
            when (result) {
                null -> Unit
                ClaimDocument.Outcome.Received -> {
                    state.document = null
                    state.claimMessage = copy.t("address.document.received")
                    state.claimMessageGood = true
                    state.claimDone = true
                }
                is ClaimDocument.Outcome.Retake -> d.error = copy.t("address.document.retake")
                is ClaimDocument.Outcome.Refused -> {
                    state.document = null
                    state.claimMessage = copy.t(result.key, "operator" to state.claimPrompt?.operator)
                    state.claimMessageGood = false
                    state.claimDone = true
                }
                is ClaimDocument.Outcome.Failed -> d.error = copy.t(result.key)
            }
        }
    }

    @Composable
    private fun DocumentScreen(d: DocumentUploadState) {
        val up = d.upload
        if (up != null) {
            val uploadCopy = remember { com.usesense.sdk.flows.UploadCopy.current() }
            com.usesense.sdk.ui.compose.components.UploadCardScreen(
                title = copy.t("address.document.title"),
                item = up,
                copy = uploadCopy,
                preview = d.uploadPreview,
                fileName = d.uploadName,
                isPdf = d.uploadIsPdf,
                sizeBytes = d.uploadSize,
                kindNoun = com.usesense.sdk.flows.UploadCopy.DOCUMENT,
                checkingHint = uploadCopy.t(if (d.uploadIsPdf) "checkingHintLong" else "checkingHint"),
                onCancel = { up.cancel() },
            )
            return
        }
        val p = d.preview
        if (p != null) {
            com.usesense.sdk.ui.compose.screens.DocumentConfirmScreen(
                bitmap = p.first,
                onUse = { uploadClaimDocument(p.second, d.previewMethod) },
                onRetake = { d.preview = null; documentStart(camera = d.previewMethod == "camera") },
                onUploadInstead = { d.preview = null; launchClaimDocumentPicker() },
            )
            return
        }
        com.usesense.sdk.ui.compose.screens.HaaScreen(
            screenKey = "claim_document",
            illustration = AddressIllustrations.BILL,
            title = copy.t("address.document.title"),
            primaryText = copy.t("address.document.camera"),
            onPrimary = { documentStart(camera = true) },
            busy = d.busy,
            notice = d.error ?: if (d.busy) copy.t("address.document.sending") else null,
            backText = copy.t("address.dispute.cancel"),
            onBack = { state.document = null },
            secondaryText = copy.t("address.document.upload"),
            onSecondary = { documentStart(camera = false) },
        ) {
            HaaBody(copy.t("address.document.body"))
            Spacer(Modifier.height(12.dp))
            com.usesense.sdk.ui.compose.screens.HaaCheck(
                copy.t("address.document.consent", "operator" to state.claimPrompt?.operator),
                d.agreed,
                { d.agreed = !d.agreed; d.error = null },
            )
        }
    }

    /**
     * The address again (API-11): the address capture's own screens, typed
     * entry, with the region lists read under the claim's token. The place
     * type is the old claim's, so it is not asked and not sent; a shop's
     * opening hours are asked when the server says they are needed.
     */
    private fun startRecapture(placeType: String = "home", from: com.usesense.sdk.flows.AddressCaptureState? = null) {
        val token = store.claimToken() ?: return claimRefused(FlowError(FlowError.Code.TOKEN_EXPIRED, "No token", "token_expired"))
        val config = com.usesense.sdk.flows.AddressCaptureConfig(placeType = placeType, entryModes = listOf("typed"), hereNow = "off")
        val st = com.usesense.sdk.flows.AddressCaptureState(config, asksHereNow = false, deviceCountry = java.util.Locale.getDefault().country)
        if (from != null) {
            // Everything typed and picked so far carries over; the hours come next.
            st.country = from.country
            st.profile = from.profile
            st.picks.addAll(from.picks)
            st.options.putAll(from.options)
            st.typed.putAll(from.typed)
            st.stage = com.usesense.sdk.flows.AddressCaptureState.Stage.HOURS
        }
        val client = AddressClient(token.apiBaseUrl)
        lateinit var controller: com.usesense.sdk.flows.AddressCaptureController
        controller = com.usesense.sdk.flows.AddressCaptureController(
            state = st,
            scope = lifecycleScope,
            readProfile = { client.claimProfile(token, it) },
            readRegions = { c, parent, q -> client.claimRegions(token, c, parent, q) },
            // The first screen is the address.claim consent; it is sent with the recapture (SDK gaps section 4).
            recordConsent = { state.recaptureConsented = true },
            submit = { inputs -> submitRecapture(controller, inputs) },
            io = { block -> withContext(Dispatchers.IO) { block() } },
            sdkVersion = com.usesense.sdk.signals.DeviceSignalCollector.SDK_VERSION,
        )
        state.claimMessage = null
        if (from == null) state.recaptureConsented = false
        state.recapture = controller
    }

    private fun submitRecapture(controller: com.usesense.sdk.flows.AddressCaptureController, inputs: org.json.JSONObject) {
        val st = controller.state
        val token = store.claimToken() ?: return claimRefused(FlowError(FlowError.Code.TOKEN_EXPIRED, "No token", "token_expired")).also { state.recapture = null }
        lifecycleScope.launch {
            val raw = try {
                withContext(Dispatchers.IO) {
                    AddressClient(token.apiBaseUrl).recapture(
                        token,
                        RecaptureAnswer.body(inputs, ClaimWindows.setupBody(applicationContext), RecaptureAnswer.consent(com.usesense.sdk.flows.ConsentLocale.tag()).takeIf { state.recaptureConsented }),
                    )
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                val fe = e as? FlowError
                when {
                    fe?.code == FlowError.Code.INVALID_INPUT && "opening_hours" in fe.details && st.config.placeType != "shop" -> {
                        // The old claim is a shop: its hours are part of the address.
                        startRecapture("shop", st)
                    }
                    fe?.code == FlowError.Code.INVALID_INPUT -> st.applyServerErrors(fe.details, fe.message)
                    fe?.serverCode == "consent_required" -> {
                        // The grant is asked again on the first screen.
                        state.recaptureConsented = false
                        st.isBusy = false
                        st.stage = com.usesense.sdk.flows.AddressCaptureState.Stage.INTRO
                    }
                    fe?.serverCode == "recapture_limit_reached" -> {
                        state.recapture = null
                        state.claimMessage = copy.t("address.recapture.limit", "operator" to state.claimPrompt?.operator)
                        state.claimMessageGood = false
                        state.claimDone = true
                    }
                    ClaimWindows.refusalKey(e) != null -> {
                        state.recapture = null
                        claimRefused(e)
                    }
                    else -> {
                        st.isBusy = false
                        st.notice = copy.t("address.claim.failed")
                    }
                }
                return@launch
            }
            val answer = RecaptureAnswer.decode(raw, token.apiBaseUrl)
            state.recapture = null
            answer.newToken?.let { t -> withContext(Dispatchers.IO) { store.saveClaimToken(t) } }
            // The capture tests' outcome only; nothing is verified by this route.
            val head = if (answer.captureResult == "review" || answer.captureResult == "blocked") {
                copy.t("address.recapture.review", "operator" to state.claimPrompt?.operator)
            } else {
                copy.t("address.recapture.saved")
            }
            val window = answer.windowToken
            if (window != null) {
                adoptWindow(window, raw.optJSONObject("next")?.optJSONObject("setup"), notice = head)
            } else {
                state.claimMessage = "$head ${copy.t("address.recapture.done")}"
                state.claimMessageGood = true
                state.claimDone = true
            }
        }
    }

    // ── Check-in out of a run ────────────────────────────────────────────────

    /** Location for the check-in, asked only after the person tapped Check in on our screen (PR-3). */
    private val askCheckInLocation = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        runCheckInBurst()
    }

    /**
     * From the progress screen: a location burst (up to 20 s), then the face
     * session from `.../check-ins/init-session` with the observation token,
     * the face capture, and `POST .../check-ins` with `{burst, session_id}`.
     * A refused location still goes on: the server answers `no_location`.
     */
    private fun startCheckIn() {
        val token = store.token() ?: return
        if (!token.isObservation || token.windowId == null || state.checkInStatus != null) return
        // SDK-35: an unannounced check-in starts only inside its countdown.
        state.unannouncedDeadlineMs?.let { deadline ->
            if (!UnannouncedCheckIn.inside(deadline, UnannouncedCheckIn.clock())) {
                state.checkInResult = UnannouncedCheckIn.EXPIRED_TEXT
                state.checkInGood = false
                return
            }
        }
        state.checkInResult = null
        state.notice = null
        state.checkInStatus = "Checking where you are"
        // Our screen came first (PR-3). The grant is on file before any prompt or
        // selfie: the server refuses a check-in without it (FS2, FS3). One retry.
        lifecycleScope.launch {
            val client = AddressClient(token.apiBaseUrl)
            var ok = false
            for (attempt in 0 until 2) {
                ok = withContext(Dispatchers.IO) {
                    runCatching {
                        client.consent(token, "address.check_in", "granted", CHECK_IN_COPY_VERSION, com.usesense.sdk.flows.ConsentLocale.tag(), CHECK_IN_SCREEN)
                    }.isSuccess
                }
                if (ok) break
            }
            if (!ok) return@launch endCheckIn(state, com.usesense.sdk.flows.HaaRefusal.CONSENT_FAILED)
            val missing = com.usesense.sdk.flows.LocationFixer.requestable(this@AddressProgressActivity).filter {
                androidx.core.content.ContextCompat.checkSelfPermission(this@AddressProgressActivity, it) != android.content.pm.PackageManager.PERMISSION_GRANTED
            }
            if (missing.isNotEmpty()) askCheckInLocation.launch(missing.toTypedArray()) else runCheckInBurst()
        }
    }

    /** The device key's registration with the window's organisation, started at the check-in. */
    private var deviceKeyRegistration: kotlinx.coroutines.Deferred<AddressDeviceKey.Registration>? = null

    private fun runCheckInBurst() {
        val burstId = com.usesense.sdk.flows.HaaBurst.newId()
        val fixer = com.usesense.sdk.flows.LocationFixer(this)
        // The device key is made and registered while the burst runs, so the selfie can be signed.
        deviceKeyRegistration = store.token()?.let { registerDeviceKey(store, it) }
        lifecycleScope.launch {
            if (fixer.currentGrant().canLocate) {
                fixer.start(com.usesense.sdk.flows.CheckInCapture.BURST_WAIT_MS, null) { _, _ -> }
                val deadline = android.os.SystemClock.elapsedRealtime() + com.usesense.sdk.flows.CheckInCapture.BURST_WAIT_MS + 500
                while (fixer.isRunning && android.os.SystemClock.elapsedRealtime() < deadline) kotlinx.coroutines.delay(200)
                fixer.cancel()
            }
            val burst = com.usesense.sdk.flows.HaaBurst.encode(burstId, fixer.keptReadings)
            // A registration still running gets a short wait; then the selfie goes ahead regardless.
            AddressDeviceKey.awaitAtMost(deviceKeyRegistration)
            beginCheckInFace(burst)
        }
    }

    private suspend fun beginCheckInFace(burst: org.json.JSONObject) {
        val token = store.token() ?: return endCheckIn(state, null)
        state.checkInStatus = "Next, a selfie"
        val client = AddressClient(token.apiBaseUrl)
        // Each init-session starts a face session with its own nonce, bound to it.
        val nonces = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()
        fun initSession(): Pair<com.usesense.sdk.api.models.CreateSessionResponse, com.usesense.sdk.flows.CheckInCapture.OutOfRunSession> {
            val raw = client.checkInInitSession(token)
            val extra = com.usesense.sdk.flows.CheckInCapture.decodeOutOfRunSession(raw)
            val created = com.usesense.sdk.flows.FlowsClient.decodeSession(raw)
            extra.attestationNonce?.let { nonces[created.sessionId] = it to extra.attestationNonceExpiresAtMs }
            return created to extra
        }
        val (session, extra) = try {
            withContext(Dispatchers.IO) { initSession() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            // FS3: say what the server said (no grant, today's limit, not started yet), never forget the token here.
            val said = (e as? FlowError)?.let { com.usesense.sdk.flows.HaaRefusal.outOfRunText(it.serverCode) }
            return endCheckIn(state, said ?: "We could not start the check-in. Check your connection and try again.")
        }
        // A15: the face capture runs in the window's environment, as the server says; never AUTO.
        val environment = com.usesense.sdk.flows.CheckInCapture.environmentOf(extra.environment)
            ?: return endCheckIn(state, "We could not start the check-in. Please try again later.")
        val config = (com.usesense.sdk.UseSense.currentConfig ?: com.usesense.sdk.UseSenseConfig(apiKey = "address_check_in")).copy(
            apiKey = "address_check_in",
            environment = environment,
            baseUrl = token.apiBaseUrl.trimEnd('/'),
            showResultScreens = false,
        )
        // The answer may come back to another instance of this screen (A8):
        // the callback holds the session, the store and the app, never this activity.
        val callback = checkInCallback(applicationContext, store, this.session.state, token, burst, nonces)
        com.usesense.sdk.ui.HostedPageActivity.startWithPrebuiltSession(
            context = this,
            config = config,
            response = session,
            sessionType = com.usesense.sdk.SessionType.ENROLLMENT,
            callback = callback,
            refreshSession = { withContext(Dispatchers.IO) { initSession().first } },
        )
    }

    private suspend fun submitCheckIn(token: AddressToken, burst: org.json.JSONObject, sessionId: String, attestation: org.json.JSONObject? = null) =
        submitCheckInFor(applicationContext, store, state, token, burst, sessionId, attestation)

    /** The door capture out of a run (Phase 2b contract section 6); the progress is read again on return. */
    private val doorCapture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        lifecycleScope.launch { load() }
    }

    private fun openDoorCapture() {
        val token = store.token() ?: return
        if (!token.isObservation || token.windowId == null) return
        runCatching { doorCapture.launch(AddressDoorActivity.intent(this, token.windowId, state.progress?.doorScan)) }
    }

    private fun reschedule() {
        AddressNotifications.reschedule(this, store)
    }

    private fun retry() {
        val link = retryLink
        retryLink = null
        lifecycleScope.launch { if (link != null) start(link, retryApi) else { state.loading = true; state.error = null; load() } }
    }

    private fun openAppSettings() {
        runCatching { startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) }
    }

    /** A walkthrough step's settings page, else this app's details page (contract section 8). */
    private fun openWalkthroughStep(step: Walkthrough.Step) {
        val intent = WalkthroughIntents.build(step.intent, packageName)?.takeIf { it.resolveActivity(packageManager) != null }
        if (intent == null || runCatching { startActivity(intent) }.isFailure) openAppSettings()
    }

    private fun withdraw(purpose: String) {
        val token = store.token() ?: return
        state.busy = true
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { AddressClient(token.apiBaseUrl).withdraw(token, purpose, COPY_VERSION, com.usesense.sdk.flows.ConsentLocale.tag(), COLLECTED_SCREEN) }.isSuccess
            }
            state.busy = false
            if (ok) {
                store.addWithdrawn(purpose)
                state.withdrawn.add(purpose)
                token.windowId?.let { w -> observationWithdrawn(applicationContext, w, purpose) }
                state.notice = "Stopped."
            } else {
                state.notice = "That did not go through. Check your connection and try again."
            }
        }
    }

    private fun stopAll() {
        val token = store.token() ?: return
        state.confirmStop = false
        state.busy = true
        // The person asked to stop: collection stops on the phone at once, whatever the network does (SDK-30).
        token.windowId?.let { AddressObservation.stop(applicationContext, it, "customer", uploadAfter = true) }
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { AddressClient(token.apiBaseUrl).stop(token) }.isSuccess }
            state.busy = false
            if (ok) {
                token.windowId?.let { AddressNotifications.cancelWindow(applicationContext, store, it) }
                state.notice = "Your address check has stopped."
                load()
            } else {
                state.notice = "That did not go through. Check your connection and try again."
            }
        }
    }

    @Composable
    private fun ProgressScreen() {
        state.recapture?.let { r ->
            com.usesense.sdk.ui.compose.screens.AddressCaptureScreen(r, state.claimPrompt?.operator)
            return
        }
        state.visit?.let { v ->
            com.usesense.sdk.ui.compose.screens.VisitScreen(
                v,
                copy,
                onSubmit = { bookVisit(v) },
                onContinue = { closeVisit(v) },
                onSaveChange = { changeLinkVisit(v) },
                onCancelVisit = { cancelLinkVisit(v) },
            )
            return
        }
        state.document?.let { d ->
            DocumentScreen(d)
            return
        }
        state.dispute?.let { d ->
            com.usesense.sdk.ui.compose.screens.DisputeScreen(d, copy, onSend = { sendLinkDispute(d) }, onClose = {
                if (d.done != null) state.claimDone = true
                state.dispute = null
            })
            return
        }
        val p = state.progress
        val claim = state.claimPrompt?.takeIf { p == null && !state.loading && state.error == null }
        val title = when {
            state.showCollected -> "What's collected and how to stop"
            state.loading -> "Your address check"
            state.error != null -> "Your address check"
            p != null -> p.headline()
            claim != null -> claimTitle(claim)
            else -> "Your address check"
        }
        HaaScreen(
            screenKey = Triple(state.showCollected, state.loading, state.error),
            illustration = AddressIllustrations.forProgress(
                error = state.error != null,
                showCollected = state.showCollected,
                hasProgress = p != null,
                ended = p?.state == "ended",
                loading = state.loading,
            ),
            title = title,
            primaryText = when {
                state.showCollected -> "Back to progress"
                state.error != null && state.canRetry -> "Try again"
                else -> "Done"
            },
            onPrimary = {
                when {
                    state.showCollected -> state.showCollected = false
                    state.error != null && state.canRetry -> retry()
                    else -> finish()
                }
            },
            busy = state.busy,
            notice = state.notice,
        ) {
            when {
                state.loading -> HaaStatus("Loading your progress")
                state.error != null -> HaaBody(state.error!!)
                state.showCollected -> Collected()
                p != null -> Progress(p)
                claim != null -> Claim(claim)
            }
        }
        if (state.confirmStop) {
            AlertDialog(
                onDismissRequest = { state.confirmStop = false },
                title = { Text("Stop your address check?") },
                text = { Text("We stop collecting your location and end the check. Nights already counted stay. This cannot be undone.") },
                confirmButton = { TextButton(onClick = { stopAll() }) { Text("Stop the check") } },
                dismissButton = { TextButton(onClick = { state.confirmStop = false }) { Text("Keep it running") } },
            )
        }
        state.switchOffer?.let { offer ->
            AlertDialog(
                onDismissRequest = { declineSwitch() },
                title = { Text("Open a different address check?") },
                text = { Text(offer.text()) },
                confirmButton = { TextButton(onClick = { acceptSwitch() }) { Text("Open the new check") } },
                dismissButton = { TextButton(onClick = { declineSwitch() }) { Text("Keep the current one") } },
            )
        }
    }

    private fun claimTitle(c: ClaimPrompt): String = when (c.kind) {
        ClaimPrompt.Kind.REFRESH -> copy.t("address.refresh.title")
        ClaimPrompt.Kind.MOVE_CHECK -> copy.t("address.move.title", "address" to c.place)
        ClaimPrompt.Kind.EVIDENCE -> if (c.operator != null) copy.t("address.evidence.title", "operator" to c.operator) else copy.t("address.evidence.title_plain")
        ClaimPrompt.Kind.RESULT -> copy.t("address.dispute.result_title")
    }

    /** A claim message's screen: what it asks, and the actions the token allows. */
    @Composable
    private fun Claim(c: ClaimPrompt) {
        when (c.kind) {
            ClaimPrompt.Kind.REFRESH -> HaaBody(copy.t("address.refresh.body", "address" to c.place))
            ClaimPrompt.Kind.MOVE_CHECK -> Unit
            ClaimPrompt.Kind.EVIDENCE -> HaaBody(copy.t("address.evidence.body"))
            ClaimPrompt.Kind.RESULT -> HaaBody(copy.t("address.dispute.result_body"))
        }
        state.claimMessage?.let {
            Spacer(Modifier.height(10.dp))
            HaaStatus(it, good = state.claimMessageGood)
        }
        if (state.claimDone || state.busy) return
        Spacer(Modifier.height(10.dp))
        when (c.kind) {
            ClaimPrompt.Kind.REFRESH -> if (state.claimMessage != null) Link(copy.t("address.evidence.check_in")) { openClaimWindow(viaCheckIns = false) }
            ClaimPrompt.Kind.MOVE_CHECK -> ClaimPrompt.MOVE_ANSWERS.forEach { a -> Link(copy.t("address.move.$a")) { answerMove(a) } }
            ClaimPrompt.Kind.EVIDENCE -> Requested(c)
            ClaimPrompt.Kind.RESULT -> {
                Link(copy.t("address.dispute.action")) { state.dispute = DisputeState() }
                Requested(c)
            }
        }
    }

    /**
     * The step an evidence request or a dispute asks for (SDK gaps section 2):
     * only that one when the server said which; both a check-in and re-entry
     * for an older server that did not say; nothing for a request no longer open.
     */
    @Composable
    private fun Requested(c: ClaimPrompt) {
        val r = c.requested
        if (r?.closed == true) return
        if (r == null) {
            if (!c.requestedKnown) {
                Link(copy.t("address.evidence.check_in")) { openClaimWindow(viaCheckIns = true) }
                Link(copy.t("address.evidence.recapture")) { startRecapture() }
            }
            return
        }
        when (r.kind) {
            "check_in" -> Link(copy.t("address.evidence.check_in")) { openClaimWindow(viaCheckIns = true) }
            "re_enter_address" -> Link(copy.t("address.evidence.recapture")) { startRecapture() }
            "document" -> Link(copy.t("address.evidence.document")) { state.document = DocumentUploadState() }
            "which_is_right" -> {
                SectionTitle(copy.t("address.evidence.which_is_right"))
                HaaBody(copy.t("address.evidence.which_body"))
                ClaimPrompt.BILL_HOME_ANSWERS.forEach { a -> Link(copy.t("address.evidence.$a")) { answerBillHome(a) } }
            }
            "agent_visit" -> Link(if (r.visitId != null) copy.t("address.visit.see") else copy.t("address.visit.choose")) { openVisit(r) }
        }
    }

    /** Whose address this check is about and who asked (R12), when the server says. */
    @Composable
    private fun Whose(p: ProgressView) {
        val lines = com.usesense.sdk.flows.CheckInCapture.whoseLines(p.subjectArea, p.subjectRegion, p.operatorName)
        if (lines.isEmpty()) return
        lines.forEach { HaaBody(it) }
        Spacer(Modifier.height(14.dp))
    }

    @Composable
    private fun SectionTitle(text: String) {
        Text(
            text,
            style = USType.body.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
            color = UseSenseTheme.colors.foreground,
            modifier = Modifier.semantics { heading() },
        )
    }

    @Composable
    private fun Progress(p: ProgressView) {
        val time = DateFormat.getTimeInstance(DateFormat.SHORT)
        Whose(p)
        p.healthText()?.let { (text, needsFix) ->
            HaaStatus(text, good = !needsFix)
            if (needsFix) {
                // The server's battery walkthrough (setup or a later retune), in its own words (contract section 8).
                val walkthrough = store.token()?.windowId?.let { ObservationStore(applicationContext).window(it)?.walkthrough }
                if (walkthrough == null) {
                    Link("Fix phone settings") { openAppSettings() }
                } else {
                    walkthrough.steps.forEachIndexed { i, step ->
                        HaaBody("${i + 1}. ${ObservationCopy.stepText(step)}")
                        Link("Open setting") { openWalkthroughStep(step) }
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
        }
        if (p.days.isNotEmpty()) {
            SectionTitle(if (p.profile == "shop") "Trading days" else "Nights")
            p.days.forEach { d ->
                val line = when (d.state) {
                    "confirmed" -> "${d.date}: confirmed" + (if (d.firstInside != null && d.lastInside != null) ", ${d.firstInside} to ${d.lastInside}" else "") +
                        (d.observations?.let { ", $it readings" } ?: "")
                    "missed" -> "${d.date}: not confirmed" + (d.reason?.let { " (${it.replace('_', ' ')})" } ?: "")
                    else -> "${d.date}: waiting"
                }
                HaaBody(line)
            }
            Spacer(Modifier.height(14.dp))
        }
        SectionTitle("What happens next")
        HaaBody(
            when (p.nextAction) {
                "check_in" -> if (p.nextAvailableNow) {
                    checkInExplanation(p)
                } else {
                    "Your next check-in opens at ${time.format(java.util.Date(p.nextOpensAtMs))}."
                }
                "door_capture" -> "When you are at the address in daylight, capture the front of the place here."
                else -> if (p.state == "ended") "Nothing more to do." else "Nothing to do now. Keep your phone with you."
            },
        )
        state.checkInResult?.let {
            Spacer(Modifier.height(10.dp))
            HaaStatus(it, good = state.checkInGood)
        }
        if (p.nextAction == "door_capture" && p.state != "ended" && "address.door_capture" !in state.withdrawn) {
            Spacer(Modifier.height(10.dp))
            Link("Capture the front now") { openDoorCapture() }
        }
        if (p.nextAction == "check_in" && p.nextAvailableNow && p.state != "ended" && "address.check_in" !in state.withdrawn) {
            val status = state.checkInStatus
            if (status != null) {
                Spacer(Modifier.height(10.dp))
                HaaStatus(status)
            } else {
                state.unannouncedDeadlineMs?.let { deadline ->
                    Spacer(Modifier.height(10.dp))
                    com.usesense.sdk.ui.compose.screens.HaaCountdown(deadline) { UnannouncedCheckIn.clock() }
                }
                Link("Check in now") { startCheckIn() }
            }
        }
        if (state.remindersOffer) {
            Spacer(Modifier.height(14.dp))
            SectionTitle("Reminders")
            HaaBody("We can remind you when something needs doing, for example the evening before your first night. Your phone will ask you to allow notifications.")
            // Offered only on Android 13 and later (AddressNotifications.canAsk).
            @Suppress("InlinedApi")
            Link("Turn on reminders") { askNotifications.launch(android.Manifest.permission.POST_NOTIFICATIONS) }
        }
        Spacer(Modifier.height(14.dp))
        Link("What's collected and how to stop") { state.showCollected = true; state.notice = null }
    }

    @Composable
    private fun Collected() {
        HaaBody("Each of these can be stopped on its own. Stopping one never stops the others.")
        Spacer(Modifier.height(12.dp))
        COLLECTED.forEach { (purpose, what) ->
            Column {
                Text(what.first, style = USType.body.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium), color = UseSenseTheme.colors.foreground)
                HaaBody(what.second)
                if (purpose in state.withdrawn) {
                    HaaBody("Stopped.")
                } else {
                    Link("Stop ${what.first.lowercase()}") { withdraw(purpose) }
                }
                Spacer(Modifier.height(12.dp))
            }
        }
        if (state.progress?.state != "ended") {
            Link("Stop the whole address check") { state.confirmStop = true }
        }
    }

    /** A link with a touch target of at least 48 dp (A13). */
    @Composable
    private fun Link(text: String, onClick: () -> Unit) = HaaLink(text, onClick)

    companion object {
        /** What a check-in does, naming the address and who asked when the server says (A3, R12). */
        fun checkInExplanation(p: ProgressView): String {
            val at = p.place()?.let { "at $it" } ?: "at the address"
            val forWhom = p.operatorName?.let { " for $it" } ?: ""
            return "You can check in now, $at$forWhom. We read your location once, then take a selfie to confirm it is you."
        }

        /** [AddressCheck.open]'s callback, told when this screen closes. */
        @Volatile internal var closeCallback: AddressCheckCallback? = null

        /** Sets [closeCallback] to [next] and returns the one it replaced, still unresolved, if any. */
        @Synchronized
        internal fun replaceCloseCallback(next: AddressCheckCallback?): AddressCheckCallback? {
            val earlier = closeCallback
            closeCallback = next
            return earlier?.takeIf { it !== next }
        }

        /**
         * A withdrawal from "What's collected and how to stop" (PR-4) takes
         * effect on the phone at once: background location stops collection
         * for the window (check-ins stay); physical activity stops the
         * activity transitions and the activity block.
         */
        internal fun observationWithdrawn(app: android.content.Context, windowId: String, purpose: String) {
            when (purpose) {
                "address.background_location" -> AddressObservation.stop(app, windowId, "permission_withdrawn", uploadAfter = true)
                "address.physical_activity" -> {
                    val w = ObservationStore(app).update(windowId) { it.copy(activityConsent = false) }
                    if (w != null) AddressObservation.register(app, w, System.currentTimeMillis(), force = true)
                }
            }
        }

        /** What [AddressCheck.status] reads without a network call. */
        internal fun progressSummary(p: ProgressView): org.json.JSONObject = org.json.JSONObject()
            .put("route", p.route).put("state", p.state).put("health", p.health ?: org.json.JSONObject.NULL)
            .put("confirmed", p.confirmed).put("needed", p.needed).put("next_action", p.nextAction).put("ends_at_ms", p.endsAtMs)

        /** The session of the screen on show, kept across a recreation in this process (A8). */
        @Volatile private var retained: ProgressSession? = null

        /** Work that must finish even if the screen that started it is destroyed (a check-in's submission). */
        private val workScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main.immediate)

        private fun checkInCallback(
            app: android.content.Context,
            store: AddressStore,
            state: ProgressScreenState,
            token: AddressToken,
            burst: org.json.JSONObject,
            nonces: Map<String, Pair<String, Long>>,
        ) = object : com.usesense.sdk.UseSenseCallback {
            override fun onSuccess(result: com.usesense.sdk.UseSenseResult) {
                workScope.launch {
                    // The nonce of the session this selfie used. An expired one is not replaced:
                    // a new init-session would start another face session, so the check-in goes without.
                    state.checkInStatus = "Sending your check-in"
                    val n = nonces[result.sessionId]
                    val scope = token.windowId?.let(AddressDeviceKey::windowScope)
                    val attestation = com.usesense.sdk.flows.CheckInAttestation.attest(app, n?.first, n?.second ?: 0L, burst, result.sessionId) { d ->
                        // Only a key registered for this window's organisation signs the check-in.
                        scope?.let { AddressDeviceKey.sign(store, it, d) }
                    }
                    submitCheckInFor(app, store, state, token, burst, result.sessionId, attestation)
                }
            }

            override fun onError(error: com.usesense.sdk.UseSenseError) {
                endCheckIn(state, "The selfie did not work. Please try again.")
            }

            override fun onCancelled() {
                endCheckIn(state, null)
            }
        }

        private suspend fun submitCheckInFor(
            app: android.content.Context,
            store: AddressStore,
            state: ProgressScreenState,
            token: AddressToken,
            burst: org.json.JSONObject,
            sessionId: String,
            attestation: org.json.JSONObject?,
        ) {
            state.checkInStatus = "Sending your check-in"
            val answer = try {
                withContext(Dispatchers.IO) { AddressClient(token.apiBaseUrl).submitCheckIn(token, burst, sessionId, attestation) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                // FS3: a refusal of this try gets its own words; the token is kept.
                val said = (e as? FlowError)?.let { com.usesense.sdk.flows.HaaRefusal.outOfRunText(it.serverCode) }
                return endCheckIn(state, said ?: "We could not send your check-in. Check your connection and try again.")
            }
            val result = com.usesense.sdk.flows.CheckInCapture.decodeResult(answer)
            state.checkInStatus = null
            if (result != null) {
                state.checkInResult = com.usesense.sdk.flows.CheckInCapture.resultText(result)
                state.checkInGood = com.usesense.sdk.flows.CheckInCapture.isGood(result)
            }
            loadInto(app, store, state)
        }

        /**
         * Starts the device key's registration with [token]'s window (contract,
         * "Android device key"); null when the token has no window. Never
         * blocks or fails the check-in: a 422 is not asked again, anything
         * else is asked again at the next check-in.
         */
        internal fun registerDeviceKey(store: AddressStore, token: AddressToken): kotlinx.coroutines.Deferred<AddressDeviceKey.Registration>? {
            val window = token.windowId ?: return null
            return AddressDeviceKey.registerAsync(store, AddressDeviceKey.windowScope(window), { body ->
                AddressClient(token.apiBaseUrl).registerAndroidDeviceKey(token, body)
            })
        }

        private fun endCheckIn(state: ProgressScreenState, notice: String?) {
            state.checkInStatus = null
            state.notice = notice
        }

        /**
         * Reads the progress of the window on show, then the reminders the
         * server holds for this phone (A4, SDK-37), and schedules them.
         */
        private suspend fun loadInto(app: android.content.Context, store: AddressStore, state: ProgressScreenState) {
            val token = store.token() ?: store.claimToken()
            if (token == null) {
                state.loading = false
                state.error = "There is nothing to show here yet. Open the link in your latest message from the app."
                state.canRetry = false
                return
            }
            val window = token.windowId
            if (window == null) {
                // An address token for a claim with no window: nothing to count yet.
                state.loading = false
                state.progress = null
                if (state.claimPrompt != null) {
                    state.error = null
                    return
                }
                state.error = "You do not have an address check running right now."
                state.canRetry = false
                return
            }
            val client = AddressClient(token.apiBaseUrl)
            try {
                // Contract section 6: the door capabilities go with the read, so the server can offer the scan.
                val body = withContext(Dispatchers.IO) { client.progress(token, com.usesense.sdk.flows.DoorScan.progressCapabilities(app)) }
                state.progress = ProgressView.decode(body)
                state.progress?.let { runCatching { ObservationStore(app).saveLastProgress(window, progressSummary(it)) } }
                state.error = null
                state.loading = false
                state.withdrawn.clear()
                state.withdrawn.addAll(store.withdrawn())
                state.remindersOffer = AddressNotifications.canAsk(app)
                val now = System.currentTimeMillis()
                if (state.progress?.state == "ended") {
                    store.markEnded(window)
                    if (ObservationStore(app).window(window)?.collecting == true) AddressObservation.stop(app, window, "window_ended", uploadAfter = true)
                    AddressNotifications.cancelWindow(app, store, window)
                    return
                }
                AddressNotifications.schedule(app, store, LocalPrompt.decodeList(body, now, window))
                // NT-CHECKIN-SLOT is scheduled on the device: one reminder per slot still to come, in place of
                // this window's earlier ones (a check-in just sent reads progress again, so they follow it).
                state.progress?.let { p -> runCatching { CheckInReminders.apply(app, store, window, p, token.expiresAtMs, now) } }
                // A4: the reminders waiting for this phone, handed out once each.
                val prompts = withContext(Dispatchers.IO) { runCatching { client.prompts(token) }.getOrNull() }
                prompts?.let { AddressNotifications.schedule(app, store, LocalPrompt.decodeList(it, now, window)) }
                AddressNotifications.reschedule(app, store)
            } catch (e: FlowError) {
                if (com.usesense.sdk.flows.HaaRefusal.forgetsToken(e)) {
                    // SDK-8: a revoked or expired token is forgotten with what it scheduled.
                    AddressNotifications.cancelWindow(app, store, window)
                    store.clearToken(window)
                    state.loading = false
                    state.error = "This check has finished, or its link has expired."
                    state.canRetry = false
                } else {
                    state.loading = false
                    state.error = "We could not load your progress. Check your connection and try again."
                    state.canRetry = true
                }
            }
        }

        const val EXTRA_LINK = "usesense.address.link"
        const val EXTRA_API = "usesense.address.api"
        const val COPY_VERSION = "address_progress.v1"
        const val CHECK_IN_COPY_VERSION = "address_progress.check_in.v1"

        /** The screens a consent out of a run is given or withdrawn on (`screen_id`). */
        const val CHECK_IN_SCREEN = "address_progress.check_in"
        const val COLLECTED_SCREEN = "address_progress.collected"

        /** PR-4: the purposes a window collects under, with what stopping does (20.1). */
        val COLLECTED: List<Pair<String, Pair<String, String>>> = listOf(
            "address.background_location" to ("Location in the background" to "Readings of where your phone is, at night, until the check ends. If you stop it, you can check in instead."),
            "address.physical_activity" to ("Physical activity" to "Whether your phone is still or moving. Stopping it changes nothing else."),
            "address.check_in" to ("Check-ins" to "Your location once and a selfie, when you check in. Days already counted stay."),
            "address.door_capture" to ("Photos of the front" to "Photos of the door or shop front. If you stop it, the photos are deleted."),
        )
    }
}
