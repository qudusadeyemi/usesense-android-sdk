package com.usesense.sdk.flows

import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * What the person has done on an address step, screen by screen (7.1):
 * intro, basics (country and place type, when the step asks), regions,
 * typed fields, shop hours (a shop only), "Are you there now?" (when
 * offered and a burst can follow) and confirm. Map search is not offered.
 *
 * Plain snapshot state so the screens observe it and JVM tests drive it.
 */
internal class AddressCaptureState(
    val config: AddressCaptureConfig,
    /** Whether "Are you there now?" is asked (AddressCapture.asksHereNow). */
    val asksHereNow: Boolean,
    /** The device's region, used only as the first suggestion when any country is allowed. */
    deviceCountry: String? = null,
) {
    enum class Stage { INTRO, BASICS, REGIONS, TYPED, HOURS, HERE_NOW, CONFIRM }

    var stage by mutableStateOf(Stage.INTRO)
    var country by mutableStateOf(
        config.countries.singleOrNull()
            ?: deviceCountry?.uppercase()?.takeIf { it.matches(Regex("^[A-Z]{2}$")) && (config.countries.isEmpty() || it in config.countries) },
    )
    /** The customer's answer when the step asks; the fixed type otherwise. */
    var placeType by mutableStateOf(AddressCapture.fixedPlaceType(config))
    var profile by mutableStateOf<AddressProfile?>(null)
    var profileLoading by mutableStateOf(false)
    /** A reference read failed: shown with a retry. */
    var loadError by mutableStateOf<String?>(null)

    /** The pick for each picked level, by its position in [AddressProfile.pickedLevels]. */
    val picks = mutableStateListOf<RegionOption?>()
    /** The list for each picked level, by position. */
    val options = mutableStateMapOf<Int, List<RegionOption>>()
    /** Which level's list is open, by position. */
    var openPicker by mutableStateOf<Int?>(null)
    var pickerQuery by mutableStateOf("")
    var regionsLoading by mutableStateOf(false)

    val typed = mutableStateMapOf<String, String>()
    /** Open days only, "HH:MM". */
    val hours = mutableStateMapOf<String, DayHours>()
    /** AC-18: "Are you there now?" defaults to no. */
    var hereNow by mutableStateOf(false)

    val errors = mutableStateMapOf<String, String>()
    var notice by mutableStateOf<String?>(null)
    var isBusy by mutableStateOf(false)

    val needsBasics: Boolean get() = config.countries.size != 1 || config.placeType == "ask"
    val resolvedPlaceType: String? get() = AddressCapture.fixedPlaceType(config) ?: placeType

    /** The screens of this step, in order. */
    fun stages(): List<Stage> = buildList {
        add(Stage.INTRO)
        if (needsBasics) add(Stage.BASICS)
        add(Stage.REGIONS)
        add(Stage.TYPED)
        if (AddressCapture.needsHours(resolvedPlaceType)) add(Stage.HOURS)
        if (asksHereNow) add(Stage.HERE_NOW)
        add(Stage.CONFIRM)
    }

    fun nextStage(): Stage? = stages().let { s -> s.getOrNull(s.indexOf(stage) + 1) }
    fun previousStage(): Stage? = stages().let { s -> s.getOrNull(s.indexOf(stage) - 1) }

    /** Picks a country: the profile and the picks belong to the old one, so they go. */
    fun chooseCountry(code: String) {
        val c = code.uppercase()
        if (c == country) return
        country = c
        profile = null
        picks.clear()
        options.clear()
        openPicker = null
    }

    /** A new profile: one empty pick per picked level. */
    fun applyProfile(p: AddressProfile) {
        profile = p
        picks.clear()
        repeat(p.pickedLevels.size) { picks.add(null) }
        options.clear()
        openPicker = null
    }

    /** Picks a region: every deeper pick and list belongs to the old parent, so they go. */
    fun pick(position: Int, region: RegionOption) {
        if (position !in picks.indices) return
        picks[position] = region
        for (i in position + 1 until picks.size) {
            picks[i] = null
            options.remove(i)
        }
        errors.remove("region_ids")
        openPicker = null
        pickerQuery = ""
    }

    /** The parent id for the list at [position]: the pick above it, or none for the first. */
    fun parentFor(position: Int): String? = if (position == 0) null else picks.getOrNull(position - 1)?.id

    /** A level whose parent is not picked yet cannot be opened. */
    fun canOpen(position: Int): Boolean = position == 0 || picks.getOrNull(position - 1) != null

    /** [list] narrowed to names (folded, as the server folds them) containing the query. */
    fun filtered(position: Int): List<RegionOption> {
        val list = options[position].orEmpty()
        val q = AddressCapture.fold(pickerQuery)
        if (q.isEmpty()) return list
        return list.filter { AddressCapture.fold(it.name).contains(q) }
    }

    val regionIds: List<String> get() = picks.mapNotNull { it?.id }

    /** Client checks for the screen on show; empty when it may move on. */
    fun stageErrors(): Map<String, String> = when (stage) {
        Stage.INTRO, Stage.HERE_NOW, Stage.CONFIRM -> emptyMap()
        Stage.BASICS -> buildMap {
            if (country == null) put("country", "Choose a country.")
            if (config.placeType == "ask" && placeType == null) put("place_type", "Say whether this is where you live, where you trade, or both.")
        }
        Stage.REGIONS -> {
            val levels = profile?.pickedLevels?.size ?: 0
            if (levels > 0 && regionIds.size == levels) emptyMap() else mapOf("region_ids" to if (levels <= 1) "Pick your region from the list." else "Pick all $levels regions from the lists.")
        }
        Stage.TYPED -> AddressCapture.submitErrors(typed, profile?.postcode, regionIds.size, profile?.pickedLevels?.size ?: 0) - "region_ids"
        Stage.HOURS -> AddressCapture.openingHoursProblem(hours)?.let { mapOf("opening_hours" to it) }.orEmpty()
    }

    /** Live 7.6 nudges for the typed screen, with the profile's numbers. */
    fun nudges(): Map<String, String> = AddressCapture.nudges(typed, profile?.sanity ?: SanityRules())

    /**
     * After a server `invalid_input`: show each error on the screen that has
     * its field, going back to the first such screen. An error no screen
     * shows stays on the confirm screen as a notice.
     */
    fun applyServerErrors(serverErrors: Map<String, String>, message: String?) {
        errors.clear()
        errors.putAll(serverErrors)
        val typedKeys = AddressCapture.TYPED_FIELDS.toSet()
        val placed = mapOf(
            Stage.BASICS to AddressCapture.BASICS_KEYS,
            Stage.REGIONS to AddressCapture.REGION_KEYS,
            Stage.TYPED to typedKeys,
            Stage.HOURS to AddressCapture.HOURS_KEYS,
        )
        val shown = stages()
        val target = shown.firstOrNull { s -> placed[s]?.any { it in serverErrors } == true }
        val unplaced = serverErrors.filterKeys { k -> shown.none { s -> placed[s]?.contains(k) == true } }
        notice = when {
            unplaced.isNotEmpty() -> unplaced.values.distinct().joinToString(" ")
            serverErrors.isEmpty() -> message
            else -> null
        }
        stage = target ?: Stage.CONFIRM
        isBusy = false
    }

    // ── Recreation ───────────────────────────────────────────────────────────

    fun toBundle(key: String): Bundle = Bundle().apply {
        putString("key", key)
        putString("stage", stage.name)
        putString("country", country)
        putString("place_type", placeType)
        putBundle("typed", Bundle().apply { typed.forEach { (k, v) -> putString(k, v) } })
        putBundle("hours", Bundle().apply { hours.forEach { (d, h) -> putStringArray(d, arrayOf(h.open, h.close)) } })
        putBoolean("here_now", hereNow)
    }

    /** Puts back what [toBundle] saved, when it is this step's. Region picks are chosen again. */
    fun restore(bundle: Bundle?, key: String) {
        if (bundle?.getString("key") != key) return
        bundle.getString("country")?.let { country = it }
        if (config.placeType == "ask") placeType = bundle.getString("place_type")
        bundle.getBundle("typed")?.let { b -> b.keySet().forEach { k -> b.getString(k)?.let { typed[k] = it } } }
        bundle.getBundle("hours")?.let { b ->
            b.keySet().forEach { d -> b.getStringArray(d)?.takeIf { it.size == 2 }?.let { hours[d] = DayHours(it[0], it[1]) } }
        }
        hereNow = bundle.getBoolean("here_now", false)
        // The region lists have to be read again; start from the regions screen at the latest.
        val saved = runCatching { Stage.valueOf(bundle.getString("stage") ?: "") }.getOrNull()
        stage = when (saved) {
            null, Stage.INTRO -> Stage.INTRO
            Stage.BASICS -> Stage.BASICS
            else -> Stage.REGIONS
        }
    }
}
