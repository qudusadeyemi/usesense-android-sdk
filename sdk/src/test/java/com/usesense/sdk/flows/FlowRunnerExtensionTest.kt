package com.usesense.sdk.flows

import android.content.Context
import android.os.Bundle
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The core's extension point on its own: with nothing registered (no
 * sdk-address) every Human at Address kind is unsupported, as before the
 * module existed; a registered extension claims exactly its kinds.
 */
class FlowRunnerExtensionTest {

    private object Fake : FlowRunnerExtension {
        override val captureKinds = setOf("fake_capture")
        override val actionKinds = setOf("fake_kind")
        override fun capabilities(context: Context) = listOf("fake_v1")
        override fun session(host: FlowRunnerHost, savedInstanceState: Bundle?): FlowRunnerExtensionSession =
            throw UnsupportedOperationException()
    }

    @After
    fun tearDown() = FlowRunnerExtensions.unregister(Fake)

    @Test
    fun `with nothing registered the address kinds stay unsupported`() {
        assertTrue(FlowRunnerExtensions.all().isEmpty())
        for (capture in listOf("location", "address", "check_in", "door", "observation", "visit")) {
            val a = PendingAction.decode(JSONObject("""{"kind":"capture","capture":"$capture"}"""))
            assertEquals(PendingAction.Unsupported("capture:$capture", "Unknown capture variant: $capture"), a)
        }
        assertEquals(PendingAction.Unsupported("observation", "Unknown pendingAction.kind: observation"), PendingAction.decode(JSONObject("""{"kind":"observation"}""")))
        assertEquals(listOf("device_signals_v1"), DeviceTrustSignals.RUNNER_CAPABILITIES)
    }

    @Test
    fun `a registered extension claims its capture variants and kinds, and nothing else`() {
        FlowRunnerExtensions.register(Fake)
        FlowRunnerExtensions.register(Fake)
        assertEquals(1, FlowRunnerExtensions.all().size)
        val raw = JSONObject("""{"kind":"capture","capture":"fake_capture","x":1}""")
        val a = PendingAction.decode(raw)
        assertEquals(PendingAction.Extension("fake_capture", raw), a)
        assertEquals(1, (a as PendingAction.Extension).raw.getInt("x"))
        assertEquals("fake_kind", (PendingAction.decode(JSONObject("""{"kind":"fake_kind"}""")) as PendingAction.Extension).kind)
        assertSame(Fake, FlowRunnerExtensions.claiming("capture", "fake_capture"))
        assertNull(FlowRunnerExtensions.claiming("capture", "address"))
        assertTrue(PendingAction.decode(JSONObject("""{"kind":"capture","capture":"address"}""")) is PendingAction.Unsupported)
        // Known core kinds are never handed to an extension.
        assertEquals(PendingAction.CaptureFace("t"), PendingAction.decode(JSONObject("""{"kind":"capture","capture":"face","toolId":"t"}""")))
    }

    @Test
    fun `the run view keeps its stepRuns for an extension`() {
        val v = FlowRunView.decode(JSONObject("""{"flowRun":{"id":"fr","state":"completed"},"stepRuns":[{"stepId":"a"}]}"""))
        assertEquals("a", v.stepRuns!!.getJSONObject(0).getString("stepId"))
        assertNull(FlowRunView.decode(JSONObject("""{"flowRun":{"id":"fr","state":"completed"}}""")).stepRuns)
    }
}
