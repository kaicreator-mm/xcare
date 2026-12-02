package com.kaicreator.location.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlanTest {

    private val min = 60_000L
    private val intervalSec = 600   // 10 分钟

    // ---------- 是否该采样 ----------

    @Test
    fun ticksWhenNeverSampledBefore() {
        assertTrue(Plan.shouldTick(0L, intervalSec, 1_000_000L))
    }

    @Test
    fun doesNotTickWithinHalfInterval() {
        // 服务被重复拉起 / 进程重启后很快又被触发:离上次采样不足半个周期,不重复采
        assertFalse(Plan.shouldTick(1_000_000L, intervalSec, 1_000_000L + 4 * min))
    }

    @Test
    fun ticksOnceHalfIntervalHasPassed() {
        assertTrue(Plan.shouldTick(1_000_000L, intervalSec, 1_000_000L + 5 * min))
    }

    @Test
    fun ticksWhenClockWentBackwards() {
        assertTrue(Plan.shouldTick(1_000_000L, intervalSec, 500_000L))
    }

    // ---------- 下一次闹钟 ----------

    @Test
    fun nextTickStaysAlignedToLastTick() {
        val last = 5_000_000L
        assertEquals(last + 10 * min, Plan.nextTickAt(last, intervalSec, last + 1 * min))
        assertEquals(last + 10 * min, Plan.nextTickAt(last, intervalSec, last + 9 * min))
    }

    @Test
    fun nextTickRestartsFromNowWhenNeverSampled() {
        val now = 5_000_000L
        assertEquals(now + 10 * min, Plan.nextTickAt(0L, intervalSec, now))
    }

    @Test
    fun nextTickRestartsFromNowWhenBaseIsStale() {
        // 闹钟丢了很久才被拉起:不要立刻连发,从现在重新起算
        val now = 5_000_000L
        assertEquals(now + 10 * min, Plan.nextTickAt(now - 10 * min, intervalSec, now))
        assertEquals(now + 10 * min, Plan.nextTickAt(now - 3 * 60 * min, intervalSec, now))
    }

    @Test
    fun nextTickNeverLandsWithinMinimumGap() {
        // 离算出来的时刻只剩 5 秒:太近,顺延一个完整周期
        val now = 5_000_000L
        assertEquals(now + 10 * min, Plan.nextTickAt(now - 10 * min + 5_000L, intervalSec, now))
    }

    // ---------- 上报 ----------

    @Test
    fun uploadOnlyDueWithPendingDataAndElapsedAttemptTime() {
        val now = 9_000_000L
        assertFalse(Plan.uploadDue(pending = 0, nextAttemptAt = 0, now = now))
        assertFalse(Plan.uploadDue(pending = 3, nextAttemptAt = now + 1, now = now))
        assertTrue(Plan.uploadDue(pending = 3, nextAttemptAt = now, now = now))
        assertTrue(Plan.uploadDue(pending = 3, nextAttemptAt = 0, now = now))
    }

    @Test
    fun successSchedulesNextAttemptOneUploadIntervalLater() {
        assertEquals(1_000L + 3600_000L, Plan.nextAttemptAfterSuccess(1_000L, 3600))
    }

    @Test
    fun failureBackoffDoublesAndCapsAtOneHour() {
        val t = 123_456L
        assertEquals(t + 1 * min, Plan.nextAttemptAfterFailure(t, 1))
        assertEquals(t + 2 * min, Plan.nextAttemptAfterFailure(t, 2))
        assertEquals(t + 4 * min, Plan.nextAttemptAfterFailure(t, 3))
        assertEquals(t + 32 * min, Plan.nextAttemptAfterFailure(t, 6))
        assertEquals(t + 60 * min, Plan.nextAttemptAfterFailure(t, 7))
        assertEquals(t + 60 * min, Plan.nextAttemptAfterFailure(t, 50))
        assertEquals(t + 1 * min, Plan.nextAttemptAfterFailure(t, 0))
    }
}
