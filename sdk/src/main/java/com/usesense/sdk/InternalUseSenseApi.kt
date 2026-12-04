package com.usesense.sdk

/**
 * Marks an API that exists only so the optional UseSense modules
 * (`ai.usesense:sdk-address`, `ai.usesense:sdk-ar`) can reach into the core
 * SDK. It is not part of the public API: it may change or go in any release,
 * without notice. Host apps must not use it.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "Internal to the UseSense SDK modules. Not for use by host apps; it may change in any release.",
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.TYPEALIAS,
)
annotation class InternalUseSenseApi
