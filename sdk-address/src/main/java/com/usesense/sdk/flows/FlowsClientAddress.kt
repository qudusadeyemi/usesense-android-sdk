package com.usesense.sdk.flows

import org.json.JSONObject
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

// The Human at Address calls of a Flow run (`/v1/sdk/flow-runs/{id}/address/...`),
// made through the core FlowsClient with the run token.

/** Reference reads already made in each run, by path (AC-6: the data is cacheable). */
private val referenceCaches: MutableMap<FlowsClient, ConcurrentHashMap<String, JSONObject>> =
    Collections.synchronizedMap(WeakHashMap())

private fun FlowsClient.referenceRead(suffix: String): JSONObject {
    val cache = referenceCaches.getOrPut(this) { ConcurrentHashMap() }
    cache[suffix]?.let { return it }
    val body = sendRun("GET", suffix)
    cache[suffix] = body
    return body
}

private fun enc(v: String): String = java.net.URLEncoder.encode(v, "UTF-8").replace("+", "%20")

/**
 * The country profile for the address screens (7.2): the SDK projection
 * at `GET /v1/sdk/flow-runs/{id}/address/profiles/{country}`.
 */
internal fun FlowsClient.addressProfile(country: String): JSONObject {
    require(country.matches(Regex("^[A-Za-z]{2}$"))) { "country must be an ISO 3166-1 alpha-2 code" }
    return referenceRead("/address/profiles/${country.uppercase()}")
}

/**
 * Regions under [parent] (level 1 when null), or a name and alias search
 * with [query]: `GET /v1/sdk/flow-runs/{id}/address/regions`.
 */
internal fun FlowsClient.addressRegions(country: String, parent: String?, query: String?): JSONObject {
    val q = StringBuilder("/address/regions?country=").append(enc(country.uppercase()))
    if (!parent.isNullOrBlank()) q.append("&parent=").append(enc(parent))
    if (!query.isNullOrBlank()) q.append("&q=").append(enc(query.take(100)))
    return referenceRead(q.toString())
}

/**
 * Records a grant or a withdrawal on our own explanation screen (PR-1,
 * PR-3): `POST /v1/sdk/flow-runs/{id}/address/consents`, answered 204.
 */
internal fun FlowsClient.recordAddressConsent(purpose: String, action: String, textVersion: String, screenId: String, locale: String) {
    val body = JSONObject()
        .put("purpose", purpose)
        .put("action", action)
        .put("text_version", textVersion)
        .put("locale", ConsentLocale.normalize(locale))
        .put("screen_id", screenId)
    sendRunNoContent("POST", "/address/consents", body)
}

/**
 * "This is wrong" on the run's result screen (Phase 4 contract):
 * `POST /v1/sdk/flow-runs/{id}/address/disputes` with
 * `{claim_id, explanation, statement?}`. 201 `{dispute_id, status,
 * requested_evidence, due_at}`; 409 `dispute_open` or
 * `dispute_limit_reached` throw a [FlowError] with that code.
 */
internal fun FlowsClient.openAddressDispute(claimId: String, explanation: String, statement: String?): JSONObject =
    sendRun("POST", "/address/disputes", com.usesense.sdk.address.AddressDispute.runBody(claimId, explanation, statement))

/**
 * "Change or cancel" on a booked visit in the run (SDK gaps section 5):
 * `POST /v1/sdk/flow-runs/{id}/address/visits/{visitId}/availability`
 * with `{availability: {days, band}}`. 409 `visit_already_booked` throws.
 */
internal fun FlowsClient.changeVisit(visitId: String, days: List<String>, band: String): JSONObject =
    sendRun("POST", "/address/visits/${enc(visitId)}/availability", com.usesense.sdk.address.VisitChange.body(days, band))

/** `POST /v1/sdk/flow-runs/{id}/address/visits/{visitId}/cancel`, the customer's cancel. */
internal fun FlowsClient.cancelVisit(visitId: String): JSONObject =
    sendRun("POST", "/address/visits/${enc(visitId)}/cancel", JSONObject())

/**
 * Registers the install's device key with the run's organisation
 * (contract, "Android device key"):
 * `POST /v1/sdk/flow-runs/:id/address/attestation/android-device-key`
 * with `{key_id, certificate_chain}`. A 422 `attestation_invalid` or a
 * 503 `verifier_unavailable` throws a [FlowError] with that code.
 */
internal fun FlowsClient.registerAndroidDeviceKey(body: JSONObject): JSONObject =
    sendRun("POST", "/address/attestation/android-device-key", body)

/**
 * The observation setup (haa-phase2-contract.md section 3):
 * `POST /v1/sdk/flow-runs/:id/observation/setup` with the run token and
 * `X-UseSense-App-Id` (the app id the server reads when the run has no
 * attested one, section 2). A 410 `window_ended` throws a [FlowError]
 * with that server code.
 */
internal fun FlowsClient.observationSetup(body: JSONObject, appId: String): JSONObject =
    sendRun("POST", "/observation/setup", body, mapOf("X-UseSense-App-Id" to appId))
