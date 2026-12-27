package com.pravesh.btcgoldoi

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

class OiDatabase private constructor(context: Context) : SQLiteOpenHelper(context, "oi_snapshots.db", null, 2) {

    companion object {
        @Volatile private var instance: OiDatabase? = null

        fun get(context: Context): OiDatabase =
            instance ?: synchronized(this) {
                instance ?: OiDatabase(context.applicationContext).also { instance = it }
            }

        private const val MAX_STORED_ROWS = 576 // 48 hours of 5m snapshots
        private const val DEDUP_WINDOW_MS = 90_000L // Merge snapshots taken within 90s
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS snapshots (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ts TEXT NOT NULL,
                epoch_ms INTEGER NOT NULL DEFAULT 0,
                json_data TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_snapshots_epoch ON snapshots(epoch_ms)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            try {
                db.execSQL("ALTER TABLE snapshots ADD COLUMN epoch_ms INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_snapshots_epoch ON snapshots(epoch_ms)")
            } catch (_: Exception) {
                db.execSQL("DROP TABLE IF EXISTS snapshots")
                onCreate(db)
            }
        }
    }

    private fun parseIsoToEpoch(ts: String): Long {
        val patterns = arrayOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'"
        )
        for (p in patterns) {
            try {
                val fmt = SimpleDateFormat(p, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                val parsed = fmt.parse(ts)
                if (parsed != null) return parsed.time
            } catch (_: Exception) {}
        }
        return System.currentTimeMillis()
    }

    @Synchronized
    fun saveSnapshot(ts: String, jsonData: String) {
        val db = writableDatabase
        val epochMs = parseIsoToEpoch(ts)

        // Check latest row to prevent duplicate rows within 90 seconds
        var latestId: Long = -1
        var latestEpoch: Long = 0
        db.rawQuery("SELECT id, epoch_ms FROM snapshots ORDER BY id DESC LIMIT 1", null).use { c ->
            if (c.moveToFirst()) {
                latestId = c.getLong(0)
                latestEpoch = c.getLong(1)
            }
        }

        val values = ContentValues().apply {
            put("ts", ts)
            put("epoch_ms", epochMs)
            put("json_data", jsonData)
        }

        if (latestId > 0 && latestEpoch > 0 && kotlin.math.abs(epochMs - latestEpoch) < DEDUP_WINDOW_MS) {
            db.update("snapshots", values, "id = ?", arrayOf(latestId.toString()))
        } else {
            db.insert("snapshots", null, values)
        }

        // Keep last 576 snapshots (~48 hours of 5-minute intervals)
        db.execSQL(
            "DELETE FROM snapshots WHERE id NOT IN (SELECT id FROM snapshots ORDER BY id DESC LIMIT $MAX_STORED_ROWS)"
        )
    }

    @Synchronized
    fun getRecentSnapshotsJson(limit: Int = 288): String {
        val items = mutableListOf<JSONObject>()
        val db = readableDatabase
        db.rawQuery(
            "SELECT json_data FROM snapshots ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                try {
                    items.add(JSONObject(cursor.getString(0)))
                } catch (_: Exception) {}
            }
        }
        items.reverse()
        val arr = JSONArray()
        for (obj in items) arr.put(obj)
        return arr.toString()
    }

    fun getSnapshotsSinceJson(ts: String): String = getSnapshotsSinceMs(parseIsoToEpoch(ts))

    @Synchronized
    fun getSnapshotsSinceMs(sinceMs: Long): String {
        val arr = JSONArray()
        readableDatabase.rawQuery(
            "SELECT json_data FROM snapshots WHERE epoch_ms >= ? ORDER BY epoch_ms DESC LIMIT 288",
            arrayOf(sinceMs.toString())
        ).use { c ->
            val rows = mutableListOf<String>()
            while (c.moveToNext()) rows.add(c.getString(0))
            for (row in rows.asReversed()) {
                try { arr.put(JSONObject(row)) } catch (_: Exception) {}
            }
        }
        return arr.toString()
    }

    @Synchronized
    fun getAllSnapshotsJson(): String {
        return getRecentSnapshotsJson(MAX_STORED_ROWS)
    }

    @Synchronized
    fun getLastSnapshotEpochMs(): Long {
        val db = readableDatabase
        db.rawQuery("SELECT epoch_ms FROM snapshots ORDER BY id DESC LIMIT 1", null).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }
    }

    @Synchronized
    fun getCount(): Int {
        val db = readableDatabase
        db.rawQuery("SELECT COUNT(*) FROM snapshots", null).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    @Synchronized
    fun clearAll() {
        writableDatabase.execSQL("DELETE FROM snapshots")
    }
}
