package com.kaicreator.location.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** 一条定位记录。ts 为定位时刻(UTC 毫秒);其余可选字段设备未提供时为 null。 */
data class LocationPoint(
    val ts: Long,
    val lat: Double,
    val lon: Double,
    val acc: Float?,
    val alt: Double?,
    val spd: Float?,
    val brg: Float?,
    val provider: String?,
)

/** 读库用:定位记录本身 + 是否已上报 */
data class StoredPoint(val point: LocationPoint, val synced: Boolean)

/** 其它采集插件的一条记录:data 为插件自定义的 JSON 文本 */
data class StoredRecord(val plugin: String, val ts: Long, val data: String)

/**
 * 本地存储:SQLite 单文件、WAL 模式。所有方法互斥串行,可在任意线程直接调用。
 *
 * points  —— 定位记录(主要数据,按时刻唯一)。
 * records —— 其它采集插件的记录,按(插件, 时刻)唯一。
 * meta    —— 键值表:设备 ID、服务器地址/令牌、服务器下发配置、调度状态、插件状态。
 *
 * 同一时刻的重复记录直接忽略,不会产生重复点。
 */
class Db private constructor(context: Context) : SQLiteOpenHelper(context, NAME, null, VERSION) {

    companion object {
        @Volatile
        private var instance: Db? = null

        fun get(context: Context): Db = instance ?: synchronized(this) {
            instance ?: Db(context.applicationContext).also { instance = it }
        }

        private const val NAME = "location.db"
        private const val VERSION = 2
        private val COLS = arrayOf("ts", "lat", "lon", "acc", "alt", "spd", "brg", "provider")
    }

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE points(
                _id INTEGER PRIMARY KEY AUTOINCREMENT,
                ts INTEGER NOT NULL UNIQUE,
                lat REAL NOT NULL,
                lon REAL NOT NULL,
                acc REAL, alt REAL, spd REAL, brg REAL, provider TEXT,
                synced INTEGER NOT NULL DEFAULT 0,
                synced_at INTEGER)"""
        )
        db.execSQL("CREATE INDEX points_synced_ts ON points(synced, ts)")
        createRecords(db)
        db.execSQL("CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createRecords(db)
    }

    private fun createRecords(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS records(
                plugin TEXT NOT NULL,
                ts INTEGER NOT NULL,
                data TEXT NOT NULL,
                synced INTEGER NOT NULL DEFAULT 0,
                synced_at INTEGER,
                PRIMARY KEY(plugin, ts))"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS records_synced_ts ON records(synced, ts)")
    }

    // ---------- meta:键值 ----------

    @Synchronized
    fun getMeta(key: String): String? =
        readableDatabase.query("meta", arrayOf("value"), "key=?", arrayOf(key), null, null, null).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    @Synchronized
    fun putMeta(key: String, value: String?) {
        if (value == null) {
            writableDatabase.delete("meta", "key=?", arrayOf(key))
        } else {
            val cv = ContentValues().apply {
                put("key", key)
                put("value", value)
            }
            writableDatabase.insertWithOnConflict("meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    // ---------- points:定位记录 ----------

    /** @return true=新插入;false=同一时刻的记录已存在 */
    @Synchronized
    fun insertPoint(p: LocationPoint): Boolean =
        writableDatabase.insertWithOnConflict("points", null, p.toValues(), SQLiteDatabase.CONFLICT_IGNORE) != -1L

    /** 未上报记录,按时间升序 */
    @Synchronized
    fun pending(limit: Int): List<LocationPoint> =
        read("SELECT ${COLS.joinToString(",")} FROM points WHERE synced=0 ORDER BY ts LIMIT $limit").map { it.point }

    @Synchronized
    fun pendingCount(): Long =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM points WHERE synced=0", null).use { c ->
            if (c.moveToFirst()) c.getLong(0) else 0L
        }

    @Synchronized
    fun markSynced(tsList: Collection<Long>, now: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (chunk in tsList.chunked(500)) {
                val sql = "UPDATE points SET synced=1, synced_at=? WHERE ts IN (${chunk.joinToString(",") { "?" }})"
                db.execSQL(sql, arrayOf<Any>(now, *chunk.toTypedArray()))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** 清理已上报的旧定位记录。未上报的记录永不被删。 */
    @Synchronized
    fun purgeUploaded(beforeTs: Long): Int =
        writableDatabase.delete("points", "synced=1 AND ts < ?", arrayOf(beforeTs.toString()))

    /** 最近的定位记录,按时间倒序 */
    @Synchronized
    fun recent(limit: Int): List<StoredPoint> =
        read("SELECT ${COLS.joinToString(",")},synced FROM points ORDER BY ts DESC LIMIT $limit")

    @Synchronized
    fun lastPoint(): LocationPoint? =
        read("SELECT ${COLS.joinToString(",")} FROM points ORDER BY ts DESC LIMIT 1").firstOrNull()?.point

    // ---------- records:其它采集插件的记录 ----------

    /** @return 新插入的条数(同一插件同一时刻已存在的忽略) */
    @Synchronized
    fun insertRecords(list: List<StoredRecord>): Int {
        val db = writableDatabase
        db.beginTransaction()
        var inserted = 0
        try {
            for (r in list) {
                val cv = ContentValues().apply {
                    put("plugin", r.plugin)
                    put("ts", r.ts)
                    put("data", r.data)
                }
                if (db.insertWithOnConflict("records", null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L) inserted++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return inserted
    }

    /** 未上报的插件记录,按时间升序 */
    @Synchronized
    fun pendingRecords(limit: Int): List<StoredRecord> =
        readableDatabase.rawQuery("SELECT plugin,ts,data FROM records WHERE synced=0 ORDER BY ts LIMIT $limit", null).use { c ->
            val out = ArrayList<StoredRecord>(c.count)
            while (c.moveToNext()) out.add(StoredRecord(c.getString(0), c.getLong(1), c.getString(2)))
            out
        }

    @Synchronized
    fun pendingRecordCount(): Long =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM records WHERE synced=0", null).use { c ->
            if (c.moveToFirst()) c.getLong(0) else 0L
        }

    @Synchronized
    fun markRecordsSynced(list: List<StoredRecord>, now: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (r in list) {
                db.execSQL("UPDATE records SET synced=1, synced_at=? WHERE plugin=? AND ts=?", arrayOf<Any>(now, r.plugin, r.ts))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** 清理已上报的旧插件记录。未上报的记录永不被删。 */
    @Synchronized
    fun purgeSyncedRecords(beforeTs: Long): Int =
        writableDatabase.delete("records", "synced=1 AND ts < ?", arrayOf(beforeTs.toString()))

    // ---------- 内部 ----------

    private fun read(sql: String): List<StoredPoint> =
        readableDatabase.rawQuery(sql, null).use { c ->
            val syncedCol = c.getColumnIndex("synced")
            val out = ArrayList<StoredPoint>(c.count)
            while (c.moveToNext()) {
                out.add(StoredPoint(readPoint(c), syncedCol >= 0 && c.getInt(syncedCol) != 0))
            }
            out
        }

    private fun readPoint(c: Cursor) = LocationPoint(
        ts = c.getLong(0),
        lat = c.getDouble(1),
        lon = c.getDouble(2),
        acc = if (c.isNull(3)) null else c.getFloat(3),
        alt = if (c.isNull(4)) null else c.getDouble(4),
        spd = if (c.isNull(5)) null else c.getFloat(5),
        brg = if (c.isNull(6)) null else c.getFloat(6),
        provider = if (c.isNull(7)) null else c.getString(7),
    )

    private fun LocationPoint.toValues() = ContentValues().apply {
        put("ts", ts)
        put("lat", lat)
        put("lon", lon)
        acc?.let { put("acc", it) }
        alt?.let { put("alt", it) }
        spd?.let { put("spd", it) }
        brg?.let { put("brg", it) }
        provider?.let { put("provider", it) }
    }
}
