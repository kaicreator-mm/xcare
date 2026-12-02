package com.kaicreator.location.core

import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** 调度用的位置状态快照(落 Prefs,进程重启不丢) */
data class AdaptiveSnapshot(
    val lat: Double,
    val lon: Double,
    val acc: Double,
    val stationaryCount: Int,
    val highFrequency: Boolean,
)

/** 电量档:LOW = 电量 ≤15% 或系统省电模式(移动优先:高频不砍,静止拉长) */
enum class PowerTier { NORMAL, LOW }

/** 一次状态机判定的输出 */
data class AdaptiveDecision(
    /** 下一轮采集间隔(分钟) */
    val intervalMin: Int,
    /** 判定后的新状态;fix 缺失时为 null(状态不变) */
    val snapshot: AdaptiveSnapshot?,
    /** 人类可读的决策原因(入持久日志/诊断) */
    val reason: String,
)

/**
 * 自适应采集状态机(0.3.0 起收回宿主,纯函数便于单测):
 * - 位移 > max(movingThreshold, 两端精度和) → 进入高频(moving 周期),长途旅行保持
 * - 连续 [AdaptiveCfg.stationaryCountRequired] 次位移 < stationaryThreshold → 判定静止,
 *   按 固定点×昼夜 选超低频;无固定点走 normal
 * - 精度差于 accuracyFilterMeters 的新点只更新位置,不切模式
 * - LOW 电量档:静止类周期 ×4(下限 2h);移动周期不动
 * 逻辑源自 plugin-location v4(AdaptiveLocationCollector.kt:115-153),差异:
 * 阈值/周期全部来自服务器下发(经 AppConfig 钳制),状态持久化,新增电量分层。
 */
internal object Adaptive {
    private const val R_EARTH = 6371000.0
    const val NIGHT_START_HOUR = 22   // 22:00-06:00 视为夜间
    const val NIGHT_END_HOUR = 6
    const val LOW_TIER_MULTIPLIER = 4
    const val LOW_TIER_FLOOR_MIN = 120

    fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        // Haversine;入参是经纬度(度),必须先化弧度
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val r1 = Math.toRadians(lat1)
        val r2 = Math.toRadians(lat2)
        return kotlin.math.asin(
            sqrt(sin(dLat / 2).let { it * it } + cos(r1) * cos(r2) * sin(dLon / 2).let { it * it })
        ) * 2 * R_EARTH
    }

    fun isNight(hourOfDay: Int): Boolean = hourOfDay >= NIGHT_START_HOUR || hourOfDay < NIGHT_END_HOUR

    fun fixedPointAt(lat: Double, lon: Double, points: List<FixedPoint>): FixedPoint? =
        points.firstOrNull { distanceMeters(lat, lon, it.lat, it.lon) <= it.radiusMeters }

    /**
     * @param prev 上次状态;lat==null 表示还没有任何定位
     * @param fixLat/fixLon/fixAcc 本次定位;null 表示本次没取到(调用方保持原节奏)
     */
    fun decide(
        prev: AdaptiveSnapshot?,
        fixLat: Double?,
        fixLon: Double?,
        fixAcc: Double?,
        hourOfDay: Int,
        cfg: AdaptiveCfg,
        intervals: IntervalsCfg,
        fixedLocations: List<FixedPoint>,
        tier: PowerTier,
    ): AdaptiveDecision {
        if (fixLat == null || fixLon == null) {
            return AdaptiveDecision(currentInterval(prev, cfg, intervals, fixedLocations, tier), null, "no-fix:keep")
        }
        if (!cfg.enabled) {
            val s = AdaptiveSnapshot(fixLat, fixLon, fixAcc ?: -1.0, 0, false)
            return AdaptiveDecision(scaleIfLow(intervals.normal, tier), s, "adaptive-off:fixed-normal")
        }
        if (prev == null || (prev.lat == 0.0 && prev.lon == 0.0)) {
            val s = AdaptiveSnapshot(fixLat, fixLon, fixAcc ?: -1.0, 0, false)
            return AdaptiveDecision(scaleIfLow(intervals.normal, tier), s, "seed:baseline")
        }

        val acc = fixAcc ?: -1.0
        // 精度过差:只更新位置,模式与计数不动(防止 GPS 漂移把静止打成移动)
        if (acc > cfg.accuracyFilterMeters) {
            val s = prev.copy(lat = fixLat, lon = fixLon, acc = acc)
            return AdaptiveDecision(currentInterval(prev, cfg, intervals, fixedLocations, tier), s, "weak-fix acc=${"%.0f".format(acc)}:keep-mode")
        }

        val dist = distanceMeters(prev.lat, prev.lon, fixLat, fixLon)
        // 移动判定:距离阈值与精度和取大,低精度历史不误触发
        val movingGate = maxOf(cfg.movingThresholdMeters, (if (prev.acc > 0) prev.acc else 0.0) + (if (acc > 0) acc else 0.0))

        if (dist > movingGate) {
            val s = AdaptiveSnapshot(fixLat, fixLon, acc, 0, true)
            return AdaptiveDecision(intervals.moving, s, "moving d=${"%.0f".format(dist)}m")
        }
        if (dist < cfg.stationaryThresholdMeters) {
            val count = prev.stationaryCount + 1
            if (count >= cfg.stationaryCountRequired && prev.highFrequency) {
                // 由动转静:固定点×昼夜选超低频
                val fp = fixedPointAt(fixLat, fixLon, fixedLocations)
                val base = when {
                    fp != null && isNight(hourOfDay) -> intervals.fixedNight
                    fp != null -> intervals.fixedDay
                    else -> intervals.normal
                }
                val s = AdaptiveSnapshot(fixLat, fixLon, acc, count, false)
                return AdaptiveDecision(scaleIfLow(base, tier), s, "stationary->idle${fp?.name?.let { " at[$it]" } ?: ""}")
            }
            val s = prev.copy(lat = fixLat, lon = fixLon, acc = acc, stationaryCount = count)
            // 还没数够 / 本来就静止:维持当前模式
            return AdaptiveDecision(modeInterval(prev, cfg, intervals, fixedLocations, tier, hourOfDay), s, "still d=${"%.0f".format(dist)}m n=$count")
        }
        // 中间地带(不移动也未达静止判据):保持模式与计数,位置更新
        val s = prev.copy(lat = fixLat, lon = fixLon, acc = acc)
        return AdaptiveDecision(modeInterval(prev, cfg, intervals, fixedLocations, tier, hourOfDay), s, "drift d=${"%.0f".format(dist)}m:hold")
    }

    /** 当前状态下的间隔(不消费新定位时用;取上次位置做固定点/昼夜判断) */
    private fun currentInterval(prev: AdaptiveSnapshot?, cfg: AdaptiveCfg, intervals: IntervalsCfg, fixedLocations: List<FixedPoint>, tier: PowerTier): Int {
        if (prev == null) return scaleIfLow(intervals.normal, tier)
        if (!cfg.enabled) return scaleIfLow(intervals.normal, tier)
        return modeInterval(prev, cfg, intervals, fixedLocations, tier, -1)
    }

    private fun modeInterval(prev: AdaptiveSnapshot, cfg: AdaptiveCfg, intervals: IntervalsCfg, fixedLocations: List<FixedPoint>, tier: PowerTier, hourOfDay: Int): Int {
        if (prev.highFrequency) return intervals.moving
        val hour = if (hourOfDay >= 0) hourOfDay else java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        val fp = fixedPointAt(prev.lat, prev.lon, fixedLocations)
        val base = when {
            fp != null && isNight(hour) -> intervals.fixedNight
            fp != null -> intervals.fixedDay
            else -> intervals.normal
        }
        return scaleIfLow(base, tier)
    }

    private fun scaleIfLow(minutes: Int, tier: PowerTier): Int =
        if (tier == PowerTier.LOW) maxOf(minutes * LOW_TIER_MULTIPLIER, LOW_TIER_FLOOR_MIN) else minutes
}
