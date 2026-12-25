package com.usesense.sdk.ui.compose.screens

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.usesense.sdk.address.AddressCopy
import com.usesense.sdk.address.AddressIllustrations
import com.usesense.sdk.address.AddressDispute
import com.usesense.sdk.address.DisputeState
import com.usesense.sdk.flows.VisitCapture
import com.usesense.sdk.flows.VisitScreenState
import com.usesense.sdk.ui.compose.USType
import com.usesense.sdk.ui.compose.UseSenseTheme

@Composable
private fun SubHeading(text: String) {
    Text(
        text,
        style = USType.body.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
        color = UseSenseTheme.colors.foreground,
        modifier = Modifier.semantics { heading() },
    )
}

/**
 * The agent visit screen (12.2, AV-21): availability, what to expect and the
 * consent on one scrolling screen, then "Booked" once the server took the
 * times. "Another way" sends nothing to share, so it asks for no consent.
 */
@Composable
internal fun VisitScreen(
    s: VisitScreenState,
    copy: AddressCopy,
    onSubmit: () -> Unit,
    onContinue: () -> Unit,
    onSaveChange: () -> Unit = {},
    onCancelVisit: () -> Unit = {},
) {
    val cfg = s.config
    if (s.booked && s.changing && !s.cancelled) {
        // "Change or cancel" (SDK gaps section 5): new times, or cancel. No confirm dialog.
        // Cancelling asks once, inline on this screen (a booked visit may still be charged): never a modal.
        HaaScreen(
            screenKey = "visit_change",
            title = copy.t("address.visit.change.title"),
            primaryText = if (s.canChange && !s.confirmingCancel) copy.t("address.visit.change.save") else null,
            onPrimary = onSaveChange,
            busy = s.busy,
            notice = s.changeMessage,
            backText = copy.t("address.visit.change.back"),
            onBack = { s.changing = false; s.confirmingCancel = false; s.changeMessage = null },
            secondaryText = if (s.confirmingCancel) null else copy.t("address.visit.change.cancel"),
            onSecondary = { s.confirmingCancel = true; s.changeMessage = null },
        ) {
            if (s.confirmingCancel) {
                HaaStatus(copy.t("address.visit.change.confirm"))
                Spacer(Modifier.height(6.dp))
                HaaLink(copy.t("address.visit.change.confirm_yes"), onCancelVisit)
                HaaLink(copy.t("address.visit.change.confirm_no")) { s.confirmingCancel = false }
                Spacer(Modifier.height(14.dp))
            }
            if (!s.canChange) {
                HaaBody(copy.t("address.visit.change.locked"))
                return@HaaScreen
            }
            HaaGroupLabel(copy.t("address.visit.days"), copy.t("address.visit.days_hint"))
            cfg.days.forEach { day -> HaaCheck(VisitCapture.dayLabel(day), day in s.days, { s.toggleDay(day) }) }
            HaaError(s.errors[VisitCapture.DAYS])
            Spacer(Modifier.height(14.dp))
            HaaGroupLabel(copy.t("address.visit.band"))
            cfg.bands.forEach { band ->
                HaaChoice(copy.t("address.visit.band.$band"), s.band == band, { s.band = band; s.errors.remove(VisitCapture.BAND) })
            }
            HaaError(s.errors[VisitCapture.BAND])
        }
        return
    }
    if (s.booked) {
        HaaScreen(
            screenKey = "visit_booked_${s.cancelled}",
            illustration = AddressIllustrations.forVisit(changing = false),
            title = if (s.cancelled) copy.t("address.visit.change.cancelled") else copy.t("address.visit.booked_title"),
            primaryText = copy.t("address.visit.continue"),
            onPrimary = onContinue,
            secondaryText = if (s.visitId != null && !s.cancelled) copy.t("address.visit.change.action") else null,
            onSecondary = if (s.visitId != null && !s.cancelled) ({ s.changing = true; s.changeMessage = null }) else null,
        ) {
            s.changeMessage?.let {
                HaaStatus(it, good = true)
                Spacer(Modifier.height(10.dp))
            }
            if (!s.cancelled) {
                HaaBody(copy.t("address.visit.booked_body", "days" to cfg.workingDays.toString()))
                Spacer(Modifier.height(10.dp))
                HaaBody(copy.t("address.visit.booked_safety"))
            }
        }
        return
    }
    HaaScreen(
        screenKey = "visit_${cfg.rebooking}",
        illustration = AddressIllustrations.forVisit(changing = false),
        title = if (cfg.rebooking) copy.t("address.visit.rebook_title") else copy.t("address.visit.title"),
        primaryText = if (s.wantsVisit || s.choice == null) copy.t("address.visit.submit") else copy.t("address.visit.submit_other"),
        onPrimary = onSubmit,
        busy = s.busy,
        notice = s.notice,
    ) {
        HaaBody(if (cfg.rebooking) copy.t("address.visit.rebook_body") else copy.t("address.visit.body"))
        Spacer(Modifier.height(14.dp))
        if (cfg.choice) {
            HaaGroupLabel(copy.t("address.visit.choice_title"))
            HaaChoice(copy.t("address.visit.choice.visit"), s.choice == VisitCapture.CHOICE_VISIT, { s.choice = VisitCapture.CHOICE_VISIT; s.errors.remove(VisitCapture.CHOICE) })
            HaaChoice(copy.t("address.visit.choice.other"), s.choice == VisitCapture.CHOICE_OTHER, { s.choice = VisitCapture.CHOICE_OTHER; s.errors.remove(VisitCapture.CHOICE) })
            HaaError(s.errors[VisitCapture.CHOICE])
            Spacer(Modifier.height(14.dp))
        }
        if (!s.wantsVisit) return@HaaScreen
        HaaGroupLabel(copy.t("address.visit.days"), copy.t("address.visit.days_hint"))
        cfg.days.forEach { day -> HaaCheck(VisitCapture.dayLabel(day), day in s.days, { s.toggleDay(day) }) }
        HaaError(s.errors[VisitCapture.DAYS])
        Spacer(Modifier.height(14.dp))
        HaaGroupLabel(copy.t("address.visit.band"))
        cfg.bands.forEach { band ->
            HaaChoice(copy.t("address.visit.band.$band"), s.band == band, { s.band = band; s.errors.remove(VisitCapture.BAND) })
        }
        HaaError(s.errors[VisitCapture.BAND])
        Spacer(Modifier.height(14.dp))
        if (s.phoneAsked) {
            HaaTextField(
                label = copy.t("address.visit.phone"),
                value = s.phone,
                onValueChange = { s.phone = it.take(20); s.errors.remove(VisitCapture.PHONE) },
                error = s.errors[VisitCapture.PHONE],
                keyboardType = KeyboardType.Phone,
            )
            Spacer(Modifier.height(12.dp))
        }
        HaaTextField(
            label = copy.t("address.visit.directions"),
            value = s.directions,
            onValueChange = { s.directions = it.take(VisitCapture.DIRECTIONS_MAX) },
            singleLine = false,
            counter = "${s.directions.length} / ${VisitCapture.DIRECTIONS_MAX}",
        )
        Spacer(Modifier.height(16.dp))
        SubHeading(copy.t("address.visit.expect_title"))
        Spacer(Modifier.height(4.dp))
        HaaBody(copy.t("address.visit.expect.when", "days" to cfg.workingDays.toString()))
        HaaBody(copy.t("address.visit.expect.safety"))
        cfg.description?.let { HaaBody(copy.t("address.visit.expect.find", "description" to it)) }
        Spacer(Modifier.height(14.dp))
        HaaCheck(copy.t("address.visit.consent"), s.agreed, { s.agreed = !s.agreed; s.errors.remove(VisitCapture.CONSENT) }, s.errors[VisitCapture.CONSENT])
    }
}

/**
 * "This is wrong" (15.5): the five explanations and an optional sentence on
 * one screen; once the server answered, what happens next.
 */
@Composable
internal fun DisputeScreen(s: DisputeState, copy: AddressCopy, onSend: () -> Unit, onClose: () -> Unit) {
    val done = s.done
    if (done != null) {
        HaaScreen(screenKey = "dispute_done", title = copy.t("address.dispute.result_title"), primaryText = copy.t("address.visit.continue"), onPrimary = onClose) {
            HaaStatus(done, good = true)
        }
        return
    }
    HaaScreen(
        screenKey = "dispute",
        title = copy.t("address.dispute.title"),
        primaryText = copy.t("address.dispute.send"),
        onPrimary = onSend,
        busy = s.busy,
        notice = s.error,
        backText = copy.t("address.dispute.cancel"),
        onBack = onClose,
    ) {
        HaaBody(copy.t("address.dispute.body"))
        Spacer(Modifier.height(12.dp))
        AddressDispute.EXPLANATIONS.forEach { e ->
            HaaChoice(copy.t("address.dispute.option.$e"), s.explanation == e, { s.explanation = e; s.error = null })
        }
        Spacer(Modifier.height(12.dp))
        HaaTextField(
            label = copy.t("address.dispute.statement"),
            value = s.statement,
            onValueChange = { s.statement = it.take(AddressDispute.STATEMENT_MAX) },
            singleLine = false,
            counter = "${s.statement.length} / ${AddressDispute.STATEMENT_MAX}",
        )
    }
}
