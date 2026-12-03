package com.usesense.sdk.address

import com.usesense.sdk.flows.CaptureCopy
import com.usesense.sdk.flows.FlowError
import com.usesense.sdk.flows.FlowRunView
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phases 4 and 5 without a screen: disputes, the claim prompts, the windows a claim opens and re-entry. */
class AddressFollowUpTest {

    // ── Copy (NT-5, NT-8) ──────────────────────────────────────────────────

    @Test
    fun `no default has an em dash, says wallet, or says images are blurred or checked by vision`() {
        AddressCopy.DEFAULTS.forEach { (k, v) ->
            assertFalse(k, v.contains('\u2014'))
            assertFalse(k, v.lowercase().contains("wallet"))
            assertFalse(k, v.lowercase().contains("blur"))
            assertFalse(k, v.lowercase().contains("vision"))
        }
    }

    @Test
    fun `the address group overrides a key nested or flat, and a blank one keeps the English`() {
        val nested = CaptureCopy.decode(JSONObject("""{"address":{"dispute":{"action":"Not right?","option":{"other":"Other"}}}}"""))
        assertEquals("Not right?", AddressCopy(nested).t("address.dispute.action"))
        assertEquals("Other", AddressCopy(nested).t("address.dispute.option.other"))
        val flat = CaptureCopy.decode(JSONObject("""{"address":{"dispute.action":"Wrong?","dispute.title":"  "}}"""))
        assertEquals("Wrong?", AddressCopy(flat).t("address.dispute.action"))
        assertEquals("What is wrong?", AddressCopy(flat).t("address.dispute.title"))
    }

    @Test
    fun `placeholders fill, and a missing operator or address reads naturally`() {
        val c = AddressCopy(null)
        assertEquals("You've asked us to look again 3 times. Contact Acme Bank for help.", c.t("address.dispute.limit", "operator" to "Acme Bank"))
        assertEquals("You've asked us to look again 3 times. Contact the company that asked for this check for help.", c.t("address.dispute.limit", "operator" to null))
        assertEquals("Still at Ikeja, Lagos?", c.t("address.move.title", "address" to "Ikeja, Lagos"))
        assertEquals("Still at this address?", c.t("address.move.title", "address" to null))
    }

    // ── "This is wrong" (15.5) ─────────────────────────────────────────────

    @Test
    fun `the bodies carry the explanation and a trimmed, capped statement only when given`() {
        val run = AddressDispute.runBody("c1", "i_live_there", "  ")
        assertEquals(setOf("claim_id", "explanation"), run.keys().asSequence().toSet())
        assertEquals("c1", run.getString("claim_id"))
        assertEquals("i_live_there", run.getString("explanation"))
        val b = AddressDispute.linkBody("other", " " + "y".repeat(600))
        assertEquals(500, b.getString("statement").length)
        assertFalse(b.has("claim_id"))
        assertEquals(listOf("i_live_there", "bill_is_mine", "i_was_travelling", "address_typed_wrong", "other"), AddressDispute.EXPLANATIONS)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `an explanation outside the contract is never sent`() {
        AddressDispute.linkBody("i_dont_like_it", null)
    }

    @Test
    fun `the answer and each refusal have their words`() {
        val c = AddressCopy(null)
        val opened = AddressDispute.decode(JSONObject("""{"dispute_id":"d1","status":"awaiting_customer","requested_evidence":["check_in"],"due_at":"2026-12-10T00:00:00Z"}"""))
        assertEquals(listOf("check_in"), opened.requestedEvidence)
        assertEquals("We're looking at it again.", AddressDispute.text(AddressDispute.Outcome.Sent(false), c, null))
        assertTrue(AddressDispute.text(AddressDispute.Outcome.Sent(true), c, null).endsWith("send you a message with the next step."))
        assertEquals(AddressDispute.Outcome.AlreadyOpen, AddressDispute.outcomeOf(FlowError(FlowError.Code.UNKNOWN, "x", "dispute_open")))
        assertEquals(AddressDispute.Outcome.Limit, AddressDispute.outcomeOf(FlowError(FlowError.Code.UNKNOWN, "x", "dispute_limit_reached")))
        assertEquals(AddressDispute.Outcome.Failed, AddressDispute.outcomeOf(FlowError(FlowError.Code.NETWORK_UNAVAILABLE, "x")))
        assertEquals("We're already looking at this.", AddressDispute.text(AddressDispute.Outcome.AlreadyOpen, c, null))
    }

    @Test
    fun `the picker asks for an explanation and at most 500 characters`() {
        val c = AddressCopy(null)
        val d = DisputeState()
        assertEquals("Choose what is wrong.", d.problem(c))
        d.explanation = "bill_is_mine"
        assertNull(d.problem(c))
        d.statement = "z".repeat(501)
        assertEquals("Keep this under 500 characters.", d.problem(c))
    }

    @Test
    fun `the newest address step resolved review or reject, naming its claim, is the one disputed`() {
        val steps = JSONArray(
            """[{"stepId":"addr","toolId":"address_capture","verdict":"pass","signals":{"address":{"claim_id":"c0"}}},
                {"stepId":"face","toolId":"face","verdict":"reject","signals":{}},
                {"stepId":"res","toolId":"residency_digital","verdict":"review","signals":{"address":{"claim_id":"c1"}}},
                {"stepId":"visit","toolId":"residency_agent_visit","verdict":"reject","signals":{"address":{"claim_id":"c2"}}}]""",
        )
        val d = AddressStepResults.disputable(steps)!!
        assertEquals("visit", d.stepId)
        assertEquals("c2", d.claimId)
        assertNull(AddressStepResults.disputable(JSONArray("""[{"verdict":"pass","signals":{"address":{"claim_id":"c0"}}}]""")))
        assertNull(AddressStepResults.disputable(null))
    }

    @Test
    fun `the run view carries the disputable step from its stepRuns, and nothing without them`() {
        val with = FlowRunView.decode(JSONObject("""{"flowRun":{"id":"fr","state":"completed","outcome":"REJECT"},
            "stepRuns":[{"stepId":"addr","verdict":"reject","signals":{"address":{"claim_id":"c9"}}}]}"""))
        assertEquals("c9", with.addressDisputable?.claimId)
        assertNull(FlowRunView.decode(JSONObject("""{"flowRun":{"id":"fr","state":"completed"}}""")).addressDisputable)
    }

    // ── Claim prompts (NT-11) ──────────────────────────────────────────────

    @Test
    fun `each message's action names its prompt, and any other keeps the old behaviour`() {
        assertEquals(ClaimPrompt.Kind.REFRESH, ClaimPrompt.kindOf("check_in"))
        ClaimPrompt.MOVE_ANSWERS.forEach { assertEquals(ClaimPrompt.Kind.MOVE_CHECK, ClaimPrompt.kindOf(it)) }
        assertEquals(ClaimPrompt.Kind.EVIDENCE, ClaimPrompt.kindOf("requested_step"))
        assertEquals(ClaimPrompt.Kind.RESULT, ClaimPrompt.kindOf("open_result"))
        assertNull(ClaimPrompt.kindOf("open_progress"))
        assertNull(ClaimPrompt.kindOf(null))
        val p = ClaimPrompt.of("moved", JSONObject("""{"subject_address":{"area":"Ikeja","region":"Lagos"},"operator_name":"Acme Bank"}"""))!!
        assertEquals("Ikeja, Lagos", p.place)
        assertEquals("Acme Bank", p.operator)
        assertNull(ClaimPrompt.of("check_in", JSONObject("""{"subject_address":null,"operator_name":null}"""))!!.place)
    }

    @Test
    fun `a setup answer gives the window's observation token for the claim`() {
        val t = ClaimWindows.tokenFrom(JSONObject("""{"window_id":"w9","purpose":"monitoring_refresh","observation_token":"obs_x","token_expires_at":"2099-01-01T00:00:00Z","route":"check_in"}"""), "https://api", "c1")!!
        assertEquals("obs_x", t.token)
        assertEquals("w9", t.windowId)
        assertEquals("c1", t.claimId)
        assertTrue(t.isObservation)
        assertTrue(t.expiresAtMs > 0)
        assertNull(ClaimWindows.tokenFrom(JSONObject("""{"window_id":"w9"}"""), "https://api", "c1"))
        assertNull(ClaimWindows.tokenFrom(null, "https://api", "c1"))
    }

    @Test
    fun `refusals map to words that end the screen, and a network failure does not`() {
        fun key(code: String?, c: FlowError.Code = FlowError.Code.UNKNOWN) = ClaimWindows.refusalKey(FlowError(c, "x", code))
        assertEquals("address.claim.not_active", key("monitoring_not_active"))
        assertEquals("address.claim.not_requested", key("recapture_not_requested"))
        assertEquals("address.claim.no_question", key("question_not_open"))
        assertEquals("address.claim.expired", key("token_invalid", FlowError.Code.TOKEN_EXPIRED))
        assertNull(key(null, FlowError.Code.NETWORK_UNAVAILABLE))
    }

    // ── Re-entry (API-11) ──────────────────────────────────────────────────

    @Test
    fun `the recapture body is the capture's inputs without place_type, with setup`() {
        val inputs = JSONObject("""{"country":"NG","region_ids":["NG-LA","NG-LA-ikeja"],"place_type":"home","entry_mode":"typed","street":"Allen Avenue","directions":"Blue gate by the church","sdk":{"platform":"android"}}""")
        val b = RecaptureAnswer.body(inputs, JSONObject().put("device", JSONObject().put("platform", "android")))
        assertFalse(b.has("place_type"))
        assertEquals("typed", b.getString("entry_mode"))
        assertEquals("android", b.getJSONObject("setup").getJSONObject("device").getString("platform"))
        assertTrue("the inputs are not changed", inputs.has("place_type"))
    }

    @Test
    fun `a recapture answer with a window gives its token, and done or a replay without setup gives none`() {
        val win = RecaptureAnswer.decode(JSONObject("""{"claim_id":"c2","previous_claim_id":"c1","source":"dispute","status":"open","replayed":false,
            "capture":{"result":"saved","reasons":[]},"address_token":{"token":"adt_new","expires_at":"2099-01-01T00:00:00Z"},
            "next":{"kind":"check_in","reason":null,"setup":{"window_id":"w2","observation_token":"obs_new","token_expires_at":"2099-01-01T00:00:00Z"}}}"""), "https://api")
        assertEquals("c2", win.claimId)
        assertEquals("saved", win.captureResult)
        assertEquals("adt_new", win.newToken!!.token)
        assertFalse(win.newToken!!.isObservation)
        assertEquals("check_in", win.next)
        assertEquals("obs_new", win.windowToken!!.token)
        assertEquals("c2", win.windowToken!!.claimId)
        val done = RecaptureAnswer.decode(JSONObject("""{"claim_id":"c2","capture":null,"replayed":true,"next":{"kind":"done","reason":"residency_off","setup":null}}"""), "https://api")
        assertEquals("done", done.next)
        assertNull(done.windowToken)
        assertNull(done.captureResult)
        assertEquals("a window kind without setup is done", "done", RecaptureAnswer.decode(JSONObject("""{"next":{"kind":"window","setup":null}}"""), "https://api").next)
    }

    @Test
    fun `a 422 names its fields from details or from field`() {
        val details = AddressClient.fieldErrors("invalid_input", JSONObject("""{"code":"invalid_input","details":{"errors":[{"field_key":"directions","message":"Too short"}]}}"""))
        assertEquals(mapOf("directions" to "Too short"), details)
        assertEquals(mapOf("explanation" to "bad"), AddressClient.fieldErrors("invalid_input", JSONObject("""{"code":"invalid_input","field":"explanation","error":"bad"}""")))
        assertTrue(AddressClient.fieldErrors("conflict", JSONObject("{}")).isEmpty())
        assertNotNull(AddressClient.fieldErrors("invalid_input", null))
    }
}
