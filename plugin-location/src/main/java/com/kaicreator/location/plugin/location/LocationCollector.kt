package com.kaicreator.location.plugin.location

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

private val CANDIDATES = listOf(LocationManager.GPS_PROVIDER, FUSED, LocationManager.NETWORK_PROVIDER)
private const val FUSED = "fused"                     // 有 GMS 的设备上系统会提供这个更省电的融合定位
private const val GOOD_ACCURACY_M = 30f               // GPS 精度到此即收工
private const val GRACE_MS = 8_000L                   // 首个定位后再等这么久,给更准的 GPS 留机会
private const val STALE_MAX_MS = 30 * 60_000L         // 实在没有新定位时,最旧可接受的已知定位
private const val FUTURE_TOLERANCE_MS = 5 * 60_000L   // 定位时间超过“现在 + 这么多”视为不可信

/**
 * 定位采集(阻塞式,宿主在工作线程调用):
 * 1. 已知定位足够新(半个记录周期内) → 直接复用,不唤醒 GPS;
 * 2. 否则同时向 GPS / fused / 网络提供者请求更新。拿到“足够准”的 GPS 定位立即收工,
 *    否则首个定位到达后再等一小会儿,最迟到超时;
 * 3. 始终没拿到 → 退回最旧不超过 30 分钟的已知定位;再没有就不产生记录。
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
        val lm = host.context.getSystemService(LocationManager::class.java) ?: return emptyList()
        val loc = try {
            fix(lm, timeoutMs, recordIntervalSec * 1000L / 2, host)
        } catch (e: Exception) {
            host.log("fix failed: $e")
            null
        } ?: return emptyList()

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
        return listOf(CollectRecord(ts, data))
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
