package ca.sekhrit.timetracker

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.roundToLong

/**
 * Performance timings for the Android app. Every span is written to logcat (tag PERF) and to a
 * small local queue that is uploaded to the sync server (`POST /v1/perf`). Read-only and
 * unapproved devices keep their timings local, so test emulators never reach the server.
 */
object PerfLog {
    private const val TAG = "PERF"
    private const val MAX_ROWS = 20_000
    private const val BATCH = 500
    private const val FLUSH_INTERVAL_MS = 60_000L
    /** The UI polls these every 2 seconds; fast runs are kept once a minute, slow runs always. */
    private val POLLED = setOf("native.state", "ui.request.state")
    private const val POLLED_SLOW_MS = 50.0
    private const val POLLED_SAMPLE_MS = 60_000L
    private val lastPolledAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private val io = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "perf-log").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }
    private val current = ThreadLocal<Span?>()
    @Volatile private var appContext: Context? = null
    @Volatile private var store: Store? = null
    @Volatile private var appVersion: String? = null
    @Volatile private var lastFlushMs = 0L
    @Volatile private var flushQueued = false
    private var insertsSinceTrim = 0

    fun init(context: Context) {
        if (appContext != null) return
        val app = context.applicationContext ?: context
        appContext = app
        appVersion = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull()
        store = Store(app)
    }

    class Span internal constructor(val name: String) : AutoCloseable {
        val atMs: Long = System.currentTimeMillis()
        private val startNs = System.nanoTime()
        private var lastNs = startNs
        private val stages = JSONObject()
        private val notes = JSONObject()
        @Volatile private var finished = false

        /** Records the time since the previous stage (or the span start) under [label]. */
        fun stage(label: String): Span = synchronized(this) {
            val now = System.nanoTime()
            stages.put(label, ms(now - lastNs))
            lastNs = now
            this
        }

        fun note(key: String, value: Any?): Span = synchronized(this) {
            notes.put(key, value ?: JSONObject.NULL)
            this
        }

        fun elapsedMs(): Double = ms(System.nanoTime() - startNs)

        fun done(status: String = "ok") {
            val (stagesCopy, notesCopy) = synchronized(this) {
                if (finished) return
                finished = true
                JSONObject(stages.toString()) to JSONObject(notes.toString())
            }
            record(name, atMs, elapsedMs(), status, stagesCopy, notesCopy)
        }

        /** Spans closed without [done] are recorded as aborted. */
        override fun close() = done("aborted")
    }

    fun span(name: String): Span = Span(name)

    /** Times [block] as [name]; a thrown exception records status `error` and is rethrown. */
    fun <T> time(name: String, block: (Span) -> T): T {
        val span = Span(name)
        val previous = current.get()
        current.set(span)
        try {
            val result = block(span)
            span.done()
            return result
        } catch (error: Throwable) {
            span.note("error", error.message ?: error.javaClass.simpleName).done("error")
            throw error
        } finally {
            current.set(previous)
        }
    }

    /** Makes [span] the target of [stage] and [note] calls on this thread while [block] runs. */
    fun <T> withCurrent(span: Span, block: () -> T): T {
        val previous = current.get()
        current.set(span)
        try { return block() } finally { current.set(previous) }
    }

    fun stage(label: String) { current.get()?.stage(label) }
    fun note(key: String, value: Any?) { current.get()?.note(key, value) }

    fun record(name: String, atMs: Long, totalMs: Double, status: String, stages: JSONObject, notes: JSONObject) {
        if (name in POLLED && status == "ok" && totalMs < POLLED_SLOW_MS) {
            val last = lastPolledAt[name]
            if (last != null && atMs - last < POLLED_SAMPLE_MS) return
            lastPolledAt[name] = atMs
        }
        runCatching { Log.i(TAG, "$name total=${totalMs.roundToLong()}ms status=$status stages=$stages notes=$notes") }
        val target = store ?: return
        val metric = JSONObject()
            .put("id", UUID.randomUUID().toString())
            .put("name", name.take(160))
            .put("at_ms", atMs)
            .put("total_ms", totalMs)
            .put("status", status.take(64))
            .put("app_version", appVersion)
            .put("stages", stages)
            .put("notes", notes)
        io.execute { runCatching { insert(target, metric) } }
    }

    /** Stores timings measured by the React UI. Each entry has name, at_ms, total_ms and optional status/stages/notes. */
    fun recordFromJs(metrics: JSONArray?) {
        if (metrics == null) return
        for (index in 0 until minOf(metrics.length(), 1000)) {
            val item = metrics.optJSONObject(index) ?: continue
            val name = item.optString("name").takeIf { it.isNotBlank() } ?: continue
            val total = item.optDouble("total_ms", -1.0).takeIf { it.isFinite() && it >= 0 } ?: continue
            record(
                name,
                item.optLong("at_ms", System.currentTimeMillis()),
                total,
                item.optString("status", "ok").ifBlank { "ok" },
                item.optJSONObject("stages") ?: JSONObject(),
                item.optJSONObject("notes") ?: JSONObject()
            )
        }
    }

    /** Uploads queued timings when this is an approved, writable device. Throttled unless [force]. */
    fun flush(force: Boolean = false) {
        val context = appContext ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastFlushMs < FLUSH_INTERVAL_MS) return
        if (flushQueued) return
        flushQueued = true
        lastFlushMs = now
        io.execute {
            try { upload(context) } finally { flushQueued = false }
        }
    }

    private fun upload(context: Context) {
        val target = store ?: return
        val sync = SyncManager(context)
        if (sync.isReadOnly() || !sync.isActive()) return
        val started = System.nanoTime()
        var sent = 0
        var batches = 0
        try {
            while (batches < 20) {
                val (ids, metrics) = target.oldest(BATCH)
                if (ids.isEmpty()) break
                if (!sync.uploadPerfMetrics(JSONObject().put("metrics", metrics).toString())) break
                target.delete(ids)
                sent += ids.size
                batches++
                if (ids.size < BATCH) break
            }
            if (sent > 0) runCatching { Log.i(TAG, "perf.upload sent=$sent batches=$batches total=${ms(System.nanoTime() - started).roundToLong()}ms") }
        } catch (error: Exception) {
            runCatching { Log.w(TAG, "perf.upload failed after $sent: ${error.message}") }
        }
    }

    private fun insert(target: Store, metric: JSONObject) {
        target.insert(metric)
        if (++insertsSinceTrim >= 500) {
            insertsSinceTrim = 0
            target.trim(MAX_ROWS)
        }
    }

    private fun ms(nanos: Long): Double = (nanos / 10_000L) / 100.0

    private class Store(context: Context) : SQLiteOpenHelper(context, "perf_metrics.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE metrics (seq INTEGER PRIMARY KEY AUTOINCREMENT, body TEXT NOT NULL)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

        fun insert(metric: JSONObject) {
            writableDatabase.insert("metrics", null, ContentValues().apply { put("body", metric.toString()) })
        }

        fun oldest(limit: Int): Pair<List<Long>, JSONArray> {
            val ids = mutableListOf<Long>()
            val metrics = JSONArray()
            readableDatabase.rawQuery("SELECT seq, body FROM metrics ORDER BY seq LIMIT ?", arrayOf(limit.toString())).use { cursor ->
                while (cursor.moveToNext()) {
                    ids.add(cursor.getLong(0))
                    runCatching { metrics.put(JSONObject(cursor.getString(1))) }
                        .onFailure { ids.removeAt(ids.size - 1); writableDatabase.delete("metrics", "seq = ?", arrayOf(cursor.getLong(0).toString())) }
                }
            }
            return ids to metrics
        }

        fun delete(ids: List<Long>) {
            if (ids.isEmpty()) return
            writableDatabase.delete("metrics", "seq <= ? AND seq >= ?", arrayOf(ids.max().toString(), ids.min().toString()))
        }

        fun trim(maxRows: Int) {
            writableDatabase.execSQL(
                "DELETE FROM metrics WHERE seq <= (SELECT seq FROM metrics ORDER BY seq DESC LIMIT 1 OFFSET ?)",
                arrayOf(maxRows)
            )
        }
    }
}
