package com.usesense.sdk.address

import android.app.Activity
import android.content.Context
import android.content.Intent
import com.usesense.sdk.flows.AddressFlowExtension
import com.usesense.sdk.flows.FlowRunnerExtensions
import kotlinx.coroutines.launch

/**
 * The address module (HaA spec 8.3, 8.5 to 8.11): the address token held
 * encrypted on the device, the progress screen, local notifications for the
 * window, the reminder deep link, and (Phase 2) background observation
 * after the person agreed to it in a Flow's observation step.
 *
 * This is the optional module `ai.usesense:sdk-address`. Call [configure]
 * with a context once in `Application.onCreate`: it registers the module
 * with the Flow runner ([register]), so a Flow's address, location,
 * check-in, door and visit steps are announced and shown, and lets the
 * module's receivers and work run after a cold start or a reboot.
 *
 * Deep links use the organisation's own scheme (`deep_link_scheme`, set in
 * the dashboard), never a scheme shared between apps. The host app registers
 * that scheme in an intent filter on one of its activities, gives the same
 * value to [configure], and passes each intent to [handle]. See README,
 * "Address prompts".
 */
object AddressCheck {

    /**
     * Registers the module with the Flow runner (`UseSenseFlows.run`), so it
     * announces the Human at Address capabilities and shows those steps.
     * [configure] calls it; call it yourself only if you do not call
     * [configure]. Without it the runner treats the module as absent: the
     * server sends a plain form for an address step. Safe to call more than once.
     */
    @JvmStatic
    fun register() {
        FlowRunnerExtensions.register(AddressFlowExtension)
    }

    @Volatile private var scheme: String? = null

    /**
     * Sets the deep link scheme of your organisation's reminder links
     * (`addressDeepLinkScheme`: the `deep_link_scheme` set in the
     * dashboard), for example in `Application.onCreate`. [handle] takes only
     * links on this scheme. Surrounding spaces are trimmed and letters
     * lowercased (schemes are case-insensitive), so `"AcmeBank"` sets
     * `acmebank`. A scheme the server would refuse (not 3 to 64 of `a-z`,
     * `0-9`, `+`, `.`, `-` starting with a letter, or a shared or reserved
     * one such as `http`, `usesense-address` or `usesense-...`) is not set:
     * this never throws; it returns false and logs why, and [handle] then
     * takes no link.
     *
     * @return true when the scheme was set.
     */
    @JvmStatic
    fun configure(addressDeepLinkScheme: String): Boolean {
        register()
        val normalised = addressDeepLinkScheme.trim().lowercase(java.util.Locale.ROOT)
        if (!AddressScheme.valid(normalised)) {
            runCatching { android.util.Log.w("AddressCheck", "addressDeepLinkScheme \"$addressDeepLinkScheme\" is not a scheme the server accepts; reminder links are not handled") }
            scheme = null
            return false
        }
        scheme = normalised
        return true
    }

    /**
     * Call once in `Application.onCreate` (spec 8.11, SDK-41). Registers
     * again what a cold start dropped (geofences, location updates and
     * activity transitions of a window still collecting), stops a window past
     * its end, and sends each window's launch heartbeat. Does nothing when no
     * address check runs on this phone. Never throws.
     */
    @JvmStatic
    fun configure(context: Context) {
        register()
        val app = context.applicationContext
        appContext = app
        // Off the main thread: it reads the sealed window list and may open the queue.
        stopScope.launch {
            runCatching { AddressObservation.restoreAll(app, reason = "launch") }
                .onFailure { runCatching { android.util.Log.w("AddressCheck", "configure: observation not restored (${it.javaClass.simpleName})") } }
            // Alarms do not survive a reboot: the reminders still to come are set again.
            if (AddressStore.hasScheduled(app)) runCatching { AddressNotifications.reschedule(app, AddressStore(app)) }
        }
    }

    /** [configure] with a context and the reminder links' scheme together. */
    @JvmStatic
    fun configure(context: Context, addressDeepLinkScheme: String): Boolean {
        configure(context)
        return configure(addressDeepLinkScheme)
    }

    @Volatile private var appContext: Context? = null

    /**
     * The address check this phone follows, without a network call: its
     * window, route, health and what it is waiting for, as last seen. Null
     * when no check runs on this phone.
     */
    @JvmStatic
    fun status(context: Context): ObservationStatus? {
        val store = AddressStore(context)
        val token = store.token() ?: return null
        val w = token.windowId ?: return null
        val obs = ObservationStore(context)
        val window = obs.window(w)
        val progress = obs.lastProgress(w)
        return ObservationStatus(
            windowId = w,
            route = window?.route ?: progress?.optStringOrNull("route"),
            collecting = window?.let { ObservationGate.inCollection(it, System.currentTimeMillis()) } ?: false,
            health = window?.health ?: progress?.optStringOrNull("health"),
            unitsConfirmed = progress?.optInt("confirmed", -1)?.takeIf { it >= 0 },
            unitsNeeded = progress?.optInt("needed", -1)?.takeIf { it >= 0 },
            nextAction = progress?.optStringOrNull("next_action"),
            endsAtMs = window?.endsAtMs?.takeIf { it > 0 } ?: progress?.optLong("ends_at_ms", 0L)?.takeIf { it > 0 },
            queuedBursts = runCatching { ObservationQueue.shared(context).depth(w) }.getOrDefault(0),
            notWorkingReason = runCatching { AddressObservation.notWorkingReason(context, w, System.currentTimeMillis()) }.getOrNull(),
        )
    }

    /**
     * Opens the progress screen (and from it a check-in or door capture)
     * when an address check runs on this phone; [callback] hears when the
     * screen closes, with the status then. Returns false, and does nothing,
     * when the module holds no token.
     *
     * One callback waits at a time: when this is called while an earlier
     * callback still waits, the earlier one is resolved at once with a null
     * status (superseded: its screen is now reported to this call's
     * callback), so a wrapper's pending promise never hangs.
     */
    @JvmStatic
    fun open(activity: Activity, callback: AddressCheckCallback?): Boolean {
        val store = AddressStore(activity)
        if (store.token() == null) return false
        AddressNotifications.reschedule(activity, store)
        AddressProgressActivity.replaceCloseCallback(callback)?.let { earlier ->
            runCatching { earlier.onClosed(null) }
        }
        activity.startActivity(Intent(activity, AddressProgressActivity::class.java))
        return true
    }

    /**
     * Opens the progress screen for a tap on one of the module's own
     * notifications, when the host routes notification intents through its
     * own activity. Returns false for any other intent. Needs [configure].
     */
    @JvmStatic
    fun handleNotification(intent: Intent?): Boolean {
        val ctx = appContext ?: return false
        if (intent == null) return false
        val n = intent.getStringExtra(AddressNotifications.EXTRA_NOTIFICATION)
        val w = intent.getStringExtra(AddressNotifications.EXTRA_WINDOW)
        if (n == null && w == null && AddressPush.tapLink(intent) == null) return false
        ctx.startActivity(
            Intent(ctx, AddressProgressActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtras(intent),
        )
        return true
    }

    /**
     * Stops the address check this phone follows (SDK-30), customer or host
     * initiated: collection stops at once on the phone (every registration
     * and job, its notifications), what is queued is uploaded, and the
     * server is told (`POST /v1/address/windows/:id/stop`, the window ends
     * `cancelled`). The token is kept so a late upload still works. Returns
     * at once: the work (the sealed token, the queue, Play services) runs off
     * the calling thread, so it is safe on the main thread.
     */
    @JvmStatic
    fun stop(context: Context) {
        val app = context.applicationContext
        stopScope.launch {
            val token = runCatching { AddressStore(app).token() }.getOrNull() ?: return@launch
            val w = token.windowId ?: return@launch
            runCatching { AddressObservation.stop(app, w, "customer", uploadAfter = true) }
            runCatching { AddressClient(token.apiBaseUrl).stop(token) }
        }
    }

    private val stopScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    /** The configured scheme, or null when [configure] has not been called. */
    internal val deepLinkScheme: String? get() = scheme

    /** Tests only. */
    internal fun resetForTest() {
        scheme = null
    }

    /**
     * Opens the progress screen for a `<your scheme>://prompt` link,
     * swapping its one-time code for the address token first. Returns false,
     * and does nothing, for any other intent (and for every intent until
     * [configure] has set the scheme), so it can be called on every intent
     * an activity receives.
     *
     * @param apiBaseUrl the API the run used; the default is production.
     */
    @JvmStatic
    @JvmOverloads
    fun handle(activity: Activity, intent: Intent?, apiBaseUrl: String = AddressDefaults.API_BASE_URL): Boolean {
        val uri = intent?.data ?: return false
        AddressDeepLink.parse(uri, scheme) ?: return false
        activity.startActivity(
            Intent(activity, AddressProgressActivity::class.java)
                .putExtra(AddressProgressActivity.EXTRA_LINK, uri.toString())
                .putExtra(AddressProgressActivity.EXTRA_API, apiBaseUrl),
        )
        return true
    }

    /**
     * Opens the progress screen when an address check is running on this
     * device. Returns false, and does nothing, when the module holds no token.
     */
    @JvmStatic
    fun open(activity: Activity): Boolean {
        val store = AddressStore(activity)
        if (store.token() == null) return false
        AddressNotifications.reschedule(activity, store)
        activity.startActivity(Intent(activity, AddressProgressActivity::class.java))
        return true
    }

    /**
     * Hosted push (optional; your organisation adds its Firebase service
     * account in Sense, Settings, Data). Pass the FCM registration token
     * from `FirebaseMessaging.getInstance().token` and from
     * `FirebaseMessagingService.onNewToken`. The SDK registers it for every
     * address check on this phone, and for ones that start later. Safe on
     * the main thread.
     */
    @JvmStatic
    fun setPushToken(context: Context, fcmToken: String) {
        AddressPush.setToken(context.applicationContext, fcmToken)
    }

    /** True for a message Sense sent (its data keys start `usesense_`). */
    @JvmStatic
    fun isAddressPush(data: Map<String, String>): Boolean = AddressPush.isOurs(data)

    /**
     * Shows a Sense push that arrived while your app is in the foreground
     * (call it from `FirebaseMessagingService.onMessageReceived`; in the
     * background Android shows it and the tap reaches [handleNotification]).
     * Sense's nightly wake (a data-only message, any app state) shows
     * nothing: the SDK takes that night's readings. Returns false, and shows
     * nothing, for anyone else's message.
     */
    @JvmStatic
    fun showPush(context: Context, data: Map<String, String>, title: String?, body: String?): Boolean =
        AddressPush.show(context.applicationContext, data, title, body)

    /** True when an address check is running on this device (a token is held). */
    @JvmStatic
    fun isActive(context: Context): Boolean = AddressStore(context).token() != null

    /**
     * Forgets everything the module holds on this device: the tokens, the
     * scheduled reminders and the notifications it showed. It does not stop
     * the check on the server; the person does that from the progress screen.
     */
    @JvmStatic
    fun clear(context: Context) {
        val store = AddressStore(context)
        AddressNotifications.cancelAll(context, store)
        AddressPush.forget(context.applicationContext)
        runCatching { AddressObservation.clearAll(context.applicationContext) }
        store.clearAll()
    }
}

/** What [AddressCheck.status] says about the check this phone follows. Null fields are not known yet. */
data class ObservationStatus(
    val windowId: String,
    /** `passive` (the phone confirms in the background) or `check_in`. */
    val route: String?,
    /** True while the phone collects in the background. */
    val collecting: Boolean,
    /** `working`, `degraded` or `not_working`, as the server last said. */
    val health: String?,
    val unitsConfirmed: Int?,
    val unitsNeeded: Int?,
    /** `check_in`, `door_capture` or `none`, as the progress screen last read. */
    val nextAction: String?,
    val endsAtMs: Long?,
    /** Bursts waiting to be uploaded. */
    val queuedBursts: Int,
    /**
     * Why the phone is not sending what it collects, when it is not, or
     * null. `token_refused`: the server answered 401 to this phone's token.
     * The readings stay queued and the phone tries again after 15 minutes,
     * 1 hour, 6 hours, then daily and at every app start, until the token
     * expires; opening a new reminder link gives it a new token at once.
     */
    val notWorkingReason: String? = null,
)

/** Told when the screen [AddressCheck.open] showed is closed. */
fun interface AddressCheckCallback {
    fun onClosed(status: ObservationStatus?)
}
