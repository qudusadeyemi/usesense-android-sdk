package com.usesense.sdk.flows

import org.json.JSONObject

/**
 * The `observation` action's `observationConfig` (haa-phase2-contract.md
 * section 1): sent only to a client that announced
 * `residency_observation_v1`. The runner shows the setup in stages (spec
 * 8.6), then returns to the host with run state `pending` and outcome
 * `awaiting_observation` (SDK-39).
 */
data class ObservationActionConfig(
    /** `home` or `shop`. */
    val profile: String,
    /** What the step allows, in order of preference: `passive`, `check_in`. */
    val routes: List<String>,
    /** PR-19: false means only check_in is offered for this app. */
    val backgroundReady: Boolean,
    /** `consent_texts.background_location` `{text_version, screen_id}`. */
    val backgroundConsentVersion: String?,
    val backgroundConsentScreen: String?,
    /** `consent_texts.physical_activity`. */
    val activityConsentVersion: String?,
    val activityConsentScreen: String?,
    /** `explain` wording keys for step 1. */
    val headlineKey: String?,
    val bodyKey: String?,
    val stopKey: String?,
    /**
     * `unannounced_check_in.slot_hours` (RE-24), or null when the step has
     * no unannounced check-in. Read from `observationConfig`, else from its
     * `check_in` config.
     */
    val unannouncedSlotHours: Int?,
    /**
     * Check-in slots in Place time, `[{start, end}]` "HH:MM", when the
     * action carries them (`unannounced_check_in.check_in_slots`, or
     * `check_in_slots` on the config or its `check_in`). The unannounced slot
     * is picked inside them; empty when the server sent none before setup.
     */
    val checkInSlots: List<Pair<String, String>> = emptyList(),
) {
    /** True when the passive route can be set up at all from this step and app. */
    val passiveOffered: Boolean get() = backgroundReady && "passive" in routes

    /**
     * The config in the action's own shape, so [decode] gives it back
     * unchanged: the setup screen keeps it in its saved state to survive a
     * process death (it holds no secret).
     */
    fun toJson(): JSONObject {
        fun pair(version: String?, screen: String?): JSONObject? =
            if (version == null && screen == null) null else JSONObject().put("text_version", version ?: JSONObject.NULL).put("screen_id", screen ?: JSONObject.NULL)
        val texts = JSONObject()
        pair(backgroundConsentVersion, backgroundConsentScreen)?.let { texts.put("background_location", it) }
        pair(activityConsentVersion, activityConsentScreen)?.let { texts.put("physical_activity", it) }
        val slots = org.json.JSONArray().apply { checkInSlots.forEach { (a, b) -> put(JSONObject().put("start", a).put("end", b)) } }
        val o = JSONObject()
            .put("profile", profile)
            .put("routes", org.json.JSONArray(routes))
            .put("background_ready", backgroundReady)
            .put("consent_texts", texts)
            .put("explain", JSONObject().put("headline_key", headlineKey ?: JSONObject.NULL).put("body_key", bodyKey ?: JSONObject.NULL).put("stop_key", stopKey ?: JSONObject.NULL))
        val hours = unannouncedSlotHours
        if (hours != null) {
            o.put("unannounced_check_in", JSONObject().put("slot_hours", hours).put("check_in_slots", slots))
        } else {
            o.put("unannounced_check_in", false)
            if (checkInSlots.isNotEmpty()) o.put("check_in_slots", slots)
        }
        return o
    }

    companion object {
        const val CAPABILITY = "residency_observation_v1"

        @JvmStatic
        fun decode(o: JSONObject?): ObservationActionConfig {
            val texts = o?.optJSONObject("consent_texts")
            val bg = texts?.optJSONObject("background_location")
            val act = texts?.optJSONObject("physical_activity")
            val explain = o?.optJSONObject("explain")
            val checkIn = o?.optJSONObject("check_in")
            val unannounced = (o?.opt("unannounced_check_in") as? JSONObject) ?: (checkIn?.opt("unannounced_check_in") as? JSONObject)
            val slots = unannounced?.optJSONArray("check_in_slots") ?: o?.optJSONArray("check_in_slots") ?: checkIn?.optJSONArray("check_in_slots")
            fun JSONObject?.s(name: String): String? {
                val obj = this ?: return null
                if (!obj.has(name) || obj.isNull(name)) return null
                return obj.optString(name, "").takeIf { it.isNotEmpty() }
            }
            return ObservationActionConfig(
                profile = if (o?.optString("profile") == "shop") "shop" else "home",
                routes = o?.optJSONArray("routes").toStringList().ifEmpty { listOf("check_in") },
                backgroundReady = o?.optBoolean("background_ready", false) ?: false,
                backgroundConsentVersion = bg.s("text_version"),
                backgroundConsentScreen = bg.s("screen_id"),
                activityConsentVersion = act.s("text_version"),
                activityConsentScreen = act.s("screen_id"),
                headlineKey = explain.s("headline_key"),
                bodyKey = explain.s("body_key"),
                stopKey = explain.s("stop_key"),
                unannouncedSlotHours = unannounced?.optInt("slot_hours", 3)?.takeIf { it in 1..24 } ?: unannounced?.let { 3 },
                checkInSlots = (0 until (slots?.length() ?: 0)).mapNotNull { i ->
                    val r = slots!!.optJSONObject(i) ?: return@mapNotNull null
                    val start = r.s("start") ?: return@mapNotNull null
                    val end = r.s("end") ?: return@mapNotNull null
                    start to end
                },
            )
        }
    }
}
