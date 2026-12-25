package com.usesense.sdk.flows

import android.content.Context
import android.os.Bundle
import com.usesense.sdk.address.AddressDeviceKey
import com.usesense.sdk.address.AddressStore

/**
 * Human at Address in the core Flow runner: the kinds this module renders,
 * what it announces, and the install's device key for a face upload's
 * binding. Registered by `AddressCheck.register()`.
 */
internal object AddressFlowExtension : FlowRunnerExtension {
    override val captureKinds: Set<String> = AddressActions.CAPTURE_KINDS

    override val actionKinds: Set<String> = AddressActions.ACTION_KINDS

    /**
     * address_capture_v1 and agent_visit_v1 always; location_v1, check_in_v1,
     * door_photo_v1, door_scan_v1 and the observation capabilities when the
     * app and the phone allow them (RunnerCapabilities).
     */
    override fun capabilities(context: Context): List<String> = RunnerCapabilities.detect(context)

    override fun session(host: FlowRunnerHost, savedInstanceState: Bundle?): FlowRunnerExtensionSession =
        AddressFlowSession(host, savedInstanceState)

    override suspend fun deviceSignature(context: Context, digest: String): Pair<String, String>? =
        AddressDeviceKey.sign(AddressStore(context), null, digest)?.let { it.keyId to it.signature }

    override fun onRunnerAbandoned(context: Context) {
        // Any photo the dead runner was waiting for can no longer be used.
        FrontagePhoto.clearStale(context, olderThanMs = 0L)
    }
}
