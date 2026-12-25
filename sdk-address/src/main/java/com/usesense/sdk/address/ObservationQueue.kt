package com.usesense.sdk.address

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.GZIPOutputStream

/**
 * The on-device queue (contract section 10, SDK-27): a private SQLite file
 * whose values (each burst, each batch body) are sealed with a Keystore key.
 * Ids, counts and times are kept in the clear so the caps can be enforced
 * without opening anything. Cap: 5,000 readings or 7 days; the oldest go
 * first and are counted in the next batch's `dropped`.
 *
 * A burst moves into a batch when the batch is made; the batch body is
 * frozen then, so a retry sends the very same bytes under the same
 * `batch_id` (idempotent, section 4) and the same signature input.
 */
internal class ObservationQueue(
    context: Context,
    private val box: SecretBox = queueBoxOverride ?: KeystoreSecretBox(QUEUE_KEY_ALIAS),
    name: String = DB_NAME,
) {
    private val helper = Helper(context.applicationContext, name)

    private class Helper(context: Context, name: String) : SQLiteOpenHelper(context, name, null, 2) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE bursts (id INTEGER PRIMARY KEY AUTOINCREMENT, window_id TEXT NOT NULL, created_ms INTEGER NOT NULL, readings INTEGER NOT NULL, body BLOB NOT NULL)")
            db.execSQL("CREATE INDEX bursts_window ON bursts(window_id, id)")
            db.execSQL(
                "CREATE TABLE batches (batch_id TEXT PRIMARY KEY, window_id TEXT NOT NULL, seq INTEGER NOT NULL, created_ms INTEGER NOT NULL, " +
                    "readings INTEGER NOT NULL, bursts INTEGER NOT NULL, body BLOB NOT NULL, burst_rows TEXT)",
            )
            db.execSQL("CREATE TABLE windows (window_id TEXT PRIMARY KEY, next_seq INTEGER NOT NULL DEFAULT 1, dropped INTEGER NOT NULL DEFAULT 0, dropped_since_ms INTEGER)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // 2: each batch remembers its bursts' queue ids and created times (not personal), for a 413.
            if (oldVersion < 2) db.execSQL("ALTER TABLE batches ADD COLUMN burst_rows TEXT")
        }
    }

    /**
     * A batch ready to send: its id, seq and the uncompressed body bytes
     * exactly as sent. [rows] holds each burst's queue id and created time,
     * in order, so a 413 puts them back where they were (null for a batch
     * made before they were kept).
     */
    class Batch(val batchId: String, val windowId: String, val seq: Long, val readings: Int, val bursts: Int, val body: ByteArray, val rows: List<Pair<Long, Long>>? = null) {
        fun gzip(): ByteArray = ObservationQueue.gzip(body)
    }

    private val lock = Any()

    /**
     * Adds a burst. A burst that cannot be sealed is not written in the
     * clear: it is counted as dropped instead.
     */
    fun addBurst(windowId: String, burst: JSONObject, nowMs: Long) = synchronized(lock) {
        val readings = BurstAssembler.readingCount(burst)
        val sealed = runCatching { box.seal(burst.toString().toByteArray(Charsets.UTF_8)) }.getOrNull()
        val db = helper.writableDatabase
        if (sealed == null) {
            addDropped(db, windowId, readings, nowMs)
            return@synchronized
        }
        db.insert("bursts", null, ContentValues().apply {
            put("window_id", windowId)
            put("created_ms", nowMs)
            put("readings", readings)
            put("body", sealed)
        })
        enforceCaps(nowMs)
    }

    /**
     * SDK-27: rows older than 7 days go, then the oldest until the queue
     * holds at most 5,000 readings. A burst with no reading (radio or
     * activity only) counts as one, so such bursts cannot grow the file
     * without bound either. Bursts not yet batched go before batches.
     */
    fun enforceCaps(nowMs: Long) = synchronized(lock) {
        val db = helper.writableDatabase
        val cutoff = nowMs - MAX_AGE_MS
        db.beginTransaction()
        try {
            for (table in listOf("bursts", "batches")) {
                val key = if (table == "bursts") "id" else "batch_id"
                db.rawQuery("SELECT $key, window_id, readings FROM $table WHERE created_ms < ?", arrayOf(cutoff.toString())).use { c ->
                    while (c.moveToNext()) {
                        addDropped(db, c.getString(1), c.getInt(2), nowMs)
                        db.delete(table, "$key = ?", arrayOf(c.getString(0)))
                    }
                }
            }
            var total = weight(db)
            while (total > MAX_READINGS) {
                val dropped = dropOldest(db, "bursts", "id", nowMs) ?: dropOldest(db, "batches", "batch_id", nowMs) ?: break
                total -= dropped
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun weight(db: SQLiteDatabase): Int {
        var total = 0
        for (table in listOf("bursts", "batches")) {
            db.rawQuery("SELECT COALESCE(SUM(MAX(readings, 1)), 0) FROM $table", null).use { c -> if (c.moveToFirst()) total += c.getInt(0) }
        }
        return total
    }

    /** Drops the oldest row of [table]; its weight, or null when the table is empty. */
    private fun dropOldest(db: SQLiteDatabase, table: String, key: String, nowMs: Long): Int? {
        db.rawQuery("SELECT $key, window_id, readings FROM $table ORDER BY created_ms ASC, $key ASC LIMIT 1", null).use { c ->
            if (!c.moveToFirst()) return null
            val readings = c.getInt(2)
            addDropped(db, c.getString(1), readings, nowMs)
            db.delete(table, "$key = ?", arrayOf(c.getString(0)))
            return readings.coerceAtLeast(1)
        }
    }

    private fun ensureWindow(db: SQLiteDatabase, windowId: String) {
        db.execSQL("INSERT OR IGNORE INTO windows(window_id) VALUES (?)", arrayOf(windowId))
    }

    private fun addDropped(db: SQLiteDatabase, windowId: String, readings: Int, nowMs: Long) {
        if (readings <= 0) return
        ensureWindow(db, windowId)
        db.execSQL(
            "UPDATE windows SET dropped = dropped + ?, dropped_since_ms = COALESCE(dropped_since_ms, ?) WHERE window_id = ?",
            arrayOf<Any>(readings, nowMs, windowId),
        )
    }

    /** Readings dropped for [windowId] since the last batch, and since when (`dropped`, SDK-27). */
    fun dropped(windowId: String): Pair<Int, Long?> = synchronized(lock) {
        helper.readableDatabase.rawQuery("SELECT dropped, dropped_since_ms FROM windows WHERE window_id = ?", arrayOf(windowId)).use { c ->
            if (!c.moveToFirst()) return@synchronized 0 to null
            c.getInt(0) to (if (c.isNull(1)) null else c.getLong(1))
        }
    }

    /** Bursts waiting for [windowId], batched or not (`queue_depth`). */
    fun depth(windowId: String? = null): Int = synchronized(lock) {
        val db = helper.readableDatabase
        var n = 0
        val where = if (windowId != null) " WHERE window_id = ?" else ""
        val args = if (windowId != null) arrayOf(windowId) else null
        db.rawQuery("SELECT COUNT(*) FROM bursts$where", args).use { c -> if (c.moveToFirst()) n += c.getInt(0) }
        db.rawQuery("SELECT COALESCE(SUM(bursts), 0) FROM batches$where", args).use { c -> if (c.moveToFirst()) n += c.getInt(0) }
        n
    }

    /** Readings waiting for [windowId], batched or not. */
    fun readings(windowId: String): Int = synchronized(lock) {
        var n = 0
        for (table in listOf("bursts", "batches")) {
            helper.readableDatabase.rawQuery("SELECT COALESCE(SUM(readings), 0) FROM $table WHERE window_id = ?", arrayOf(windowId)).use { c -> if (c.moveToFirst()) n += c.getInt(0) }
        }
        n
    }

    /** The oldest batch not yet acknowledged, to send again with the same id and bytes. Null when there is none or it cannot be opened. */
    fun pendingBatch(windowId: String): Batch? = synchronized(lock) {
        val db = helper.writableDatabase
        db.rawQuery("SELECT batch_id, seq, readings, bursts, body, burst_rows FROM batches WHERE window_id = ? ORDER BY seq ASC LIMIT 1", arrayOf(windowId)).use { c ->
            if (!c.moveToFirst()) return@synchronized null
            val id = c.getString(0)
            val body = runCatching { box.open(c.getBlob(4)) }.getOrNull()
            if (body == null) {
                // Unreadable (the key went with a backup restore): it can never be sent.
                addDropped(db, windowId, c.getInt(2), System.currentTimeMillis())
                db.delete("batches", "batch_id = ?", arrayOf(id))
                return@synchronized null
            }
            Batch(id, windowId, c.getLong(1), c.getInt(2), c.getInt(3), body, if (c.isNull(5)) null else decodeRows(c.getString(5)))
        }
    }

    /** True when [windowId] has anything to send. */
    fun hasWork(windowId: String): Boolean = synchronized(lock) {
        val (d, _) = dropped(windowId)
        depth(windowId) > 0 || d > 0
    }

    /**
     * Makes the next batch for [windowId] from its oldest bursts: at most
     * [limits].maxReadings readings, at most [limits].maxCompressedBytes
     * once gzipped and 1 MiB before. [build] makes the body from the
     * bursts, the seq, the batch id and `dropped`. The dropped count moves
     * into the batch. Null when there is nothing to send.
     */
    fun makeBatch(
        windowId: String,
        limits: UploadLimits,
        nowMs: Long,
        /**
         * Each burst as it may be sent, and how many of its readings were
         * left out (counted in `dropped`); a null burst is dropped whole.
         */
        prune: (JSONObject) -> Pair<JSONObject?, Int> = { it to 0 },
        /** Bug 6: bursts queued at or after this (the grace past `collect_until`) wait. 0: none wait. */
        heldFromMs: Long = 0L,
        build: (batchId: String, seq: Long, bursts: JSONArray, dropped: Int, droppedSinceMs: Long?) -> JSONObject,
    ): Batch? = synchronized(lock) {
        val db = helper.writableDatabase
        ensureWindow(db, windowId)
        val rows = ArrayList<Triple<Long, Int, JSONObject>>()
        val created = HashMap<Long, Long>()
        var readings = 0
        val held = if (heldFromMs > 0L) " AND created_ms < $heldFromMs" else ""
        db.rawQuery("SELECT id, readings, body, created_ms FROM bursts WHERE window_id = ?$held ORDER BY id ASC", arrayOf(windowId)).use { c ->
            while (c.moveToNext()) {
                val stored = c.getInt(1)
                if (rows.isNotEmpty() && readings + stored > limits.maxReadings) break
                val opened = runCatching { JSONObject(String(box.open(c.getBlob(2)), Charsets.UTF_8)) }.getOrNull()
                if (opened == null) {
                    addDropped(db, windowId, stored, nowMs)
                    db.delete("bursts", "id = ?", arrayOf(c.getLong(0).toString()))
                    continue
                }
                val (json, left) = runCatching { prune(opened) }.getOrDefault(opened to 0)
                if (left > 0) addDropped(db, windowId, left, nowMs)
                if (json == null) {
                    db.delete("bursts", "id = ?", arrayOf(c.getLong(0).toString()))
                    continue
                }
                val n = BurstAssembler.readingCount(json)
                rows += Triple(c.getLong(0), n, json)
                created[c.getLong(0)] = c.getLong(3)
                readings += n
            }
        }
        val (dropped, since) = dropped(windowId)
        if (rows.isEmpty() && dropped == 0) return@synchronized null
        val seq = db.rawQuery("SELECT next_seq FROM windows WHERE window_id = ?", arrayOf(windowId)).use { c -> if (c.moveToFirst()) c.getLong(0) else 1L }
        val batchId = UUID.randomUUID().toString()
        var take = rows.size
        var body: ByteArray
        while (true) {
            val arr = JSONArray()
            rows.take(take).forEach { arr.put(it.third) }
            body = build(batchId, seq, arr, dropped, since).toString().toByteArray(Charsets.UTF_8)
            if (take <= 1 || (body.size <= MAX_UNCOMPRESSED && gzip(body).size <= limits.maxCompressedBytes)) break
            take = (take * 3 / 4).coerceAtMost(take - 1)
        }
        val used = rows.take(take)
        val sealed = runCatching { box.seal(body) }.getOrNull() ?: return@synchronized null
        db.beginTransaction()
        try {
            used.forEach { db.delete("bursts", "id = ?", arrayOf(it.first.toString())) }
            db.insert("batches", null, ContentValues().apply {
                put("batch_id", batchId)
                put("window_id", windowId)
                put("seq", seq)
                put("created_ms", nowMs)
                put("readings", used.sumOf { it.second })
                put("bursts", used.size)
                put("body", sealed)
                put("burst_rows", encodeRows(used.map { it.first to (created[it.first] ?: nowMs) }))
            })
            db.execSQL("UPDATE windows SET next_seq = ?, dropped = 0, dropped_since_ms = NULL WHERE window_id = ?", arrayOf<Any>(seq + 1, windowId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        Batch(batchId, windowId, seq, used.sumOf { it.second }, used.size, body, used.map { it.first to (created[it.first] ?: nowMs) })
    }

    /** Bug 6: the bursts queued at or after [fromMs] (the grace past `collect_until`) are deleted unsent. */
    fun deleteBurstsFrom(windowId: String, fromMs: Long): Int = synchronized(lock) {
        helper.writableDatabase.delete("bursts", "window_id = ? AND created_ms >= ?", arrayOf(windowId, fromMs.toString()))
    }

    /** The server acknowledged [batchId]: it goes. */
    fun ack(batchId: String) = synchronized(lock) {
        helper.writableDatabase.delete("batches", "batch_id = ?", arrayOf(batchId))
        Unit
    }

    /**
     * 400 `invalid_request`: the batch can never succeed. It goes, and its
     * readings, with the drops it carried, are reported in the next `dropped`.
     */
    fun reject(batch: Batch, nowMs: Long) = synchronized(lock) {
        val db = helper.writableDatabase
        val carried = runCatching { JSONObject(String(batch.body, Charsets.UTF_8)).optJSONObject("dropped")?.optInt("readings", 0) ?: 0 }.getOrDefault(0)
        db.delete("batches", "batch_id = ?", arrayOf(batch.batchId))
        addDropped(db, batch.windowId, batch.readings + carried, nowMs)
    }

    /**
     * 413 `payload_too_large` (and 409 `idempotency_conflict`): the batch
     * goes and its bursts return to the queue, to be sent again in smaller
     * batches with new ids. Each burst goes back under its own queue id and
     * created time, so it keeps its place ahead of newer bursts and its age
     * for the 7-day cap. The drops it carried are counted again.
     */
    fun unbatch(batch: Batch, nowMs: Long) = synchronized(lock) {
        val db = helper.writableDatabase
        val body = runCatching { JSONObject(String(batch.body, Charsets.UTF_8)) }.getOrNull()
        db.delete("batches", "batch_id = ?", arrayOf(batch.batchId))
        val carried = body?.optJSONObject("dropped")?.optInt("readings", 0) ?: 0
        if (carried > 0) addDropped(db, batch.windowId, carried, nowMs)
        val bursts = body?.optJSONArray("bursts") ?: return@synchronized
        val rows = batch.rows?.takeIf { it.size == bursts.length() }
        for (i in 0 until bursts.length()) {
            val b = bursts.optJSONObject(i) ?: continue
            val sealed = runCatching { box.seal(b.toString().toByteArray(Charsets.UTF_8)) }.getOrNull()
            if (sealed == null) {
                addDropped(db, batch.windowId, BurstAssembler.readingCount(b), nowMs)
                continue
            }
            val row = rows?.get(i)
            val values = ContentValues().apply {
                put("window_id", batch.windowId)
                put("created_ms", row?.second ?: nowMs)
                put("readings", BurstAssembler.readingCount(b))
                put("body", sealed)
            }
            // Its old id, free since the batch took it; a new one only if that is somehow taken.
            val placed = row != null && db.insertWithOnConflict("bursts", null, ContentValues(values).apply { put("id", row.first) }, SQLiteDatabase.CONFLICT_IGNORE) != -1L
            if (!placed) db.insert("bursts", null, values)
        }
    }

    private fun encodeRows(rows: List<Pair<Long, Long>>): String =
        JSONArray().apply { rows.forEach { (id, at) -> put(JSONArray().put(id).put(at)) } }.toString()

    private fun decodeRows(raw: String): List<Pair<Long, Long>>? = runCatching {
        val a = JSONArray(raw)
        (0 until a.length()).map { a.getJSONArray(it).let { r -> r.getLong(0) to r.getLong(1) } }
    }.getOrNull()

    /** 410 `window_ended`: everything queued for the window goes (section 4). */
    fun deleteWindow(windowId: String) = synchronized(lock) {
        val db = helper.writableDatabase
        db.delete("bursts", "window_id = ?", arrayOf(windowId))
        db.delete("batches", "window_id = ?", arrayOf(windowId))
        db.delete("windows", "window_id = ?", arrayOf(windowId))
        Unit
    }

    /** Everything goes (AddressCheck.clear). */
    fun clearAll() = synchronized(lock) {
        val db = helper.writableDatabase
        db.delete("bursts", null, null)
        db.delete("batches", null, null)
        db.delete("windows", null, null)
        Unit
    }

    fun close() = helper.close()

    companion object {
        const val DB_NAME = "com.usesense.address.queue.db"
        const val QUEUE_KEY_ALIAS = "com.usesense.address.queue"
        const val MAX_READINGS = 5_000
        const val MAX_AGE_MS = 7L * 24 * 3600 * 1000
        const val MAX_UNCOMPRESSED = 1_048_576

        /** Tests only: Robolectric has no AndroidKeyStore. */
        @Volatile internal var queueBoxOverride: SecretBox? = null

        @Volatile private var instance: ObservationQueue? = null

        /** One queue per process, so its lock covers every caller. */
        @JvmStatic
        fun shared(context: Context): ObservationQueue = instance ?: synchronized(this) {
            instance ?: ObservationQueue(context).also { instance = it }
        }

        /** Tests only. */
        internal fun resetShared() = synchronized(this) {
            instance?.close()
            instance = null
        }

        @JvmStatic
        fun gzip(bytes: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            GZIPOutputStream(out).use { it.write(bytes) }
            return out.toByteArray()
        }
    }
}
