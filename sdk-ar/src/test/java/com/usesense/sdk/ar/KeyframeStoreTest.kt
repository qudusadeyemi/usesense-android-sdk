package com.usesense.sdk.ar

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * The keyframes and keyframe 2 candidates, shared by the GL thread (which
 * takes them) and the UI thread (which reviews, sends or discards them):
 * one lock, the start keyframe gating the door, and no file left behind.
 */
class KeyframeStoreTest {
    private val dir: File = Files.createTempDirectory("kf").toFile()
    private val direct = Executor { it.run() }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun file(name: String): File = File(dir, name).apply { writeText("jpeg") }

    private fun done(f: File?): Future<File?> = CompletableFuture.completedFuture(f)

    @Test
    fun `the start keyframe is missing, then pending, then ready, and a failed write is taken again`() {
        val s = KeyframeStore(direct)
        val gen = s.generation()
        assertEquals(KeyframeStore.Start.MISSING, s.start())
        val pending = CompletableFuture<File?>()
        assertTrue(s.putKeyframe(gen, "start", 0, pending))
        assertEquals(KeyframeStore.Start.PENDING, s.start())
        pending.complete(null)
        // The JPEG could not be written: the entry goes, so the next frame takes it again.
        assertEquals(KeyframeStore.Start.MISSING, s.start())
        assertFalse(s.has("start"))
        assertTrue(s.putKeyframe(gen, "start", 300, done(file("start.jpg"))))
        assertEquals(KeyframeStore.Start.READY, s.start())
        assertEquals(300L, s.times()["start"])
    }

    @Test
    fun `the door waits for the start keyframe`() {
        val s = KeyframeStore(direct)
        assertFalse(s.doorAllowed(ScanRecorder.Verdict.OK))
        s.putKeyframe(s.generation(), "start", 0, CompletableFuture())
        assertFalse("still being written", s.doorAllowed(ScanRecorder.Verdict.OK))
        s.putKeyframe(s.generation(), "start", 0, done(file("start.jpg")))
        assertTrue(s.doorAllowed(ScanRecorder.Verdict.OK))
        assertFalse(s.doorAllowed(ScanRecorder.Verdict.TOO_SHORT))
    }

    @Test
    fun `promoting keyframe 2 deletes the other candidates, and dropped ones are deleted`() {
        val s = KeyframeStore(direct)
        val gen = s.generation()
        val c = (0 until 4).map { file("mid-$it.jpg") }
        c.forEachIndexed { i, f -> s.putCandidate(gen, i, i * 100L, done(f)) }
        s.dropCandidates(gen, listOf(1))
        assertFalse(c[1].exists())
        assertTrue(s.promoteMid(gen, 2))
        assertTrue(c[2].exists())
        assertFalse(c[0].exists())
        assertFalse(c[3].exists())
        assertEquals(200L, s.times()["mid"])
        assertEquals(c[2], s.files()["mid"])
        assertFalse("an unknown candidate cannot be promoted", KeyframeStore(direct).promoteMid(0, 9))
    }

    @Test
    fun `a discard deletes every file, and a frame from the discarded scan is refused and deleted`() {
        val s = KeyframeStore(direct)
        val old = s.generation()
        val start = file("start.jpg")
        val cand = file("mid-0.jpg")
        s.putKeyframe(old, "start", 0, done(start))
        s.putCandidate(old, 0, 0, done(cand))
        s.discard()
        assertFalse(start.exists())
        assertFalse(cand.exists())
        assertEquals(KeyframeStore.Start.MISSING, s.start())
        // The GL thread was still on a frame of the old scan.
        val late = file("mid-1.jpg")
        assertFalse(s.putCandidate(old, 1, 100, done(late)))
        assertFalse(late.exists())
        val lateKf = file("door.jpg")
        assertFalse(s.putKeyframe(old, "door", 100, done(lateKf)))
        assertFalse(lateKf.exists())
        assertNull(s.times()["door"])
        assertTrue(s.putKeyframe(s.generation(), "start", 0, done(file("start.jpg"))))
    }

    @Test
    fun `after a scan is handed back, the stale files in its folder are swept`() {
        val keep = setOf(file("recording.json"), file("start.jpg"), file("mid-3.jpg"), file("door.jpg"))
        val stale = listOf(file("mid-0.jpg"), file("mid-5.jpg"))
        KeyframeStore.sweep(dir, keep)
        keep.forEach { assertTrue(it.exists()) }
        stale.forEach { assertFalse(it.exists()) }
        KeyframeStore.sweep(dir, emptySet())
        assertEquals(0, dir.listFiles()!!.size)
    }

    @Test
    fun `the GL and UI threads can use it at once`() {
        val s = KeyframeStore(direct)
        val error = AtomicReference<Throwable?>()
        val go = CountDownLatch(1)
        val gl = thread {
            go.await()
            runCatching {
                repeat(2_000) { i ->
                    val gen = s.generation()
                    s.putCandidate(gen, i, i.toLong(), done(null))
                    if (i % 3 == 0) s.dropCandidates(gen, listOf(i - 1))
                    s.putKeyframe(gen, "start", i.toLong(), done(null))
                }
            }.onFailure { error.set(it) }
        }
        val ui = thread {
            go.await()
            runCatching {
                repeat(2_000) { i ->
                    s.times()
                    s.start()
                    if (i % 50 == 0) s.discard()
                    s.promoteMid(s.generation(), i)
                }
            }.onFailure { error.set(it) }
        }
        go.countDown()
        gl.join()
        ui.join()
        error.get()?.let { throw it }
    }
}
