package com.usesense.sdk.flows

import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer

/**
 * The `address` capture kind (HaA spec 7.1, 8.2): the step's settings as the
 * server sends them under `addressConfig`.
 *
 * Every value is a plain string so that a value this SDK does not know yet
 * decodes instead of failing. Decoding never throws.
 *
 * @property placeType `ask`, `home` or `shop`. `ask` shows the question
 *   "Is this where you live, where you trade, or both?".
 * @property countries upper-case ISO 3166-1 alpha-2 codes. Empty: any country.
 * @property entryModes `map` and or `typed`. This SDK offers `typed` only.
 * @property hereNow `offer`, `require` or `off`: whether "Are you there now?"
 *   is asked, and whether a location burst follows.
 */
data class AddressCaptureConfig(
    val toolId: String? = null,
    val placeType: String = "ask",
    val countries: List<String> = emptyList(),
    val entryModes: List<String> = listOf("map", "typed"),
    val hereNow: String = "offer",
) {
    companion object {
        /** Reads the action, with the server's own defaults for anything absent or unknown. */
        @JvmStatic
        fun decode(raw: JSONObject): AddressCaptureConfig {
            val cfg = raw.optJSONObject("addressConfig") ?: JSONObject()
            val placeType = cfg.optString("place_type", "").takeIf { it in setOf("ask", "home", "shop") } ?: "ask"
            val countries = cfg.optJSONArray("countries").toStringList()
                .map { it.trim().uppercase() }
                .filter { it.matches(Regex("^[A-Z]{2}$")) }
                .distinct()
            val modes = cfg.optJSONArray("entry_modes").toStringList().filter { it == "map" || it == "typed" }.distinct()
            val hereNow = cfg.optString("here_now", "").takeIf { it in setOf("offer", "require", "off") } ?: "offer"
            return AddressCaptureConfig(
                toolId = raw.opt("toolId") as? String,
                placeType = placeType,
                countries = countries,
                entryModes = modes.ifEmpty { listOf("map", "typed") },
                hereNow = hereNow,
            )
        }
    }
}

/** One level of a country's address (7.2). */
internal data class AddressLevel(val level: Int, val label: String, val picked: Boolean)

/** A postcode rule, or none for a country whose addresses have no postcode. */
internal data class PostcodeRule(val label: String, val required: Boolean, val pattern: String?, val example: String?)

/** 7.6 `typed_sanity` rules, shipped with the profile so the nudges use the server's numbers. */
internal data class SanityRules(
    val minLetters: Int = 5,
    val keyboardRunMinLetters: Int = 6,
    val keyboardRunMaxRatio: Double = 0.6,
    val repeatedCharRun: Int = 4,
    val vowelMinLetters: Int = 7,
    val vowelMinShare: Double = 0.15,
    val placeholders: List<String> = listOf("nil", "none", "n/a", "same as above", "no address", "test", "xxx"),
    val rejectDigitsOnly: Boolean = true,
    val landmarkRequiresArea: Boolean = true,
) {
    companion object {
        fun decode(raw: JSONObject?): SanityRules {
            if (raw == null) return SanityRules()
            val d = SanityRules()
            val kb = raw.optJSONObject("keyboard_run")
            val vs = raw.optJSONObject("vowel_share")
            return SanityRules(
                minLetters = raw.optInt("min_letters", d.minLetters),
                keyboardRunMinLetters = kb?.optInt("min_token_letters", d.keyboardRunMinLetters) ?: d.keyboardRunMinLetters,
                keyboardRunMaxRatio = kb?.optDouble("max_adjacent_ratio", d.keyboardRunMaxRatio) ?: d.keyboardRunMaxRatio,
                repeatedCharRun = raw.optInt("repeated_char_run", d.repeatedCharRun),
                vowelMinLetters = vs?.optInt("min_token_letters", d.vowelMinLetters) ?: d.vowelMinLetters,
                vowelMinShare = vs?.optDouble("min_share", d.vowelMinShare) ?: d.vowelMinShare,
                placeholders = raw.optJSONArray("placeholders")?.toStringList() ?: d.placeholders,
                rejectDigitsOnly = raw.optBoolean("reject_digits_only", d.rejectDigitsOnly),
                landmarkRequiresArea = raw.optBoolean("landmark_requires_area", d.landmarkRequiresArea),
            )
        }
    }
}

/**
 * What the capture screens need from a country profile: the SDK projection
 * served at `GET /v1/sdk/flow-runs/{id}/address/profiles/{country}`.
 */
internal data class AddressProfile(
    val country: String,
    val levels: List<AddressLevel>,
    /** The typed fields the profile shows, limited to the keys the server reads. */
    val fields: List<String>,
    val postcode: PostcodeRule?,
    val sanity: SanityRules,
    /** AC-12: shown under the region pickers. */
    val attributions: List<String>,
) {
    /** The levels picked from a list, in order. The server wants one region id per level. */
    val pickedLevels: List<AddressLevel> get() = levels.filter { it.picked }.sortedBy { it.level }

    companion object {
        fun decode(body: JSONObject): AddressProfile {
            val p = body.optJSONObject("profile") ?: body
            val levelsArr = p.optJSONArray("levels")
            val levels = ArrayList<AddressLevel>()
            if (levelsArr != null) {
                for (i in 0 until levelsArr.length()) {
                    val l = levelsArr.optJSONObject(i) ?: continue
                    val level = l.optInt("level", -1).takeIf { it >= 1 } ?: continue
                    levels += AddressLevel(level, l.optString("label", "Region"), l.optString("input") == "picked")
                }
            }
            val shown = p.optJSONArray("fields")?.toStringList()?.toSet()
                ?: setOf("street", "number", "area", "landmark", "directions")
            val fields = AddressCapture.TYPED_FIELDS.filter { it in shown || it == AddressCapture.DIRECTIONS } -
                AddressCapture.POSTCODE
            val postcode = p.optJSONObject("postcode")?.let {
                PostcodeRule(
                    label = it.optString("label", "Postcode"),
                    required = it.optBoolean("required", false),
                    pattern = it.optString("pattern", "").takeIf { s -> s.isNotEmpty() && !it.isNull("pattern") },
                    example = it.optString("example", "").takeIf { s -> s.isNotEmpty() && !it.isNull("example") },
                )
            }
            val attributions = (p.optJSONArray("attributions") ?: body.optJSONArray("attributions"))?.let { arr ->
                (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.optString("text", "")?.takeIf { it.isNotBlank() } }
            }.orEmpty().distinct()
            return AddressProfile(
                country = (p.optString("country", "").ifEmpty { body.optString("country", "") }).uppercase(),
                levels = levels,
                fields = fields,
                postcode = postcode,
                sanity = SanityRules.decode(p.optJSONObject("sanity_rules") ?: body.optJSONObject("sanity_rules")),
                attributions = attributions,
            )
        }
    }
}

/** One row of a region list (`GET .../address/regions`). */
internal data class RegionOption(val id: String, val name: String, val level: Int, val parent: String?, val hasChildren: Boolean) {
    companion object {
        fun decodeList(body: JSONObject): List<RegionOption> {
            val arr = body.optJSONArray("regions") ?: return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                val r = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = r.optString("id", "").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                RegionOption(
                    id = id,
                    name = r.optString("name", id),
                    level = r.optInt("level", 0),
                    parent = if (r.isNull("parent")) null else r.optString("parent", "").takeIf { it.isNotEmpty() },
                    hasChildren = r.optBoolean("has_children", false),
                )
            }
        }
    }
}

/** Opening hours for one weekday, "HH:MM" each. */
internal data class DayHours(val open: String, val close: String)

/** 7.6 `typed_sanity` failures, the server's names. */
internal enum class SanityFailure {
    TOO_FEW_LETTERS, KEYBOARD_RUN, REPEATED_CHARACTERS, FEW_VOWELS, PLACEHOLDER, DIGITS_ONLY, LANDMARK_WITHOUT_AREA,
}

/**
 * The pure half of the address kind: the field keys and payload of
 * modules/address/capture/inputs.ts, the live sanity nudges of 7.6 and the
 * shop-hours rule of 7.1. Kept free of Android so it is tested on the JVM.
 */
internal object AddressCapture {
    /** The capability string for the `address` kind (8.2). */
    const val CAPABILITY = "address_capture_v1"

    const val DIRECTIONS = "directions"
    const val POSTCODE = "postcode"

    /** The typed keys the server reads (TypedFields in inputs.ts), in screen order. */
    val TYPED_FIELDS = listOf("street", "number", "area", "landmark", POSTCODE, DIRECTIONS)

    /** 7.1: "How would someone find you?" */
    const val DIRECTIONS_MIN = 10
    const val DIRECTIONS_MAX = 280
    const val FIELD_MAX = 200

    /** 7.1: at least 4 hours a day on at least 3 days. */
    const val SHOP_MIN_HOURS = 4.0
    const val SHOP_MIN_DAYS = 3

    val DAYS = listOf("mon", "tue", "wed", "thu", "fri", "sat", "sun")

    /** The only entry mode this SDK draws. Map search waits for a provider decision (AC-13). */
    const val ENTRY_MODE = "typed"

    /**
     * Whether this SDK can render a step with this configuration. A step that
     * offers map search only cannot be done by typing: the server would refuse
     * `entry_mode: typed` (inputs.ts readSubmission).
     */
    @JvmStatic
    fun renderable(config: AddressCaptureConfig): Boolean = ENTRY_MODE in config.entryModes

    /**
     * The advance that asks the server for its own form fallback, for a step
     * this SDK cannot draw (map search only). Any `addr_` key puts the
     * address step on the form path (inputs.ts readSubmission: readForm);
     * with nothing else in it the server answers with the first form
     * screen it would have sent a client without `address_capture_v1`
     * (country and place type, a region list, or the typed fields), and the
     * runner draws that and the screens after it as ordinary forms. The
     * value names the server's own entry mode for that path.
     */
    @JvmStatic
    fun formFallbackInputs(): JSONObject = JSONObject().put(FORM_FALLBACK_KEY, "form_fallback")

    const val FORM_FALLBACK_KEY = "addr_entry_mode"

    /** Whether to ask "Are you there now?". Only when it is offered and a burst can follow. */
    @JvmStatic
    fun asksHereNow(config: AddressCaptureConfig, locationSupported: Boolean): Boolean =
        config.hereNow == "offer" && locationSupported

    /** The place type the step fixes, or null when the customer is asked. */
    @JvmStatic
    fun fixedPlaceType(config: AddressCaptureConfig): String? = config.placeType.takeIf { it == "home" || it == "shop" }

    /** True when the step needs shop opening hours. */
    @JvmStatic
    fun needsHours(placeType: String?): Boolean = placeType == "shop" || placeType == "both"

    // ── Opening hours ────────────────────────────────────────────────────────

    private val HHMM = Regex("^([01]\\d|2[0-3]):([0-5]\\d)$")

    private fun minutes(s: String) = s.substring(0, 2).toInt() * 60 + s.substring(3, 5).toInt()

    /** Hours open on a day, as the server counts them (a close before the open runs past midnight). */
    @JvmStatic
    fun hoursOf(day: DayHours): Double? {
        if (!HHMM.matches(day.open) || !HHMM.matches(day.close)) return null
        var span = minutes(day.close) - minutes(day.open)
        if (span <= 0) span += 24 * 60
        return minOf(24.0, span / 60.0)
    }

    /** The server's own message when the hours do not meet 7.1, or null when they do. */
    @JvmStatic
    fun openingHoursProblem(hours: Map<String, DayHours>): String? {
        if (hours.values.any { hoursOf(it) == null }) {
            return "Opening hours must give an opening and a closing time (HH:MM) for each day."
        }
        val days = hours.filterKeys { it in DAYS }.values.count { (hoursOf(it) ?: 0.0) >= SHOP_MIN_HOURS }
        return if (days >= SHOP_MIN_DAYS) {
            null
        } else {
            "The shop must be open at least 4 hours a day on at least 3 days."
        }
    }

    // ── Payload ──────────────────────────────────────────────────────────────

    /**
     * The `inputs` of the advance call for an `address` action, exactly the
     * keys of inputs.ts readSubmission: `country`, `region_ids`, `place_type`,
     * `entry_mode`, the typed fields as entered (trimmed, empty ones left
     * out), `opening_hours` for a shop, `here_now` and `sdk`.
     *
     * `place_type` is sent only when the customer was asked: when the step
     * fixes it, the server uses its own. `here_now` is left out when the step
     * has it `off`. No `pin` (map search is not offered) and no `started_location`.
     */
    @JvmStatic
    @JvmOverloads
    fun encodeInputs(
        config: AddressCaptureConfig,
        country: String,
        regionIds: List<String>,
        placeType: String?,
        typed: Map<String, String>,
        openingHours: Map<String, DayHours>?,
        hereNow: Boolean?,
        sdkVersion: String,
        copyVersion: String = COPY_VERSION,
    ): JSONObject {
        val out = JSONObject()
        out.put("country", country.trim().uppercase())
        out.put("region_ids", JSONArray(regionIds))
        if (config.placeType == "ask" && placeType != null) out.put("place_type", placeType)
        out.put("entry_mode", ENTRY_MODE)
        for (key in TYPED_FIELDS) {
            val v = typed[key]?.trim()
            if (!v.isNullOrEmpty()) out.put(key, v)
        }
        val resolved = fixedPlaceType(config) ?: placeType
        if (needsHours(resolved) && openingHours != null) {
            val hours = JSONObject()
            for (day in DAYS) openingHours[day]?.let { hours.put(day, JSONObject().put("open", it.open).put("close", it.close)) }
            out.put("opening_hours", hours)
        }
        when (config.hereNow) {
            "off" -> Unit
            "require" -> out.put("here_now", true)
            else -> out.put("here_now", hereNow == true)
        }
        out.put("sdk", JSONObject().put("platform", "android").put("version", sdkVersion).put("copy_version", copyVersion))
        return out
    }

    /** The copy version of these screens, sent with the claim (AC-1) and on the consent (PR-3). */
    const val COPY_VERSION = "address_capture.v1"

    /**
     * Client-side checks that mirror the server's at submit (inputs.ts
     * checkCommon), so the person sees the problem before the round trip.
     * The server stays the authority. Sanity nudges are not here: they never block.
     */
    @JvmStatic
    fun submitErrors(
        typed: Map<String, String>,
        postcode: PostcodeRule?,
        regionIdsPicked: Int,
        regionLevels: Int,
    ): Map<String, String> {
        val errors = LinkedHashMap<String, String>()
        if (regionIdsPicked != regionLevels || regionLevels == 0) {
            errors["region_ids"] = if (regionLevels <= 1) "Pick your region from the list." else "Pick all $regionLevels regions from the lists."
        }
        val d = typed[DIRECTIONS]?.trim().orEmpty()
        if (d.length < DIRECTIONS_MIN || d.length > DIRECTIONS_MAX) {
            errors[DIRECTIONS] = "Tell us how someone would find you, in $DIRECTIONS_MIN to $DIRECTIONS_MAX characters."
        }
        for (k in listOf("street", "number", "area", "landmark", POSTCODE)) {
            val v = typed[k]?.trim().orEmpty()
            if (v.length > FIELD_MAX) errors[k] = "Keep this under $FIELD_MAX characters."
        }
        if (postcode != null) {
            val v = typed[POSTCODE]?.trim().orEmpty()
            if (postcode.required && v.isEmpty()) errors[POSTCODE] = "Enter your ${postcode.label.lowercase()}."
            val pattern = postcode.pattern
            if (v.isNotEmpty() && pattern != null && runCatching { !Regex("^(?:$pattern)$").matches(v) }.getOrDefault(false)) {
                errors[POSTCODE] = postcode.example?.let { "This does not look like a ${postcode.label.lowercase()}, for example $it." }
                    ?: "This does not look like a ${postcode.label.lowercase()}."
            }
        }
        return errors
    }

    // ── 7.6 typed_sanity, as nudges ──────────────────────────────────────────

    private val KEY_ROWS = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
    private val KEY_POS: Map<Char, Pair<Int, Int>> = buildMap {
        KEY_ROWS.forEachIndexed { r, row -> row.forEachIndexed { i, ch -> put(ch, r to i) } }
    }

    private fun adjacentKeys(a: Char, b: Char): Boolean {
        val pa = KEY_POS[a] ?: return false
        val pb = KEY_POS[b] ?: return false
        if (a == b) return false
        if (pa.first == pb.first) return Math.abs(pa.second - pb.second) == 1
        if (Math.abs(pa.first - pb.first) != 1) return false
        val (upper, lower) = if (pa.first < pb.first) pa to pb else pb to pa
        return lower.second == upper.second || lower.second == upper.second - 1
    }

    /** Share of consecutive letter pairs that are neighbouring keys (the server's adjacentKeyRatio). */
    @JvmStatic
    fun adjacentKeyRatio(token: String): Double {
        val letters = token.lowercase().filter { it in 'a'..'z' }
        if (letters.length < 2) return 0.0
        var n = 0
        for (i in 1 until letters.length) if (adjacentKeys(letters[i - 1], letters[i])) n++
        return n.toDouble() / (letters.length - 1)
    }

    private fun letterCount(s: String) = s.count { Character.isLetter(it) }

    private val FOLD_EXTRA = mapOf(
        'đ' to "d", 'Đ' to "d", 'ł' to "l", 'Ł' to "l", 'ø' to "o", 'Ø' to "o", 'ß' to "ss", 'æ' to "ae", 'Æ' to "ae",
        'ı' to "i", 'ɗ' to "d", 'Ɗ' to "d", 'ɓ' to "b", 'Ɓ' to "b", 'ƙ' to "k", 'Ƙ' to "k", 'ƴ' to "y", 'Ƴ' to "y",
    )

    /** Lower case, accents removed, punctuation to spaces: the server's foldRegionName. */
    @JvmStatic
    fun fold(value: String): String {
        val swapped = buildString { value.forEach { append(FOLD_EXTRA[it] ?: it) } }
        return Normalizer.normalize(swapped, Normalizer.Form.NFKD)
            .replace(Regex("[\\u0300-\\u036f]"), "")
            .replace(Regex("['\\u2018\\u2019\\u02bc`]"), "")
            .lowercase()
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private val VOWELS = setOf('a', 'e', 'i', 'o', 'u')

    /** The text-level failures of one value (the server checks each text part the same way). */
    private fun textFailures(value: String, rules: SanityRules): Set<SanityFailure> {
        val out = LinkedHashSet<SanityFailure>()
        val folded = fold(value)
        if (rules.placeholders.any { fold(it) == folded }) out += SanityFailure.PLACEHOLDER
        val run = maxOf(1, rules.repeatedCharRun - 1)
        if (Regex("(.)\\1{$run,}").containsMatchIn(value.lowercase().replace(Regex("\\s+"), ""))) {
            out += SanityFailure.REPEATED_CHARACTERS
        }
        for (token in folded.split(" ")) {
            val letters = letterCount(token)
            if (letters >= rules.keyboardRunMinLetters && adjacentKeyRatio(token) > rules.keyboardRunMaxRatio) {
                out += SanityFailure.KEYBOARD_RUN
            }
            if (letters >= rules.vowelMinLetters) {
                val vowels = token.count { it in VOWELS }
                if (vowels.toDouble() / letters < rules.vowelMinShare) out += SanityFailure.FEW_VOWELS
            }
        }
        return out
    }

    private val DIGITS_ONLY = Regex("^[\\d\\s\\p{P}]+$")

    /**
     * 7.6 `typed_sanity`, field by field, with the profile's rules: what the
     * server will fail at submit, placed under the field it comes from.
     * `too_few_letters` (counted across street, number, area and landmark)
     * sits under the last of those that has text. Nothing is reported until
     * the person has typed something, and the own-name rule is not run: the
     * SDK does not know the customer's name.
     */
    @JvmStatic
    fun sanityByField(typed: Map<String, String>, rules: SanityRules): Map<String, Set<SanityFailure>> {
        val out = LinkedHashMap<String, MutableSet<SanityFailure>>()
        fun add(key: String, f: SanityFailure) { out.getOrPut(key) { LinkedHashSet() }.add(f) }
        val value = { k: String -> typed[k]?.trim().orEmpty() }

        val addressKeys = listOf("street", "number", "area", "landmark").filter { value(it).isNotEmpty() }
        if (addressKeys.isNotEmpty() && addressKeys.sumOf { letterCount(value(it)) } < rules.minLetters) {
            add(addressKeys.last(), SanityFailure.TOO_FEW_LETTERS)
        }
        for (k in listOf("street", "area", "landmark", DIRECTIONS)) {
            val v = value(k)
            if (v.isNotEmpty()) textFailures(v, rules).forEach { add(k, it) }
        }
        if (rules.rejectDigitsOnly) {
            for (k in listOf("street", "area", "landmark")) {
                val v = value(k)
                if (v.isNotEmpty() && DIGITS_ONLY.matches(v) && v.any { it.isDigit() }) add(k, SanityFailure.DIGITS_ONLY)
            }
        }
        if (rules.landmarkRequiresArea && value("landmark").isNotEmpty() && value("area").isEmpty()) {
            add("landmark", SanityFailure.LANDMARK_WITHOUT_AREA)
        }
        return out
    }

    /** One nudge per field, the first failure's: a hint, never a block. */
    @JvmStatic
    fun nudges(typed: Map<String, String>, rules: SanityRules): Map<String, String> =
        sanityByField(typed, rules).mapValues { (_, failures) -> nudgeText(failures.first()) }

    @JvmStatic
    fun nudgeText(failure: SanityFailure): String = when (failure) {
        SanityFailure.TOO_FEW_LETTERS -> "Add a little more, such as the street or area name."
        SanityFailure.KEYBOARD_RUN -> "This looks like keys pressed in a row. Check the spelling."
        SanityFailure.REPEATED_CHARACTERS -> "A letter is repeated several times. Check the spelling."
        SanityFailure.FEW_VOWELS -> "This word looks unusual. Check the spelling."
        SanityFailure.PLACEHOLDER -> "Please give the real details rather than a placeholder."
        SanityFailure.DIGITS_ONLY -> "Add the name as well as any number."
        SanityFailure.LANDMARK_WITHOUT_AREA -> "Add the area too, so the landmark can be found."
    }

    /** Field keys the person can see on each screen, to place a server error. */
    val BASICS_KEYS = setOf("country", "place_type")
    val REGION_KEYS = setOf("region_ids")
    val HOURS_KEYS = setOf("opening_hours")
}
