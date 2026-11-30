package com.usesense.sdk.address

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import com.usesense.sdk.flows.ObservationActionConfig
import com.usesense.sdk.signals.DeviceSignalCollector
import org.json.JSONArray
import org.json.JSONObject

/**
 * What this phone announces for observation (contract sections 1 and 3).
 * The SDK's manifest declares none of the observation permissions, so a host
 * opts in by declaring them itself (docs/address-observation.md).
 * `residency_observation_v1` only when the host declared both
 * ACCESS_FINE_LOCATION and ACCESS_BACKGROUND_LOCATION (on every API level,
 * so the opt-in is the same everywhere) and Play services can serve fused
 * location and geofences. The radio, activity and pressure capabilities come
 * only with it, and only when the phone has them: `activity_v1` only when
 * the host declared ACTIVITY_RECOGNITION, `radio_wifi_v1` only with
 * ACCESS_WIFI_STATE.
 */
internal object ObservationCapabilities {
    const val OBSERVATION = ObservationActionConfig.CAPABILITY
    const val WIFI = "radio_wifi_v1"
    const val CELL = "radio_cell_v1"
    const val ACTIVITY = "activity_v1"
    const val PRESSURE = "pressure_v1"

    /** Pure: the list from what the phone and the app have. */
    fun of(
        api: Int,
        declared: Set<String>,
        playServices: Boolean,
        wifi: Boolean,
        telephony: Boolean,
        pressure: Boolean,
    ): List<String> {
        val location = PermissionStates.FINE in declared
        val background = PermissionStates.BACKGROUND in declared
        if (!location || !background || !playServices) return emptyList()
        return buildList {
            add(OBSERVATION)
            if (wifi && "android.permission.ACCESS_WIFI_STATE" in declared) add(WIFI)
            if (telephony) add(CELL)
            if (PermissionStates.ACTIVITY in declared) add(ACTIVITY)
            if (pressure) add(PRESSURE)
        }
    }

    @JvmStatic
    fun detect(context: Context): List<String> = runCatching {
        val pm = context.packageManager
        val declared = pm.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions?.toSet().orEmpty()
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        of(
            api = Build.VERSION.SDK_INT,
            declared = declared,
            playServices = AndroidObservationPlatform.playServicesAvailable(context),
            wifi = pm.hasSystemFeature(PackageManager.FEATURE_WIFI),
            telephony = pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY),
            pressure = sm?.getDefaultSensor(Sensor.TYPE_PRESSURE) != null,
        )
    }.getOrDefault(emptyList())
}

/** The stages of setup (spec 8.6), in order. */
internal enum class SetupStage { EXPLAIN, LOCATION, BACKGROUND, ACTIVITY, NOTIFICATIONS, SLOT, SUBMIT, BATTERY, TEST, CHECK_IN_ROUTE, DONE }

/**
 * What decides the next stage. [visited] holds the stages already shown,
 * so no stage is ever shown twice (SDK-22: no looping).
 */
internal data class SetupFacts(
    val api: Int,
    val passiveOffered: Boolean,
    /** The person agreed to background collection on our first screen. */
    val backgroundConsented: Boolean,
    val foregroundGranted: Boolean,
    val precise: Boolean,
    val backgroundGranted: Boolean,
    val activityAvailable: Boolean,
    val notificationsAskable: Boolean,
    /** The route the setup call answered; null before it. */
    val route: String? = null,
    /** Battery settings would stop overnight collection (SDK-23). */
    val batteryRestricted: Boolean = false,
    /** The step has an unannounced check-in (RE-24): the person picks its slot before the setup call. */
    val unannouncedSlot: Boolean = false,
    val visited: Set<SetupStage> = emptySet(),
)

/**
 * The order of setup (spec 8.6, SDK-21, SDK-22). Pure, so each branch
 * (Android 10 against 11 and later, a refusal at each step) is tested on
 * the JVM.
 *
 * - Our screen comes before every system prompt; each prompt is one stage.
 * - Location all the time is asked once. If it, location while in use, or
 *   precise location is refused, setup does not loop: it goes on to the
 *   setup call, which answers the check_in route, and explains that route.
 * - Physical activity and notifications are optional and asked only when
 *   they can be.
 * - The battery walkthrough and the setup test come after the setup call:
 *   the walkthrough is in its answer, and the test burst is uploaded with
 *   the observation token it issues.
 */
internal object SetupFlow {
    fun first(f: SetupFacts): SetupStage = if (f.passiveOffered) SetupStage.EXPLAIN else afterPermissions(f, passive = false)

    /** True when the passive route can still come out of this setup. */
    fun passiveStillPossible(f: SetupFacts): Boolean =
        f.passiveOffered && f.backgroundConsented && f.foregroundGranted && f.precise && (f.api < 29 || f.backgroundGranted)

    fun next(current: SetupStage, f: SetupFacts): SetupStage {
        val seen = f.visited + current
        val g = f.copy(visited = seen)
        return when (current) {
            SetupStage.EXPLAIN -> if (!g.backgroundConsented) afterPermissions(g, passive = false) else afterExplain(g)
            SetupStage.LOCATION -> if (g.foregroundGranted && g.precise) afterLocation(g) else afterPermissions(g, passive = false)
            SetupStage.BACKGROUND -> afterPermissions(g, passive = passiveStillPossible(g))
            SetupStage.ACTIVITY -> afterActivity(g)
            SetupStage.NOTIFICATIONS -> beforeSubmit(g)
            SetupStage.SLOT -> SetupStage.SUBMIT
            SetupStage.SUBMIT -> when {
                g.route != ObservationWindow.ROUTE_PASSIVE -> SetupStage.CHECK_IN_ROUTE
                g.batteryRestricted && SetupStage.BATTERY !in seen -> SetupStage.BATTERY
                else -> SetupStage.TEST
            }
            SetupStage.BATTERY -> SetupStage.TEST
            SetupStage.TEST, SetupStage.CHECK_IN_ROUTE, SetupStage.DONE -> SetupStage.DONE
        }
    }

    private fun afterExplain(f: SetupFacts): SetupStage =
        if ((!f.foregroundGranted || !f.precise) && SetupStage.LOCATION !in f.visited) SetupStage.LOCATION
        else if (f.foregroundGranted && f.precise) afterLocation(f)
        else afterPermissions(f, passive = false)

    private fun afterLocation(f: SetupFacts): SetupStage = when {
        f.api >= 29 && !f.backgroundGranted && SetupStage.BACKGROUND !in f.visited -> SetupStage.BACKGROUND
        else -> afterPermissions(f, passive = passiveStillPossible(f))
    }

    private fun afterPermissions(f: SetupFacts, passive: Boolean): SetupStage = when {
        passive && f.activityAvailable && SetupStage.ACTIVITY !in f.visited -> SetupStage.ACTIVITY
        else -> afterActivity(f)
    }

    private fun afterActivity(f: SetupFacts): SetupStage =
        if (f.notificationsAskable && SetupStage.NOTIFICATIONS !in f.visited) SetupStage.NOTIFICATIONS else beforeSubmit(f)

    /**
     * RE-24: the unannounced slot is picked before the setup call, which
     * carries it (`unannounced_slot_start`). On either route: check-ins
     * include the unannounced one.
     */
    private fun beforeSubmit(f: SetupFacts): SetupStage =
        if (f.unannouncedSlot && SetupStage.SLOT !in f.visited) SetupStage.SLOT else SetupStage.SUBMIT

    /** SDK-23: a restriction that would stop collection overnight, worth the walkthrough. */
    fun batteryRestricted(power: JSONObject, walkthroughOffered: Boolean): Boolean {
        val bgRestricted = power.optBoolean("background_restricted", false)
        val bucket = power.optString("standby_bucket", "")
        val optimised = power.has("ignoring_optimizations") && !power.optBoolean("ignoring_optimizations")
        return bgRestricted || bucket == "restricted" || bucket == "rare" || (walkthroughOffered && optimised)
    }
}

/** The setup call's body (contract section 3). */
internal object SetupRequest {
    /** One consent as recorded on our screen (Phase 1 consent contract). */
    data class Consent(val purpose: String, val textVersion: String, val locale: String, val screenId: String) {
        fun toJson(): JSONObject = JSONObject().put("purpose", purpose).put("action", "granted")
            .put("text_version", textVersion).put("locale", locale).put("screen_id", screenId)
    }

    fun device(context: Context): JSONObject = JSONObject()
        .put("platform", "android")
        .put("os", "android")
        .put("model", Build.MODEL ?: "")
        .put("manufacturer", Build.MANUFACTURER ?: "")
        .put("os_version", Build.VERSION.RELEASE ?: "")
        .put("sdk_version", DeviceSignalCollector.SDK_VERSION)
        .put("app_id", context.packageName)

    fun build(
        windowId: String?,
        consents: List<Consent>,
        device: JSONObject,
        capabilities: List<String>,
        permissions: JSONObject,
        power: JSONObject,
        setupTest: Boolean,
        /** RE-24: the chosen slot's start, "HH:MM" Place time; omitted when the step has none. */
        unannouncedSlotStart: String? = null,
    ): JSONObject = JSONObject().apply {
        windowId?.let { put("window_id", it) }
        put("consents", JSONArray(consents.map { it.toJson() }))
        put("device", device)
        put("capabilities", JSONArray(capabilities))
        put("permissions", permissions)
        put("power", power)
        put("setup_test", if (setupTest) "scheduled" else "unavailable")
        unannouncedSlotStart?.let { put("unannounced_slot_start", it) }
    }

    /**
     * `setup_test: "scheduled"` only when this phone will run the passive
     * route (so the window waits for the test burst, RE-32); otherwise
     * "unavailable", and the window is not held waiting for a burst that
     * will never come.
     */
    fun willTest(f: SetupFacts): Boolean = SetupFlow.passiveStillPossible(f)
}
