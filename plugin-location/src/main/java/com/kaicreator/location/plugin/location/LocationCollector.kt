package com.kaicreator.location.plugin.location

import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import com.kaicreator.location.contract.CollectRecord
import com.kaicreator.location.contract.Collector
import com.kaicreator.location.contract.HostApi
import org.json.JSONObject
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

private val CANDIDATES = listOf(LocationManager.GPS_PROVIDER, FUSED, LocationManager.NETWORK_PROVIDER)
private val COARSE_PROVIDERS = listOf(FUSED, LocationManager.NETWORK_PROVIDER)
private const val FUSED = "fused"                     // 有 GMS 的设备上系统会提供这个更省电的融合定位
private const val GOOD_ACCURACY_M = 30f               // GPS 精度到此即收工
private const val GRACE_MS = 8_000L                   // 首个定位后再等这么久,给更准的 GPS 留机会
private const val STALE_MAX_MS = 30 * 60_000L         // 实在没有新定位时,最旧可接受的已知定位
private const val FUTURE_TOLERANCE_MS = 5 * 60_000L   // 定位时间超过“现在 + 这么多”视为不可信
private const val COARSE_TIMEOUT_MS = 10_000L         // 粗测(network/fused)最长等待
private const val COARSE_REUSE_MS = 3 * 60_000L       // 粗测已知位可复用的年龄
private const val STATE_LAST_LAT = "last_lat"
private const val STATE_LAST_LON = "last_lon"
private const val STATE_LAST_TS = "last_ts"

/** 粗测先行判定(纯函数,可单测) */
internal enum class CoarseVerdict { SKIP_GPS, UNRELIABLE_COARSE, NEED_PRECISE, NO_HISTORY }

internal object CoarsePolicy {
    /**
     * - 无历史 → NO_HISTORY(首点必须精确,给服务器学固定点打底)
     * - 粗测缺精度或差于 maxAcc(基站漂移)→ UNRELIABLE_COARSE:记粗点但不叫醒 GPS,
     *   宿主状态机的 accuracyFilter 会把它当弱定位,不会误切模式
     * - 可靠且位移 ≤ gate → SKIP_GPS(省电主路径)
     * - 可靠且位移 > gate → NEED_PRECISE(疑似移动,取精确点判高频)
     */
    fun decide(hasLast: Boolean, distMeters: Double, netAcc: Double?, gate: Double, maxAcc: Double): CoarseVerdict {
        if (!hasLast) return CoarseVerdict.NO_HISTORY
        val acc = netAcc ?: return CoarseVerdict.UNRELIABLE_COARSE
        if (acc > maxAcc) return CoarseVerdict.UNRELIABLE_COARSE
        return if (distMeters <= gate) CoarseVerdict.SKIP_GPS else CoarseVerdict.NEED_PRECISE
    }
}

/**
 * 定位采集 v6(阻塞式,宿主在工作线程调用)——粗测先行省电:
 * 1. 已知定位足够新(半个记录周期内) → 直接复用;
 * 2. 先用 network/fused 粗测(≤10s,不开 GPS):两次粗测位置相近(≤gate 且精度可靠)就记粗点,**跳过 GPS**;
 * 3. 粗测显示疑似移动 / 无历史 / 拿不到粗测 → 走 GPS 精测(GPS+fused+network 同启,现有策略);
 * 4. 历史位置优先取宿主 settings().lastFix(0.3.0 透传,与宿主状态机同源);
 *    宿主没有(0.2.0 兼容线)则用插件自己的 SharedPreferences——跨进程持久,修掉 v4 内存态易失的问题。
 *
 * 记录字段:lat lon acc alt spd brg provider;ts 为定位时刻。
 */
class LocationCollector : Collector {

    private class State {
        val lock = ReentrantLock()
        val changed: Condition = lock.newCondition()
        var best: Location? = null
        var firstAt = 0L     // elapsedRealtime:首个定位到达的时刻,0=还没有
        var done = false
    }

    override fun collect(host: HostApi): List<CollectRecord> {
        val settings = host.settings()
        val timeoutMs = intSetting(settings, "fixTimeoutSec", 45).toLong() * 1000
        val recordIntervalSec = intSetting(settings, "recordIntervalSec", 600)
        val gate = doubleSetting(settings, "coarseGateMeters", 200.0)
        val maxAcc = doubleSetting(settings, "coarseMaxAccMeters", 400.0)
        val lm = host.context.getSystemService(LocationManager::class.java) ?: return emptyList()

        // 层 1:半个记录周期内任意来源的已知定位 → 直接复用(0 唤醒)
        val nowElapsed = SystemClock.elapsedRealtime()
        freshestKnown(lm)?.takeIf { ageMs(it, nowElapsed) in 0..(recordIntervalSec * 1000L / 2) }?.let { known ->
            host.log("reuse fresh known (${known.provider})")
            return listOf(recordOf(known, host))
        }

        // 层 2:粗测先行(network/fused,不开 GPS)
        val last = lastFix(host, settings)
        val net = try {
            quickCoarse(lm)
        } catch (e: Exception) {
            host.log("coarse fix failed: $e")
            null
        }
        if (net != null) {
            val netAcc = if (net.hasAccuracy()) net.accuracy.toDouble() else null
            val dist = last?.let { distanceMeters(it[0], it[1], net.latitude, net.longitude) } ?: 0.0
            when (CoarsePolicy.decide(last != null, dist, netAcc, gate, maxAcc)) {
                CoarseVerdict.SKIP_GPS, CoarseVerdict.UNRELIABLE_COARSE -> {
                    saveFix(host, net)
                    host.log("coarse ${"%.0f".format(dist)}m acc=${netAcc?.toInt() ?: "-"} -> skip GPS")
                    return listOf(recordOf(net, host))
                }
                else -> Unit  // 疑似移动/无历史:落到精测
            }
        }

        // 层 3:GPS 精测(现有策略:三源同启、好 GPS 即收工、8s grace、45s 超时、stale 兜底)
        val loc = try {
            fix(lm, timeoutMs, recordIntervalSec * 1000L / 2, host)
        } catch (e: Exception) {
            host.log("fix failed: $e")
            null
        } ?: return emptyList()
        saveFix(host, loc)
        return listOf(recordOf(loc, host))
    }

    /** 定位 → 上报记录;ts 做时钟异常钳制 */
    private fun recordOf(loc: Location, host: HostApi): CollectRecord {
        val now = System.currentTimeMillis()
        val ts = if (loc.time <= 0 || loc.time > now + FUTURE_TOLERANCE_MS || loc.time < now - STALE_MAX_MS) now else loc.time
        val data = JSONObject().apply {
            put("lat", loc.latitude)
            put("lon", loc.longitude)
            if (loc.hasAccuracy()) put("acc", loc.accuracy.toDouble()) else put("acc", JSONObject.NULL)
            if (loc.hasAltitude()) put("alt", loc.altitude) else put("alt", JSONObject.NULL)
            if (loc.hasSpeed()) put("spd", loc.speed.toDouble()) else put("spd", JSONObject.NULL)
            if (loc.hasBearing()) put("brg", loc.bearing.toDouble()) else put("brg", JSONObject.NULL)
            put("provider", loc.provider ?: JSONObject.NULL)
        }
        host.log("location ${"%.5f".format(loc.latitude)},${"%.5f".format(loc.longitude)} acc=${loc.accuracy} ${loc.provider}")
        return CollectRecord(ts, data)
    }

    /** 参考位置:优先宿主透传(0.3.0 状态机同源),回落插件自身持久 prefs(0.2.0 兼容线) */
    private fun lastFix(host: HostApi, settings: JSONObject?): DoubleArray? {
        settings?.optJSONObject("lastFix")?.let { o ->
            val lat = o.optDouble("lat", Double.NaN)
            val lon = o.optDouble("lon", Double.NaN)
            if (lat.isFinite() && lon.isFinite()) return doubleArrayOf(lat, lon)
        }
        val sp = host.context.getSharedPreferences("loc_collector", Context.MODE_PRIVATE)
        val lat = sp.getString(STATE_LAST_LAT, null)?.toDoubleOrNull() ?: return null
        val lon = sp.getString(STATE_LAST_LON, null)?.toDoubleOrNull() ?: return null
        return doubleArrayOf(lat, lon)
    }

    private fun saveFix(host: HostApi, loc: Location) {
        try {
            host.context.getSharedPreferences("loc_collector", Context.MODE_PRIVATE).edit()
                .putString(STATE_LAST_LAT, loc.latitude.toString())
                .putString(STATE_LAST_LON, loc.longitude.toString())
                .putLong(STATE_LAST_TS, System.currentTimeMillis())
                .apply()
        } catch (e: Exception) {
            host.log("save state failed: $e")
        }
    }

    /** 粗测:较新 network/fused 已知位直接复用,否则起监听等**第一个**定位,≤10s */
    private fun quickCoarse(lm: LocationManager): Location? {
        val now = SystemClock.elapsedRealtime()
        COARSE_PROVIDERS.mapNotNull { p ->
            try { lm.getLastKnownLocation(p) } catch (e: Exception) { null }
        }.filter { it.latitude.isFinite() && it.longitude.isFinite() }
            .minByOrNull { ageMs(it, now) }
            ?.takeIf { ageMs(it, now) in 0..COARSE_REUSE_MS }
            ?.let { return it }

        val providers = COARSE_PROVIDERS.filter { available(lm, it) }
        if (providers.isEmpty()) return null
        val state = State()
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                state.lock.withLock {
                    val cur = state.best
                    if (cur == null || better(location, cur)) state.best = location
                    state.done = true
                    state.changed.signalAll()
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String, status: Int, extras: Bundle) = Unit

            @Deprecated("Deprecated in Java")
            override fun onProviderEnabled(provider: String) = Unit

            @Deprecated("Deprecated in Java")
            override fun onProviderDisabled(provider: String) = Unit
        }
        try {
            for (p in providers) lm.requestLocationUpdates(p, 0L, 0f, listener, Looper.getMainLooper())
            state.lock.withLock {
                val deadline = SystemClock.elapsedRealtime() + COARSE_TIMEOUT_MS
                while (!state.done) {
                    val wait = deadline - SystemClock.elapsedRealtime()
                    if (wait <= 0) break
                    try {
                        state.changed.awaitNanos(wait * 1_000_000L)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
                return state.best
            }
        } catch (e: Exception) {
            return null
        } finally {
            try { lm.removeUpdates(listener) } catch (_: Exception) {}
        }
    }

    private fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val r1 = Math.toRadians(lat1)
        val r2 = Math.toRadians(lat2)
        return asin(sqrt(sin(dLat / 2).let { it * it } + cos(r1) * cos(r2) * sin(dLon / 2).let { it * it })) * 2 * 6371000.0
    }

    private fun doubleSetting(settings: JSONObject?, key: String, default: Double): Double = try {
        if (settings != null && settings.has(key)) settings.getDouble(key) else default
    } catch (e: Exception) {
        default
    }

    private fun intSetting(settings: JSONObject?, key: String, default: Int): Int = try {
        if (settings != null && settings.has(key)) settings.getInt(key) else default
    } catch (e: Exception) {
        default
    }

    private fun fix(lm: LocationManager, timeoutMs: Long, freshWindowMs: Long, host: HostApi): Location? {
        val start = SystemClock.elapsedRealtime()
        freshestKnown(lm)?.let { known ->
            val age = ageMs(known, start)
            if (age in 0..freshWindowMs) return known
        }
        val providers = CANDIDATES.filter { available(lm, it) }
        if (providers.isEmpty()) return staleKnown(lm, start)

        val state = State()
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                state.lock.withLock {
                    val cur = state.best
                    if (cur == null || better(location, cur)) state.best = location
                    if (state.firstAt == 0L) state.firstAt = SystemClock.elapsedRealtime()
                    if (isGoodGps(location)) state.done = true
                    state.changed.signalAll()
                }
            }

            // 26-29 的系统上这几个仍是接口的抽象方法,不实现会在运行时抛 AbstractMethodError
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String, status: Int, extras: Bundle) = Unit

            @Deprecated("Deprecated in Java")
            override fun onProviderEnabled(provider: String) = Unit

            @Deprecated("Deprecated in Java")
            override fun onProviderDisabled(provider: String) = Unit
        }
        try {
            for (p in providers) lm.requestLocationUpdates(p, 0L, 0f, listener, Looper.getMainLooper())
        } catch (e: Exception) {
            host.log("requestLocationUpdates failed: $e")
            return staleKnown(lm, start)
        }
        try {
            state.lock.withLock {
                val deadline = start + timeoutMs
                while (!state.done) {
                    val now = SystemClock.elapsedRealtime()
                    val until = if (state.firstAt == 0L) deadline else minOf(deadline, state.firstAt + GRACE_MS)
                    val waitMs = until - now
                    if (waitMs <= 0) break
                    try {
                        state.changed.awaitNanos(waitMs * 1_000_000L)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
                return state.best ?: staleKnown(lm, SystemClock.elapsedRealtime())
            }
        } finally {
            try {
                lm.removeUpdates(listener)
            } catch (_: Exception) {
            }
        }
    }

    private fun available(lm: LocationManager, provider: String): Boolean = try {
        provider in lm.allProviders && lm.isProviderEnabled(provider)
    } catch (e: Exception) {
        false
    }

    /** 各提供者里最新的已知定位(按单调时钟算年龄,不受改系统时间影响) */
    private fun freshestKnown(lm: LocationManager): Location? {
        val now = SystemClock.elapsedRealtime()
        return CANDIDATES.mapNotNull { p ->
            try {
                lm.getLastKnownLocation(p)
            } catch (e: Exception) {
                null
            }
        }.filter { it.latitude.isFinite() && it.longitude.isFinite() }.minByOrNull { ageMs(it, now) }
    }

    private fun staleKnown(lm: LocationManager, nowElapsed: Long): Location? =
        freshestKnown(lm)?.takeIf { ageMs(it, nowElapsed) in 0..STALE_MAX_MS }

    private fun ageMs(loc: Location, nowElapsed: Long): Long =
        (nowElapsed * 1_000_000L - loc.elapsedRealtimeNanos) / 1_000_000L

    private fun better(a: Location, b: Location): Boolean {
        val accA = if (a.hasAccuracy()) a.accuracy.toDouble() else Double.MAX_VALUE
        val accB = if (b.hasAccuracy()) b.accuracy.toDouble() else Double.MAX_VALUE
        return if (accA != accB) accA < accB else a.time > b.time
    }

    private fun isGoodGps(loc: Location): Boolean =
        loc.provider == LocationManager.GPS_PROVIDER && loc.hasAccuracy() && loc.accuracy <= GOOD_ACCURACY_M
}
