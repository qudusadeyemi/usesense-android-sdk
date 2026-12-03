package com.usesense.sdk.address

import android.content.Context
import com.usesense.sdk.flows.FlowError
import org.json.JSONObject

/**
 * A message about a claim with no window open (NT-11): its deep link is
 * exchanged for an address token (`token_type: "address"`), and the link's
 * action (`a=`) says which message it came from (notifications catalogue):
 *
 * - `check_in`: NT-REFRESH (MN-5). The SDK opens the refresh window
 *   (`POST /v1/address/claims/{id}/windows`) and runs it as any check-in window.
 * - `still_here`, `moved`, `only_away`: NT-MOVE-CHECK (MN-9). The body of the
 *   message carries the first action, so the question is always asked on
 *   screen; nothing is answered for the person.
 * - `requested_step`: NT-EVIDENCE-REQUEST (RV-5). A check-in or the address
 *   again (what the token allows; the server refuses what was not asked).
 * - `open_result`: NT-DISPUTE-UPDATE (15.5). "This is wrong", and the steps a
 *   dispute can ask for.
 *
 * Any other action keeps the earlier behaviour: nothing to do here.
 */
internal data class ClaimPrompt(val kind: Kind, val place: String?, val operator: String?) {
    enum class Kind { REFRESH, MOVE_CHECK, EVIDENCE, RESULT }

    companion object {
        val MOVE_ANSWERS = listOf("still_here", "moved", "only_away")

        fun kindOf(action: String?): Kind? = when (action) {
            "check_in" -> Kind.REFRESH
            in MOVE_ANSWERS -> Kind.MOVE_CHECK
            "requested_step" -> Kind.EVIDENCE
            "open_result" -> Kind.RESULT
            else -> null
        }

        /** The prompt for [action], with whose address and who asked from the exchange answer (R12). Null for any other action. */
        fun of(action: String?, exchange: JSONObject?): ClaimPrompt? {
            val kind = kindOf(action) ?: return null
            val whose = exchange?.optJSONObject("subject_address")
            val place = listOfNotNull(whose?.optStringOrNull("area"), whose?.optStringOrNull("region")).joinToString(", ").ifBlank { null }
            return ClaimPrompt(kind, place, exchange?.optStringOrNull("operator_name"))
        }
    }
}

/** The windows a claim token opens (claims/{id}/windows, claims/{id}/check-ins, a recapture's next step). */
internal object ClaimWindows {
    /**
     * The body these routes take: the observation setup's (Phase 2 contract
     * section 3) with no consents and no observation capabilities, so the
     * server answers the check-in route (MN-6: monitoring never starts
     * background collection; the check-in's own consent is asked on the
     * progress screen before the first check-in, as for any window).
     */
    fun setupBody(context: Context): JSONObject {
        val platform = AndroidObservationPlatform(context)
        val facts = runCatching { platform.facts(AddressObservation.askedPermissions(context), AddressObservation.permanentlyDenied(context)) }.getOrNull()
        return SetupRequest.build(
            windowId = null,
            consents = emptyList(),
            device = SetupRequest.device(context),
            capabilities = emptyList(),
            permissions = facts?.permissions ?: JSONObject(),
            power = facts?.power ?: JSONObject(),
            setupTest = false,
        )
    }

    /** The window's observation token from a setup answer, for [claimId]; null when the answer has none. */
    fun tokenFrom(answer: JSONObject?, apiBaseUrl: String, claimId: String?): AddressToken? {
        val token = answer?.optStringOrNull("observation_token") ?: return null
        val window = answer.optStringOrNull("window_id") ?: return null
        return AddressToken(
            token = token,
            windowId = window,
            claimId = claimId,
            expiresAtMs = answer.optStringOrNull("token_expires_at")?.let(::parseIso) ?: 0L,
            apiBaseUrl = apiBaseUrl,
            type = AddressToken.OBSERVATION,
        )
    }

    /** What a refused claim call says, or null for a failure worth a retry. */
    fun refusalKey(e: Throwable): String? = when ((e as? FlowError)?.serverCode) {
        "monitoring_not_active", "conflict", "address_not_enabled", "not_found" -> "address.claim.not_active"
        "recapture_not_requested" -> "address.claim.not_requested"
        "question_not_open" -> "address.claim.no_question"
        "token_invalid", "token_expired", "gone" -> "address.claim.expired"
        else -> if ((e as? FlowError)?.code == FlowError.Code.TOKEN_EXPIRED || (e as? FlowError)?.code == FlowError.Code.TOKEN_INVALID) "address.claim.expired" else null
    }
}

/** The recapture answer (API-11). */
internal data class RecaptureAnswer(
    val claimId: String?,
    /** `saved`, `review` or `blocked`; null on a replay. Never a verification. */
    val captureResult: String?,
    /** The address token for the new claim. */
    val newToken: AddressToken?,
    /** `window`, `check_in` or `done`. */
    val next: String,
    /** The window's observation token when [next] is `window` or `check_in`. */
    val windowToken: AddressToken?,
) {
    companion object {
        fun decode(body: JSONObject, apiBaseUrl: String): RecaptureAnswer {
            val claim = body.optStringOrNull("claim_id")
            val at = body.optJSONObject("address_token")
            val newToken = at?.optStringOrNull("token")?.let {
                AddressToken(it, null, claim, at.optStringOrNull("expires_at")?.let(::parseIso) ?: 0L, apiBaseUrl, AddressToken.ADDRESS)
            }
            val next = body.optJSONObject("next")
            val kind = next?.optStringOrNull("kind")?.takeIf { it == "window" || it == "check_in" } ?: "done"
            val window = if (kind == "done") null else ClaimWindows.tokenFrom(next?.optJSONObject("setup"), apiBaseUrl, claim)
            return RecaptureAnswer(
                claimId = claim,
                captureResult = body.optJSONObject("capture")?.optStringOrNull("result"),
                newToken = newToken,
                next = if (window == null) "done" else kind,
                windowToken = window,
            )
        }

        /**
         * The body: the capture's own inputs at the top level (`place_type`
         * left out: the server keeps the old claim's) and `setup` for the
         * window it may open.
         */
        fun body(inputs: JSONObject, setup: JSONObject): JSONObject {
            val out = JSONObject(inputs.toString())
            out.remove("place_type")
            out.put("setup", setup)
            return out
        }
    }
}

/** The local prompts in a setup answer, for the window it opened. */
internal fun setupPrompts(answer: JSONObject?, windowId: String?, nowMs: Long): List<LocalPrompt> =
    if (answer == null) emptyList() else LocalPrompt.decodeList(answer, nowMs, windowId)
