package com.usesense.sdk.ui.compose.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.usesense.sdk.flows.FormField
import com.usesense.sdk.flows.FormFieldType
import com.usesense.sdk.ui.compose.USType
import com.usesense.sdk.ui.compose.UseSenseTheme
import com.usesense.sdk.ui.compose.components.USButton
import com.usesense.sdk.ui.compose.components.USButtonSize
import com.usesense.sdk.ui.compose.components.USButtonVariant
import com.usesense.sdk.ui.compose.components.USScreenScaffold
import com.usesense.sdk.ui.compose.components.USTextField
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.CalendarToday
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.remember
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import com.usesense.sdk.ui.compose.UseSenseColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import com.usesense.sdk.ui.illustration.UseSenseIllustration
import com.usesense.sdk.ui.illustration.UseSenseIllustrations

/**
 * Form surface state. Validation / coercion stays in the flow runner (single
 * source); this holder collects values and carries server/client errors so the
 * subject's input survives an invalid_input re-render.
 */
class FormState(val fields: List<FormField>, serverErrors: Map<String, String> = emptyMap()) {
    val values = mutableStateMapOf<String, String>()
    val booleans = mutableStateMapOf<String, Boolean>()
    val errors = mutableStateMapOf<String, String>().apply { putAll(serverErrors) }
    var isBusy by mutableStateOf(false)
    /**
     * Optional status line rendered above the fields. Used by location capture
     * to report position acquisition without blocking the form.
     */
    var statusLine by mutableStateOf<String?>(null)
    /** True when the status reports success rather than a recoverable problem. */
    var statusIsGood by mutableStateOf(false)
    /** An optional action offered inside the status line, e.g. "Share my location". */
    var statusAction by mutableStateOf<SecondaryAction?>(null)

    /**
     * An optional extra action offered below the fields, used by location
     * capture to offer a frontage photo. Never gates the continue button.
     */
    class SecondaryAction(
        val title: String,
        val hint: String? = null,
        /** False while the action is running: shown, but not tappable. */
        val enabled: Boolean = true,
        val perform: () -> Unit,
    )

    /**
     * A problem with the submit that belongs to no field on the form, e.g. a
     * server `invalid_input` on a key the form does not show.
     */
    var notice by mutableStateOf<String?>(null)
    var secondaryAction by mutableStateOf<SecondaryAction?>(null)

    /**
     * A photo uploading for this form (UPLOAD-v1): the inline card, shown in
     * place of [secondaryAction] while set. Never gates the continue button
     * beyond [waitingText]'s short wait.
     */
    class UploadCard(
        val item: com.usesense.sdk.upload.UploadItem<*>?,
        val copy: com.usesense.sdk.flows.UploadCopy,
        val preview: androidx.compose.ui.graphics.ImageBitmap?,
        val title: String?,
        val kindNoun: String,
        val retakeText: String,
        val onRetake: () -> Unit,
        val onCancel: () -> Unit,
    )

    var upload by mutableStateOf<UploadCard?>(null)

    /** Said above the continue button while it waits for an upload ("Finishing your uploads"). */
    var waitingText by mutableStateOf<String?>(null)

    /** Raw value the runner validates/coerces: Boolean for checkbox, String otherwise. */
    fun raw(field: FormField): Any =
        if (field.type == FormFieldType.CHECKBOX) booleans[field.key] ?: false else values[field.key] ?: ""
}

/**
 * "A few details" — the typed-field form, matching the hosted FieldForm on the
 * Phase 0 kit (brand inputs + inline errors).
 */
@Composable
fun FormScreen(
    state: FormState,
    onContinue: () -> Unit,
    modifier: Modifier = Modifier,
    brandColor: Color? = null,
    title: String = "A few details",
    continueText: String = "Continue",
    /** A core illustration name (UseSenseIllustrations) above the title; null for none (a long form stays clear). */
    illustration: String? = null,
) {
    UseSenseTheme {
        val colors = UseSenseTheme.colors
        val brand = brandColor ?: colors.primary
        USScreenScaffold(
            modifier = modifier,
            footer = {
                Column {
                    state.waitingText?.let { waiting ->
                        Text(
                            waiting,
                            style = USType.body.copy(fontSize = 13.sp),
                            color = colors.mutedForeground,
                            modifier = Modifier
                                .padding(bottom = 8.dp)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                    USButton(
                        text = continueText,
                        onClick = onContinue,
                        variant = USButtonVariant.Primary,
                        size = USButtonSize.Large,
                        loading = state.isBusy,
                    )
                }
            },
        ) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                Spacer(Modifier.height(4.dp))
                if (illustration != null) UseSenseIllustration(illustration)
                Text(title, style = USType.h2.copy(fontSize = 24.sp), color = colors.foreground)
                state.statusLine?.let { status ->
                    Spacer(Modifier.height(14.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, colors.border, RoundedCornerShape(12.dp))
                            .background(colors.card, RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (state.statusIsGood) "\u2713" else "\u2022",
                                color = if (state.statusIsGood) brand else colors.mutedForeground,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(status, style = USType.body.copy(fontSize = 13.5.sp), color = colors.mutedForeground)
                        }
                        state.statusAction?.let { action ->
                            Text(
                                action.title,
                                style = USType.body.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium),
                                color = brand,
                                modifier = Modifier
                                    .padding(start = 16.dp, top = 4.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { action.perform() }
                                    .padding(vertical = 8.dp, horizontal = 4.dp),
                            )
                        }
                    }
                }
                state.notice?.let { notice ->
                    Spacer(Modifier.height(10.dp))
                    Text(notice, style = USType.body.copy(fontSize = 13.sp), color = colors.criticalText)
                }
                Spacer(Modifier.height(18.dp))
                val card = state.upload
                if (card != null) {
                    com.usesense.sdk.ui.compose.components.UploadInlineCard(
                        item = card.item,
                        copy = card.copy,
                        preview = card.preview,
                        fileName = card.title,
                        kindNoun = card.kindNoun,
                        onCancel = card.onCancel,
                        onRetake = card.onRetake,
                        retakeText = card.retakeText,
                        showRetakeWhenDone = true,
                    )
                    Spacer(Modifier.height(18.dp))
                }
                if (card == null) state.secondaryAction?.let { secondary ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, colors.border, RoundedCornerShape(12.dp))
                            .clickable(enabled = secondary.enabled) { secondary.perform() }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                    ) {
                        Text(
                            secondary.title,
                            style = USType.body.copy(fontSize = 15.sp),
                            color = if (secondary.enabled) brand else colors.mutedForeground,
                        )
                        secondary.hint?.let {
                            Spacer(Modifier.height(4.dp))
                            Text(it, style = USType.body.copy(fontSize = 12.sp), color = colors.mutedForeground)
                        }
                    }
                    Spacer(Modifier.height(18.dp))
                }
                state.fields.forEachIndexed { i, field ->
                    if (i > 0) Spacer(Modifier.height(18.dp))
                    when (field.type) {
                        FormFieldType.CHECKBOX -> {
                            Column {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(
                                        checked = state.booleans[field.key] ?: false,
                                        onCheckedChange = { state.booleans[field.key] = it },
                                        colors = CheckboxDefaults.colors(checkedColor = brand),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(field.label ?: humanise(field.key), style = USType.body.copy(fontSize = 15.sp), color = colors.foreground)
                                }
                                val err = state.errors[field.key]
                                if (err != null) {
                                    Text(err, style = USType.body.copy(fontSize = 12.sp), color = colors.criticalText, modifier = Modifier.padding(start = 4.dp))
                                }
                            }
                        }
                        FormFieldType.SELECT, FormFieldType.COUNTRY -> SelectField(field, state, brand, colors)
                        FormFieldType.DATE -> DateField(field, state, brand, colors)
                        else -> USTextField(
                            value = state.values[field.key] ?: "",
                            onValueChange = { state.values[field.key] = it },
                            label = field.label ?: humanise(field.key),
                            placeholder = field.placeholder ?: "",
                            error = state.errors[field.key],
                            keyboardType = keyboardType(field.type),
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun FieldLabel(field: FormField, colors: UseSenseColors) {
    Text(
        field.label ?: humanise(field.key),
        style = USType.body.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
        color = colors.foreground,
    )
}

private fun selectOptions(field: FormField): List<FormField.Option> {
    field.options?.takeIf { it.isNotEmpty() }?.let { return it }
    field.allowedCountries?.takeIf { it.isNotEmpty() }?.let { list -> return list.map { FormField.Option(it, it) } }
    return emptyList()
}

@Composable
private fun SelectField(field: FormField, state: FormState, brand: Color, colors: UseSenseColors) {
    var expanded by remember { mutableStateOf(false) }
    val options = selectOptions(field)
    val current = options.firstOrNull { it.value == state.values[field.key] }
    val err = state.errors[field.key]
    Column {
        FieldLabel(field, colors)
        Spacer(Modifier.height(6.dp))
        Box {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.card)
                    .border(1.dp, if (err != null) colors.destructive else colors.border, RoundedCornerShape(12.dp))
                    .clickable { expanded = true }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    current?.label ?: (field.placeholder ?: "Select"),
                    style = USType.body,
                    color = if (current == null) colors.mutedForeground else colors.foreground,
                    modifier = Modifier.weight(1f),
                )
                Icon(Icons.Filled.ArrowDropDown, null, tint = colors.mutedForeground)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { opt ->
                    DropdownMenuItem(
                        text = { Text(opt.label) },
                        onClick = {
                            state.values[field.key] = opt.value
                            expanded = false
                        },
                    )
                }
            }
        }
        if (err != null) {
            Spacer(Modifier.height(6.dp))
            Text(err, style = USType.body.copy(fontSize = 12.sp), color = colors.criticalText)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DateField(field: FormField, state: FormState, brand: Color, colors: UseSenseColors) {
    var show by remember { mutableStateOf(false) }
    val value = state.values[field.key] ?: ""
    val err = state.errors[field.key]
    Column {
        FieldLabel(field, colors)
        Spacer(Modifier.height(6.dp))
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(colors.card)
                .border(1.dp, if (err != null) colors.destructive else colors.border, RoundedCornerShape(12.dp))
                .clickable { show = true }
                .padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                value.ifEmpty { field.placeholder ?: "Select a date" },
                style = USType.body,
                color = if (value.isEmpty()) colors.mutedForeground else colors.foreground,
                modifier = Modifier.weight(1f),
            )
            Icon(Icons.Filled.CalendarToday, null, tint = colors.mutedForeground, modifier = Modifier.size(18.dp))
        }
        if (err != null) {
            Spacer(Modifier.height(6.dp))
            Text(err, style = USType.body.copy(fontSize = 12.sp), color = colors.criticalText)
        }
    }
    if (show) {
        val dateState = rememberDatePickerState()
        DatePickerDialog(
            onDismissRequest = { show = false },
            confirmButton = {
                TextButton(onClick = {
                    dateState.selectedDateMillis?.let { millis ->
                        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
                        state.values[field.key] = fmt.format(Date(millis))
                    }
                    show = false
                }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { show = false }) { Text("Cancel") } },
        ) {
            DatePicker(state = dateState)
        }
    }
}

private fun keyboardType(type: FormFieldType): KeyboardType = when (type) {
    FormFieldType.NUMBER -> KeyboardType.Number
    FormFieldType.EMAIL -> KeyboardType.Email
    FormFieldType.TEL -> KeyboardType.Phone
    else -> KeyboardType.Text
}

private fun humanise(key: String): String =
    key.replace('_', ' ').replaceFirstChar { it.uppercase() }
