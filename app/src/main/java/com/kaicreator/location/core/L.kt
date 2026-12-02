package com.kaicreator.location.core

import android.util.Log
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import org.json.JSONArray
import org.json.JSONObject

/**
 * 统一日志出口:logcat + 本地滚动文件 + 内存环。
 * 文件 (`filesDir/logs/app.log` ⇄ `app.1.log`,各 256KB) 让"重启后 app 没反应 /
 * 记录没更新"这类事故在下次上报时能把**死前最后几行**带回来;
 * 崩溃经 UncaughtExceptionHandler 落完整栈后再交还系统。
 *
 * 行格式 `seq\tts\tlevel\tmsg`,seq = (进程启动毫秒 << 20) | 进程内计数,
 * 跨进程重启仍单调(回拨时钟极端情况下靠游标只增不减兜底)。
 */
internal object L {
    private const val TAG = "LocTracker"
    private const val MAX_LEVELS = "DEWI"       // 允许的级别字符
    private const val RING_MAX = 500
    private const val FILE_MAX_BYTES = 256L * 1024
    private const val FILE_NAME = "app.log"
    private const val ROTATED_NAME = "app.1.log"

    /** 一条日志。seq 全局单调,供上报游标使用 */
    data class Entry(val seq: Long, val ts: Long, val level: String, val msg: String)

    private val procStartMs = System.currentTimeMillis()
    private var counter = 0L

    private val lock = Any()
    private val ring = ArrayDeque<Entry>()
    private var dir: File? = null
    private var writer: BufferedWriter? = null
    private var bytesWritten = 0L
    private var unflushed = 0
    private var crashHandlerInstalled = false

    /** 幂等;在 TrackerService/MainActivity/Worker 入口都调一次。锁屏前存储不可用时静默降级为内存环 */
    fun attach(filesDir: File) {
        synchronized(lock) {
            if (!crashHandlerInstalled) {
                crashHandlerInstalled = true
                installCrashHandler()
            }
            if (dir != null) return
            dir = runCatching { File(filesDir, "logs").also { it.mkdirs() } }
                .onFailure { L.logcat("W", "log files dir unavailable: $it", null) }
                .getOrNull()
        }
    }

    fun d(msg: String) = log("D", msg, null)
    fun i(msg: String) = log("I", msg, null)
    fun w(msg: String, tr: Throwable? = null) = log("W", msg, tr)
    fun e(msg: String, tr: Throwable? = null) = log("E", msg, tr)

    private fun log(level: String, msg: String, tr: Throwable?) {
        val full = if (tr != null) "$msg: ${tr.stackTraceToString().take(1200)}" else msg
        logcat(level, full, tr)
        val e = nextEntry(level, full)
        synchronized(lock) { appendLocked(e) }
    }

    /** JVM 单测下 android.util.Log 会抛,吞掉让本类可测 */
    private fun logcat(level: String, msg: String, tr: Throwable?) {
        try {
            when (level) {
                "D" -> Log.d(TAG, msg)
                "I" -> Log.i(TAG, msg)
                "W" -> Log.w(TAG, msg, tr)
                else -> Log.e(TAG, msg, tr)
            }
        } catch (ignore: Throwable) {
        }
    }

    private fun nextEntry(level: String, msg: String): Entry = synchronized(lock) {
        val seq = (procStartMs shl 20) or (counter++ and 0xFFFFF)
        Entry(seq, System.currentTimeMillis(), level, msg.replace('\n', '⏎').replace('\t', ' '))
    }

    private fun appendLocked(e: Entry) {
        ring.addLast(e)
        while (ring.size > RING_MAX) ring.removeFirst()
        val d = dir ?: return
        try {
            val w = writer ?: openLocked(d).also { writer = it }
            val line = "${e.seq}\t${e.ts}\t${e.level}\t${e.msg}\n"
            w.write(line)
            bytesWritten += line.toByteArray(Charsets.UTF_8).size
            unflushed++
            // W/E 立即落盘;D/I 批量
            if (e.level == "E" || e.level == "W" || unflushed >= 20) {
                w.flush()
                unflushed = 0
                if (bytesWritten > FILE_MAX_BYTES) rotateLocked(d)
            }
        } catch (t: Throwable) {
            runCatching { writer?.close() }
            writer = null
            dir = null // 下轮 attach 重试
        }
    }

    private fun openLocked(d: File): BufferedWriter {
        val f = File(d, FILE_NAME)
        bytesWritten = f.length()
        return BufferedWriter(OutputStreamWriter(FileOutputStream(f, true), Charsets.UTF_8))
    }

    private fun rotateLocked(d: File) {
        runCatching { writer?.close() }
        writer = null
        val cur = File(d, FILE_NAME)
        runCatching { File(d, ROTATED_NAME).delete() }
        runCatching { cur.renameTo(File(d, ROTATED_NAME)) }
        bytesWritten = 0
    }

    /**
     * 读取 seq > cursor 的持久日志(旧文件在前),按级别过滤、总字节 ≤ maxBytes(丢旧留新)。
     * 返回 (entries, 本批最大 seq)。level: "off"|"error"|"warn"|"info"
     */
    fun readSince(cursor: Long, maxBytes: Int, level: String): Pair<List<Entry>, Long> {
        val all = ArrayList<Entry>()
        synchronized(lock) {
            // 先冲掉批量缓冲,保证 D/I 尾批可见
            runCatching { writer?.flush(); unflushed = 0 }
            val d = dir
            if (d != null) {
                for (name in arrayOf(ROTATED_NAME, FILE_NAME)) {
                    val f = File(d, name)
                    if (!f.isFile) continue
                    runCatching {
                        f.forEachLine(Charsets.UTF_8) { line ->
                            parse(line)?.let { if (it.seq > cursor) all.add(it) }
                        }
                    }
                }
            }
        }
        val keep = when (level) {
            "off" -> emptyList()
            "error" -> all.filter { it.level == "E" }
            "warn" -> all.filter { it.level == "E" || it.level == "W" }
            else -> all // info 及以上全量(含 D)
        }
        // 从最新往回装,预算 maxBytes
        val out = ArrayList<Entry>()
        var size = 0
        for (e in keep.asReversed()) {
            val cost = e.msg.length + 32
            if (size + cost > maxBytes && out.isNotEmpty()) break
            size += cost
            out.add(e)
        }
        out.reverse()
        val maxSeq = out.lastOrNull()?.seq ?: cursor
        return out to maxSeq
    }

    /** 转上报用 JSON 数组 */
    fun toJsonArray(entries: List<Entry>): JSONArray {
        val arr = JSONArray()
        entries.forEach { arr.put(JSONObject().put("seq", it.seq).put("ts", it.ts).put("level", it.level).put("msg", it.msg)) }
        return arr
    }

    private fun parse(line: String): Entry? {
        val parts = line.split('\t', limit = 4)
        if (parts.size < 4) return null
        val seq = parts[0].toLongOrNull() ?: return null
        val ts = parts[1].toLongOrNull() ?: return null
        val level = if (parts[2].length == 1 && MAX_LEVELS.contains(parts[2])) parts[2] else "I"
        return Entry(seq, ts, level, parts[3])
    }

    private fun installCrashHandler() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, err ->
            try {
                e("UNCAUGHT in ${t.name}", err)
                synchronized(lock) { runCatching { writer?.flush() } }
            } catch (ignore: Throwable) {
            }
            prev?.uncaughtException(t, err)
        }
    }

    /** 测试辅助:重置目标目录状态 */
    internal fun resetForTest() {
        synchronized(lock) {
            runCatching { writer?.close() }
            writer = null
            dir = null
            ring.clear()
            bytesWritten = 0
            unflushed = 0
            counter = 0
        }
    }
}
