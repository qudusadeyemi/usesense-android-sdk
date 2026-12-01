package com.usesense.sdk.ar

import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Future

/**
 * The scan's keyframes (by role) and keyframe 2 candidates (by id), each a
 * time and the JPEG being written. The GL thread takes them and the UI thread
 * reviews, hands back or discards them, so every access is under one lock.
 *
 * Each scan is a generation: [discard] deletes every file and starts the
 * next one, and a frame the GL thread was still taking for the discarded
 * scan is refused and its file deleted, so nothing is left on the phone.
 * Files are deleted on [cleanup] (the encoder's thread, after the JPEG is
 * written).
 */
internal class KeyframeStore(private val cleanup: Executor) {
    enum class Start { MISSING, PENDING, READY }

    private val lock = Any()
    private var gen = 0
    private val keyframes = HashMap<String, Pair<Long, Future<File?>>>()
    private val candidates = HashMap<Int, Pair<Long, Future<File?>>>()

    /** The current scan's generation, to pass with each put from the GL thread. */
    fun generation(): Int = synchronized(lock) { gen }

    /** Keeps keyframe [role]; false (and the file deleted) when [generation] is a discarded scan's. */
    fun putKeyframe(generation: Int, role: String, t: Long, file: Future<File?>): Boolean {
        synchronized(lock) {
            if (generation != gen) {
                delete(file)
                return false
            }
            // A role is written to one file name, so a retaken keyframe overwrites the old file.
            keyframes[role] = t to file
        }
        return true
    }

    fun putCandidate(generation: Int, id: Int, t: Long, file: Future<File?>): Boolean {
        synchronized(lock) {
            if (generation != gen) {
                delete(file)
                return false
            }
            candidates[id] = t to file
        }
        return true
    }

    /** Deletes the candidates the midpoint picker let go. */
    fun dropCandidates(generation: Int, ids: List<Int>) {
        val gone = synchronized(lock) {
            if (generation != gen) return
            ids.mapNotNull { candidates.remove(it)?.second }
        }
        gone.forEach(::delete)
    }

    fun has(role: String): Boolean = synchronized(lock) { keyframes.containsKey(role) }

    /**
     * Keyframe 1: missing, still being written, or ready. A JPEG that could
     * not be written is forgotten here, so the GL thread takes it again.
     */
    fun start(): Start = synchronized(lock) {
        val f = keyframes["start"]?.second ?: return Start.MISSING
        if (!f.isDone) return Start.PENDING
        val file = runCatching { f.get() }.getOrNull()
        if (file == null || !file.isFile) {
            keyframes.remove("start")
            return Start.MISSING
        }
        Start.READY
    }

    /** "This is my door" is offered only within the limits and once keyframe 1 exists. */
    fun doorAllowed(verdict: ScanRecorder.Verdict): Boolean = verdict == ScanRecorder.Verdict.OK && start() == Start.READY

    /**
     * Keyframe 2 is the candidate [id]: it becomes the `mid` keyframe and every
     * other candidate is deleted. False when there is no such candidate.
     */
    fun promoteMid(generation: Int, id: Int): Boolean {
        val gone: List<Future<File?>>
        synchronized(lock) {
            if (generation != gen) return false
            val mid = candidates.remove(id) ?: return false
            gone = candidates.values.map { it.second }
            candidates.clear()
            keyframes["mid"] = mid
        }
        gone.forEach(::delete)
        return true
    }

    fun times(): Map<String, Long> = synchronized(lock) { keyframes.mapValues { it.value.first } }

    /** The keyframe files by role, waiting for any still being written (not on the GL thread). */
    fun files(): Map<String, File?> {
        val futures = synchronized(lock) { keyframes.mapValues { it.value.second } }
        return futures.mapValues { (_, f) -> runCatching { f.get() }.getOrNull()?.takeIf { it.isFile } }
    }

    /** Deletes every keyframe and candidate and starts a new generation. */
    fun discard() {
        val gone = synchronized(lock) {
            gen++
            val all = keyframes.values.map { it.second } + candidates.values.map { it.second }
            keyframes.clear()
            candidates.clear()
            all
        }
        gone.forEach(::delete)
    }

    private fun delete(f: Future<File?>) {
        runCatching { cleanup.execute { runCatching { f.get()?.delete() } } }
    }

    companion object {
        /** Deletes every file in [dir] except [keep]: what a scan leaves behind once it is handed back or discarded. */
        fun sweep(dir: File, keep: Set<File>) {
            val kept = keep.map { it.absoluteFile }.toSet()
            dir.listFiles()?.forEach { f -> if (f.isFile && f.absoluteFile !in kept) runCatching { f.delete() } }
        }
    }
}
