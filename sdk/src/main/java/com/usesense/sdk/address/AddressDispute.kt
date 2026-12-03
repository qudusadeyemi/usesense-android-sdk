package com.usesense.sdk.address

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.usesense.sdk.flows.FlowError
import org.json.JSONArray
import org.json.JSONObject

/**
 * "This is wrong" (HaA spec 15.5; Phase 4 contract "SDK change needed"): a
 * one-screen picker of the five explanations and an optional sentence, sent
 * with the run's token (`POST /v1/sdk/flow-runs/{runId}/address/disputes`,
 * on the run's result screen) or with the claim's address token
 * (`POST /v1/address/claims/{id}/disputes`, from a message's deep link).
 * No images are taken. No new capture kind, so no capability.
 */
internal object AddressDispute {
    /** The explanations, in screen order (the contract's words are their copy keys). */
    val EXPLANATIONS = listOf("i_live_there", "bill_is_mine", "i_was_travelling", "address_typed_wrong", "other")

    const val STATEMENT_MAX = 500

    /** The address steps whose result can be disputed: resolved `review` or `reject`. */
    val DISPUTABLE = setOf("review", "reject")

    /** The run route's body: `{claim_id, explanation, statement?}`. */
    fun runBody(claimId: String, explanation: String, statement: String?): JSONObject =
        linkBody(explanation, statement).put("claim_id", claimId)

    /** The address-token route's body: `{explanation, statement?}`. */
    fun linkBody(explanation: String, statement: String?): JSONObject {
        require(explanation in EXPLANATIONS) { "unknown explanation" }
        val out = JSONObject().put("explanation", explanation)
        statement?.trim()?.take(STATEMENT_MAX)?.takeIf { it.isNotEmpty() }?.let { out.put("statement", it) }
        return out
    }

    /** 201 `{dispute_id, status, requested_evidence, due_at}`. */
    data class Opened(val disputeId: String?, val status: String?, val requestedEvidence: List<String>)

    fun decode(body: JSONObject?): Opened {
        val arr: JSONArray? = body?.optJSONArray("requested_evidence")
        return Opened(
            disputeId = body?.optStringOrNull("dispute_id"),
            status = body?.optStringOrNull("status"),
            requestedEvidence = (0 until (arr?.length() ?: 0)).mapNotNull { i -> arr!!.optString(i, "").takeIf { it.isNotEmpty() } },
        )
    }

    /** What the screen says after a send. */
    sealed class Outcome {
        data class Sent(val nextByMessage: Boolean) : Outcome()
        object AlreadyOpen : Outcome()
        object Limit : Outcome()
        object Failed : Outcome()
    }

    fun outcomeOf(e: Throwable): Outcome = when ((e as? FlowError)?.serverCode) {
        "dispute_open" -> Outcome.AlreadyOpen
        "dispute_limit_reached" -> Outcome.Limit
        else -> Outcome.Failed
    }

    /** The words for [o]; null for a failure that leaves the picker on screen. */
    fun text(o: Outcome, copy: AddressCopy, operator: String?): String = when (o) {
        is Outcome.Sent -> if (o.nextByMessage) copy.t("address.dispute.sent") + " " + copy.t("address.dispute.next_message") else copy.t("address.dispute.sent")
        Outcome.AlreadyOpen -> copy.t("address.dispute.already_open")
        Outcome.Limit -> copy.t("address.dispute.limit", "operator" to operator)
        Outcome.Failed -> copy.t("address.dispute.failed")
    }
}

/** The picker's state, observed by the screen. */
internal class DisputeState {
    var explanation by mutableStateOf<String?>(null)
    var statement by mutableStateOf("")
    var error by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
    /** Set once the server answered (sent, already open, or the limit): the picker closes and this shows. */
    var done by mutableStateOf<String?>(null)

    /** Client checks; null when it may be sent. */
    fun problem(copy: AddressCopy): String? = when {
        explanation == null -> copy.t("address.dispute.choose")
        statement.trim().length > AddressDispute.STATEMENT_MAX -> copy.t("address.dispute.too_long")
        else -> null
    }
}

/**
 * The address steps of a run (its `stepRuns`, as the run view carries them):
 * the newest one that resolved `review` or `reject` and names its claim
 * (`signals.address.claim_id`) is the one "This is wrong" is about.
 */
internal object AddressStepResults {
    data class Disputable(val stepId: String?, val toolId: String?, val verdict: String, val claimId: String)

    /** The newest step's agent visit id (`signals.address.visit.id`), or null. */
    fun visitId(stepRuns: JSONArray?): String? {
        if (stepRuns == null) return null
        var found: String? = null
        for (i in 0 until stepRuns.length()) {
            stepRuns.optJSONObject(i)?.optJSONObject("signals")?.optJSONObject("address")?.optJSONObject("visit")?.optStringOrNull("id")?.let { found = it }
        }
        return found
    }

    fun disputable(stepRuns: JSONArray?): Disputable? {
        if (stepRuns == null) return null
        var found: Disputable? = null
        for (i in 0 until stepRuns.length()) {
            val s = stepRuns.optJSONObject(i) ?: continue
            val verdict = s.optStringOrNull("verdict") ?: continue
            if (verdict !in AddressDispute.DISPUTABLE) continue
            val claim = s.optJSONObject("signals")?.optJSONObject("address")?.optStringOrNull("claim_id") ?: continue
            found = Disputable(s.optStringOrNull("stepId"), s.optStringOrNull("toolId"), verdict, claim)
        }
        return found
    }
}
