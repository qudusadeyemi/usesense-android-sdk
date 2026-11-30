package com.usesense.sdk.flows

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Moves an address step from screen to screen and reads the reference data
 * each screen needs. The reads and the submit are handed in, so the runner
 * supplies the network and tests supply fakes.
 */
internal class AddressCaptureController(
    val state: AddressCaptureState,
    private val scope: CoroutineScope,
    /** The profile body for a country (blocking; called off the main thread by [io]). */
    private val readProfile: (String) -> JSONObject,
    /** The region list body for (country, parent, query). */
    private val readRegions: (String, String?, String?) -> JSONObject,
    /** Records the `address.claim` grant shown on the intro screen (best effort). */
    private val recordConsent: () -> Unit,
    /** Sends the advance with these inputs. */
    private val submit: (JSONObject) -> Unit,
    /** Runs a blocking call off the main thread. */
    private val io: suspend (() -> Unit) -> Unit,
    private val sdkVersion: String,
) {
    private var searchJob: Job? = null
    private var consentSent = false

    /** The primary button of the current screen. */
    fun next() {
        if (state.isBusy) return
        val errs = state.stageErrors()
        state.errors.clear()
        state.errors.putAll(errs)
        state.notice = null
        if (errs.isNotEmpty()) return
        when (state.stage) {
            AddressCaptureState.Stage.INTRO -> {
                if (!consentSent) {
                    consentSent = true
                    scope.launch { io { runCatching { recordConsent() } } }
                }
                advanceTo(state.nextStage())
            }
            AddressCaptureState.Stage.CONFIRM -> send()
            else -> advanceTo(state.nextStage())
        }
    }

    fun back() {
        if (state.isBusy) return
        state.errors.clear()
        state.notice = null
        state.openPicker = null
        state.previousStage()?.let { state.stage = it }
    }

    private fun advanceTo(stage: AddressCaptureState.Stage?) {
        stage ?: return
        state.stage = stage
        if (stage == AddressCaptureState.Stage.REGIONS) ensureProfile()
    }

    /** The profile of the chosen country, then the first level's list. */
    fun ensureProfile() {
        val country = state.country ?: return
        val p = state.profile
        if (p != null && p.country == country) {
            if (state.options[0] == null && p.pickedLevels.isNotEmpty()) loadLevel(0)
            return
        }
        state.profileLoading = true
        state.loadError = null
        scope.launch {
            var body: JSONObject? = null
            var failure: Throwable? = null
            io { try { body = readProfile(country) } catch (e: CancellationException) { throw e } catch (e: Throwable) { failure = e } }
            state.profileLoading = false
            if (state.country != country) return@launch
            val b = body
            if (b == null) {
                state.loadError = failureText(failure)
                return@launch
            }
            val profile = AddressProfile.decode(b)
            state.applyProfile(profile.copy(country = profile.country.ifEmpty { country }))
            if (profile.pickedLevels.isNotEmpty()) loadLevel(0)
        }
    }

    /** Opens the list for a level, reading it when it is not held yet. */
    fun openPicker(position: Int) {
        if (!state.canOpen(position)) return
        state.pickerQuery = ""
        state.openPicker = if (state.openPicker == position) null else position
        if (state.openPicker == position && state.options[position] == null) loadLevel(position)
    }

    fun pick(position: Int, region: RegionOption) {
        state.pick(position, region)
        val next = position + 1
        if (next < state.picks.size) loadLevel(next)
    }

    /**
     * The search box. Names are filtered on the device as the person types;
     * when nothing on the list matches, the server's name and alias search
     * is asked once the typing pauses (aliases such as an old spelling are
     * known only there).
     */
    fun query(position: Int, text: String) {
        state.pickerQuery = text
        searchJob?.cancel()
        if (AddressCapture.fold(text).length < 2 || state.filtered(position).isNotEmpty()) return
        val country = state.country ?: return
        val parent = state.parentFor(position)
        searchJob = scope.launch {
            delay(SEARCH_DEBOUNCE_MS)
            var body: JSONObject? = null
            io { runCatching { body = readRegions(country, parent, text) } }
            val found = body?.let(RegionOption::decodeList).orEmpty()
            if (found.isEmpty() || state.pickerQuery != text) return@launch
            val level = state.profile?.pickedLevels?.getOrNull(position)?.level
            val merged = (state.options[position].orEmpty() + found.filter { level == null || it.level == level })
                .distinctBy { it.id }
            state.options[position] = merged
        }
    }

    fun retry() {
        state.loadError = null
        if (state.profile == null) ensureProfile() else state.picks.indices.firstOrNull { state.options[it] == null && state.canOpen(it) }?.let(::loadLevel)
    }

    private fun loadLevel(position: Int) {
        val country = state.country ?: return
        val parent = state.parentFor(position)
        if (position > 0 && parent == null) return
        state.regionsLoading = true
        state.loadError = null
        scope.launch {
            var body: JSONObject? = null
            var failure: Throwable? = null
            io { try { body = readRegions(country, parent, null) } catch (e: CancellationException) { throw e } catch (e: Throwable) { failure = e } }
            state.regionsLoading = false
            // The person picked something else meanwhile.
            if (state.country != country || state.parentFor(position) != parent) return@launch
            val b = body
            if (b == null) {
                state.loadError = failureText(failure)
                return@launch
            }
            state.options[position] = RegionOption.decodeList(b)
        }
    }

    private fun send() {
        val country = state.country ?: return
        state.isBusy = true
        val inputs = AddressCapture.encodeInputs(
            config = state.config,
            country = country,
            regionIds = state.regionIds,
            placeType = state.placeType,
            typed = state.typed.toMap(),
            openingHours = state.hours.toMap(),
            hereNow = if (state.asksHereNow) state.hereNow else null,
            sdkVersion = sdkVersion,
        )
        submit(inputs)
    }

    private fun failureText(e: Throwable?): String {
        val code = (e as? FlowError)?.serverCode
        return when (code) {
            "region_data_unavailable" -> "The list of regions for this country is not available yet. Please try again later."
            else -> "We could not load the list. Check your connection and try again."
        }
    }

    companion object {
        const val SEARCH_DEBOUNCE_MS = 300L
    }
}
