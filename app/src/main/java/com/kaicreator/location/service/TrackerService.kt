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
import com.kaicreator.location.core.AppConfig
import com.kaicreator.location.core.Fmt
import com.kaicreator.location.core.L
import com.kaicreator.location.core.Perms
import com.kaicreator.location.core.Plan
import com.kaicreator.location.core.CollectionCoordinator
import com.kaicreator.location.core.ProcessExitDiagnostics
import com.kaicreator.location.core.SyncCoordinator
import com.kaicreator.location.core.SyncOutcome
import com.kaicreator.location.core.PowerSnap
import com.kaicreator.location.core.Prefs
import com.kaicreator.location.core.Scheduler
import com.kaicreator.location.work.Schedule
import com.kaicreator.location.data.Db
import com.kaicreator.location.plugin.PluginManager
import com.kaicreator.location.ui.MainActivity
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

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
    private lateinit var collection: CollectionCoordinator
    private val worker = Executors.newSingleThreadExecutor()
    private var wakeLock: PowerManager.WakeLock? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private val notifLock = Any()
    @Volatile private var stopping = false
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
        collection = CollectionCoordinator(
            applicationContext,
            prefs,
            db,
            pluginManager,
            { !stopping && prefs.trackingEnabled && !prefs.userStopped && Perms.hasLocation(this) },
            ::acquireWakeLock,
            ::releaseWakeLock,
        )
        ProcessExitDiagnostics.capture(this, prefs)
        prefs.lastServiceStartAt = System.currentTimeMillis()
        prefs.lastServiceHeartbeatAt = prefs.lastServiceStartAt
        prefs.lastStartFailure = null
        isRunning = true
        // 排在最前面:后面的任务都排在它后面,拿到的都是已初始化的插件管理器
        enqueueWorker {
            try {
                pluginManager.init()
            } catch (e: Exception) {
                L.w("plugin init failed", e)
            }
        }
        registerNetworkCallback()
        Schedule.syncFloor(this, prefs.trackingEnabled)
        L.i("service created")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** 所有 Service 工作都经过一个可关闭入口；销毁后拒绝新任务并丢弃排队任务。 */
    private fun enqueueWorker(block: () -> Unit) {
        if (stopping) return
        try {
            worker.execute {
                if (!stopping) block()
            }
        } catch (_: RejectedExecutionException) {
            L.d("service worker rejected task after teardown")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!prefs.trackingEnabled || prefs.userStopped) {
            L.i("user stop recorded; refusing automatic service restart")
            Scheduler.cancel(this)
            Schedule.cancelAll(this)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!Perms.hasLocation(this)) {
            // 定位权限已被收回:无法再以定位类型前台运行。收掉闹钟静默退出,等用户重新授权。
            L.w("location permission missing; stopping")
            prefs.lastStartFailure = "location_permission_missing"
            prefs.trackingEnabled = false
            Schedule.cancelAll(this)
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
        prefs.lastServiceHeartbeatAt = System.currentTimeMillis()
        L.i("onStart action=${intent?.action ?: "sticky-restart"}")
        when (intent?.action) {
            ACTION_STOP -> enqueueWorker {
                prefs.userStopped = true
                prefs.trackingEnabled = false
                Scheduler.cancel(this)
                Schedule.cancelAll(this)
                setMotionProbe(false)
                L.i("tracking disabled by user")
                stopSelf()
            }

            ACTION_TICK -> enqueueWorker { tick() }

            ACTION_SAMPLE_NOW -> enqueueWorker {
                collection.collect(prefs.config, dueOnly = false)
                finishIfIdle()
            }

            ACTION_UPLOAD_NOW -> enqueueWorker {
                prefs.failCount = 0
                flush(force = true)
                finishIfIdle()
            }

            ACTION_RESCHEDULE -> enqueueWorker { if (prefs.trackingEnabled) scheduleNext() }

            // ACTION_START,以及进程被杀后系统按 START_STICKY 重启(intent 为 null)
            else -> enqueueWorker { if (prefs.trackingEnabled) tick() else stopSelf() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopping = true
        isRunning = false
        isForegroundActive = false
        synchronized(notifLock) {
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
        worker.shutdownNow()
        L.i("service destroyed")
        super.onDestroy()
    }

    // ---------- 一个记录周期 ----------

    /** 先排好下一次闹钟(防中途被杀丢周期),再让到期的插件采集、按需上报。 */
    private fun tick() {
        if (stopping) return
        if (!prefs.trackingEnabled) {
            Scheduler.cancel(this)
            stopSelf()
            return
        }
        val tickStart = System.currentTimeMillis()
        prefs.lastServiceHeartbeatAt = tickStart
        scheduleNext()
        try {
            collection.collect(prefs.config, dueOnly = true, tickStart = tickStart)
            if (stopping) return
            flush(force = false)
            if (stopping) return
            collection.purgeOld(prefs.config)
        } catch (e: Exception) {
            L.w("tick failed", e)
        } finally {
            if (!stopping) {
                updateNotification()
                scheduleNext()
            }
        }
    }

    // ---------- 上报 ----------

    /**
     * 把积压的定位与插件记录上报到服务器。[force]=true 无视周期与退避立即发,且没有积压时也发一次空上报
     * (用来校验地址/令牌并拉取最新配置)。任何失败都不丢数据,只记录退避。
     */
    private fun flush(force: Boolean) {
        if (stopping || !prefs.trackingEnabled || prefs.userStopped || !Perms.hasLocation(this)) return
        try {
            acquireWakeLock(WAKE_UPLOAD_MS)
            when (SyncCoordinator.run(
                context = this,
                force = force,
                applyControlPlane = true,
                pluginManager = pluginManager,
                onConfigApplied = { applyConfig(it) },
                shouldContinue = { !stopping && prefs.trackingEnabled && !prefs.userStopped && Perms.hasLocation(this) },
                maxRounds = 2,
            )) {
                SyncOutcome.SUCCESS -> {
                    // 10 轮批次上限或旧协议缺少可选 ACK 时，仍可能有本地积压；交给独立 Worker/地板周期继续处理。
                    if (prefs.trackingEnabled && !prefs.userStopped &&
                        SyncCoordinator.hasPending(applicationContext)
                    ) {
                        Schedule.scheduleUpload(applicationContext)
                    } else {
                        Schedule.uploadDone(applicationContext)
                    }
                }
                SyncOutcome.OFFLINE, SyncOutcome.RETRY -> {
                    if (prefs.trackingEnabled && !prefs.userStopped &&
                        SyncCoordinator.hasPending(applicationContext)
                    ) {
                        val delayMs = (prefs.nextAttemptAt - System.currentTimeMillis()).coerceAtLeast(0L)
                        Schedule.scheduleUpload(applicationContext, delayMs)
                    }
                }
                SyncOutcome.BUSY -> L.d("sync busy; another path owns the upload gate")
                SyncOutcome.NO_WORK -> Unit
            }
        } finally {
            releaseWakeLock()
            if (!stopping) updateNotification()
        }
    }

    private fun applyConfig(new: AppConfig) {
        if (stopping) return
        prefs.config = new
        L.i("config updated: v${new.version} record=${new.recordIntervalSec}s upload=${new.uploadIntervalSec}s " +
            "fix=${new.fixTimeoutSec}s retention=${new.retentionDays}d plugins=${new.plugins}")
        scheduleNext()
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
        if (stopping || !prefs.trackingEnabled) return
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
            val intervalSec = collection.effectiveIntervalSec(cfg)
            Scheduler.scheduleAt(this, Plan.nextTickAt(prefs.lastTickAt, intervalSec, now))
        }
    }

    /**
     * 低电静止期的移动探针:系统计步探测器(TYPE_STEP_DETECTOR,硬件协处理,静止时零事件,
     * 不需要 Google Play Services,无 GMS 的 HONOR/新小米同样可用)。
     * 检到步伐 → 限频后直接排一次 tick(GPS 确认真在移动则进高频;误触发由状态机维持静止)。
     */
    private fun setMotionProbe(on: Boolean) {
        if (stopping && on) return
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
                enqueueWorker { tick() }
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
                    enqueueWorker {
                        if (prefs.failCount > 0) {
                            prefs.failCount = 0
                            prefs.nextAttemptAt = 0
                        }
                        flush(force = false)
                    }
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        enqueueWorker { flush(force = false) }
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
        if (stopping) return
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
            isForegroundActive = true
            prefs.lastStartFailure = null
            prefs.lastServiceHeartbeatAt = System.currentTimeMillis()
            true
        } catch (e: Exception) {
            prefs.lastStartFailure = "foreground_start_failed:${e.javaClass.simpleName}: ${e.message}".take(160)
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
        private const val WAKE_UPLOAD_MS = 180_000L
        private const val RETRY_NOT_ELIGIBLE_MS = 30 * 60_000L
        private const val MOTION_PROBE_MAX_LATENCY_US = 10_000_000       // 计步事件允许系统合并 10s 再送
        private const val STEP_TICK_MIN_INTERVAL_MS = 5 * 60_000L        // 探针触发 tick 的限频,防步数风暴
        const val FLOOR_PERIOD_SEC = 15 * 60                             // 与 Schedule 的 15 分钟地板一致

        /** 进程内标志:服务实例是否存活(UI 自愈用) */
        @Volatile
        var isRunning = false
            private set

        @Volatile
        var isForegroundActive = false
            private set

        /** 拉起前台服务。失败(系统不允许后台启动等)返回 false,由调用方兜底。 */
        fun start(context: Context, action: String = ACTION_START): Boolean = try {
            context.startForegroundService(Intent(context, TrackerService::class.java).setAction(action))
            true
        } catch (e: Exception) {
            runCatching {
                Prefs.get(context.applicationContext).lastStartFailure =
                    "service_start_rejected:${e.javaClass.simpleName}: ${e.message}".take(160)
            }
            L.w("cannot start service ($action): $e")
            false
        }

        /** 是否具备自启条件:用户已开启记录,且持有定位权限 */
        fun canSelfStart(context: Context): Boolean {
            val prefs = Prefs.get(context)
            ProcessExitDiagnostics.capture(context, prefs)
            return prefs.trackingEnabled && !prefs.userStopped && Perms.hasLocation(context)
        }
    }
}
