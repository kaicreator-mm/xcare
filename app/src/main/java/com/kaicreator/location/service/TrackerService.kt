package com.kaicreator.location.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.kaicreator.location.R
import com.kaicreator.location.contract.HostApi
import com.kaicreator.location.core.Adaptive
import com.kaicreator.location.core.AdaptiveSnapshot
import com.kaicreator.location.core.AppConfig
import com.kaicreator.location.core.AppUpdate
import com.kaicreator.location.core.Fmt
import com.kaicreator.location.core.L
import com.kaicreator.location.core.Net
import com.kaicreator.location.core.Perms
import com.kaicreator.location.core.Plan
import com.kaicreator.location.core.PowerSnap
import com.kaicreator.location.core.PowerTier
import com.kaicreator.location.core.Prefs
import com.kaicreator.location.core.Scheduler
import com.kaicreator.location.core.Uploader
import com.kaicreator.location.core.UploadResult
import com.kaicreator.location.work.Schedule
import com.kaicreator.location.data.Db
import com.kaicreator.location.data.StoredRecord
import com.kaicreator.location.data.LocationPoint
import com.kaicreator.location.plugin.PluginManager
import com.kaicreator.location.plugin.PluginRecord
import com.kaicreator.location.ui.MainActivity
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * 采集宿主的前台服务(定位类型)。所有实际工作都排在单线程 [worker] 上串行执行,主线程只做启动和通知。
 *
 * 宿主自己不做任何采集:它负责周期调度、存储、上报、配置、插件加载与回滚、保活;采集逻辑全在插件里。
 *
 * 保活分几层,彼此独立兜底:
 * - 常驻前台服务 + START_STICKY:被杀后系统会在资源允许时自动重启;
 * - 每个记录周期一个精确闹钟(Scheduler):灭屏时按时唤醒,进程死了负责拉起;
 * - 开机/应用升级后由 BootReceiver 重新拉起并重排闹钟;
 * - 采集与上报期间持有部分唤醒锁,保证灭屏下 CPU 不被挂起。
 */
class TrackerService : Service() {

    private lateinit var prefs: Prefs
    private lateinit var db: Db
    private lateinit var pluginManager: PluginManager
    private val worker = Executors.newSingleThreadExecutor()
    private var wakeLock: PowerManager.WakeLock? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private val notifLock = Any()
    private var stopping = false
    private var isForeground = false
    private var motionProbeOn = false
    private var stepSensorManager: SensorManager? = null
    private var mainHandler: android.os.Handler? = null
    private var lastStepTickAt = 0L

    override fun onCreate() {
        super.onCreate()
        L.attach(filesDir)
        prefs = Prefs.get(this)
        db = Db.get(this)
        pluginManager = PluginManager(this, prefs)
        isRunning = true
        // 排在最前面:后面的任务都排在它后面,拿到的都是已初始化的插件管理器
        worker.execute {
            try {
                pluginManager.init()
            } catch (e: Exception) {
                L.w("plugin init failed", e)
            }
        }
        registerNetworkCallback()
        Schedule.syncFloor(this, prefs.trackingEnabled)
        L.i("service created (id=${prefs.deviceId()})")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Perms.hasLocation(this)) {
            // 定位权限已被收回:无法再以定位类型前台运行。收掉闹钟静默退出,等用户重新授权。
            L.w("location permission missing; stopping")
            Scheduler.cancel(this)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!startForegroundSafely()) {
            // 典型原因:没有「始终允许」定位权限,系统不允许开机 / 闹钟拉起的定位前台服务转前台。
            // 留一个慢速重试闹钟:用户之后在系统设置里补上授权,下一个重试点就能自行恢复,不必手动打开应用。
            if (prefs.trackingEnabled) {
                L.w("not eligible to run as location FGS now; will retry in ${RETRY_NOT_ELIGIBLE_MS / 60_000} min")
                Scheduler.scheduleAt(this, System.currentTimeMillis() + RETRY_NOT_ELIGIBLE_MS)
            }
            stopSelf()
            return START_NOT_STICKY
        }
        L.i("onStart action=${intent?.action ?: "sticky-restart"}")
        when (intent?.action) {
            ACTION_STOP -> worker.execute {
                prefs.trackingEnabled = false
                Scheduler.cancel(this)
                Schedule.cancelAll(this)
                setMotionProbe(false)
                L.i("tracking disabled by user")
                stopSelf()
            }

            ACTION_TICK -> worker.execute { tick() }

            ACTION_SAMPLE_NOW -> worker.execute {
                collect(prefs.config, dueOnly = false)
                finishIfIdle()
            }

            ACTION_UPLOAD_NOW -> worker.execute {
                prefs.failCount = 0
                flush(force = true)
                finishIfIdle()
            }

            ACTION_RESCHEDULE -> worker.execute { if (prefs.trackingEnabled) scheduleNext() }

            // ACTION_START,以及进程被杀后系统按 START_STICKY 重启(intent 为 null)
            else -> worker.execute { if (prefs.trackingEnabled) tick() else stopSelf() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        synchronized(notifLock) {
            stopping = true
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        netCallback?.let { cb ->
            try {
                getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb)
            } catch (_: Exception) {
            }
        }
        netCallback = null
        releaseWakeLock()
        setMotionProbe(false)
        worker.shutdown()
        L.i("service destroyed")
        super.onDestroy()
    }

    // ---------- 一个记录周期 ----------

    /** 先排好下一次闹钟(防中途被杀丢周期),再让到期的插件采集、按需上报。 */
    private fun tick() {
        if (!prefs.trackingEnabled) {
            Scheduler.cancel(this)
            stopSelf()
            return
        }
        val tickStart = System.currentTimeMillis()
        scheduleNext()
        try {
            collect(prefs.config, dueOnly = true, tickStart = tickStart)
            flush(force = false)
            purgeOld(prefs.config)
        } catch (e: Exception) {
            L.w("tick failed", e)
        } finally {
            updateNotification()
            scheduleNext()
        }
    }

    /** 是否到了某个插件该采一次的时候。定位以 [tickStart] 为周期起点,避免服务被重复拉起时密集采样。 */
    private fun isDue(name: String, cfg: AppConfig, now: Long): Boolean =
        if (name == LOCATION) Plan.shouldTick(prefs.lastTickAt, effectiveIntervalSec(cfg), now)
        else pluginManager.isDue(name, cfg, now)

    /** 当前模式的有效定位采集间隔(秒):高频=服务器 intervals.moving;静止=idleIntervalMin;自适应关闭回落全局记录周期 */
    private fun effectiveIntervalSec(cfg: AppConfig): Int = when {
        !cfg.adaptive.enabled -> cfg.recordIntervalSec
        prefs.highFrequency -> cfg.intervals.moving * 60
        else -> prefs.idleIntervalMin * 60
    }

    /**
     * 让到期的插件各采一次并落库。[dueOnly]=false 时无视周期全部采一次(手动触发)。
     * 定位插件产出的进位置表,其它插件产出的进通用记录表。
     */
    private fun collect(cfg: AppConfig, dueOnly: Boolean = true, tickStart: Long = System.currentTimeMillis()) {
        if (!pluginManager.isInitialized) return
        acquireWakeLock(cfg.fixTimeoutSec * 1000L + WAKE_MARGIN_MS)
        try {
            for (plugin in pluginManager.plugins()) {
                if (!cfg.pluginEnabled(plugin.name)) continue
                if (dueOnly && !isDue(plugin.name, cfg, tickStart)) continue
                val records = try {
                    pluginManager.collect(plugin, PluginHostApi(plugin.name, cfg))
                } catch (e: Exception) {
                    L.w("plugin ${plugin.name} crashed the host worker", e)
                    emptyList()
                }
                store(plugin.name, records)
                if (plugin.name == LOCATION) {
                    if (dueOnly) prefs.lastTickAt = tickStart
                    if (records.isNotEmpty()) {
                        prefs.lastRecordAt = System.currentTimeMillis()
                        prefs.lastFixFailAt = 0
                        updateAdaptive(cfg, records.last())
                    } else {
                        prefs.lastFixFailAt = System.currentTimeMillis()
                    }
                }
            }
        } finally {
            releaseWakeLock()
        }
    }

    private fun store(pluginName: String, records: List<PluginRecord>) {
        if (records.isEmpty()) return
        if (pluginName == LOCATION) {
            for (r in records) {
                val point = toLocationPoint(r) ?: continue
                db.insertPoint(point)
            }
        } else {
            db.insertRecords(records.map { StoredRecord(it.plugin, it.ts, it.data) })
        }
    }

    /** 定位插件产出的记录转成位置表的结构;字段不对就丢这一条并记日志 */
    private fun toLocationPoint(r: PluginRecord): LocationPoint? = try {
        val d = JSONObject(r.data)
        LocationPoint(
            ts = r.ts,
            lat = d.getDouble("lat"),
            lon = d.getDouble("lon"),
            acc = d.optDoubleOrNull("acc")?.toFloat(),
            alt = d.optDoubleOrNull("alt"),
            spd = d.optDoubleOrNull("spd")?.toFloat(),
            brg = d.optDoubleOrNull("brg")?.toFloat(),
            provider = if (d.isNull("provider")) null else d.optString("provider"),
        )
    } catch (e: JSONException) {
        L.w("location plugin produced an invalid record: $e")
        null
    }

    private fun JSONObject.optDoubleOrNull(key: String): Double? = if (isNull(key)) null else optDouble(key)

    /** 宿主暴露给插件的接口:只给 application context、本插件的设置和日志 */
    private inner class PluginHostApi(private val pluginName: String, private val cfg: AppConfig) : HostApi {
        override val context: Context get() = applicationContext

        override fun settings(): JSONObject? = try {
            JSONObject().apply {
                put("recordIntervalSec", cfg.recordIntervalSec)
                put("fixTimeoutSec", cfg.fixTimeoutSec)
                cfg.plugins[pluginName]?.let { put("plugin", it.toJson()) }
                // location v6 粗测先行:宿主持久化的最近定位 + 服务器 coarse 参数
                if (pluginName == LOCATION && prefs.lastFixTs > 0) {
                    put("lastFix", JSONObject()
                        .put("lat", prefs.lastFixLat)
                        .put("lon", prefs.lastFixLon)
                        .put("acc", prefs.lastFixAcc)
                        .put("ts", prefs.lastFixTs))
                }
                put("coarseGateMeters", cfg.adaptive.coarseGateMeters)
                put("coarseMaxAccMeters", cfg.adaptive.coarseMaxAccMeters)
            }
        } catch (e: JSONException) {
            null
        }

        override fun log(message: String) = L.i("[$pluginName] $message")
    }

    // ---------- 上报 ----------

    /**
     * 把积压的定位与插件记录上报到服务器。[force]=true 无视周期与退避立即发,且没有积压时也发一次空上报
     * (用来校验地址/令牌并拉取最新配置)。任何失败都不丢数据,只记录退避。
     */
    private fun flush(force: Boolean) {
        try {
            val now = System.currentTimeMillis()
            if (!force && !Plan.uploadDue(db.pendingCount() + db.pendingRecordCount(), prefs.nextAttemptAt, now)) return
            if (!Net.online(this)) {
                L.d("flush: offline, data stays local")
                // 有积压就排一个带 CONNECTED 约束的上传 job:即使进程随后被杀,
                // 联网由 JobScheduler 唤醒 UploadWorker——比只靠进程内网络回调更兜底
                if (db.pendingCount() + db.pendingRecordCount() > 0) Schedule.scheduleUpload(applicationContext)
                return
            }
            val cfg = prefs.config
            val uploader = Uploader(prefs.serverUrl, prefs.token)
            // v2 负载:待归并旧设备 ID + 增量日志(游标只随成功前进)
            val legacy = prefs.legacyDeviceIds()
            val (logEntries, logMaxSeq) = if (cfg.logLevel == AppConfig.LOG_OFF) emptyList<L.Entry>() to prefs.logCursor
            else L.readSince(prefs.logCursor, LOG_BUDGET_BYTES, cfg.logLevel)
            acquireWakeLock(WAKE_UPLOAD_MS)
            try {
                var rounds = 0
                var handled = false            // 配置 / 更新 / 插件清单只在第一次成功时处理一次
                var recordsSupported: Boolean? = null
                while (rounds++ < MAX_ROUNDS) {
                    val points = db.pending(BATCH_SIZE)
                    // 老版本服务器不认识插件记录:本轮不再重发,留在本地等服务器升级
                    val records = if (recordsSupported == false) emptyList() else db.pendingRecords(BATCH_SIZE)
                    if (points.isEmpty() && records.isEmpty() && !(force && rounds == 1)) break
                    val logsJson = if (rounds == 1 && logEntries.isNotEmpty()) L.toJsonArray(logEntries) else null
                    when (val res = uploader.report(
                        prefs.deviceId(), deviceName(), points, records, cfg, diagnostics(),
                        if (rounds == 1) legacy else emptyList(), logsJson,
                    )) {
                        is UploadResult.Failure -> {
                            recordFailure(res.message)
                            // 交给 WorkManager 的 CONNECTED 约束通道:联网自动重试,不再依赖下一次 tick
                            Schedule.scheduleUpload(applicationContext)
                            return
                        }
                        is UploadResult.Success -> {
                            val doneAt = System.currentTimeMillis()
                            db.markSynced(points.map { it.ts }, doneAt)
                            recordsSupported = res.recordsAccepted
                            if (res.recordsAccepted && records.isNotEmpty()) db.markRecordsSynced(records, doneAt)
                            prefs.nextAttemptAt = Plan.nextAttemptAfterSuccess(doneAt, res.config?.uploadIntervalSec ?: cfg.uploadIntervalSec)
                            prefs.failCount = 0
                            prefs.lastUploadOkAt = doneAt
                            prefs.lastError = null
                            Schedule.uploadDone(applicationContext)
                            // 服务器确认收到才推进游标(v1 服务器无这些字段,自然跳过)
                            if (logsJson != null && logMaxSeq > prefs.logCursor) {
                                prefs.logCursor = logMaxSeq
                                L.i("logs shipped: ${logEntries.size} (cursor -> $logMaxSeq)")
                            }
                            if (res.mergedDevices.isNotEmpty()) {
                                prefs.ackMergedDevices(res.mergedDevices)
                                L.i("legacy devices merged on server: ${res.mergedDevices}")
                            }
                            L.i("upload ok: points=${points.size} records=${records.size}" +
                                if (records.isNotEmpty() && !res.recordsAccepted) " (server did not accept plugin records; kept local)" else "")
                            if (!handled) {
                                handled = true
                                res.config?.let { if (it != cfg) applyConfig(it) }
                                AppUpdate.onReport(applicationContext, res.app)
                                if (res.plugins.isNotEmpty()) pluginManager.sync(res.plugins, prefs.serverUrl, prefs.token)
                            }
                        }
                    }
                    if (points.isEmpty() && records.isEmpty()) break // 空上报只发一次
                }
            } finally {
                releaseWakeLock()
            }
        } catch (e: Exception) {
            recordFailure(e.toString())
            Schedule.scheduleUpload(applicationContext)
            L.w("flush error", e)
        } finally {
            updateNotification()
        }
    }

    private fun recordFailure(message: String) {
        val failCount = prefs.failCount + 1
        prefs.failCount = failCount
        prefs.nextAttemptAt = Plan.nextAttemptAfterFailure(System.currentTimeMillis(), failCount)
        prefs.lastError = message.take(200)
        L.w("upload failed ($failCount): $message")
    }

    /** 服务器下发了不同的配置:落库并按新周期重排闹钟 */
    private fun applyConfig(new: AppConfig) {
        prefs.config = new
        L.i("config updated: v${new.version} record=${new.recordIntervalSec}s upload=${new.uploadIntervalSec}s " +
            "fix=${new.fixTimeoutSec}s retention=${new.retentionDays}d plugins=${new.plugins}")
        scheduleNext()
    }

    /** 随上报带上的设备诊断:设备不正常时服务器上就能看出原因,不用去读手机上的状态页 */
    private fun diagnostics(): JSONObject? = try {
        val power = PowerSnap.read(this)
        JSONObject().apply {
            put("bgLoc", Perms.hasBackgroundLocation(this@TrackerService))
            put("battExempt", Perms.ignoringBatteryOptimizations(this@TrackerService))
            put("notif", Perms.hasNotifications(this@TrackerService))
            put("phone", Perms.hasPhoneState(this@TrackerService))
            put("nearby", Perms.hasNearbyDevices(this@TrackerService))
            put("activity", Perms.hasActivityRecognition(this@TrackerService))
            put("canInstall", AppUpdate.canInstall(this@TrackerService))
            put("lastTickAt", prefs.lastTickAt)
            put("lastFixFailAt", prefs.lastFixFailAt)
            put("pendingPoints", db.pendingCount())
            put("pendingRecords", db.pendingRecordCount())
            put("plugins", if (pluginManager.isInitialized) pluginManager.diagnostics() else JSONArray())
            // 0.3.0(v2):电量与调度形态
            put("batteryPct", power.pct)
            put("charging", power.charging)
            put("powerSave", power.powerSave)
            put("tier", if (PowerSnap.tier(power) == PowerTier.LOW) "low" else "normal")
            put("highFreq", prefs.highFrequency)
            put("idleDueAt", prefs.idleDueAt)
            put("logsPending", L.readSince(prefs.logCursor, Int.MAX_VALUE, prefs.config.logLevel).first.size)
        }
    } catch (e: JSONException) {
        null
    }

    private fun purgeOld(cfg: AppConfig) {
        val before = if (cfg.retentionDays <= 0) Long.MAX_VALUE else System.currentTimeMillis() - cfg.retentionDays * 86_400_000L
        val n = db.purgeUploaded(before) + db.purgeSyncedRecords(before)
        if (n > 0) L.i("purged $n uploaded records")
    }

    /**
     * 用最新定位跑一遍状态机,落库新状态与周期(0.3.0:自适应从插件收回宿主)。
     * 参数全部来自服务器配置(AppConfig 已钳制);决策与电量档写进持久日志,事故可回查。
     */
    private fun updateAdaptive(cfg: AppConfig, newest: PluginRecord) {
        if (!cfg.adaptive.enabled) {
            prefs.highFrequency = false
            prefs.idleIntervalMin = (cfg.recordIntervalSec / 60).coerceAtLeast(1)
            return
        }
        val fix = try {
            val d = JSONObject(newest.data)
            Triple(d.getDouble("lat"), d.getDouble("lon"), if (d.isNull("acc")) null else d.optDouble("acc"))
        } catch (e: JSONException) {
            L.w("adaptive: cannot parse location record", e)
            return
        }
        val prev = if (prefs.lastFixLat == 0.0 && prefs.lastFixLon == 0.0) null
        else AdaptiveSnapshot(prefs.lastFixLat, prefs.lastFixLon, prefs.lastFixAcc, prefs.stationaryCount, prefs.highFrequency)
        val snap = PowerSnap.read(this)
        val decision = Adaptive.decide(
            prev, fix.first, fix.second, fix.third,
            PowerSnap.hourOfDay(), cfg.adaptive, cfg.intervals, cfg.fixedLocations, PowerSnap.tier(snap),
        )
        decision.snapshot?.let {
            prefs.lastFixLat = it.lat
            prefs.lastFixLon = it.lon
            prefs.lastFixAcc = it.acc
            prefs.lastFixTs = newest.ts
            prefs.stationaryCount = it.stationaryCount
            prefs.highFrequency = it.highFrequency
        }
        if (decision.snapshot?.highFrequency != true) prefs.idleIntervalMin = decision.intervalMin
        L.i("adaptive: ${decision.reason} interval=${decision.intervalMin}min batt=${snap.pct}%${if (snap.charging) "/chg" else ""}${if (snap.low) "/LOW" else ""}")
    }

    /**
     * 排下一次采集,混合双通道:
     * - 高频(移动)或静止周期 <15 分钟(WorkManager 周期法定下限,地板达不到更细节奏):
     *   精确闹钟按周期跑——这是 AlarmManager 的主要用途;
     * - 静止周期 ≥15 分钟:不挂闹钟,由 15 分钟地板到点点火(生产省电形态),
     *   低电档再开计步探针保证"移动优先";
     * 两通道都断时互相兜底(地板拉起死服务,闹钟拉起被清任务)。
     */
    private fun scheduleNext() {
        if (!prefs.trackingEnabled) return
        val now = System.currentTimeMillis()
        val cfg = prefs.config
        val floorSec = FLOOR_PERIOD_SEC
        if (cfg.adaptive.enabled && !prefs.highFrequency && prefs.idleIntervalMin * 60 >= floorSec) {
            Scheduler.cancel(this)
            prefs.idleDueAt = Plan.nextTickAt(prefs.lastTickAt, prefs.idleIntervalMin * 60, now)
            val low = PowerSnap.read(this).low
            setMotionProbe(low)
            L.d("idle scheduled: due in ${(prefs.idleDueAt - now) / 1000}s probe=$low")
        } else {
            prefs.idleDueAt = 0
            setMotionProbe(false)
            val intervalSec = effectiveIntervalSec(cfg)
            Scheduler.scheduleAt(this, Plan.nextTickAt(prefs.lastTickAt, intervalSec, now))
        }
    }

    /**
     * 低电静止期的移动探针:系统计步探测器(TYPE_STEP_DETECTOR,硬件协处理,静止时零事件,
     * 不需要 Google Play Services,无 GMS 的 HONOR/新小米同样可用)。
     * 检到步伐 → 限频后直接排一次 tick(GPS 确认真在移动则进高频;误触发由状态机维持静止)。
     */
    private fun setMotionProbe(on: Boolean) {
        if (on == motionProbeOn) return
        try {
            if (on) {
                val sm = getSystemService(SensorManager::class.java) ?: return
                val sensor = sm.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
                if (sensor == null) {
                    L.i("motion probe unavailable: no step detector sensor")
                    return
                }
                // 低功率档 + 大上报延迟,由系统批量合并唤醒;进程死则监听自然消失
                sm.registerListener(stepListener, sensor, SensorManager.SENSOR_DELAY_NORMAL, MOTION_PROBE_MAX_LATENCY_US, probeHandler())
                stepSensorManager = sm
            } else {
                stepSensorManager?.unregisterListener(stepListener)
                stepSensorManager = null
            }
            motionProbeOn = on
        } catch (e: Exception) {
            L.w("motion probe ${if (on) "on" else "off"} failed", e)
        }
    }

    private fun probeHandler(): android.os.Handler =
        mainHandler ?: android.os.Handler(android.os.Looper.getMainLooper()).also { mainHandler = it }

    private val stepListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val now = System.currentTimeMillis()
            if (now - lastStepTickAt < STEP_TICK_MIN_INTERVAL_MS) return
            if (!prefs.highFrequency) {
                lastStepTickAt = now
                L.i("motion probe: steps detected -> tick now")
                worker.execute { tick() }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
    }

    private fun finishIfIdle() {
        if (!prefs.trackingEnabled) stopSelf()
    }

    private fun deviceName(): String = "${Build.MANUFACTURER} ${Build.MODEL}".trim()

    // ---------- 网络恢复即补传 ----------

    private fun registerNetworkCallback() {
        try {
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    // 换了网络:之前的失败退避清零,马上补传一次
                    worker.execute {
                        if (prefs.failCount > 0) {
                            prefs.failCount = 0
                            prefs.nextAttemptAt = 0
                        }
                        flush(force = false)
                    }
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        worker.execute { flush(force = false) }
                    }
                }
            }
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(cb)
            netCallback = cb
        } catch (e: Exception) {
            L.w("network callback unavailable", e)
        }
    }

    // ---------- 唤醒锁 ----------

    private fun acquireWakeLock(timeoutMs: Long) {
        try {
            val wl = wakeLock ?: getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kaicreator:tracker")
                ?.also {
                    it.setReferenceCounted(false)
                    wakeLock = it
                }
            wl?.acquire(timeoutMs)
        } catch (e: Exception) {
            L.w("wake lock failed", e)
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
    }

    // ---------- 常驻通知 ----------

    private fun notificationText(): String {
        val parts = ArrayList<String>(3)
        val last = prefs.lastRecordAt
        parts.add(if (last > 0) getString(R.string.notif_last_record, Fmt.time(last)) else getString(R.string.notif_idle))
        parts.add("待上报 ${db.pendingCount() + db.pendingRecordCount()} 条")
        prefs.lastError?.let { parts.add(it) }
        return parts.joinToString(" · ")
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = notificationText()
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_location)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(pi)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    /** 服务一启动就必须立刻转前台(系统给 5 秒);失败时让调用方收场 */
    private fun startForegroundSafely(): Boolean {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.notif_channel_name), NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.notif_channel_desc)
            }
        )
        return try {
            val n = buildNotification()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            } else {
                startForeground(NOTIF_ID, n)
            }
            isForeground = true
            true
        } catch (e: Exception) {
            L.w("startForeground failed", e)
            false
        }
    }

    private fun updateNotification() {
        synchronized(notifLock) {
            if (stopping || !isForeground) return
            try {
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
            } catch (e: Exception) {
                L.w("notify failed", e)
            }
        }
    }

    companion object {
        const val ACTION_START = "com.kaicreator.location.START"
        const val ACTION_TICK = "com.kaicreator.location.TICK"
        const val ACTION_STOP = "com.kaicreator.location.STOP"
        const val ACTION_SAMPLE_NOW = "com.kaicreator.location.SAMPLE_NOW"
        const val ACTION_UPLOAD_NOW = "com.kaicreator.location.UPLOAD_NOW"
        const val ACTION_RESCHEDULE = "com.kaicreator.location.RESCHEDULE"

        /** 定位插件的包名:它是主数据,宿主对它的记录格式有专门处理 */
        const val LOCATION = "location"

        private const val CHANNEL_ID = "tracker"
        private const val NOTIF_ID = 1
        private const val BATCH_SIZE = 500
        private const val MAX_ROUNDS = 10
        private const val WAKE_MARGIN_MS = 120_000L
        private const val WAKE_UPLOAD_MS = 180_000L
        private const val RETRY_NOT_ELIGIBLE_MS = 30 * 60_000L
        private const val MOTION_PROBE_MAX_LATENCY_US = 10_000_000       // 计步事件允许系统合并 10s 再送
        private const val STEP_TICK_MIN_INTERVAL_MS = 5 * 60_000L        // 探针触发 tick 的限频,防步数风暴
        const val FLOOR_PERIOD_SEC = 15 * 60                             // 与 Schedule 的 15 分钟地板一致
        private const val LOG_BUDGET_BYTES = 36_000   // 单次上报带的日志上限(服务端还会二次限流)

        /** 进程内标志:服务实例是否存活(UI 自愈用) */
        @Volatile
        var isRunning = false
            private set

        /** 拉起前台服务。失败(系统不允许后台启动等)返回 false,由调用方兜底。 */
        fun start(context: Context, action: String = ACTION_START): Boolean = try {
            context.startForegroundService(Intent(context, TrackerService::class.java).setAction(action))
            true
        } catch (e: Exception) {
            L.w("cannot start service ($action): $e")
            false
        }

        /** 是否具备自启条件:用户已开启记录,且持有定位权限 */
        fun canSelfStart(context: Context): Boolean =
            Prefs.get(context).trackingEnabled && Perms.hasLocation(context)
    }
}
