package com.usesense.sdk.flows

/**
 * Uniform error taxonomy for the Flows runner, mirroring the web SDK's
 * FlowError and the iOS SDK's FlowError struct. See `guides/flows/errors`
 * in the API docs for the per-code recovery patterns host apps should
 * implement.
 */
class FlowError(
    val code: Code,
    message: String,
    /** Server-side error code passed through verbatim when present. */
    val serverCode: String? = null,
    /**
     * Per-field validation errors keyed by FormField.key. Populated only when
     * `code == INVALID_INPUT`. The runner surfaces these inline rather than
     * terminating the run via the host-app callback.
     */
    val details: Map<String, String> = emptyMap(),
) : RuntimeException(message) {
    enum class Code(val wire: String) {
        TOKEN_EXPIRED("token_expired"),
        TOKEN_INVALID("token_invalid"),
        NETWORK_UNAVAILABLE("network_unavailable"),
        PERMISSION_DENIED("permission_denied"),
        PROVIDER_UNAVAILABLE("provider_unavailable"),
        CANCELLED("cancelled"),
        UNSUPPORTED_ACTION("unsupported_action"),
        INVALID_INPUT("invalid_input"),

        /** Face capture did not finish in time (camera open / frame capture). */
        CAPTURE_TIMEOUT("capture_timeout"),

        /** Face capture packaging, upload or scoring did not finish in time. */
        UPLOAD_TIMEOUT("upload_timeout"),

        /** The run stayed in a non-actionable state past the runner's polling budget. */
        RUN_TIMEOUT("run_timeout"),
        UNKNOWN("unknown");
    }

    /**
     * The HTTP status the server answered with, or null when no response came
     * back (the upload queue retries only on no response, 5xx and 429).
     */
    @com.usesense.sdk.InternalUseSenseApi
    var httpStatus: Int? = null

    /** A 429's Retry-After, in milliseconds, when the server sent one. */
    @com.usesense.sdk.InternalUseSenseApi
    var retryAfterMs: Long? = null

    override fun toString(): String = "FlowError(${code.wire}): $message"
}
