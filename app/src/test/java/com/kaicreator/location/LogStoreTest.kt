package com.kaicreator.location

import com.kaicreator.location.core.L
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** L 的持久化/轮转/游标行为(JVM 单测,logcat 调用在 L 内部已吞异常) */
class LogStoreTest {
    private val dir = File.createTempFile("logtest", "").let {
        it.delete(); it.mkdirs(); it
    }

    @After fun tearDown() {
        L.resetForTest()
        dir.deleteRecursively()
    }

    @Test fun entriesPersistAndReadBackByCursor() {
        L.attach(dir)
        L.i("boot receiver fired")
        L.w("startForeground failed")
        L.e("UNCAUGHT in main", RuntimeException("boom"))
        val (entries, maxSeq) = L.readSince(0, 100_000, "info")
        assertEquals(3, entries.size)
        assertEquals("boot receiver fired", entries[0].msg)
        assertEquals(listOf("I", "W", "E"), entries.map { it.level })
        assertTrue(maxSeq > entries[0].seq)
        // 游标语义:cursor 之后只剩尾部
        val (tail, _) = L.readSince(entries[1].seq, 100_000, "info")
        assertEquals(1, tail.size)
        assertEquals("E", tail[0].level)
        assertTrue(tail[0].msg.contains("boom"))
    }

    @Test fun levelFilters() {
        L.attach(dir)
        L.d("debug line"); L.i("info line"); L.w("warn line"); L.e("err line")
        assertEquals(1, L.readSince(0, 100_000, "error").first.size)   // E
        assertEquals(2, L.readSince(0, 100_000, "warn").first.size)    // W+E
        assertEquals(4, L.readSince(0, 100_000, "info").first.size)
        assertEquals(0, L.readSince(0, 100_000, "off").first.size)
    }

    @Test fun byteBudgetKeepsNewest() {
        L.attach(dir)
        repeat(50) { L.i("line-$it " + "x".repeat(100)) }
        val (entries, _) = L.readSince(0, 600, "info")
        assertTrue("kept=${entries.size}", entries.isNotEmpty())
        assertEquals("line-49 " + "x".repeat(100), entries.last().msg)
        assertTrue(entries.size < 50)
    }

    @Test fun rotationKeepsRecentFileReadable() {
        L.attach(dir)
        // 制造 >256KB 触发轮转(每条 ~2KB)
        repeat(150) { L.i("big-${it}-" + "y".repeat(2000)) }
        assertTrue(File(dir, "logs/app.log").length() <= 260_000L)
        // 轮转后仍能读到(至少当前文件内)最新条目
        val (entries, _) = L.readSince(0, 5000, "info")
        assertTrue(entries.isNotEmpty())
        assertTrue(entries.last().msg.startsWith("big-149"))
    }

    @Test fun newlineSanitizedInFile() {
        L.attach(dir)
        L.w("multi\nline\tmessage")
        val (entries, _) = L.readSince(0, 10_000, "info")
        assertEquals("multi⏎line message", entries[0].msg)
    }

    @Test fun seqMonotonicWithinProcess() {
        L.attach(dir)
        L.i("a"); L.i("b"); L.i("c")
        val (entries, _) = L.readSince(0, 10_000, "info")
        val seqs = entries.map { it.seq }
        assertEquals(seqs.sorted(), seqs)
        assertEquals(seqs.size, seqs.toSet().size)
    }
}
