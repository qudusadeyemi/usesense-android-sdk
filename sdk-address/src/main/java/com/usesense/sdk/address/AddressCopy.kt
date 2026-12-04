package com.usesense.sdk.address

import com.usesense.sdk.flows.CaptureCopy

/**
 * The words of the Phases 3 to 5 address screens (agent visit, "This is
 * wrong", the claim prompts and the address re-entry), keyed as the spec's
 * `address` copy group (NT-5, 17.3): an operator overrides any of them in the
 * Brand text editor or in code under `copy.capture.address`, for example
 * `{"capture": {"address": {"dispute": {"action": "Not right?"}}}}` or the
 * flat `{"capture": {"address": {"dispute.action": "Not right?"}}}`. A blank
 * or missing key keeps the English here. House style: plain, outcome-led,
 * no em dashes, "account" never "wallet", nothing about images being
 * blurred or checked by vision.
 *
 * Placeholders: `{operator}` (who asked for the check), `{address}` (the
 * short address: area and region, never the street), `{days}` and
 * `{description}`. An unknown placeholder renders as written.
 */
internal class AddressCopy(private val overrides: CaptureCopy?) {

    /** The text for [key] (a key of [DEFAULTS]) with [vars] filled in. */
    fun t(key: String, vararg vars: Pair<String, String?>): String {
        val raw = overrides?.text(key) ?: DEFAULTS[key] ?: key
        return fill(raw, vars.toMap())
    }

    companion object {
        /** The operator's name when the server gave none. */
        const val SOMEONE = "the company that asked for this check"

        /** The copy for a screen outside a run: what the host set at `UseSense.initialize`. */
        fun current(): AddressCopy = AddressCopy(com.usesense.sdk.UseSense.currentConfig?.branding?.copy?.capture)

        internal fun fill(raw: String, vars: Map<String, String?>): String {
            var out = raw
            for ((k, v) in vars) {
                val value = when (k) {
                    "operator" -> v?.takeIf { it.isNotBlank() } ?: SOMEONE
                    "address" -> v?.takeIf { it.isNotBlank() } ?: "this address"
                    else -> v ?: ""
                }
                out = out.replace("{$k}", value)
            }
            return out
        }

        /** Every key with its English default. Tests check none has an em dash. */
        val DEFAULTS: Map<String, String> = mapOf(
            // ── "This is wrong" (15.5, Phase 4 contract "SDK change needed") ──
            "address.dispute.action" to "This is wrong",
            "address.dispute.title" to "What is wrong?",
            "address.dispute.body" to "Tell us what is wrong and we will look at your address again.",
            "address.dispute.option.i_live_there" to "I do live there",
            "address.dispute.option.bill_is_mine" to "That bill is mine",
            "address.dispute.option.i_was_travelling" to "I was travelling",
            "address.dispute.option.address_typed_wrong" to "The address was typed wrong",
            "address.dispute.option.other" to "Something else",
            "address.dispute.statement" to "Anything you want to add (optional)",
            "address.dispute.send" to "Send",
            "address.dispute.cancel" to "Back",
            "address.dispute.choose" to "Choose what is wrong.",
            "address.dispute.too_long" to "Keep this under 500 characters.",
            "address.dispute.sent" to "We're looking at it again.",
            "address.dispute.next_message" to "If we need anything else from you, we will send you a message with the next step.",
            "address.dispute.already_open" to "We're already looking at this.",
            "address.dispute.limit" to "You've asked us to look again 3 times. Contact {operator} for help.",
            "address.dispute.failed" to "That did not go through. Check your connection and try again.",
            "address.dispute.result_title" to "Your address check",
            "address.dispute.result_body" to "If something about this result is wrong, tell us and we will look at it again.",

            // ── Agent visit (12.2, AV-21) ──
            "address.visit.title" to "When are you usually at the address?",
            "address.visit.body" to "This is not an appointment. It helps the agent come when someone is there.",
            "address.visit.rebook_title" to "Choose new times for the visit",
            "address.visit.rebook_body" to "The agent could not finish the visit. Tell us when you are usually there and we will send someone again.",
            "address.visit.choice_title" to "How would you like to confirm your address?",
            "address.visit.choice.visit" to "Have someone visit",
            "address.visit.choice.other" to "Another way",
            "address.visit.days" to "Days you are usually there",
            "address.visit.days_hint" to "Choose every day that suits you.",
            "address.visit.band" to "Usually there in the",
            "address.visit.band.morning" to "Morning, 9 to 12",
            "address.visit.band.afternoon" to "Afternoon, 12 to 4",
            "address.visit.band.evening" to "Evening, 4 to 6",
            "address.visit.phone" to "Phone number the agent can call",
            "address.visit.directions" to "How would someone find you? (optional)",
            "address.visit.expect_title" to "What to expect",
            "address.visit.expect.when" to "An agent will come within about {days} working days.",
            "address.visit.expect.safety" to "They will carry ID and will never ask for money, a PIN or a code.",
            "address.visit.expect.find" to "To find the place they will use: {description}",
            "address.visit.consent" to "I agree that my name, phone number, address, directions, photo and the times above are shared with the visiting agent. The agent will carry ID and will never ask for money, a PIN or a code.",
            "address.visit.submit" to "Book the visit",
            "address.visit.submit_other" to "Continue",
            "address.visit.booked_title" to "We have your times",
            "address.visit.booked_body" to "An agent will come within about {days} working days, on one of the days you chose. Have your ID card ready.",
            "address.visit.booked_safety" to "The agent will never ask for money, a PIN or a code.",
            "address.visit.continue" to "Continue",
            "address.visit.error.days" to "Choose at least one day.",
            "address.visit.error.band" to "Choose a time of day.",
            "address.visit.error.phone" to "Enter a phone number the agent can call.",
            "address.visit.error.consent" to "Tick the box so we can share these details with the agent.",
            "address.visit.error.choice" to "Choose how you would like to confirm your address.",
            "address.visit.error.consent_failed" to "We could not save your agreement. Check your connection and try again.",

            "address.visit.change.action" to "Change or cancel",
            "address.visit.change.title" to "Change or cancel your visit",
            "address.visit.change.save" to "Save the new times",
            "address.visit.change.cancel" to "Cancel the visit",
            "address.visit.change.back" to "Back",
            "address.visit.change.saved" to "Your new times are saved.",
            "address.visit.change.cancelled" to "Your visit is cancelled.",
            "address.visit.change.confirm" to "Cancel the visit? It cannot be undone, and an agent may already be on the way.",
            "address.visit.change.confirm_yes" to "Yes, cancel the visit",
            "address.visit.change.confirm_no" to "Keep the visit",
            "address.visit.change.locked" to "The agent already has this visit, so the times cannot change now.",
            "address.visit.not_in_region" to "Agent visits are not available for this address.",
            "address.visit.loading" to "Loading your visit",
            "address.visit.see" to "See your visit",
            "address.visit.choose" to "Choose times for the visit",
            "address.visit.change.already_booked" to "The agent already has this visit, so the times cannot change now. You can still cancel it.",
            "address.visit.change.finished" to "This visit has already finished.",

            // ── The address vision check on door and frontage photos (vision contract section 4) ──
            "door.retake.blur_failed" to "This photo could not be made private, so it was not kept. Please take it again.",
            "door.retake.interior" to "This photo shows the inside of a building. Please take a photo of the outside, from the street.",
            "door.vision_unavailable" to "We could not check your photo just now. Nothing is wrong with it. Please try again in a few minutes.",
            "door.retake.shop_front" to "We need a photo that shows the shop front. Please take one from the street, with the shop and any sign in view.",
            "door.vision.saw" to "The check saw {what}.",
            "door.vision.class.dwelling_front" to "the front of a home",
            "door.vision.class.shop_front" to "a shop front",
            "door.vision.class.gate" to "a gate",
            "door.vision.class.street" to "a street",
            "door.vision.class.interior" to "the inside of a building",
            "door.vision.class.screen" to "a screen or a printed picture",
            "door.vision.class.other" to "something it could not place",
            "door.vision.door_number" to "Door number read: {text}",
            "door.vision.signboard" to "Sign read: {text}",
            // Shown only for images the server says were blurred (vision.blurred true).
            "door.vision.blurred" to "Faces and number plates were blurred.",

            // ── Claim prompts opened from a message (13.2, 13.3, 15.4, 15.5) ──
            "address.refresh.title" to "Confirm you still live here",
            "address.refresh.body" to "It's been a while. Check in once at {address} to confirm you still live there.",
            "address.refresh.starting" to "Getting your check-in ready",
            "address.move.title" to "Still at {address}?",
            "address.move.still_here" to "Yes, still here",
            "address.move.moved" to "I've moved",
            "address.move.only_away" to "I was only away",
            "address.move.thanks_away" to "Thanks. Nothing changes.",
            "address.move.thanks_here" to "Thanks for confirming.",
            "address.evidence.title" to "{operator} needs one more thing",
            "address.evidence.title_plain" to "One more thing is needed to confirm your address",
            "address.evidence.body" to "Do the step your message asked for.",
            "address.evidence.check_in" to "Check in at the address",
            "address.evidence.recapture" to "Enter the address again",
            "address.claim.not_requested" to "That step was not asked for. Follow the steps in your latest message.",
            "address.claim.not_active" to "This address is not being checked any more. Nothing more to do.",
            "address.claim.no_question" to "There is no question waiting for you now. Nothing more to do.",
            "address.claim.expired" to "This link has expired. Open your latest message, or ask for a new link.",
            "address.claim.failed" to "We could not do that. Check your connection and try again.",
            "address.claim.nothing" to "You do not have an address check running right now.",

            "address.claim.nothing_needed" to "Nothing more is needed from you now.",
            "address.evidence.document" to "Upload a document",
            "address.evidence.which_is_right" to "Which is right?",
            "address.evidence.which_body" to "Your bill and where we saw you do not match. Tell us which is right.",
            "address.evidence.bill_for_another_place" to "The bill is for another place",
            "address.evidence.live_at_bill_address" to "I live at the address on the bill",
            "address.evidence.both_mine" to "Both are mine",
            "address.evidence.answered" to "Thanks. We have your answer.",

            // ── A document outside a run (RV-5 document, "That bill is mine") ──
            "address.document.title" to "Upload a document",
            "address.document.body" to "Send a bill or letter that shows your name and this address. A photo or a PDF is fine.",
            "address.document.consent" to "I agree that {operator} stores this document and checks it against my address.",
            "address.document.error.consent" to "Tick the box so we can store and check the document.",
            "address.document.camera" to "Take a photo",
            "address.document.upload" to "Upload a file",
            "address.document.sending" to "Sending your document",
            "address.document.received" to "We have your document. Nothing more is needed from you now.",
            "address.document.retake" to "We could not read that document. Please try again with a clearer photo or file.",
            "address.document.too_many" to "You have sent the most documents allowed for this request. Contact {operator} for help.",
            "address.document.too_large" to "That file is too large. Use one under 12 MB.",
            "address.document.wrong_type" to "Send a photo (JPEG or PNG) or a PDF.",

            // ── Re-entering the address (API-11) ──
            "address.recapture.saved" to "We have your new address.",
            "address.recapture.review" to "We have your new address. {operator} will look at it.",
            "address.recapture.done" to "Nothing more to do now.",
            "address.recapture.limit" to "You've entered a new address 3 times. Contact {operator} for help.",
            "address.recapture.no_reference" to "We cannot take a new address in the app right now. Please try again later.",
        )
    }
}
