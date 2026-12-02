package com.kaicreator.location.core

import org.junit.Assert.assertEquals
import org.junit.Test

/** 服务器下发的配置必须是“给什么都不至于让客户端失灵”的,这里把各种脏输入都过一遍。 */
class AppConfigTest {

    @Test
    fun defaultsWhenNothingProvided() {
        val c = AppConfig.of(null, null, null, null, null, null)
        assertEquals(600, c.recordIntervalSec)
        assertEquals(3600, c.uploadIntervalSec)
        assertEquals(45, c.fixTimeoutSec)
        assertEquals(30, c.retentionDays)
        assertEquals(0, c.version)
    }

    @Test
    fun readsPlainIntegers() {
        val c = AppConfig.of(7, 5, 30, 20, 7, null)
        assertEquals(300, c.recordIntervalSec)
        assertEquals(1800, c.uploadIntervalSec)
        assertEquals(20, c.fixTimeoutSec)
        assertEquals(7, c.retentionDays)
        assertEquals(7, c.version)
    }

    @Test
    fun clampsOutOfRangeValues() {
        val c = AppConfig.of(-3, 0, 100000, 1, -5, null)
        assertEquals(0, c.version)
        assertEquals(60, c.recordIntervalSec)                    // 下限 1 分钟
        assertEquals(7 * 1440 * 60, c.uploadIntervalSec)          // 上限 7 天
        assertEquals(5, c.fixTimeoutSec)                          // 下限 5 秒
        assertEquals(0, c.retentionDays)                          // 0=上报后即删
    }

    @Test
    fun acceptsDecimalsAndNumericStrings() {
        val c = AppConfig.of("3", 2.6, " 15 ", 45.9, "12", null)
        assertEquals(3, c.version)
        assertEquals(180, c.recordIntervalSec)                    // 2.6 → 3 分钟
        assertEquals(900, c.uploadIntervalSec)
        assertEquals(46, c.fixTimeoutSec)                         // 45.9 → 46
        assertEquals(12, c.retentionDays)
    }

    @Test
    fun fallsBackToDefaultsOnNonNumericValues() {
        val c = AppConfig.of(true, "abc", Double.NaN, Double.NEGATIVE_INFINITY, listOf(1), null)
        assertEquals(0, c.version)
        assertEquals(600, c.recordIntervalSec)
        assertEquals(3600, c.uploadIntervalSec)
        assertEquals(45, c.fixTimeoutSec)
        assertEquals(30, c.retentionDays)
    }

    @Test
    fun hugeValuesClampToMaximumInsteadOfOverflowing() {
        val c = AppConfig.of(Long.MAX_VALUE, 1L shl 40, 1e300, -1e300, 1L shl 33, null)
        assertEquals(Int.MAX_VALUE, c.version)
        assertEquals(1440 * 60, c.recordIntervalSec)
        assertEquals(7 * 1440 * 60, c.uploadIntervalSec)
        assertEquals(5, c.fixTimeoutSec)
        assertEquals(3650, c.retentionDays)
    }
}
