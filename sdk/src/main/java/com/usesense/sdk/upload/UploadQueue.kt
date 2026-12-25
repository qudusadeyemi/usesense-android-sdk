package com.usesense.sdk.upload

import com.usesense.sdk.InternalUseSenseApi
import com.usesense.sdk.flows.FlowError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * One file or photo being sent (SPEC section 2). Screens read [state] and
 * [hint]; the code that started it reads [await] (or [outcome]).
 */
@InternalUseSenseApi
class UploadItem<T> internal constructor(
    val id: String,
    val kind: UploadKind,
) {
    /** Sent as `Idempotency-Key` on every send of this item, retries included. */
    val idempotencyKey: String = UUID.randomUUID().toString()

    private val stateFlow = MutableStateFlow<UploadState>(UploadState.Queued)
    val state: StateFlow<UploadState> = stateFlow.asStateFlow()

    private val hintFlow = MutableStateFlow(UploadHint.NONE)
    val hint: StateFlow<UploadHint> = hintFlow.asStateFlow()

    private val outcomeFlow = MutableStateFlow<UploadOutcome<T>?>(null)
    val outcome: StateFlow<UploadOutcome<T>?> = outcomeFlow.asStateFlow()

    /** The body size once known (0 before). */
    @Volatile var totalBytes: Long = 0L
        internal set

    internal var controls: Controls? = null

    internal interface Controls {
        fun retry()
        fun retryNow()
        fun keepWaiting()
        fun cancel()
    }

    internal fun set(s: UploadState) {
        stateFlow.value = s
    }

    internal fun hint(h: UploadHint) {
        hintFlow.value = h
    }

    internal fun finish(o: UploadOutcome<T>?) {
        outcomeFlow.value = o
    }

    /** Suspends until the item ends (done, retake, failed or cancelled). */
    suspend fun await(): UploadOutcome<T> = outcomeFlow.filterNotNull().first()

    /** The answer, once done. */
    val value: T? get() = (outcomeFlow.value as? UploadOutcome.Success<T>)?.value

    /** "Try again" on a failed item: send it again (the prepared file is kept). */
    fun retry() = controls?.retry() ?: Unit

    /** "Try again" on the very-slow hint: stop this send and start again now. */
    fun retryNow() = controls?.retryNow() ?: Unit

    /** "Keep waiting" on the very-slow hint. */
    fun keepWaiting() = controls?.keepWaiting() ?: Unit

    /** Stops the item; nothing else is touched. */
    fun cancel() = controls?.cancel() ?: Unit
}

/**
 * The upload queue (SPEC section 2): at most [maxConcurrent] items send at
 * once; each item retries a network error with no response, a 5xx or a 429
 * up to [UploadPolicy.maxRetries] times (1 s, 2 s, 4 s; 429 honours
 * Retry-After up to 10 s), never any other 4xx, always with the item's one
 * Idempotency-Key; a 409 `upload_in_progress` waits 2, 4, then 8 s and sends
 * again with that key. An attempt with no bytes moving for 20 s while
 * sending is stopped and sent again; once the body is out (checking) the
 * item is never re-sent on its own and offers no Try again: only the item's
 * budget (120 s across attempts and waits, offline time excluded) ends it,
 * as failed with Try again. An offline device pauses the item until it is
 * back (not counted as a retry).
 *
 * [clock] and [connectivity] are injectable for tests; the queue lives in
 * [scope] (the screen's lifecycle scope), so it goes when the screen goes.
 */
@InternalUseSenseApi
class UploadQueue @JvmOverloads constructor(
    private val scope: CoroutineScope,
    val maxConcurrent: Int = 2,
    val policy: UploadPolicy = UploadPolicy.DEFAULT,
    private val connectivity: UploadConnectivity = UploadConnectivity.ALWAYS_ONLINE,
    private val events: UploadEventSink = UploadEventSink.DEFAULT,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val permits = Semaphore(maxConcurrent)
    private val itemsFlow = MutableStateFlow<List<UploadItem<*>>>(emptyList())

    /** Every item started on this queue, oldest first. */
    val items: StateFlow<List<UploadItem<*>>> = itemsFlow.asStateFlow()

    /**
     * Starts an item. [prepare] runs once (resize, encode) and its result is
     * kept for every retry; [send] runs per attempt with an [UploadCall].
     * [retakeOf] turns a thrown refusal into a retake (vision 422s); a step
     * may also throw [UploadRetake] itself.
     */
    @JvmOverloads
    fun <P, T> enqueue(
        kind: UploadKind,
        prepare: suspend () -> P,
        send: suspend UploadCall.(P) -> T,
        retakeOf: (Throwable) -> UploadRetake? = { null },
        id: String = UUID.randomUUID().toString(),
        /** This item's timing; a `video` item uses [UploadPolicy.forVideo]. */
        itemPolicy: UploadPolicy = policy,
    ): UploadItem<T> {
        val item = UploadItem<T>(id, kind)
        val runner = Runner(item, prepare, send, retakeOf, itemPolicy)
        item.controls = runner
        itemsFlow.value = itemsFlow.value + item
        runner.start()
        return item
    }

    /** Cancels every item still running. */
    fun cancelAll() {
        itemsFlow.value.forEach { if (!it.state.value.terminal) it.cancel() }
    }

    private object Restart : RuntimeException("restart")

    private class Prepared<P>(val value: P)

    private inner class Runner<P, T>(
        private val item: UploadItem<T>,
        private val prepare: suspend () -> P,
        private val send: suspend UploadCall.(P) -> T,
        private val retakeOf: (Throwable) -> UploadRetake?,
        private val policy: UploadPolicy,
    ) : UploadItem.Controls {
        /** The item's budget spent so far (attempts and waits; paused and queued time excluded). */
        @Volatile private var budgetUsedMs = 0L
        private var job: Job? = null
        private var prepared: Prepared<P>? = null
        @Volatile private var call: UploadCall? = null
        @Volatile private var checking = false
        @Volatile private var lastProgressAt = 0L
        @Volatile private var keepWaitingAt = 0L
        @Volatile private var restartRequested = false
        @Volatile private var timedOut: Boolean? = null
        @Volatile private var startedEvent = false
        @Volatile private var cancelled = false

        fun start() {
            cancelled = false
            // Each start (the first, or the person's Try again) has the whole budget;
            // the item, and so its Idempotency-Key, stay the same.
            budgetUsedMs = 0L
            item.finish(null)
            item.set(UploadState.Queued)
            job = scope.launch { loop() }
        }

        override fun retry() {
            val s = item.state.value
            if (s is UploadState.Failed) start()
        }

        override fun retryNow() {
            // Only while bytes are going out. Once the body is sent the server
            // has it: a second send would store it twice (SPEC rule 2).
            if (item.state.value is UploadState.Sending && !checking) {
                restartRequested = true
            }
        }

        override fun keepWaiting() {
            keepWaitingAt = clock()
            item.hint(UploadHint.NONE)
        }

        override fun cancel() {
            if (item.state.value.terminal) return
            cancelled = true
            call?.cancelTransport()
            job?.cancel()
            item.hint(UploadHint.NONE)
            item.set(UploadState.Cancelled)
            item.finish(UploadOutcome.Cancelled)
        }

        private suspend fun loop() {
            var retries = 0
            var inProgressWaits = 0
            var attempts = 0
            while (true) {
                if (!connectivity.online.value) {
                    item.set(UploadState.Paused)
                    connectivity.online.first { it }
                }
                item.set(UploadState.Queued)
                val result: Result<T> = permits.withPermit {
                    try {
                        val p = prepared ?: run {
                            item.set(UploadState.Preparing)
                            Prepared(withContext(io) { prepare() }).also { prepared = it }
                        }
                        attempts++
                        Result.success(attempt(p.value, attempts - 1))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        Result.failure(e)
                    }
                }
                item.hint(UploadHint.NONE)
                if (cancelled) return
                val value = result.getOrNull()
                if (result.isSuccess) {
                    @Suppress("UNCHECKED_CAST")
                    succeed(value as T)
                    return
                }
                val error = result.exceptionOrNull()!!
                if (error === Restart) {
                    // The person asked to try again now: not counted as a retry.
                    attempts--
                    continue
                }
                val retake = (error as? UploadRetake) ?: retakeOf(error)
                if (retake != null) {
                    item.set(UploadState.NeedsRetake(retake.reason, retake.userMessage))
                    item.finish(UploadOutcome.NeedsRetake(retake.reason, retake.userMessage))
                    safely { events.failed(item.id, item.kind, retake.reason, retryable = false) }
                    return
                }
                if (error is UploadTimeoutException && !error.idle) {
                    // The budget ran out (perhaps while checking): Try again, never on its own.
                    return fail(error, attempts, retryable = true)
                }
                if (UploadErrors.isNoResponse(error) && !connectivity.online.value) {
                    // Offline: wait for the network, then send again. Not a retry.
                    attempts--
                    continue
                }
                val remaining = policy.totalTimeoutMs - budgetUsedMs
                if (UploadErrors.isInProgress(error)) {
                    // The server is still on the first send with this key: wait and
                    // send again with the same key, within the budget.
                    inProgressWaits++
                    val wait = policy.inProgressDelay(inProgressWaits)
                    if (wait >= remaining) return fail(UploadTimeoutException(idle = false), attempts, retryable = true)
                    item.set(UploadState.Retrying(retries + inProgressWaits))
                    delay(wait)
                    budgetUsedMs += wait
                    continue
                }
                val cls = UploadErrors.classify(error)
                if (cls is UploadErrorClass.Retry && retries < policy.maxRetries) {
                    val wait = policy.delayBefore(retries + 1, cls.retryAfterMs)
                    if (wait >= remaining) return fail(error, attempts, retryable = true)
                    retries++
                    item.set(UploadState.Retrying(retries))
                    delay(wait)
                    budgetUsedMs += wait
                    continue
                }
                return fail(error, attempts, retryable = cls is UploadErrorClass.Retry)
            }
        }

        private fun fail(error: Throwable, attempts: Int, retryable: Boolean) {
            item.set(UploadState.Failed(error.message, retryable))
            item.finish(UploadOutcome.Failed(error, attempts, retryable))
            safely { events.failed(item.id, item.kind, reasonOf(error), retryable) }
        }

        private fun succeed(value: T) {
            item.set(UploadState.Done)
            item.finish(UploadOutcome.Success(value))
            safely { events.completed(item.id, item.kind, item.totalBytes) }
        }

        private suspend fun attempt(p: P, attemptIndex: Int): T = coroutineScope {
            checking = false
            timedOut = null
            restartRequested = false
            val startedAt = clock()
            // What is left of the item's budget bounds this attempt, in every stage.
            val deadline = startedAt + (policy.totalTimeoutMs - budgetUsedMs).coerceAtLeast(0L)
            lastProgressAt = startedAt
            item.set(UploadState.Sending(0, item.totalBytes))
            val c = UploadCall(
                itemId = item.id,
                idempotencyKey = item.idempotencyKey,
                attempt = attemptIndex,
                onBytes = { sent, total -> onBytes(sent, total) },
                onChecking = { onChecking() },
            )
            call = c
            val work = async(io) { c.send(p) }
            val watchdog = launch {
                while (true) {
                    delay(policy.tickMs)
                    val now = clock()
                    val since = now - maxOf(lastProgressAt, keepWaitingAt)
                    item.hint(
                        when {
                            since >= policy.verySlowHintMs -> UploadHint.VERY_SLOW
                            since >= policy.slowHintMs -> UploadHint.SLOW
                            else -> UploadHint.NONE
                        },
                    )
                    val stop = when {
                        restartRequested -> true
                        !checking && now - lastProgressAt >= policy.idleTimeoutMs -> { timedOut = true; true }
                        now >= deadline -> { timedOut = false; true }
                        else -> false
                    }
                    if (stop) {
                        c.cancelTransport()
                        work.cancel()
                        return@launch
                    }
                }
            }
            try {
                work.await()
            } catch (e: CancellationException) {
                val t = timedOut
                when {
                    cancelled -> throw e
                    t != null -> throw UploadTimeoutException(idle = t)
                    restartRequested -> throw Restart
                    else -> throw e
                }
            } finally {
                watchdog.cancel()
                call = null
                budgetUsedMs += (clock() - startedAt).coerceAtLeast(0L)
            }
        }

        private fun onBytes(sent: Long, total: Long) {
            if (cancelled) return
            lastProgressAt = clock()
            if (total > 0) item.totalBytes = total
            if (!startedEvent) {
                startedEvent = true
                safely { events.started(item.id, item.kind, total) }
            }
            if (!checking) item.set(UploadState.Sending(sent, total))
            // Runs on the transport's writer thread: a host listener that throws
            // must never break the upload.
            safely { events.progress(item.id, item.kind, sent, total) }
        }

        private fun onChecking() {
            if (cancelled || checking) return
            checking = true
            lastProgressAt = clock()
            item.set(UploadState.Checking)
        }
    }

    companion object {
        /** Runs an event emission; a throwing host listener is logged away, never thrown into the upload. */
        internal inline fun safely(block: () -> Unit) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }

        /** The reason on UPLOAD_FAILED: the server's code, else what failed. */
        @JvmStatic
        fun reasonOf(e: Throwable): String = when (e) {
            is UploadTimeoutException -> if (e.idle) "timeout" else "budget"
            is FlowError -> e.serverCode ?: e.code.wire
            is java.io.IOException -> "network"
            else -> "unknown"
        }
    }
}
