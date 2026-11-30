package com.usesense.sdk.address

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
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
import com.usesense.sdk.ui.compose.screens.HaaScreen
import com.usesense.sdk.ui.compose.screens.HaaStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Locale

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
}

/**
 * The progress screen (SDK-36, 16.4): opened from a deep link, a
 * notification or the host's `UseSenseAddress.open`. Swaps a link's one-time
 * code for the address token first (API-20). Not exported: only this app's
 * own code starts it.
 */
internal class AddressProgressActivity : ComponentActivity() {
    private val state = ProgressScreenState()
    private lateinit var store: AddressStore

    /** POST_NOTIFICATIONS, asked only after our own explanation (PR-3). */
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        state.remindersOffer = false
        reschedule()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = AddressStore(this)
        setContent { UseSenseTheme { ProgressScreen() } }
        // The code is used once, here, and not kept in the saved state.
        val link = AddressDeepLink.parse(intent.getStringExtra(EXTRA_LINK)?.let(Uri::parse))
        val api = intent.getStringExtra(EXTRA_API) ?: AddressDefaults.API_BASE_URL
        intent.removeExtra(EXTRA_LINK)
        lifecycleScope.launch { start(link?.takeIf { savedInstanceState == null }, api) }
    }

    private suspend fun start(link: AddressDeepLink?, api: String) {
        state.loading = true
        state.error = null
        val code = link?.exchangeCode
        if (code != null && !holdsWindowToken(link)) {
            try {
                val body = withContext(Dispatchers.IO) { AddressClient(api).exchange(code, store.bindingId()) }
                val token = AddressToken.fromExchange(body, api, link.windowId, link.claimId)
                if (token == null) {
                    fail("Something went wrong opening this link. Please try again.", retry = false)
                    return
                }
                if (token.isObservation) {
                    // The window's token: the one this module keeps.
                    store.saveToken(token)
                } else {
                    // An address token is for a claim prompt; it never replaces the window's token.
                    claimToken = token
                }
                AddressNotifications.schedule(this, store, LocalPrompt.decodeList(body, System.currentTimeMillis()))
            } catch (e: FlowError) {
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
        }
        load()
    }

    /** An address token from a claim prompt, for this screen only. */
    private var claimToken: AddressToken? = null

    /** A native SDK that already holds the window's observation token ignores the link's code. */
    private fun holdsWindowToken(link: AddressDeepLink): Boolean {
        val window = link.windowId ?: return false
        val held = store.token() ?: return false
        return held.isObservation && held.windowId == window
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

    private suspend fun load() {
        val token = store.token() ?: claimToken
        if (token == null) {
            fail("There is nothing to show here yet. Open the link in your latest message from the app.", retry = false)
            return
        }
        if (token.windowId == null) {
            // An address token for a claim with no window: nothing to count yet.
            state.loading = false
            state.progress = null
            state.error = "You do not have an address check running right now."
            return
        }
        try {
            val body = withContext(Dispatchers.IO) { AddressClient(token.apiBaseUrl).progress(token) }
            state.progress = ProgressView.decode(body)
            state.loading = false
            state.withdrawn.clear()
            state.withdrawn.addAll(store.withdrawn())
            state.remindersOffer = AddressNotifications.canAsk(this)
            AddressNotifications.schedule(this, store, LocalPrompt.decodeList(body, System.currentTimeMillis()))
            reschedule()
            if (state.progress?.state == "ended") AddressNotifications.cancelAll(this, store)
        } catch (e: FlowError) {
            if (e.code == FlowError.Code.TOKEN_EXPIRED || e.code == FlowError.Code.TOKEN_INVALID) {
                // SDK-8: a revoked or expired token is forgotten with what it scheduled.
                AddressNotifications.cancelAll(this, store)
                store.clearToken()
                fail("This check has finished, or its link has expired.", retry = false)
            } else {
                fail("We could not load your progress. Check your connection and try again.", retry = true)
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
        state.checkInResult = null
        state.notice = null
        state.checkInStatus = "Checking where you are"
        // Our screen came first (PR-3): the grant is recorded, best effort, before any prompt.
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                AddressClient(token.apiBaseUrl).consent(token, "address.check_in", "granted", CHECK_IN_COPY_VERSION, Locale.getDefault().toLanguageTag(), CHECK_IN_SCREEN)
            }
        }
        val missing = com.usesense.sdk.flows.LocationFixer.requestable(this).filter {
            androidx.core.content.ContextCompat.checkSelfPermission(this, it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) askCheckInLocation.launch(missing.toTypedArray()) else runCheckInBurst()
    }

    private fun runCheckInBurst() {
        val burstId = com.usesense.sdk.flows.HaaBurst.newId()
        val fixer = com.usesense.sdk.flows.LocationFixer(this)
        lifecycleScope.launch {
            if (fixer.currentGrant().canLocate) {
                fixer.start(com.usesense.sdk.flows.CheckInCapture.BURST_WAIT_MS, null) { _, _ -> }
                val deadline = android.os.SystemClock.elapsedRealtime() + com.usesense.sdk.flows.CheckInCapture.BURST_WAIT_MS + 500
                while (fixer.isRunning && android.os.SystemClock.elapsedRealtime() < deadline) kotlinx.coroutines.delay(200)
                fixer.cancel()
            }
            val burst = com.usesense.sdk.flows.HaaBurst.encode(burstId, fixer.keptReadings)
            beginCheckInFace(burst)
        }
    }

    private suspend fun beginCheckInFace(burst: org.json.JSONObject) {
        val token = store.token() ?: return endCheckIn(null)
        state.checkInStatus = "Next, a selfie"
        val client = AddressClient(token.apiBaseUrl)
        val session = try {
            withContext(Dispatchers.IO) { com.usesense.sdk.flows.FlowsClient.decodeSession(client.checkInInitSession(token)) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            return endCheckIn("We could not start the check-in. Check your connection and try again.")
        }
        val config = (com.usesense.sdk.UseSense.currentConfig ?: com.usesense.sdk.UseSenseConfig(apiKey = "address_check_in")).copy(
            apiKey = "address_check_in",
            environment = com.usesense.sdk.UseSenseEnvironment.AUTO,
            baseUrl = token.apiBaseUrl.trimEnd('/'),
            showResultScreens = false,
        )
        val callback = object : com.usesense.sdk.UseSenseCallback {
            override fun onSuccess(result: com.usesense.sdk.UseSenseResult) {
                lifecycleScope.launch { submitCheckIn(token, burst, result.sessionId) }
            }

            override fun onError(error: com.usesense.sdk.UseSenseError) {
                endCheckIn("The selfie did not work. Please try again.")
            }

            override fun onCancelled() {
                endCheckIn(null)
            }
        }
        com.usesense.sdk.ui.HostedPageActivity.startWithPrebuiltSession(
            context = this,
            config = config,
            response = session,
            sessionType = com.usesense.sdk.SessionType.ENROLLMENT,
            callback = callback,
            refreshSession = { withContext(Dispatchers.IO) { com.usesense.sdk.flows.FlowsClient.decodeSession(client.checkInInitSession(token)) } },
        )
    }

    private suspend fun submitCheckIn(token: AddressToken, burst: org.json.JSONObject, sessionId: String) {
        state.checkInStatus = "Sending your check-in"
        val answer = try {
            withContext(Dispatchers.IO) { AddressClient(token.apiBaseUrl).submitCheckIn(token, burst, sessionId) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            return endCheckIn("We could not send your check-in. Check your connection and try again.")
        }
        val result = com.usesense.sdk.flows.CheckInCapture.decodeResult(answer)
        state.checkInStatus = null
        if (result != null) {
            state.checkInResult = com.usesense.sdk.flows.CheckInCapture.resultText(result)
            state.checkInGood = com.usesense.sdk.flows.CheckInCapture.isGood(result)
        }
        load()
    }

    private fun endCheckIn(notice: String?) {
        state.checkInStatus = null
        state.notice = notice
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

    private fun withdraw(purpose: String) {
        val token = store.token() ?: return
        state.busy = true
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { AddressClient(token.apiBaseUrl).withdraw(token, purpose, COPY_VERSION, Locale.getDefault().toLanguageTag(), COLLECTED_SCREEN) }.isSuccess
            }
            state.busy = false
            if (ok) {
                store.addWithdrawn(purpose)
                state.withdrawn.add(purpose)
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
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { AddressClient(token.apiBaseUrl).stop(token) }.isSuccess }
            state.busy = false
            if (ok) {
                AddressNotifications.cancelAll(this@AddressProgressActivity, store)
                state.notice = "Your address check has stopped."
                load()
            } else {
                state.notice = "That did not go through. Check your connection and try again."
            }
        }
    }

    @Composable
    private fun ProgressScreen() {
        val p = state.progress
        val title = when {
            state.showCollected -> "What's collected and how to stop"
            state.loading -> "Your address check"
            state.error != null -> "Your address check"
            p != null -> p.headline()
            else -> "Your address check"
        }
        HaaScreen(
            screenKey = Triple(state.showCollected, state.loading, state.error),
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
        p.healthText()?.let { (text, needsFix) ->
            HaaStatus(text, good = !needsFix)
            if (needsFix) Link("Fix phone settings") { openAppSettings() }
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
                    "You can check in now, at the address. We read your location once, then take a selfie to confirm it is you."
                } else {
                    "Your next check-in opens at ${time.format(java.util.Date(p.nextOpensAtMs))}."
                }
                "door_capture" -> "When you are at the address in daylight, take photos of the front from the app's verification screen."
                else -> if (p.state == "ended") "Nothing more to do." else "Nothing to do now. Keep your phone with you."
            },
        )
        state.checkInResult?.let {
            Spacer(Modifier.height(10.dp))
            HaaStatus(it, good = state.checkInGood)
        }
        if (p.nextAction == "check_in" && p.nextAvailableNow && p.state != "ended" && "address.check_in" !in state.withdrawn) {
            val status = state.checkInStatus
            if (status != null) {
                Spacer(Modifier.height(10.dp))
                HaaStatus(status)
            } else {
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

    @Composable
    private fun Link(text: String, onClick: () -> Unit) {
        Text(
            text,
            style = USType.body.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
            color = UseSenseTheme.colors.primary,
            modifier = Modifier
                .clickable(role = Role.Button) { onClick() }
                .padding(vertical = 8.dp),
        )
    }

    companion object {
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
