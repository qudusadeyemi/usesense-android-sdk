package com.usesense.sdk.address

import com.usesense.sdk.ui.illustration.UseSenseIllustrationLayer

/**
 * The Human at Address illustrations: their names and which page shows
 * which. The art itself is [AddressIllustrationData] (generated; never edit
 * it by hand); the core renderer (com.usesense.sdk.ui.illustration) parses,
 * sizes, tints and draws it. Pages pass a name from here to HaaScreen's
 * `illustration`; camera, map and live-capture surfaces show none.
 */
internal object AddressIllustrations {
    const val ADDRESS = "address"
    const val MAP_SEARCH = "map_search"
    const val LOCATION = "location"
    const val LOCATION_ALWAYS = "location_always"
    const val PRECISE = "precise"
    const val MOTION = "motion"
    const val REMINDERS = "reminders"
    const val OVERNIGHT = "overnight"
    const val USUAL_TIMES = "usual_times"
    const val SETTING_UP = "setting_up"
    const val ALL_SET = "all_set"
    const val CHECK_IN_INSTEAD = "check_in_instead"
    const val CHECK_IN = "check_in"
    const val DOOR = "door"
    const val BILL = "bill"
    const val VISIT = "visit"
    const val PROGRESS = "progress"
    const val ENDED = "ended"
    const val ERROR = "error"

    /** Every name a page may ask for; each must exist in [AddressIllustrationData.all]. */
    val NAMES = listOf(
        ADDRESS, MAP_SEARCH, LOCATION, LOCATION_ALWAYS, PRECISE, MOTION, REMINDERS, OVERNIGHT, USUAL_TIMES,
        SETTING_UP, ALL_SET, CHECK_IN_INSTEAD, CHECK_IN, DOOR, BILL, VISIT, PROGRESS, ENDED, ERROR,
    )

    /** The address art for [name], or null when there is none; drawn by the core renderer. */
    fun layers(name: String?): List<UseSenseIllustrationLayer>? = name?.let { AddressIllustrationData.all[it] }

    // ── Page mapping ─────────────────────────────────────────────────────────

    /**
     * Background observation setup. EXPLAIN introduces the check of the
     * address, so it shows [ADDRESS]. LOCATION asks for Precise on the same
     * screen, so it shows [LOCATION]; there is no separate precise page.
     * BATTERY is the overnight page; DONE has no content.
     */
    fun forSetup(stage: SetupStage, failed: Boolean = false): String? = if (failed) ERROR else when (stage) {
        SetupStage.EXPLAIN -> ADDRESS
        SetupStage.LOCATION -> LOCATION
        SetupStage.BACKGROUND -> LOCATION_ALWAYS
        SetupStage.ACTIVITY -> MOTION
        SetupStage.NOTIFICATIONS -> REMINDERS
        SetupStage.SLOT -> USUAL_TIMES
        SetupStage.SUBMIT -> SETTING_UP
        SetupStage.BATTERY -> OVERNIGHT
        SetupStage.TEST -> ALL_SET
        SetupStage.CHECK_IN_ROUTE -> CHECK_IN_INSTEAD
        SetupStage.DONE -> null
    }

    /** The address step (typed entry; Android has no map): the intro only, the rest are forms. */
    fun forAddressEntry(stage: com.usesense.sdk.flows.AddressCaptureState.Stage): String? =
        if (stage == com.usesense.sdk.flows.AddressCaptureState.Stage.INTRO) ADDRESS else null

    /** The check-in: its explanation only; locating, sending and the result keep the screen to the status. */
    fun forCheckIn(intro: Boolean): String? = if (intro) CHECK_IN else null

    /** The door photo or scan explanation only, never the camera or the scan. */
    fun forDoor(intro: Boolean): String? = if (intro) DOOR else null

    /** The agent visit booking and its confirmation; not the change form. */
    fun forVisit(changing: Boolean): String? = if (changing) null else VISIT

    /**
     * The progress screen: the header while loading or showing progress,
     * [ENDED] once the check has ended, [ERROR] when it could not load.
     * "What's collected" and claim prompts show none.
     */
    fun forProgress(error: Boolean, showCollected: Boolean, hasProgress: Boolean, ended: Boolean, loading: Boolean): String? = when {
        showCollected -> null
        error -> ERROR
        loading -> PROGRESS
        hasProgress && ended -> ENDED
        hasProgress -> PROGRESS
        else -> null
    }
}
