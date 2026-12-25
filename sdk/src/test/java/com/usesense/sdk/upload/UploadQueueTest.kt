package com.usesense.sdk.upload

import com.usesense.sdk.flows.FlowError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections

/** The upload queue against virtual time (SPEC section 9). */
@OptIn(ExperimentalCoroutinesApi::class)
class UploadQueueTest {

    private class RecordingSink : UploadEventSink {
        val events: MutableList<String> = Collections.synchronizedList(ArrayList())
        override fun started(itemId: String, kind: UploadKind, total: Long) { events += "started:${kind.wire}:$total" }
        override fun progress(itemId: String, kind: UploadKind, sent: Long, total: Long) { events += "progress:$sent/$total" }
        override fun completed(itemId: String, kind: UploadKind, total: Long) { events += "completed:${kind.wire}" }
        override fun failed(itemId: String, kind: UploadKind, reason: String, retryable: Boolean) { events += "failed:$reason:$retryable" }
    }

    private fun TestScope.queue(
        connectivity: UploadConnectivity = UploadConnectivity.ALWAYS_ONLINE,
        sink: UploadEventSink = UploadEventSink.NONE,
        policy: UploadPolicy = UploadPolicy.DEFAULT,
    ) = UploadQueue(
        // Foreground work on the test scheduler (advanceUntilIdle skips backgroundScope),
        // but not a child of the test, so a paused item does not hold runTest open.
        kotlinx.coroutines.CoroutineScope(StandardTestDispatcher(testScheduler) + kotlinx.coroutines.SupervisorJob()),
        policy = policy,
        connectivity = connectivity,
        events = sink,
        clock = { testScheduler.currentTime },
        io = StandardTestDispatcher(testScheduler),
    )

    private fun http(status: Int, retryAfterMs: Long? = null) =
        FlowError(FlowError.Code.UNKNOWN, "status $status").apply { httpStatus = status; this.retryAfterMs = retryAfterMs }

    @Test
    fun `at most two items send at once`() = runTest {
        val q = queue()
        var running = 0
        var peak = 0
        val items = (1..5).map {
            q.enqueue(UploadKind.DOOR_PHOTO, prepare = { it }, send = { n ->
                running++
                peak = maxOf(peak, running)
                delay(1_000)
                running--
                n
            })
        }
        advanceUntilIdle()
        assertEquals(2, peak)
        assertTrue(items.all { it.state.value == UploadState.Done })
        assertEquals(listOf(1, 2, 3, 4, 5), items.map { it.value })
    }

    @Test
    fun `no response and 5xx are retried after 1, 2 then 4 seconds with one idempotency key`() = runTest {
        val q = queue()
        val sentAt = mutableListOf<Long>()
        val keys = mutableSetOf<String>()
        val item = q.enqueue(UploadKind.DOCUMENT, prepare = { "x" }, send = {
            sentAt += testScheduler.currentTime
            keys += idempotencyKey
            when (sentAt.size) {
                1 -> throw IOException("reset")
                2 -> throw http(502)
                3 -> throw http(503)
                else -> "ok"
            }
        })
        advanceUntilIdle()
        assertEquals(UploadOutcome.Success("ok"), item.outcome.value)
        assertEquals(listOf(0L, 1_000L, 3_000L, 7_000L), sentAt)
        assertEquals("every send of one item carries the same key", setOf(item.idempotencyKey), keys)
    }

    @Test
    fun `after three retries the item fails, retryable, and Try again sends it once more`() = runTest {
        val sink = RecordingSink()
        val q = queue(sink = sink)
        var sends = 0
        var prepares = 0
        val item = q.enqueue(UploadKind.DOCUMENT, prepare = { prepares++; "x" }, send = {
            sends++
            if (sends <= 4) throw http(500) else "ok"
        })
        advanceUntilIdle()
        val failed = item.state.value as UploadState.Failed
        assertTrue(failed.retryable)
        assertTrue(item.outcome.value is UploadOutcome.Failed)
        assertEquals(4, sends)
        assertTrue(sink.events.any { it.startsWith("failed:") && it.endsWith(":true") })

        item.retry()
        advanceUntilIdle()
        assertEquals(UploadState.Done, item.state.value)
        assertEquals(5, sends)
        assertEquals("the prepared file is kept for Try again", 1, prepares)
    }

    @Test
    fun `a 429 waits for Retry-After, capped at 10 seconds`() = runTest {
        val q = queue()
        val sentAt = mutableListOf<Long>()
        q.enqueue(UploadKind.DOCUMENT, prepare = { "x" }, send = {
            sentAt += testScheduler.currentTime
            when (sentAt.size) {
                1 -> throw http(429, retryAfterMs = 3_000)
                2 -> throw http(429, retryAfterMs = 60_000)
                else -> "ok"
            }
        })
        advanceUntilIdle()
        assertEquals(listOf(0L, 3_000L, 13_000L), sentAt)
    }

    @Test
    fun `a 4xx is not retried`() = runTest {
        val q = queue()
        var sends = 0
        val item = q.enqueue(UploadKind.DOCUMENT, prepare = { "x" }, send = { sends++; throw http(400) })
        advanceUntilIdle()
        assertEquals(1, sends)
        assertFalse((item.state.value as UploadState.Failed).retryable)
    }

    @Test
    fun `no bytes for 20 seconds ends the attempt and it is sent again`() = runTest {
        val q = queue()
        var sends = 0
        var cancelledTransport = 0
        val item = q.enqueue(UploadKind.DOCUMENT, prepare = { "x" }, send = {
            sends++
            onCancel { cancelledTransport++ }
            if (sends == 1) {
                progress(10, 100)
                awaitCancellation()
            }
            progress(100, 100)
            "ok"
        })
        advanceUntilIdle()
        assertEquals(UploadState.Done, item.state.value)
        assertEquals(2, sends)
        assertEquals("the stuck call was cancelled", 1, cancelledTransport)
    }

    @Test
    fun `the checking stage is not cut by the idle timeout`() = runTest {
        val q = queue()
        var sends = 0
        val item = q.enqueue(UploadKind.DOCUMENT, prepare = { "x" }, send = {
            sends++
            progress(100, 100) // all bytes out: checking
            delay(25_000) // the server takes its time
            "ok"
        })
        advanceUntilIdle()
        assertEquals(UploadState.Done, item.state.value)
        assertEquals(1, sends)
    }

    @Test
    fun `slow hints show at 8 and 30 seconds`() = runTest {
        val q = queue(policy = UploadPolicy(idleTimeoutMs = 60_000))
        val gate = CompletableDeferred<Unit>()
        val item = q.enqueue(UploadKind.DOCUMENT, prepare = { "x" }, send = { gate.await(); "ok" })
        runCurrent()
        testScheduler.advanceTimeBy(8_500)
        assertEquals(UploadHint.SLOW, item.hint.value)
        testScheduler.advanceTimeBy(22_000)
        assertEquals(UploadHint.VERY_SLOW, item.hint.value)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(UploadHint.NONE, item.hint.value)
    }

    @Test
    fun `offline pauses the item and it sends when the network is back, not counted as a retry`() = runTest {
        val net = ManualUploadConnectivity(initial = false)
        val q = queue(connectivity = net)
        var sends = 0
        val item = q.enqueue(UploadKind.DOOR_PHOTO, prepare = { "x" }, send = { sends++; "ok" })
        advanceUntilIdle()
        assertEquals(UploadState.Paused, item.state.value)
        assertEquals(0, sends)
        net.set(true)
        advanceUntilIdle()
        assertEquals(UploadState.Done, item.state.value)
        assertEquals(1, sends)
    }

    @Test
    fun `a send that loses the network waits for it and sends again`() = runTest {
        val net = ManualUploadConnectivity(initial = true)
        val q = queue(connectivity = net)
        var sends = 0
        val item = q.enqueue(UploadKind.DOOR_PHOTO, prepare = { "x" }, send = {
            sends++
            if (sends == 1) {
                net.set(false)
                throw IOException("no route")
            }
            "ok"
        })
        advanceUntilIdle()
        assertEquals(UploadState.Paused, item.state.value)
        net.set(true)
        advanceUntilIdle()
        assertEquals(UploadState.Done, item.state.value)
        assertEquals(2, sends)
    }

    @Test
    fun `a refusal needs a retake, not a retry`() = runTest {
        val sink = RecordingSink()
        val q = queue(sink = sink)
        var sends = 0
        val refusal = FlowError(FlowError.Code.INVALID_INPUT, "inside", "interior_image").apply { httpStatus = 422 }
        val item = q.enqueue(
            UploadKind.DOOR_PHOTO,
            prepare = { "x" },
            send = { sends++; throw refusal },
            retakeOf = { e -> if ((e as? FlowError)?.serverCode == "interior_image") UploadRetake("interior_image", "Take it from outside") else null },
        )
        advanceUntilIdle()
        assertEquals(1, sends)
        assertEquals(UploadState.NeedsRetake("interior_image", "Take it from outside"), item.state.value)
        assertEquals(UploadOutcome.NeedsRetake("interior_image", "Take it from outside"), item.outcome.value)
        assertTrue(sink.events.contains("failed:interior_image:false"))
    }

    @Test
    fun `a send that throws UploadRetake needs a retake`() = runTest {
        val q = queue()
        val item = q.enqueue(UploadKind.DOCUMENT, prepare = { "x" }, send = { throw UploadRetake("unreadable", "Try a clearer photo") })
        advanceUntilIdle()
        assertTrue(item.state.value is UploadState.NeedsRetake)
    }

    @Test
    fun `cancel stops the item`() = runTest {
        val q = queue()
        val item = q.enqueue(UploadKind.DOCUMENT, prepare = { "x" }, send = { awaitCancellation() })
        runCurrent()
        item.cancel()
        advanceUntilIdle()
        assertEquals(UploadState.Cancelled, item.state.value)
        assertEquals(UploadOutcome.Cancelled, item.outcome.value)
    }

    @Test
    fun `events are started, progress, completed`() = runTest {
        val sink = RecordingSink()
        val q = queue(sink = sink)
        q.enqueue(UploadKind.FRONTAGE_PHOTO, prepare = { "x" }, send = {
            progress(0, 200)
            progress(100, 200)
            progress(200, 200)
            "ok"
        })
        advanceUntilIdle()
        assertEquals("started:frontage_photo:200", sink.events.first())
        assertTrue(sink.events.contains("progress:100/200"))
        assertEquals("completed:frontage_photo", sink.events.last())
    }

    // ── Server idempotency contract (documents honour Idempotency-Key) ──────

    @Test
    fun `Try again after a failure sends the same bytes with the same key`() = runTest {
        val q = queue()
        val keys = mutableListOf<String>()
        var sends = 0
        val item = q.enqueue(UploadKind.DOCUMENT, prepare = { "x" }, send = {
            sends++
            keys += idempotencyKey
            if (sends <= 4) throw http(500) else "ok"
        })
        advanceUntilIdle()
        assertTrue(item.state.value is UploadState.Failed)
        item.retry()
        advanceUntilIdle()
        assertEquals(UploadState.Done, item.state.value)
        assertEquals(5, keys.size)
        assertEquals("one key for automatic retries and Try again", setOf(item.idempotencyKey), keys.toSet())
    }

    @Test
    fun `while checking nothing is re-sent and Try again is not offered, the budget ends it with Try again`() = runTest {
        val q = queue()
        var sends = 0
        val item = q.enqueue(UploadKind.DOCUMENT, prepare = { "x" }, send = {
            sends++
            progress(100, 100) // the body is out: checking
            awaitCancellation() // the answer never comes
        })
        runCurrent()
        testScheduler.advanceTimeBy(40_000)
        assertEquals(UploadState.Checking, item.state.value)
        assertEquals("the slow hint, Keep waiting only", UploadHint.VERY_SLOW, item.hint.value)
        item.retryNow() // ignored while checking
        testScheduler.advanceTimeBy(1_000)
        assertEquals(UploadState.Checking, item.state.value)
        advanceUntilIdle()
        val failed = item.state.value as UploadState.Failed
        assertTrue("Try again offered once the budget ends", failed.retryable)
        assertEquals("never re-sent on its own", 1, sends)
        assertTrue(testScheduler.currentTime in 120_000L..121_000L)
    }

    @Test
    fun `a 409 upload_in_progress waits 2 then 4 seconds and re-sends with the same key`() = runTest {
        val q = queue()
        val sentAt = mutableListOf<Long>()
        val keys = mutableSetOf<String>()
        val item = q.enqueue(UploadKind.DOCUMENT, prepare = { "x" }, send = {
            sentAt += testScheduler.currentTime
            keys += idempotencyKey
            if (sentAt.size <= 2) {
                throw FlowError(FlowError.Code.UNKNOWN, "busy", "upload_in_progress").apply { httpStatus = 409; retryAfterMs = 2_000 }
            }
            "ok"
        })
        advanceUntilIdle()
        assertEquals(UploadState.Done, item.state.value)
        assertEquals(listOf(0L, 2_000L, 6_000L), sentAt)
        assertEquals(setOf(item.idempotencyKey), keys)
    }

    @Test
    fun `a 409 upload_in_progress is never a failure while the budget lasts`() = runTest {
        val q = queue()
        var sends = 0
        val item = q.enqueue(UploadKind.DOCUMENT, prepare = { "x" }, send = {
            sends++
            throw FlowError(FlowError.Code.UNKNOWN, "busy", "upload_in_progress").apply { httpStatus = 409 }
        })
        advanceUntilIdle()
        // 2 + 4 + 8 + 8 ... seconds until the 120 s budget: then Try again.
        assertTrue(sends > 10)
        assertTrue((item.state.value as UploadState.Failed).retryable)
        assertTrue(testScheduler.currentTime <= 120_000L)
    }

    @Test
    fun `the budget is per item, across attempts and waits`() = runTest {
        val q = queue()
        var sends = 0
        val item = q.enqueue(UploadKind.DOCUMENT, prepare = { "x" }, send = {
            sends++
            repeat(50) { i ->
                progress(i.toLong(), 100)
                delay(1_000)
            }
            throw http(500)
        })
        advanceUntilIdle()
        // 0..50 s, wait 1 s, 51..101 s, wait 2 s, then the third send hits 120 s.
        assertEquals(3, sends)
        assertTrue((item.state.value as UploadState.Failed).retryable)
        assertTrue(testScheduler.currentTime in 120_000L..121_000L)
    }

    @Test
    fun `offline time is not counted against the budget`() = runTest {
        val net = ManualUploadConnectivity(initial = false)
        val q = queue(connectivity = net)
        val item = q.enqueue(UploadKind.DOOR_PHOTO, prepare = { "x" }, send = { progress(1, 1); delay(100_000); "ok" })
        runCurrent()
        testScheduler.advanceTimeBy(600_000)
        assertEquals(UploadState.Paused, item.state.value)
        net.set(true)
        advanceUntilIdle()
        assertEquals("100 s checking fits in the 120 s budget", UploadState.Done, item.state.value)
    }

    @Test
    fun `video gets max(300 s, bytes at 16 KB per s) and a 60 s idle`() {
        val small = UploadPolicy.forVideo(1_000_000)
        assertEquals(300_000L, small.totalTimeoutMs)
        assertEquals(60_000L, small.idleTimeoutMs)
        assertEquals(640_000L, UploadPolicy.forVideo(10L * 1024 * 1024).totalTimeoutMs)
    }

    @Test
    fun `a video item checking for 200 s is not cut`() = runTest {
        val q = queue()
        val item = q.enqueue(
            UploadKind.VIDEO,
            prepare = { "x" },
            send = { progress(10, 10); delay(200_000); "ok" },
            itemPolicy = UploadPolicy.forVideo(1_000),
        )
        advanceUntilIdle()
        assertEquals(UploadState.Done, item.state.value)
    }

    @Test
    fun `a throwing host listener never breaks the upload`() = runTest {
        val throwing = object : UploadEventSink {
            override fun started(itemId: String, kind: UploadKind, total: Long) = error("host bug")
            override fun progress(itemId: String, kind: UploadKind, sent: Long, total: Long) = error("host bug")
            override fun completed(itemId: String, kind: UploadKind, total: Long) = error("host bug")
            override fun failed(itemId: String, kind: UploadKind, reason: String, retryable: Boolean) = error("host bug")
        }
        val q = queue(sink = throwing)
        val item = q.enqueue(UploadKind.DOCUMENT, prepare = { "x" }, send = { progress(5, 10); progress(10, 10); "ok" })
        advanceUntilIdle()
        assertEquals(UploadState.Done, item.state.value)

        val emitter = EmitterSink { _, _ -> throw IllegalStateException("host listener") }
        emitter.started("i", UploadKind.DOCUMENT, 10)
        emitter.progress("i", UploadKind.DOCUMENT, 5, 10)
        emitter.failed("i", UploadKind.DOCUMENT, "x", true)
    }
}
