package com.usesense.sdk.flows

import android.os.Bundle

/**
 * Which step a form overlay belongs to, and what of it survives the runner
 * Activity being recreated (rotation where the lock does not apply, a window
 * resize, the system reclaiming the Activity while the camera app is open).
 */
@com.usesense.sdk.InternalUseSenseApi
object FormSurface {

    /** Identifies the step a form surface was built for. */
    @JvmStatic
    fun key(kind: String, stepId: String?): String = "$kind:$stepId"

    /**
     * True when the form on screen is this same step's and must be refreshed
     * in place (keeping what the person typed) instead of rebuilt.
     *
     * The same step is rendered again after a server `invalid_input`, and
     * when the server answers a busy run with the unchanged view. A different
     * step, including a second form or location step straight after the
     * first, always gets a fresh surface with fresh state. Without a step id
     * two steps of one kind cannot be told apart, so the form is only reused
     * for the one case that is certain: the re-render after `invalid_input`.
     */
    @JvmStatic
    fun reuses(existingKey: String?, newKey: String, hasStepId: Boolean, afterInvalidInput: Boolean): Boolean =
        existingKey != null && existingKey == newKey && (hasStepId || afterInvalidInput)

    /**
     * The message for a server `invalid_input` that names no field on the
     * form: errors keyed by something the form does not show, or no keyed
     * error at all. Null when every error has a field to sit under.
     */
    @JvmStatic
    fun unplacedError(errors: Map<String, String>, fieldKeys: Collection<String>, message: String?): String? {
        val unplaced = errors.filterKeys { it !in fieldKeys }.values.filter { it.isNotBlank() }.distinct()
        return when {
            unplaced.isNotEmpty() -> unplaced.joinToString(" ")
            errors.isEmpty() -> message?.takeIf { it.isNotBlank() }
            else -> null
        }
    }
}

/**
 * What the person has done on a form step, saved across a recreation of the
 * runner Activity and applied only to the same step. An extension's own form
 * (the location step) saves one too, with what else it needs next to it.
 */
@com.usesense.sdk.InternalUseSenseApi
data class FormSnapshot(
    val key: String,
    val values: Map<String, String>,
    val booleans: Map<String, Boolean>,
) {
    fun toBundle(): Bundle = Bundle().apply {
        putString(KEY, key)
        putBundle(VALUES, Bundle().apply { values.forEach { (k, v) -> putString(k, v) } })
        putBundle(BOOLEANS, Bundle().apply { booleans.forEach { (k, v) -> putBoolean(k, v) } })
    }

    companion object {
        private const val KEY = "key"
        private const val VALUES = "values"
        private const val BOOLEANS = "booleans"

        @JvmStatic
        fun fromBundle(bundle: Bundle?): FormSnapshot? {
            val key = bundle?.getString(KEY) ?: return null
            val values = bundle.getBundle(VALUES)
            val booleans = bundle.getBundle(BOOLEANS)
            return FormSnapshot(
                key = key,
                values = values?.keySet()?.mapNotNull { k -> values.getString(k)?.let { k to it } }?.toMap().orEmpty(),
                booleans = booleans?.keySet()?.associateWith { booleans.getBoolean(it) }.orEmpty(),
            )
        }
    }
}
