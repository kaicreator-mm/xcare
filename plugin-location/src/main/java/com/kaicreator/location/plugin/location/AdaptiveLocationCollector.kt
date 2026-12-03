package com.kaicreator.location.plugin.location

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import kotlin.math.*

private val CANDIDATES = listOf(LocationManager.GPS_PROVIDER, FUSED, LocationManager.NETWORK_PROVIDER)
private val COARSE_PROVIDERS = listOf(FUSED, LocationManager.NETWORK_PROVIDER)
private const val FUSED = "fused"
private const val GOOD_ACCURACY_M = 30f
private const val GRACE_MS = 8_000L
private const val STALE_MAX_MS = 30 * 60_000L
private const val FUTURE_TOLERANCE_MS = 5 * 60_000L
// v100(自 v6 移植):粗测先行参数
private const val COARSE_TIMEOUT_MS = 10_000L
private const val COARSE_REUSE_MS = 3 * 60_000L
private const val PREFS_NAME = "loc_collector_v100"

/**
 * 自适应定位采集插件（0.2.0 兼容，不需要升级 APP）：
 * - 插件自己管理调度：通过 HostApi.context 访问 AlarmManager，自己设置下一次采集的闹钟
 * - 移动检测：距离 > 1000 米 → 高频采集（1 分钟）
 * - 静止检测：连续 3 次距离 < 200 米 → 低频采集
 * - 固定点优化：在家/办公室等固定点，夜间超低频（2 小时），白天低频（30 分钟）
 * - 服务器端参数优化：通过 HostApi.settings() 读取服务器下发的参数和固定点配置
 *
 * v100 增量（0.2.0 兼容线专属序列，与主线 v5/v6 版本号永不冲突）：
 * - 粗测先行（移植自 v6）：每轮先用 network/fused（≤10s，不开 GPS）与上轮位置比对，
 *   相近且精度可靠 → 直接记粗点，GPS 零点火；疑似移动/无历史/粗测失败 → 走原有精测全流程
 * - 粗测参考态存插件自有 SharedPreferences（跨进程持久；0.2.0 宿主不传 lastFix，不依赖新键）
 * - 取位失败不再掐断自调度链（v4 缺陷：return 前补挂 normal 周期闹钟）
 */
class AdaptiveLocationCollector : Collector {

    private class State {
        val lock = ReentrantLock()
        val changed: Condition = lock.newCondition()
        var best: Location? = null
        var firstAt = 0L
        var done = false
    }

    // 移动检测状态
    private var lastLat: Double? = null
    private var lastLon: Double? = null
    private var lastAcc: Float? = null
    private var lastTimestamp = 0L
    private var stationaryCount = 0
    private var isHighFrequency = false
    private var receiverRegistered = false

    override fun collect(host: HostApi): List<CollectRecord> {
        val context = host.context
        val settings = host.settings()

        // 首次调用时注册接收器（Android 13+ 必须指定导出标志）
        if (!receiverRegistered) {
            val filter = IntentFilter("com.kaicreator.location.ADAPTIVE_COLLECT")
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(AdaptiveCollectReceiver(), filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(AdaptiveCollectReceiver(), filter)
            }
            receiverRegistered = true
        }

        val location = collectWithCoarse(host, context, settings) ?: run {
            // v100 修复:取位失败也重排闹钟,自调度链不断(v4 原缺陷直接 return)
            val normalFallback = settings?.optJSONObject("intervals")?.optInt("normal", 15) ?: 15
            scheduleNextCollect(context, normalFallback * 60_000L)
            return emptyList()
        }

        // 读取服务器下发的参数
        val adaptiveEnabled = settings?.optJSONObject("adaptive")?.optBoolean("enabled", true) ?: true
        val movingThreshold = settings?.optJSONObject("adaptive")?.optDouble("movingThresholdMeters", 1000.0) ?: 1000.0
        val stationaryThreshold = settings?.optJSONObject("adaptive")?.optDouble("stationaryThresholdMeters", 200.0) ?: 200.0
        val stationaryCountRequired = settings?.optJSONObject("adaptive")?.optInt("stationaryCountRequired", 3) ?: 3
        val intervals = settings?.optJSONObject("intervals")
        val movingInterval = intervals?.optInt("moving", 1) ?: 1
        val fixedLocationDayInterval = intervals?.optInt("fixedLocationDay", 30) ?: 30
        val fixedLocationNightInterval = intervals?.optInt("fixedLocationNight", 120) ?: 120
        val normalInterval = intervals?.optInt("normal", 15) ?: 15

        // 如果服务器关闭了自适应，按固定频率采集
        if (!adaptiveEnabled) {
            val interval = settings?.optInt("intervalMinutes", 15) ?: 15
            scheduleNextCollect(context, interval * 60_000L)
            return listOf(CollectRecord(location.time, locationToJson(location)))
        }

        // 首次启动：默认低频，记录位置
        if (lastLat == null) {
            lastLat = location.latitude
            lastLon = location.longitude
            lastAcc = location.accuracy
            lastTimestamp = location.time
            scheduleNextCollect(context, normalInterval * 60_000L)
            return listOf(CollectRecord(location.time, locationToJson(location)))
        }

        // 定位精度太差（> 200 米），跳过本次判断
        if (location.accuracy > 200 || lastAcc!! > 200) {
            lastLat = location.latitude
            lastLon = location.longitude
            lastAcc = location.accuracy
            lastTimestamp = location.time
            val interval = if (isHighFrequency) movingInterval else normalInterval
            scheduleNextCollect(context, interval * 60_000L)
            return listOf(CollectRecord(location.time, locationToJson(location)))
        }

        // 计算距离
        val distance = distanceMeters(lastLat!!, lastLon!!, location.latitude, location.longitude)
        val accuracyThreshold = maxOf(movingThreshold, (lastAcc!! + location.accuracy).toDouble())

        when {
            // 移动检测：距离 > 阈值，切换到高频
            distance > accuracyThreshold && !isHighFrequency -> {
                isHighFrequency = true
                stationaryCount = 0
                scheduleNextCollect(context, movingInterval * 60_000L)
                host.log("检测到移动（${distance.toInt()}m > ${movingThreshold}m），切换到高频采集")
            }

            // 静止检测：连续 N 次距离 < 阈值，回到低频
            distance < stationaryThreshold && isHighFrequency -> {
                stationaryCount++
                if (stationaryCount >= stationaryCountRequired) {
                    isHighFrequency = false
                    stationaryCount = 0
                    // 根据固定点和时间段决定频率
                    val isFixedLocation = isInFixedLocation(location, settings)
                    val isNight = isNightTime()
                    val interval = when {
                        isFixedLocation && isNight -> fixedLocationNightInterval
                        isFixedLocation && !isNight -> fixedLocationDayInterval
                        else -> normalInterval
                    }
                    scheduleNextCollect(context, interval * 60_000L)
                    host.log("检测到静止，回到低频采集（固定点=$isFixedLocation 夜间=$isNight 间隔=${interval}分钟）")
                } else {
                    scheduleNextCollect(context, movingInterval * 60_000L)  // 继续高频
                }
            }

            // 保持当前模式
            else -> {
                val interval = if (isHighFrequency) movingInterval else normalInterval
                scheduleNextCollect(context, interval * 60_000L)
            }
        }

        // 更新位置
        lastLat = location.latitude
        lastLon = location.longitude
        lastAcc = location.accuracy
        lastTimestamp = location.time

        return listOf(CollectRecord(location.time, locationToJson(location)))
    }

    /**
     * v100 粗测先行(逻辑同主线 v6,判定内联以兼容 0.2.0 宿主——其 settings() 无 coarse 键,
     * 全部走内置默认 gate=200/maxAcc=400):
     * 1) 有历史(插件自存 prefs)→ network/fused 粗测;
     * 2) 粗测可靠且位移 ≤gate → 直接返回粗点(GPS 不启动);粗测不可靠也返回粗点
     *    (交给下方既有的 ">200m 跳过判断" 弱定位分支,同样不白开 GPS);
     * 3) 疑似移动/无历史/无粗测来源 → 走原有 getLocation 精测。
     */
    private fun collectWithCoarse(host: HostApi, context: Context, settings: JSONObject?): Location? {
        val gate = settings?.optDouble("coarseGateMeters", 200.0) ?: 200.0
        val maxAcc = settings?.optDouble("coarseMaxAccMeters", 400.0) ?: 400.0
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastLat = sp.getString("last_lat", null)?.toDoubleOrNull()
        val lastLon = sp.getString("last_lon", null)?.toDoubleOrNull()
        if (lastLat != null && lastLon != null) {
            val net = try {
                quickCoarse(context)
            } catch (e: Exception) {
                host.log("coarse fix failed: $e")
                null
            }
            if (net != null) {
                val acc = if (net.hasAccuracy()) net.accuracy.toDouble() else null
                val dist = distanceMeters(lastLat, lastLon, net.latitude, net.longitude)
                val skip = acc == null || acc > maxAcc || dist <= gate
                if (skip) {
                    saveCoarseState(sp, net)
                    host.log("coarse ${dist.toInt()}m acc=${acc?.toInt() ?: "-"} -> skip GPS")
                    return net
                }
                host.log("coarse ${dist.toInt()}m -> precise GPS")
            }
        }
        val precise = getLocation(context, settings)
        if (precise != null) saveCoarseState(sp, precise)
        return precise
    }

    private fun saveCoarseState(sp: android.content.SharedPreferences, loc: Location) {
        try {
            sp.edit()
                .putString("last_lat", loc.latitude.toString())
                .putString("last_lon", loc.longitude.toString())
                .putLong("last_ts", System.currentTimeMillis())
                .apply()
        } catch (e: Exception) {
            // 状态写失败只影响下一轮粗判,不丢本轮数据
        }
    }

    /** 粗测:较新 network/fused 已知位直接复用,否则起监听等第一个定位,≤10s,不开 GPS */
    private fun quickCoarse(context: Context): Location? {
        val lm = context.getSystemService(LocationManager::class.java) ?: return null
        val now = SystemClock.elapsedRealtime()
        COARSE_PROVIDERS.mapNotNull { p ->
            try { lm.getLastKnownLocation(p) } catch (e: Exception) { null }
        }.filter { it.latitude.isFinite() && it.longitude.isFinite() }
            .minByOrNull { (now * 1_000_000L - it.elapsedRealtimeNanos) / 1_000_000L }
            ?.takeIf { (now * 1_000_000L - it.elapsedRealtimeNanos) / 1_000_000L in 0..COARSE_REUSE_MS }
            ?.let { return it }

        val providers = COARSE_PROVIDERS.filter {
            try { it in lm.allProviders && lm.isProviderEnabled(it) } catch (e: Exception) { false }
        }
        if (providers.isEmpty()) return null
        val state = State()
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                state.lock.withLock {
                    val cur = state.best
                    if (cur == null || location.accuracy < cur.accuracy) state.best = location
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

    /** 插件自己设置下一次采集的闹钟 */
    private fun scheduleNextCollect(context: Context, delayMs: Long) {
        val am = context.getSystemService(AlarmManager::class.java)
        val intent = Intent(context, AdaptiveCollectReceiver::class.java).apply {
            action = "com.kaicreator.location.ADAPTIVE_COLLECT"
        }
        val pi = PendingIntent.getBroadcast(
            context, 1002, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // 非精确闹钟，系统合并唤醒，省电
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + delayMs, pi)
    }

    /** 判断是否在某个固定点范围内 */
    private fun isInFixedLocation(location: Location, settings: JSONObject?): Boolean {
        val fixedLocations = settings?.optJSONArray("fixedLocations") ?: return false
        for (i in 0 until fixedLocations.length()) {
            val fixed = fixedLocations.getJSONObject(i)
            val distance = distanceMeters(
                location.latitude, location.longitude,
                fixed.getDouble("lat"), fixed.getDouble("lon")
            )
            if (distance < fixed.getDouble("radiusMeters")) {
                return true
            }
        }
        return false
    }

    /** 判断是否是夜间（22:00-06:00） */
    private fun isNightTime(): Boolean {
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        return hour >= 22 || hour < 6
    }

    private fun getLocation(context: Context, settings: JSONObject?): Location? {
        val timeoutMs = (settings?.optInt("fixTimeoutSeconds", 45) ?: 45) * 1000L
        val recordIntervalSec = settings?.optInt("recordIntervalMinutes", 10)?.times(60) ?: 600
        val lm = context.getSystemService(LocationManager::class.java) ?: return null
        return try {
            fix(lm, timeoutMs, recordIntervalSec * 1000L / 2)
        } catch (e: Exception) {
            null
        }
    }

    private fun fix(lm: LocationManager, timeoutMs: Long, freshWindowMs: Long): Location? {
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

    private fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).pow(2) + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
        return r * 2 * atan2(sqrt(a), sqrt(1 - a))
    }

    private fun locationToJson(location: Location): JSONObject {
        return JSONObject().apply {
            put("lat", location.latitude)
            put("lon", location.longitude)
            if (location.hasAccuracy()) put("acc", location.accuracy.toDouble()) else put("acc", JSONObject.NULL)
            if (location.hasAltitude()) put("alt", location.altitude) else put("alt", JSONObject.NULL)
            if (location.hasSpeed()) put("spd", location.speed.toDouble()) else put("spd", JSONObject.NULL)
            if (location.hasBearing()) put("brg", location.bearing.toDouble()) else put("brg", JSONObject.NULL)
            put("provider", location.provider ?: JSONObject.NULL)
        }
    }
}

/** 闹钟接收器：插件自己处理采集 */
class AdaptiveCollectReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "com.kaicreator.location.ADAPTIVE_COLLECT") return

        val collector = AdaptiveLocationCollector()
        val host = object : HostApi {
            override val context: Context = context
            override fun settings() = null  // 可以从 Prefs 读取
            override fun log(message: String) {
                android.util.Log.i("AdaptiveCollect", message)
            }
        }

        // 采集位置（会触发移动检测和调度切换）
        collector.collect(host)
    }
}
