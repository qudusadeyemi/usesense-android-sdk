package com.usesense.sdk.flows

/**
 * Reaches into the runner Activity and its address session for the Robolectric
 * tests: the address screens' state lives in [AddressFlowSession] now, the
 * runner's own (the view, the core form, the face primer) in [FlowsActivity].
 */
internal fun FlowsActivity.addressSession(): AddressFlowSession {
    val f = FlowsActivity::class.java.getDeclaredField("extensions").apply { isAccessible = true }
    @Suppress("UNCHECKED_CAST")
    val sessions = f.get(this) as List<Pair<FlowRunnerExtension, FlowRunnerExtensionSession>>
    return sessions.map { it.second }.filterIsInstance<AddressFlowSession>().single()
}

private fun fieldOf(type: Class<*>, name: String): java.lang.reflect.Field? =
    type.declaredFields.firstOrNull { it.name == name }?.apply { isAccessible = true }

/**
 * A field of the address session or the runner. Both have a `formState` and a
 * `formKey` (the location form and the core form): the one that is set wins.
 */
@Suppress("UNCHECKED_CAST")
internal fun <T> FlowsActivity.readRunner(name: String): T {
    val session = addressSession()
    val inSession = fieldOf(AddressFlowSession::class.java, name)
    val inRunner = fieldOf(FlowsActivity::class.java, name)
    val sessionValue = inSession?.get(session)
    if (inSession != null && (sessionValue != null || inRunner == null)) return sessionValue as T
    return (inRunner ?: throw NoSuchFieldException(name)).get(this) as T
}

internal fun FlowsActivity.writeRunner(name: String, value: Any?) {
    val inSession = fieldOf(AddressFlowSession::class.java, name)
    if (inSession != null) inSession.set(addressSession(), value) else fieldOf(FlowsActivity::class.java, name)!!.set(this, value)
}

/** Registers the address module with the runner, as AddressCheck.register() does. */
internal fun registerAddressModule() = FlowRunnerExtensions.register(AddressFlowExtension)
