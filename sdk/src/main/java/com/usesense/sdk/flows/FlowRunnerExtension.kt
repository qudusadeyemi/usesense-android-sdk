package com.usesense.sdk.flows

import android.content.Context
import android.os.Bundle
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ComposeView
import com.usesense.sdk.InternalUseSenseApi
import com.usesense.sdk.UseSenseResult
import com.usesense.sdk.ui.compose.screens.FormState
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The extension point an optional module (`ai.usesense:sdk-address`)
 * plugs into the Flow runner with. The core runner knows nothing of the
 * kinds an extension renders: it hands every pending action an extension
 * claims to that extension, announces the extension's capabilities with its
 * own, and otherwise treats the action as unsupported.
 *
 * A contract between the UseSense modules, not an API for host apps: a host
 * only adds the module and calls its `register()`.
 */
@InternalUseSenseApi
interface FlowRunnerExtension {
    /** The `capture` variants of `{kind: "capture"}` actions this extension renders. */
    val captureKinds: Set<String>

    /** Top-level `kind` values this extension renders. */
    val actionKinds: Set<String> get() = emptySet()

    /**
     * What the runner Activity announces for this extension on this phone
     * (`client.capabilities`), next to the core's own. Called on the main
     * thread when the runner starts; must not block.
     */
    fun capabilities(context: Context): List<String>

    /** One per runner Activity, made in its `onCreate`, before it is started. */
    fun session(host: FlowRunnerHost, savedInstanceState: Bundle?): FlowRunnerExtensionSession

    /**
     * The binding v2 `android_device` signature of a face upload: the
     * install's registered device key over the UTF-8 bytes of the lowercase
     * hex [digest], as (key id, base64 DER signature). Null when there is no
     * registered key. Never makes a key and never throws.
     */
    suspend fun deviceSignature(context: Context, digest: String): Pair<String, String>? = null

    /**
     * A runner Activity recreated after a process death closed without
     * running (its host callback died with the process): anything kept for
     * that runner (a photo being taken) can go.
     */
    fun onRunnerAbandoned(context: Context) {}
}

/** What a [FlowRunnerExtension] does inside one runner Activity. */
@InternalUseSenseApi
interface FlowRunnerExtensionSession {
    /** Renders [action], a kind the extension claimed. */
    fun render(action: PendingAction.Extension)

    /**
     * Called before every step is rendered: remove the screens of earlier
     * steps, except the one that renders [keep] (the same step again keeps
     * what the person did).
     */
    fun removeChrome(keep: PendingAction?)

    /**
     * A settled run: true when the extension showed its own end screen (and
     * reported the result itself through [FlowRunnerHost.reportSuccess]).
     */
    fun showSettled(view: FlowRunView): Boolean = false

    /** A second action on the review end screen, as (label, action); null for none. */
    fun reviewAction(view: FlowRunView?): Pair<String, () -> Unit>? = null

    fun onStart() {}

    fun onResume() {}

    fun onStop() {}

    fun onSaveInstanceState(outState: Bundle) {}

    /** [finishing] is `Activity.isFinishing`: false when the Activity is only being recreated. */
    fun onDestroy(finishing: Boolean) {}
}

/** The runner as an extension session sees it. */
@InternalUseSenseApi
interface FlowRunnerHost {
    val activity: ComponentActivity

    /** The runner's root view: extension screens are added to it, full size. */
    val root: FrameLayout
    val client: FlowsClient
    val options: RunFlowOptions

    /** The run view on screen. Setting it does not render: call [render]. */
    var view: FlowRunView?

    /** The run's merged copy (code over dashboard over built-in). */
    val copy: FlowCopy?

    /** The org's name and logo for the headers; null when the header is hidden. */
    val brandName: String?
    val brandLogo: String?

    /** Per-field server errors from the last advance (cleared by a step that advanced on its own). */
    var fieldErrors: Map<String, String>

    /** The message of the last `invalid_input`, for an error no field can show. */
    var invalidInputMessage: String?

    /** True only while the runner renders again after an `invalid_input` on the same step. */
    val afterInvalidInput: Boolean

    /** Wraps [view]'s content in the run's resolved white-label appearance. */
    fun themed(view: ComposeView, content: @Composable () -> Unit)

    /** Adds [view] to [root] at full size. */
    fun addOverlay(view: ComposeView)

    suspend fun advance(inputs: JSONObject)

    suspend fun load()

    suspend fun cancelRun()

    fun render()

    fun showSpinner(message: String? = null)

    fun hideSpinner()

    fun reportSuccess(result: FlowRunResult, finishActivity: Boolean = true)

    fun reportError(error: FlowError)

    fun showStatusView(screen: @Composable () -> Unit)

    /** The retry screen for a step this SDK cannot show (logged and reported as the core does). */
    fun showUnsupported(action: PendingAction.Unsupported)

    /** Asks every extension for its capabilities again (one became known late) and announces the result. */
    fun refreshCapabilities()

    /** The face primer and capture; [onCaptured] gets the finished capture. */
    fun launchFaceCapture(toolId: String?, purpose: String?, onCaptured: (UseSenseResult) -> Unit)

    /** Removes the core form on screen, if any. */
    fun removeFormChrome()

    /** The form a recreated runner was showing, if it belongs to the step with [key]; given out once. */
    fun takeRestoredForm(key: String): FormSnapshot?

    /** The core form validation: an error message, or null when [raw] is valid. */
    fun validate(field: FormField, raw: Any): String?

    /** [raw] as the type the server expects for [field]. */
    fun coerce(field: FormField, raw: Any): Any

    /** The same step rendered again: keep [form], refresh what the server said. */
    fun refreshForm(form: FormState)
}

/**
 * The registered runner extensions. An optional module registers once at
 * app start (`AddressCheck.register()`); registering the same class again
 * does nothing.
 */
@InternalUseSenseApi
object FlowRunnerExtensions {
    private val registered = CopyOnWriteArrayList<FlowRunnerExtension>()

    @JvmStatic
    fun register(extension: FlowRunnerExtension) {
        synchronized(registered) {
            if (registered.none { it.javaClass == extension.javaClass }) registered += extension
        }
    }

    /** Tests only. */
    @JvmStatic
    fun unregister(extension: FlowRunnerExtension) {
        synchronized(registered) { registered.removeAll { it.javaClass == extension.javaClass } }
    }

    @JvmStatic
    fun all(): List<FlowRunnerExtension> = registered.toList()

    /** The extension that renders a `capture` action of [capture], or a top-level [kind]. */
    @JvmStatic
    fun claiming(kind: String, capture: String?): FlowRunnerExtension? = registered.firstOrNull {
        if (kind == "capture") capture != null && capture in it.captureKinds else kind in it.actionKinds
    }

    /** The device key signature from the first extension that has one. */
    internal suspend fun deviceSignature(context: Context, digest: String): Pair<String, String>? {
        for (e in registered) {
            val s = try {
                e.deviceSignature(context, digest)
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (_: Throwable) {
                null
            }
            if (s != null) return s
        }
        return null
    }
}
