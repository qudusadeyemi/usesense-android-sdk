package com.usesense.sdk.address

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.usesense.sdk.flows.ConsentLocale
import com.usesense.sdk.flows.FlowError
import com.usesense.sdk.flows.FlowsClient
import com.usesense.sdk.flows.HaaRefusal
import com.usesense.sdk.flows.ObservationActionConfig
import com.usesense.sdk.ui.compose.UseSenseTheme
import com.usesense.sdk.ui.compose.screens.HaaBody
import com.usesense.sdk.ui.compose.screens.HaaChoice
import com.usesense.sdk.ui.compose.screens.HaaLink
import com.usesense.sdk.ui.compose.screens.HaaScreen
import com.usesense.sdk.ui.compose.screens.HaaStatus
import kotlinx.coroutines.Dispatchers
import com.usesense.sdk.flows.observationSetup
import com.usesense.sdk.flows.recordAddressConsent
import com.usesense.sdk.flows.registerAndroidDeviceKey
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * The `observation` action's setup (spec 8.6 steps 1 to 7): our own screen
 * before every system prompt, the consents recorded (and their 204 awaited)
 * before each prompt, location while in use, location all the time (the
 * Android 10 prompt, or on Android 11 and later the settings page it opens),
 * physical activity and notifications (both optional), then the setup call,
 * the battery walkthrough from the server, and the setup test. A refusal
 * never loops (SDK-22): setup goes on with the check_in route and says so.
 *
 * Started by the Flow runner; not exported. Answers [RESULT_OK] when setup
 * is done (the runner hands back `pending` / `awaiting_observation`),
 * [RESULT_RELOAD] when the run must be read again (the window ended, or the
 * runner's hand-over was lost and could not be restored), and
 * RESULT_CANCELED only when the person left from the first screen. A process
 * death mid-setup is survived: the hand-over (run id, API, window id, the
 * action's config) is in the saved state and the run token sealed in
 * [AddressStore] until the screen closes.
 */
internal class ObservationSetupActivity : ComponentActivity() {
    /** What the runner hands over, kept out of the intent (the run token is in it). */
    class Pending(val client: FlowsClient, val apiBaseUrl: String, val windowId: String?, val config: ObservationActionConfig)

    private class UiState {
        var stage by mutableStateOf(SetupStage.EXPLAIN)
        var busy by mutableStateOf(false)
        var notice by mutableStateOf<String?>(null)
        var error by mutableStateOf<String?>(null)
        /** The unannounced slot's start the person has selected, minutes of the day (RE-24). */
        var slot by mutableStateOf<Int?>(null)
    }

    private val ui = UiState()
    private lateinit var pending: Pending
    private val visited = LinkedHashSet<SetupStage>()
    private val consents = ArrayList<SetupRequest.Consent>()
    private var backgroundConsented = false
    private var activityConsented = false
    private var route: String? = null
    private var walkthrough: Walkthrough? = null
    private var windowId: String? = null
    private var restricted = false
    /** The unannounced slot's start once the person confirmed it, "HH:MM" Place time. */
    private var slotStart: String? = null

    private val obs by lazy { ObservationStore(this) }

    private val askLocation = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        noteAsked(PermissionStates.FINE)
        advance()
    }
    private val askBackground = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        noteAsked(PermissionStates.BACKGROUND)
        advance()
    }
    private val askActivity = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        noteAsked(PermissionStates.ACTIVITY)
        advance()
    }
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        noteAsked(PermissionStates.NOTIFICATIONS)
        advance()
    }
    private val openSetting = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val handed = current
        // After a process death the runner's hand-over is gone: the saved state and the sealed run token give it back.
        val p = handed ?: savedInstanceState?.let { restorePending(it) }
        if (p == null) {
            // Truly lost: the runner reads the run again rather than cancel it.
            setResult(RESULT_RELOAD)
            finish()
            return
        }
        pending = p
        if (handed != null && savedInstanceState == null) {
            val app = applicationContext
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching { AddressStore(app).saveSetupRunToken(p.client.runId, p.client.runToken, p.apiBaseUrl) }
            }
        }
        windowId = p.windowId
        savedInstanceState?.let(::restore)
        if (savedInstanceState == null) ui.stage = SetupFlow.first(facts())
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Only the first screen can be left; later stages run forward (no prompt is shown twice).
                if (ui.stage == SetupStage.EXPLAIN && !ui.busy) {
                    setResult(Activity.RESULT_CANCELED)
                    finish()
                }
            }
        })
        setContent { UseSenseTheme { Screen() } }
        if (ui.stage == SetupStage.SUBMIT && savedInstanceState != null) submit()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing && ::pending.isInitialized) {
            val app = applicationContext
            val runId = pending.client.runId
            setupScope.launch { runCatching { AddressStore(app).clearSetupRunToken(runId) } }
        }
    }

    /** The runner's hand-over rebuilt from [b] and the sealed run token; null when either is gone. */
    private fun restorePending(b: Bundle): Pending? {
        val runId = b.getString(STATE_RUN) ?: return null
        val api = b.getString(STATE_API) ?: return null
        val config = b.getString(STATE_CONFIG)?.let { runCatching { ObservationActionConfig.decode(JSONObject(it)) }.getOrNull() } ?: return null
        val token = runCatching { AddressStore(this).setupRunToken(runId) }.getOrNull() ?: return null
        return Pending(FlowsClient(runId, token, api), api, b.getString(STATE_PENDING_WINDOW), config)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // The hand-over without the run token (sealed in AddressStore instead).
        outState.putString(STATE_RUN, pending.client.runId)
        outState.putString(STATE_API, pending.apiBaseUrl)
        outState.putString(STATE_PENDING_WINDOW, pending.windowId)
        outState.putString(STATE_CONFIG, pending.config.toJson().toString())
        outState.putString("stage", ui.stage.name)
        outState.putStringArrayList("visited", ArrayList(visited.map { it.name }))
        outState.putBoolean("bg", backgroundConsented)
        outState.putBoolean("act", activityConsented)
        outState.putString("route", route)
        outState.putString("window", windowId)
        outState.putBoolean("restricted", restricted)
        outState.putString("slot_start", slotStart)
        ui.slot?.let { outState.putInt("slot", it) }
        outState.putStringArrayList("consents", ArrayList(consents.map { it.toJson().toString() }))
    }

    private fun restore(b: Bundle) {
        b.getString("stage")?.let { s -> runCatching { ui.stage = SetupStage.valueOf(s) } }
        b.getStringArrayList("visited")?.forEach { s -> runCatching { visited += SetupStage.valueOf(s) } }
        backgroundConsented = b.getBoolean("bg")
        activityConsented = b.getBoolean("act")
        route = b.getString("route")
        windowId = b.getString("window") ?: windowId
        restricted = b.getBoolean("restricted")
        slotStart = b.getString("slot_start")
        if (b.containsKey("slot")) ui.slot = b.getInt("slot")
        b.getStringArrayList("consents")?.forEach { raw ->
            runCatching {
                val o = JSONObject(raw)
                consents += SetupRequest.Consent(o.getString("purpose"), o.getString("text_version"), o.getString("locale"), o.getString("screen_id"))
            }
        }
        windowId?.let { w -> walkthrough = obs.window(w)?.walkthrough }
    }

    // ── Facts and stages ─────────────────────────────────────────────────────

    private fun declared(): Set<String> = runCatching {
        packageManager.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS).requestedPermissions?.toSet()
    }.getOrNull().orEmpty()

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun facts(): SetupFacts {
        val d = declared()
        val api = Build.VERSION.SDK_INT
        return SetupFacts(
            api = api,
            passiveOffered = pending.config.passiveOffered && ObservationCapabilities.detect(this).contains(ObservationCapabilities.OBSERVATION),
            backgroundConsented = backgroundConsented,
            foregroundGranted = granted(PermissionStates.FINE) || granted(PermissionStates.COARSE),
            precise = granted(PermissionStates.FINE),
            backgroundGranted = api < 29 || granted(PermissionStates.BACKGROUND),
            // As announced (activity_v1): only when the host declared ACTIVITY_RECOGNITION.
            activityAvailable = PermissionStates.ACTIVITY in d,
            notificationsAskable = AddressNotifications.canAsk(this),
            route = route,
            batteryRestricted = restricted,
            unannouncedSlot = pending.config.unannouncedSlotHours != null,
            visited = visited,
        )
    }

    private fun noteAsked(permission: String) {
        obs.putFlag(ObservationStore.ASKED_PREFIX + permission, true)
        val forever = !granted(permission) && !ActivityCompat.shouldShowRequestPermissionRationale(this, permission)
        obs.putFlag("denied_forever.$permission", forever)
    }

    /** Moves to the stage after the current one. */
    private fun advance() {
        val f = facts()
        val next = SetupFlow.next(ui.stage, f)
        visited += ui.stage
        ui.notice = null
        ui.busy = false
        ui.stage = next
        when (next) {
            SetupStage.SUBMIT -> submit()
            SetupStage.DONE -> done()
            else -> Unit
        }
    }

    private fun done() {
        setResult(Activity.RESULT_OK)
        finish()
    }

    // ── Consents (Phase 1 contract: recorded, 204 awaited, before the prompt) ─

    private suspend fun recordConsent(purpose: String, version: String, screen: String): Boolean {
        val locale = ConsentLocale.tag()
        for (attempt in 0 until 2) {
            val ok = withContext(Dispatchers.IO) {
                runCatching { pending.client.recordAddressConsent(purpose, "granted", version, screen, locale) }.isSuccess
            }
            if (ok) {
                consents.removeAll { it.purpose == purpose }
                consents += SetupRequest.Consent(purpose, version, ConsentLocale.normalize(locale), screen)
                return true
            }
        }
        return false
    }

    private fun agreeBackground() {
        ui.busy = true
        lifecycleScope.launch {
            val c = pending.config
            val ok = recordConsent(
                BACKGROUND_PURPOSE,
                c.backgroundConsentVersion ?: DEFAULT_BACKGROUND_VERSION,
                c.backgroundConsentScreen ?: DEFAULT_BACKGROUND_SCREEN,
            )
            ui.busy = false
            if (!ok) {
                ui.notice = HaaRefusal.CONSENT_FAILED
                return@launch
            }
            backgroundConsented = true
            advance()
        }
    }

    private fun agreeActivity() {
        ui.busy = true
        lifecycleScope.launch {
            val c = pending.config
            val ok = recordConsent(ACTIVITY_PURPOSE, c.activityConsentVersion ?: DEFAULT_ACTIVITY_VERSION, c.activityConsentScreen ?: DEFAULT_ACTIVITY_SCREEN)
            ui.busy = false
            if (!ok) {
                ui.notice = HaaRefusal.CONSENT_FAILED
                return@launch
            }
            activityConsented = true
            if (Build.VERSION.SDK_INT >= 29 && !granted(PermissionStates.ACTIVITY)) askActivity.launch(PermissionStates.ACTIVITY) else advance()
        }
    }

    // ── The setup call ───────────────────────────────────────────────────────

    private fun submit() {
        ui.busy = true
        ui.error = null
        val f = facts()
        val test = SetupRequest.willTest(f)
        val platform = AddressObservation.platformFactory(this)
        lifecycleScope.launch {
            val factsNow = withContext(Dispatchers.IO) { platform.facts(AddressObservation.askedPermissions(applicationContext), AddressObservation.permanentlyDenied(applicationContext)) }
            // Contract section 2: outside sandbox the server reads background readiness from the app attested
            // when this install registers its device key under the run token, so that comes first, awaited. A
            // refusal (app_mismatch, attestation_invalid) or a failure just goes on: setup then answers check_in.
            registerRunKey()
            val caps = ObservationCapabilities.detect(this@ObservationSetupActivity)
            val body = SetupRequest.build(windowId, consents, SetupRequest.device(this@ObservationSetupActivity), caps, factsNow.permissions, factsNow.power, test, slotStart)
            val answer = try {
                withContext(Dispatchers.IO) { pending.client.observationSetup(body, AddressObservation.appId(applicationContext)) }
            } catch (e: FlowError) {
                ui.busy = false
                if (e.serverCode == "window_ended" || e.serverCode == "window_not_found") {
                    setResult(RESULT_RELOAD)
                    finish()
                } else {
                    ui.error = "We could not finish setting up. Check your connection and try again."
                }
                return@launch
            }
            // Off the main thread: sealing the token and window (Keystore), the queue, Play services registrations.
            val activityGranted = activityConsented && granted(activityPermission())
            val window = withContext(Dispatchers.IO) { runCatching { applyAnswer(answer, test, activityGranted) }.getOrNull() }
            ui.busy = false
            if (window == null) {
                ui.error = "Something went wrong setting up. Please try again."
                return@launch
            }
            windowId = window.windowId
            route = window.route
            walkthrough = window.walkthrough
            restricted = window.isPassive && SetupFlow.batteryRestricted(factsNow.power, window.walkthrough != null)
            advance()
        }
    }

    /** Registers the install's device key under the run token (scope `run:<id>`), waiting at most [RUN_KEY_WAIT_MS]. */
    private suspend fun registerRunKey() {
        val client = pending.client
        val store = AddressStore(applicationContext)
        val registration = AddressDeviceKey.registerAsync(store, AddressDeviceKey.runScope(client.runId), { body -> client.registerAndroidDeviceKey(body) })
        AddressDeviceKey.awaitAtMost(registration, RUN_KEY_WAIT_MS)
    }

    /**
     * Keeps what the setup answer gives (contract section 3): the
     * observation token (sealed, SDK-8), the window, the local prompts, and
     * on the passive route the wake-ups, the floor and the setup test.
     * Registers the device key with the window so batches can be signed.
     */
    private fun applyAnswer(answer: JSONObject, setupTestPlanned: Boolean, activityGranted: Boolean): ObservationWindow? {
        val api = pending.apiBaseUrl
        val window = ObservationWindow.fromSetup(
            answer, api, activityGranted, pending.config.profile,
            unannouncedSlotStart = slotStart,
            unannouncedSlotHours = pending.config.unannouncedSlotHours ?: UnannouncedCheckIn.DEFAULT_SLOT_HOURS,
        ) ?: return null
        val token = answer.optStringOrNull("observation_token") ?: return null
        val addressStore = AddressStore(applicationContext)
        val held = AddressToken(token, window.windowId, null, answer.optStringOrNull("token_expires_at")?.let(::parseIso) ?: 0L, api, AddressToken.OBSERVATION)
        addressStore.saveToken(held)
        val now = System.currentTimeMillis()
        runCatching { AddressNotifications.schedule(applicationContext, addressStore, LocalPrompt.decodeList(answer, now, window.windowId), now) }
        AddressObservation.begin(applicationContext, window, setupTest = setupTestPlanned && window.isPassive)
        // RE-24: a reminder at the start of the chosen slot on every remaining day, on either route.
        runCatching {
            val t = AddressObservation.clock()
            AddressNotifications.schedule(applicationContext, addressStore, UnannouncedCheckIn.reminders(window, t), t)
        }
        AddressDeviceKey.registerAsync(addressStore, AddressDeviceKey.windowScope(window.windowId), { body ->
            AddressClient(api).registerAndroidDeviceKey(held, body)
        })
        return window
    }

    /** The slot starts offered (RE-24): inside the check-in slots the action sent, else the fixed list. */
    private fun slotOptions(): List<Int> {
        val hours = pending.config.unannouncedSlotHours ?: UnannouncedCheckIn.DEFAULT_SLOT_HOURS
        val slots = pending.config.checkInSlots.mapNotNull { (s, e) ->
            val a = DailyPeriod.minutes(s) ?: return@mapNotNull null
            val b = DailyPeriod.minutes(e) ?: return@mapNotNull null
            TimeRange(a, b)
        }
        return UnannouncedCheckIn.slotStarts(slots, hours)
    }

    private fun confirmSlot() {
        val picked = ui.slot ?: UnannouncedCheckIn.preselected(slotOptions()) ?: return
        slotStart = DailyPeriod.hhmm(picked)
        advance()
    }

    private fun activityPermission() = if (Build.VERSION.SDK_INT >= 29) PermissionStates.ACTIVITY else PermissionStates.ACTIVITY_GMS

    // ── Battery walkthrough (SDK-23, SDK-24) ─────────────────────────────────

    private fun launchStep(step: Walkthrough.Step) {
        val intent = WalkthroughIntents.build(step.intent, packageName)
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        val target = intent?.takeIf { it.resolveActivity(packageManager) != null } ?: fallback
        try {
            openSetting.launch(target)
        } catch (_: ActivityNotFoundException) {
            runCatching { openSetting.launch(fallback) }
        } catch (_: SecurityException) {
            runCatching { openSetting.launch(fallback) }
        }
    }

    /** "Done" or "I can't change this": a heartbeat records the state, and setup goes on (SDK-24). */
    private fun leaveBattery(reason: String) {
        windowId?.let { AddressObservation.schedulerFactory(applicationContext).enqueueHeartbeat(it, reason) }
        advance()
    }

    // ── Screens ──────────────────────────────────────────────────────────────

    @Composable
    private fun Screen() {
        val home = pending.config.profile != "shop"
        val error = ui.error
        if (error != null) {
            HaaScreen(screenKey = "error", illustration = AddressIllustrations.forSetup(ui.stage, failed = true), title = "Setting up your address check", primaryText = "Try again", onPrimary = { submit() }, busy = ui.busy) {
                HaaBody(error)
            }
            return
        }
        when (ui.stage) {
            SetupStage.EXPLAIN -> HaaScreen(
                screenKey = ui.stage,
                illustration = AddressIllustrations.forSetup(ui.stage),
                title = ObservationCopy.headline(home),
                primaryText = "Continue",
                onPrimary = { agreeBackground() },
                busy = ui.busy,
                notice = ui.notice,
                secondaryText = "Check in instead",
                onSecondary = { advance() },
            ) {
                ObservationCopy.disclosure(appLabel(), home).forEach { HaaBody(it); Spacer(Modifier.height(8.dp)) }
            }
            SetupStage.LOCATION -> HaaScreen(
                screenKey = ui.stage,
                illustration = AddressIllustrations.forSetup(ui.stage),
                title = "Allow your location",
                primaryText = "Continue",
                onPrimary = { askLocation.launch(arrayOf(PermissionStates.FINE, PermissionStates.COARSE)) },
            ) {
                HaaBody("Next, your phone asks to use your location. Choose Precise, and allow it while using the app.")
            }
            SetupStage.BACKGROUND -> HaaScreen(
                screenKey = ui.stage,
                illustration = AddressIllustrations.forSetup(ui.stage),
                title = "Allow location all the time",
                primaryText = if (Build.VERSION.SDK_INT >= 30) "Open settings" else "Continue",
                onPrimary = { askBackground.launch(PermissionStates.BACKGROUND) },
            ) {
                ObservationCopy.background(Build.VERSION.SDK_INT, backgroundLabel(), home).forEach { HaaBody(it); Spacer(Modifier.height(8.dp)) }
            }
            SetupStage.ACTIVITY -> HaaScreen(
                screenKey = ui.stage,
                illustration = AddressIllustrations.forSetup(ui.stage),
                title = "Allow physical activity?",
                primaryText = "Allow",
                onPrimary = { agreeActivity() },
                busy = ui.busy,
                notice = ui.notice,
                secondaryText = "Skip",
                onSecondary = { advance() },
            ) {
                HaaBody("Knowing whether your phone is still or moving lets us take fewer readings, which saves battery. Only still or moving is used, nothing about your health.")
                Spacer(Modifier.height(8.dp))
                HaaBody("This is optional. Your check works without it.")
            }
            SetupStage.NOTIFICATIONS -> HaaScreen(
                screenKey = ui.stage,
                illustration = AddressIllustrations.forSetup(ui.stage),
                title = "Turn on reminders?",
                primaryText = "Turn on",
                // Offered only on Android 13 and later (AddressNotifications.canAsk).
                onPrimary = { askNotifications.launch(PermissionStates.NOTIFICATIONS) },
                secondaryText = "Skip",
                onSecondary = { advance() },
            ) {
                HaaBody("We will tell you if something needs doing, for example if your check stops working or a check-in is due.")
            }
            SetupStage.SLOT -> {
                val hours = pending.config.unannouncedSlotHours ?: UnannouncedCheckIn.DEFAULT_SLOT_HOURS
                val options = slotOptions()
                val selected = ui.slot ?: UnannouncedCheckIn.preselected(options)
                HaaScreen(
                    screenKey = ui.stage,
                    illustration = AddressIllustrations.forSetup(ui.stage),
                    title = "Choose a time you are usually ${if (home) "at home" else "at your shop"}",
                    primaryText = "Continue",
                    onPrimary = { confirmSlot() },
                ) {
                    HaaBody(
                        "Once during your check, we will ask you to check in ${if (home) "at home" else "at your shop"} without warning, " +
                            "at some point inside the $hours hours you choose here. You will have 20 minutes once you open the request.",
                    )
                    Spacer(Modifier.height(8.dp))
                    HaaBody("Times are local time at the address.")
                    Spacer(Modifier.height(10.dp))
                    options.forEach { start ->
                        HaaChoice(UnannouncedCheckIn.label(start, hours), selected = start == selected, onSelect = { ui.slot = start })
                    }
                }
            }
            SetupStage.SUBMIT -> HaaScreen(screenKey = ui.stage, illustration = AddressIllustrations.forSetup(ui.stage), title = "Setting up your address check", primaryText = null, onPrimary = {}) {
                HaaStatus("Setting up")
            }
            SetupStage.BATTERY -> HaaScreen(
                screenKey = ui.stage,
                illustration = AddressIllustrations.forSetup(ui.stage),
                title = "Keep it working overnight",
                primaryText = "Done",
                onPrimary = { leaveBattery("walkthrough_done") },
                secondaryText = "I can't change this",
                onSecondary = { leaveBattery("cant_change") },
            ) {
                HaaBody("Your phone may stop this app in the background to save battery. Change this setting so your check keeps working at night.")
                Spacer(Modifier.height(10.dp))
                val steps = walkthrough?.steps.orEmpty().ifEmpty { listOf(Walkthrough.Step("walkthrough.app_settings", null)) }
                steps.forEachIndexed { i, step ->
                    HaaBody("${i + 1}. ${ObservationCopy.stepText(step)}")
                    HaaLink("Open setting") { launchStep(step) }
                    Spacer(Modifier.height(6.dp))
                }
            }
            SetupStage.TEST -> HaaScreen(screenKey = ui.stage, illustration = AddressIllustrations.forSetup(ui.stage), title = "You're all set", primaryText = "Done", onPrimary = { advance() }) {
                HaaBody(ObservationCopy.testDone(home))
                Spacer(Modifier.height(8.dp))
                HaaBody(ObservationCopy.howToStop())
            }
            SetupStage.CHECK_IN_ROUTE -> HaaScreen(screenKey = ui.stage, illustration = AddressIllustrations.forSetup(ui.stage), title = "Check in instead", primaryText = "Done", onPrimary = { advance() }) {
                ObservationCopy.checkInRoute(home).forEach { HaaBody(it); Spacer(Modifier.height(8.dp)) }
            }
            SetupStage.DONE -> HaaScreen(screenKey = ui.stage, illustration = AddressIllustrations.forSetup(ui.stage), title = "Done", primaryText = null, onPrimary = {}) {}
        }
    }

    private fun appLabel(): String = runCatching { applicationInfo.loadLabel(packageManager).toString() }.getOrDefault("This app")

    private fun backgroundLabel(): String? =
        if (Build.VERSION.SDK_INT >= 30) runCatching { packageManager.backgroundPermissionOptionLabel.toString() }.getOrNull() else null

    companion object {
        /** The runner's hand-over; read once in onCreate. */
        @Volatile internal var current: Pending? = null

        const val RESULT_RELOAD = Activity.RESULT_FIRST_USER + 1

        /** How long the setup call waits for the run key registration (a StrongBox key can take seconds to make). */
        const val RUN_KEY_WAIT_MS = 10_000L

        private const val STATE_RUN = "pending_run"
        private const val STATE_API = "pending_api"
        private const val STATE_PENDING_WINDOW = "pending_window"
        private const val STATE_CONFIG = "pending_config"

        /** Work that must outlive the screen (forgetting the sealed run token). */
        private val setupScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

        const val BACKGROUND_PURPOSE = "address.background_location"
        const val ACTIVITY_PURPOSE = "address.physical_activity"
        /** Used only when the action carries no consent_texts (the server always sends them). */
        const val DEFAULT_BACKGROUND_VERSION = "address.background_location.v1"
        const val DEFAULT_BACKGROUND_SCREEN = "address.setup.background_location"
        const val DEFAULT_ACTIVITY_VERSION = "address.physical_activity.v1"
        const val DEFAULT_ACTIVITY_SCREEN = "address.setup.physical_activity"

        fun intent(context: Context): Intent = Intent(context, ObservationSetupActivity::class.java)
    }
}

/** The settings intent of a walkthrough step; `{package}` in `data` is this app's package. */
internal object WalkthroughIntents {
    fun build(i: Walkthrough.StepIntent?, packageName: String): Intent? {
        if (i == null) return null
        val intent = Intent(i.action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (i.pkg != null && i.cls != null) intent.setClassName(i.pkg, i.cls) else if (i.pkg != null) intent.setPackage(i.pkg)
        i.data?.let { d -> intent.data = Uri.parse(d.replace("{package}", packageName)) }
        return intent
    }
}

/**
 * The words of setup. Step 1 is the prominent disclosure Play requires
 * before the background location prompt: what is collected, that it is
 * collected when the app is closed, why, when it stops and how to stop it.
 */
internal object ObservationCopy {
    fun headline(home: Boolean) = if (home) "We'll confirm where you live over a few nights" else "We'll confirm where you trade over a few days"

    fun disclosure(app: String, home: Boolean): List<String> = listOf(
        "$app collects your phone's location to confirm your ${if (home) "home" else "shop"} address, even when the app is closed or not in use.",
        "What is collected: your phone's location a few times an hour, ${if (home) "mostly at night" else "during opening hours"}; the Wi-Fi and mobile networks your phone can see, scrambled on the phone (never network names); and, if you allow it, whether the phone is still or moving.",
        "It stops by itself when the check ends, after a few ${if (home) "nights" else "days"}. You can stop it at any time from the address check screen, or by turning off location for this app.",
        "If you prefer, you can check in at the address instead.",
    )

    fun background(api: Int, label: String?, home: Boolean): List<String> {
        val why = "So we can confirm your address while the app is closed, your phone needs to allow location all the time${if (home) " at night" else ""}."
        return if (api >= 30) {
            listOf(why, "On the next screen, choose \"${label ?: "Allow all the time"}\". Then come back to this app.")
        } else {
            listOf(why, "Next, your phone asks about location. Choose \"Allow all the time\".")
        }
    }

    fun testDone(home: Boolean) =
        "Keep your phone with you and switched on. We'll tell you if it's working before ${if (home) "tonight" else "your next opening hours"}."

    fun howToStop() = "You can see your progress and stop the check at any time from the address check screen."

    fun checkInRoute(home: Boolean): List<String> = listOf(
        if (home) "We'll ask you to check in at home on three days instead." else "We'll ask you to check in at your shop on three days instead.",
        "Each check-in takes about ten seconds: we read your location once, then take a selfie to confirm it is you. We'll remind you when a check-in is due.",
    )

    /**
     * A walkthrough step's words (contract section 8): the server's `text`,
     * in the walkthrough's locale, as is; only without it the local line for
     * its key. The key itself is never shown.
     */
    fun stepText(step: Walkthrough.Step): String = step.text?.takeIf { it.isNotBlank() } ?: walkthroughText(step.textKey)

    /** The server's walkthrough keys, worded; an unknown key gets a general line. */
    fun walkthroughText(key: String): String = when {
        key.contains("battery_optim") || key.contains("unrestricted") -> "Open battery settings for this app and choose Unrestricted (or Don't optimise)."
        key.contains("autostart") || key.contains("auto_start") || key.contains("auto_launch") -> "Allow this app to start automatically."
        key.contains("sleeping") || key.contains("deep_sleep") -> "Make sure this app is not in the list of sleeping apps."
        key.contains("background") -> "Allow this app to run in the background."
        key.contains("lock") -> "Lock this app in recent apps so it is not closed."
        else -> "Open this app's settings and allow it to run in the background without battery limits."
    }
}
