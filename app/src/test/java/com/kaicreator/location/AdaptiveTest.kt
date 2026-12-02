package com.kaicreator.location

import com.kaicreator.location.core.Adaptive
import com.kaicreator.location.core.AdaptiveCfg
import com.kaicreator.location.core.AdaptiveDecision
import com.kaicreator.location.core.AdaptiveSnapshot
import com.kaicreator.location.core.FixedPoint
import com.kaicreator.location.core.IntervalsCfg
import com.kaicreator.location.core.PowerTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveTest {
    private val cfg = AdaptiveCfg.DEFAULT          // 1000/200/3/200
    private val iv = IntervalsCfg.DEFAULT          // 1/30/120/15
    private val home = listOf(FixedPoint("home", 31.2304, 121.4737, 200.0))
    private val seed = AdaptiveSnapshot(31.2304, 121.4737, 10.0, 0, false)

    private fun decide(
        prev: AdaptiveSnapshot?,
        lat: Double?, lon: Double?, acc: Double? = 10.0,
        hour: Int = 12, tier: PowerTier = PowerTier.NORMAL,
        fixed: List<FixedPoint> = emptyList(),
    ) = Adaptive.decide(prev, lat, lon, acc, hour, cfg, iv, fixed, tier)

    @Test fun seedOnFirstFix() {
        val d = decide(null, 31.2304, 121.4737)
        assertEquals(15, d.intervalMin)
        assertEquals("seed:baseline", d.reason)
        assertEquals(0, d.snapshot!!.stationaryCount)
    }

    @Test fun noFixKeepsCurrentMode() {
        val d = decide(seed.copy(highFrequency = true), null, null)
        assertEquals(1, d.intervalMin)   // moving 模式保持
        assertNull(d.snapshot)
        val d2 = decide(seed, null, null)
        assertEquals(15, d2.intervalMin)
    }

    @Test fun movesOverThresholdEntersHighFreq() {
        // 纬度差 ~1.8km > 1000m
        val d = decide(seed, 31.2464, 121.4737)
        assertEquals(1, d.intervalMin)
        assertTrue(d.snapshot!!.highFrequency)
        assertEquals(0, d.snapshot.stationaryCount)
    }

    @Test fun longTripStaysHighFreqRegardlessOfDuration() {
        // 持续移动:每一轮都是 moving,不因超时回落(用户明确否决过 30min 强制降频)
        var s = seed.copy(highFrequency = true, stationaryCount = 0)
        var lat = seed.lat
        repeat(5) {
            lat += 0.009   // ~1km/轮
            val d = decide(s, lat, seed.lon)
            assertEquals("round $it", 1, d.intervalMin)
            s = d.snapshot!!
            assertTrue(s.highFrequency)
        }
    }

    @Test fun stationaryNeedsNConsecutiveShortFixesThenDropsToIdle() {
        val moving = seed.copy(highFrequency = true)
        // 连续 3 次 <200m 才判静止(用户算法:3 次)
        val d1 = decide(moving, 31.23041, 121.47371)  // ~1.4m
        assertEquals(1, d1.intervalMin)               // 还没数够:保持高频
        val d2 = decide(d1.snapshot!!, 31.23042, 121.47372)
        assertEquals(1, d2.intervalMin)
        val d3 = decide(d2.snapshot!!, 31.23043, 121.47373)
        assertEquals(15, d3.intervalMin)              // 静止确认:普通低频(白天无固定点)
        assertTrue(d3.reason.contains("stationary"))
        // 已静止后再来短距:维持 normal
        val d4 = decide(d3.snapshot!!, 31.23044, 121.47374)
        assertEquals(15, d4.intervalMin)
    }

    @Test fun fixedLocationDayNightIntervals() {
        // 处于固定点内且刚从高频转静止
        val moving = AdaptiveSnapshot(31.2304, 121.4737, 10.0, 2, true)
        val day = decide(moving, 31.23041, 121.47371, hour = 14, fixed = home)
        assertEquals(30, day.intervalMin)   // fixedLocationDay
        val night = decide(moving, 31.23041, 121.47371, hour = 23, fixed = home)
        assertEquals(120, night.intervalMin) // fixedLocationNight
    }

    @Test fun weakFixUpdatesPositionWithoutModeSwitch() {
        // 漂移 1.5km 但精度 800m > accuracyFilter 200 → 只挪位置,不掉高频
        val moving = seed.copy(highFrequency = true)
        val d = decide(moving, 31.2464, 121.4737, acc = 800.0)
        assertEquals(1, d.intervalMin)
        assertTrue(d.snapshot!!.highFrequency)
        assertTrue(d.reason.contains("weak-fix"))
    }

    @Test fun accuracySumGatePreventsFalseMotion() {
        // 位移 900m < 1000 但精度和 600+600 → gate=max(1000,1200)=1200 > 900 → 不算移动
        val d = decide(AdaptiveSnapshot(31.2304, 121.4737, 600.0, 0, false), 31.2385, 121.4737, acc = 600.0)
        assertTrue(!d.snapshot!!.highFrequency)
    }

    @Test fun lowTierStretchesIdleButNotMoving() {
        // 移动:LOW 不砍高频
        val mv = decide(seed, 31.2464, 121.4737, tier = PowerTier.LOW)
        assertEquals(1, mv.intervalMin)
        // 已静止态 + LOW:normal 15*4=60 → floor 120
        val idle = decide(seed.copy(stationaryCount = 5), 31.23041, 121.47371, tier = PowerTier.LOW)
        assertEquals(120, idle.intervalMin)
        // 从高频转静止 + LOW:30*4=120
        val movingToIdle = decide(AdaptiveSnapshot(31.2304, 121.4737, 10.0, 2, true), 31.23041, 121.47371, hour = 14, tier = PowerTier.LOW, fixed = home)
        assertEquals(120, movingToIdle.intervalMin)
    }

    @Test fun adaptiveDisabledFallsBackToNormal() {
        val off = cfg.copy(enabled = false)
        val d = Adaptive.decide(seed, 31.2464, 121.4737, 10.0, 12, off, iv, emptyList(), PowerTier.NORMAL)
        assertEquals(15, d.intervalMin)
        assertTrue(!d.snapshot!!.highFrequency)
    }

    @Test fun nightBoundary() {
        assertTrue(Adaptive.isNight(23))
        assertTrue(Adaptive.isNight(5))
        assertTrue(!Adaptive.isNight(6))
        assertTrue(!Adaptive.isNight(21))
    }

    @Test fun haversineSanity() {
        val d = Adaptive.distanceMeters(31.2304, 121.4737, 31.2394, 121.4737)
        assertTrue("d=$d", d in 900.0..1100.0)  // 0.009° 纬度 ≈ 1000m
        assertEquals(0.0, Adaptive.distanceMeters(31.0, 121.0, 31.0, 121.0), 0.001)
    }
}
