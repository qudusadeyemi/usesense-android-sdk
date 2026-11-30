package com.usesense.sdk.ui.compose.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.usesense.sdk.flows.AddressCapture
import com.usesense.sdk.flows.AddressCaptureController
import com.usesense.sdk.flows.AddressCaptureState
import com.usesense.sdk.flows.AddressCaptureState.Stage
import com.usesense.sdk.flows.DayHours
import com.usesense.sdk.ui.compose.USType
import com.usesense.sdk.ui.compose.UseSenseTheme
import java.util.Locale

/** The address step's screens (7.1), typed entry only. */
@Composable
internal fun AddressCaptureScreen(controller: AddressCaptureController, displayName: String?) {
    val s = controller.state
    val back = if (s.stage == Stage.INTRO) null else "Back"
    // System back goes one screen back, as the on-screen Back does; only on
    // the first screen does it leave the step (and the run).
    BackHandler(enabled = s.stage != Stage.INTRO) { controller.back() }
    val primary = when (s.stage) {
        Stage.INTRO -> "Start"
        Stage.CONFIRM -> "Submit address"
        else -> "Continue"
    }
    HaaScreen(
        screenKey = s.stage,
        title = titleFor(s),
        primaryText = primary,
        onPrimary = { controller.next() },
        busy = s.isBusy,
        primaryEnabled = !(s.stage == Stage.REGIONS && (s.profileLoading || s.profile == null)),
        notice = s.notice,
        backText = back,
        onBack = { controller.back() },
    ) {
        when (s.stage) {
            Stage.INTRO -> Intro(displayName)
            Stage.BASICS -> Basics(s)
            Stage.REGIONS -> Regions(controller)
            Stage.TYPED -> Typed(s)
            Stage.HOURS -> Hours(s)
            Stage.HERE_NOW -> HereNow(s)
            Stage.CONFIRM -> Confirm(s)
        }
    }
}

private fun titleFor(s: AddressCaptureState): String = when (s.stage) {
    Stage.INTRO -> "Your address"
    Stage.BASICS -> if (s.config.placeType == "ask") "About this place" else "Your country"
    Stage.REGIONS -> "Where is it?"
    Stage.TYPED -> "The address"
    Stage.HOURS -> "Opening hours"
    Stage.HERE_NOW -> "Are you there now?"
    Stage.CONFIRM -> "Check your address"
}

@Composable
private fun Intro(displayName: String?) {
    val who = displayName ?: "We"
    HaaBody("$who will store the address you give and check that it makes sense, for example that the area is in the region you pick.")
    Spacer(Modifier.height(10.dp))
    HaaBody("You do not need to be at the address to do this. It takes about two minutes.")
}

private fun countryName(code: String): String = Locale("", code).getDisplayCountry(Locale.getDefault()).ifBlank { code }

@Composable
private fun Basics(s: AddressCaptureState) {
    if (s.config.countries.size != 1) {
        var open by remember { mutableStateOf(false) }
        var query by remember { mutableStateOf("") }
        HaaPickerRow(
            label = "Country",
            value = s.country?.let(::countryName),
            placeholder = "Choose a country",
            onClick = { open = !open },
            error = s.errors["country"],
        )
        if (open) {
            val all = s.config.countries.ifEmpty { Locale.getISOCountries().toList() }
            val q = AddressCapture.fold(query)
            val shown = all.map { it to countryName(it) }
                .filter { q.isEmpty() || AddressCapture.fold(it.second).contains(q) || it.first.equals(query.trim(), ignoreCase = true) }
                .sortedBy { it.second }
            if (all.size > 8) HaaTextField(label = "Search countries", value = query, onValueChange = { query = it })
            shown.take(60).forEach { (code, name) ->
                ListRow(name, selected = code == s.country) {
                    s.chooseCountry(code)
                    s.errors.remove("country")
                    open = false
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
    if (s.config.placeType == "ask") {
        Text("Is this where you live, where you trade, or both?", style = USType.body.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium), color = UseSenseTheme.colors.foreground)
        Spacer(Modifier.height(8.dp))
        listOf("home" to "Where I live", "shop" to "Where I trade", "both" to "Both").forEach { (value, label) ->
            HaaChoice(label, selected = s.placeType == value, onSelect = {
                s.placeType = value
                s.errors.remove("place_type")
            })
        }
        s.errors["place_type"]?.let { ErrorLine(it) }
    }
}

@Composable
private fun Regions(controller: AddressCaptureController) {
    val s = controller.state
    val profile = s.profile
    when {
        s.loadError != null -> {
            ErrorLine(s.loadError!!)
            Spacer(Modifier.height(8.dp))
            LinkText("Try again") { controller.retry() }
            return
        }
        profile == null -> {
            HaaStatus("Loading the regions")
            return
        }
    }
    profile!!.pickedLevels.forEachIndexed { position, level ->
        HaaPickerRow(
            label = level.label,
            value = s.picks.getOrNull(position)?.name,
            placeholder = if (s.canOpen(position)) "Choose" else "Choose ${profile.pickedLevels.getOrNull(position - 1)?.label ?: "the region"} first",
            onClick = { controller.openPicker(position) },
            enabled = s.canOpen(position),
            error = if (position == s.picks.indexOfFirst { it == null }) s.errors["region_ids"] else null,
        )
        if (s.openPicker == position) {
            HaaTextField(label = "Search ${level.label}", value = s.pickerQuery, onValueChange = { controller.query(position, it) })
            Spacer(Modifier.height(6.dp))
            val list = s.filtered(position)
            when {
                s.options[position] == null -> HaaStatus("Loading")
                list.isEmpty() -> HaaBody("Nothing matches. Check the spelling.")
                else -> list.take(80).forEach { r -> ListRow(r.name, selected = s.picks.getOrNull(position)?.id == r.id) { controller.pick(position, r) } }
            }
        }
        Spacer(Modifier.height(10.dp))
    }
    if (profile.attributions.isNotEmpty()) {
        Spacer(Modifier.height(12.dp))
        Text(
            "About this map: " + profile.attributions.joinToString(". "),
            style = USType.body.copy(fontSize = 11.sp),
            color = UseSenseTheme.colors.mutedForeground,
        )
    }
}

private fun fieldLabel(key: String, postcodeLabel: String?): String = when (key) {
    "street" -> "Street (optional)"
    "number" -> "House or shop number (optional)"
    "area" -> "Area or neighbourhood (optional)"
    "landmark" -> "Nearest landmark (optional)"
    AddressCapture.POSTCODE -> postcodeLabel ?: "Postcode"
    else -> "How would someone find you?"
}

@Composable
private fun Typed(s: AddressCaptureState) {
    val profile = s.profile
    val nudges = s.nudges()
    val keys = buildList {
        addAll((profile?.fields ?: listOf("street", "number", "area", "landmark", AddressCapture.DIRECTIONS)) - AddressCapture.DIRECTIONS)
        if (profile?.postcode != null) add(AddressCapture.POSTCODE)
        add(AddressCapture.DIRECTIONS)
    }
    keys.forEachIndexed { i, key ->
        if (i > 0) Spacer(Modifier.height(14.dp))
        val value = s.typed[key].orEmpty()
        val directions = key == AddressCapture.DIRECTIONS
        HaaTextField(
            label = fieldLabel(key, profile?.postcode?.let { if (it.required) it.label else "${it.label} (optional)" }),
            value = value,
            onValueChange = {
                s.typed[key] = it
                s.errors.remove(key)
            },
            nudge = nudges[key],
            error = s.errors[key],
            counter = if (directions) "${value.trim().length} of ${AddressCapture.DIRECTIONS_MAX} characters, at least ${AddressCapture.DIRECTIONS_MIN}" else null,
            singleLine = !directions,
            placeholder = if (directions) "For example: blue gate after the pharmacy, second house on the left" else profile?.postcode?.example?.takeIf { key == AddressCapture.POSTCODE }.orEmpty(),
        )
    }
}

private val DAY_NAMES = mapOf("mon" to "Monday", "tue" to "Tuesday", "wed" to "Wednesday", "thu" to "Thursday", "fri" to "Friday", "sat" to "Saturday", "sun" to "Sunday")

@Composable
private fun Hours(s: AddressCaptureState) {
    HaaBody("When is the shop usually open? We need at least 4 hours a day on at least 3 days.")
    Spacer(Modifier.height(10.dp))
    s.errors["opening_hours"]?.let { ErrorLine(it); Spacer(Modifier.height(8.dp)) }
    AddressCapture.DAYS.forEach { day ->
        val name = DAY_NAMES.getValue(day)
        val h = s.hours[day]
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(name, style = USType.body.copy(fontSize = 15.sp), color = UseSenseTheme.colors.foreground, modifier = Modifier.weight(1f))
            Text(if (h != null) "Open" else "Closed", style = USType.body.copy(fontSize = 13.sp), color = UseSenseTheme.colors.mutedForeground)
            Spacer(Modifier.width(8.dp))
            Switch(
                checked = h != null,
                onCheckedChange = { on ->
                    if (on) s.hours[day] = DayHours("08:00", "18:00") else s.hours.remove(day)
                    s.errors.remove("opening_hours")
                },
                modifier = Modifier.semantics { contentDescription = "Open on $name" },
            )
        }
        if (h != null) {
            Row(Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    HaaTextField(label = "$name opens (HH:MM)", value = h.open, keyboardType = KeyboardType.Number, onValueChange = { s.hours[day] = h.copy(open = it.take(5)) })
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    HaaTextField(label = "$name closes (HH:MM)", value = h.close, keyboardType = KeyboardType.Number, onValueChange = { s.hours[day] = h.copy(close = it.take(5)) })
                }
            }
            Spacer(Modifier.height(6.dp))
        }
    }
}

@Composable
private fun HereNow(s: AddressCaptureState) {
    HaaBody("If you are at this address now, we can check your location once to help confirm it. If not, that is fine: carry on.")
    Spacer(Modifier.height(12.dp))
    HaaChoice("No, I am somewhere else", selected = !s.hereNow, onSelect = { s.hereNow = false })
    HaaChoice("Yes, I am there now", selected = s.hereNow, onSelect = { s.hereNow = true }, hint = "We will ask to use your location on the next screen.")
}

@Composable
private fun Confirm(s: AddressCaptureState) {
    val lines = buildList {
        val first = listOfNotNull(s.typed["number"]?.trim()?.takeIf { it.isNotEmpty() }, s.typed["street"]?.trim()?.takeIf { it.isNotEmpty() }).joinToString(" ")
        if (first.isNotEmpty()) add(first)
        s.typed["area"]?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        s.typed["landmark"]?.trim()?.takeIf { it.isNotEmpty() }?.let { add("Near $it") }
        s.typed[AddressCapture.POSTCODE]?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        val regions = s.picks.mapNotNull { it?.name }.reversed().joinToString(", ")
        if (regions.isNotEmpty()) add(regions)
        s.country?.let { add(countryName(it)) }
    }
    lines.forEach { Text(it, style = USType.body, color = UseSenseTheme.colors.foreground) }
    Spacer(Modifier.height(8.dp))
    s.typed[AddressCapture.DIRECTIONS]?.trim()?.takeIf { it.isNotEmpty() }?.let {
        Text("How to find it", style = USType.body.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium), color = UseSenseTheme.colors.foreground)
        HaaBody(it)
    }
    Spacer(Modifier.height(16.dp))
    Text("What happens next", style = USType.body.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium), color = UseSenseTheme.colors.foreground)
    HaaBody(
        if (s.hereNow) {
            "When you submit, we will ask to check your location once, then carry on."
        } else {
            "When you submit, we save the address as you entered it and check it. You may be asked for more later."
        },
    )
}

@Composable
private fun ListRow(text: String, selected: Boolean, onClick: () -> Unit) {
    val colors = UseSenseTheme.colors
    Text(
        (if (selected) "✓ " else "") + text,
        style = USType.body.copy(fontSize = 15.sp),
        color = if (selected) colors.primary else colors.foreground,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClickLabel = "Choose $text") { onClick() }
            .padding(vertical = 10.dp, horizontal = 4.dp),
    )
}

@Composable
private fun LinkText(text: String, onClick: () -> Unit) {
    Text(
        text,
        style = USType.body.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
        color = UseSenseTheme.colors.primary,
        modifier = Modifier.clickable(role = Role.Button) { onClick() }.padding(vertical = 8.dp),
    )
}

@Composable
internal fun ErrorLine(text: String) {
    Text(
        text,
        style = USType.body.copy(fontSize = 13.sp),
        color = UseSenseTheme.colors.criticalText,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
    )
}
