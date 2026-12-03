package com.kaicreator.location.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.AlarmManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import com.kaicreator.location.BuildConfig
import com.kaicreator.location.R
import com.kaicreator.location.core.AppConfig
import com.kaicreator.location.core.AppUpdate
import com.kaicreator.location.core.Fmt
import com.kaicreator.location.core.L
import com.kaicreator.location.core.Perms
import com.kaicreator.location.core.ProcessExitDiagnostics
import com.kaicreator.location.core.RuntimeDiagnostics
import com.kaicreator.location.core.RuntimeStatus
import com.kaicreator.location.core.PluginState
import com.kaicreator.location.core.Prefs
import com.kaicreator.location.core.Scheduler
import com.kaicreator.location.core.UpdateInfo
import com.kaicreator.location.data.Db
import com.kaicreator.location.data.LocationPoint
import com.kaicreator.location.data.StoredPoint
import com.kaicreator.location.service.TrackerService
import java.util.concurrent.Executors

/**
 * 唯一的界面:首次设置(授权)与状态查看。只读库不在主线程做。
 * 这里不参与采集,关掉界面不影响任何功能。
 */
class MainActivity : Activity() {

    private data class Snap(
        val enabled: Boolean,
        val running: Boolean,
        val runtimeStatus: RuntimeStatus,
        val lastExitReason: String?,
        val lastStartFailure: String?,
        val hasLocation: Boolean,
        val hasBackgroundLocation: Boolean,
        val hasNotif: Boolean,
        val batteryExempt: Boolean,
        val canExact: Boolean,
        /** 采集插件依赖的运行时权限:电话状态 / 附近设备 / 身体活动 */
        val collectorPerms: Map<String, Boolean>,
        val cfg: AppConfig,
        val serverUrl: String,
        val lastPoint: LocationPoint?,
        val lastFixFailAt: Long,
        val pendingPoints: Long,
        val pendingRecords: Long,
        val lastUploadOkAt: Long,
        val failCount: Int,
        val nextAttemptAt: Long,
        val lastError: String?,
        val recent: List<StoredPoint>,
        val pluginStates: Map<String, PluginState>,
        val pendingUpdate: UpdateInfo?,
        val canInstall: Boolean,
    )

    private lateinit var prefs: Prefs
    private lateinit var db: Db
    private lateinit var statusView: TextView
    private lateinit var recentView: TextView
    private lateinit var btnEnable: Button
    private lateinit var btnDisable: Button
    private lateinit var btnSampleNow: Button
    private lateinit var btnUploadNow: Button
    private lateinit var btnNotif: Button
    private lateinit var btnBattery: Button
    private lateinit var btnBackground: Button
    private lateinit var btnPerms: Button
    private lateinit var btnUpdate: Button
    private lateinit var editUrl: EditText
    private lateinit var editToken: EditText

    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private var pendingRender: Runnable? = null
    private var deviceId = ""

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, REFRESH_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        L.attach(filesDir)
        prefs = Prefs.get(this)
        db = Db.get(this)
        ProcessExitDiagnostics.capture(this, prefs)

        statusView = findViewById(R.id.status)
        recentView = findViewById(R.id.recent)
        btnEnable = findViewById(R.id.btn_enable)
        btnDisable = findViewById(R.id.btn_disable)
        btnSampleNow = findViewById(R.id.btn_sample_now)
        btnUploadNow = findViewById(R.id.btn_upload_now)
        btnNotif = findViewById(R.id.btn_notif)
        btnBattery = findViewById(R.id.btn_battery)
        btnBackground = findViewById(R.id.btn_background)
        btnPerms = findViewById(R.id.btn_perms)
        btnUpdate = findViewById(R.id.btn_update)
        editUrl = findViewById(R.id.edit_url)
        editToken = findViewById(R.id.edit_token)

        editUrl.setText(prefs.serverUrl)
        editToken.setText(prefs.token)

        btnEnable.setOnClickListener { requestPermissions(Perms.runtimePermissions(), REQ_RUNTIME) }
        btnDisable.setOnClickListener { disableTracking() }
        btnSampleNow.setOnClickListener {
            if (!prefs.trackingEnabled) toast(R.string.toast_need_enable)
            else if (!Perms.hasLocation(this)) toast(R.string.toast_need_location)
            else TrackerService.start(this, TrackerService.ACTION_SAMPLE_NOW)
        }
        btnUploadNow.setOnClickListener {
            if (Perms.hasLocation(this)) TrackerService.start(this, TrackerService.ACTION_UPLOAD_NOW)
            else toast(R.string.toast_need_location)
        }
        btnNotif.setOnClickListener {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
        btnBattery.setOnClickListener { promptBatteryOptimization() }
        btnBackground.setOnClickListener { promptBackgroundLocation() }
        btnPerms.setOnClickListener { requestPermissions(missingCollectorPerms(), REQ_PERMS) }
        btnUpdate.setOnClickListener { installPendingUpdate() }
        findViewById<Button>(R.id.btn_save).setOnClickListener { saveSettings() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        isResumed = true
        // 回到前台时自愈:已开启采集但服务没在跑(被厂商清理等)就再拉起来
        if (prefs.trackingEnabled && !prefs.userStopped && Perms.hasLocation(this) && !TrackerService.isRunning) {
            TrackerService.start(this, TrackerService.ACTION_START)
        }
        // 从“更新已就绪”的通知点进来:直接进入安装
        if (intent.getBooleanExtra(AppUpdate.EXTRA_INSTALL_UPDATE, false)) {
            intent.removeExtra(AppUpdate.EXTRA_INSTALL_UPDATE)
            btnUpdate.post { installPendingUpdate() }
        }
        ui.post(ticker)
    }

    override fun onPause() {
        isResumed = false
        ui.removeCallbacks(ticker)
        pendingRender?.let { ui.removeCallbacks(it) }
        super.onPause()
    }

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }

    // ---------- 状态刷新 ----------

    private fun refresh() {
        if (isDestroyed) return
        io.execute {
            val s = snapshot()
            val r = Runnable { if (!isDestroyed && !isFinishing) render(s) }
            pendingRender?.let { ui.removeCallbacks(it) }
            pendingRender = r
            ui.post(r)
        }
    }

    private fun collectorPerms(): Map<String, Boolean> = linkedMapOf(
        "电话状态" to Perms.hasPhoneState(this),
        "附近设备" to Perms.hasNearbyDevices(this),
        "身体活动" to Perms.hasActivityRecognition(this),
    )

    private fun missingCollectorPerms(): Array<String> = buildList {
        if (!Perms.hasPhoneState(this@MainActivity)) add(Manifest.permission.READ_PHONE_STATE)
        if (!Perms.hasNearbyDevices(this@MainActivity)) add(Manifest.permission.NEARBY_WIFI_DEVICES)
        if (!Perms.hasActivityRecognition(this@MainActivity)) add(Manifest.permission.ACTIVITY_RECOGNITION)
    }.toTypedArray()

    private fun snapshot(): Snap {
        val am = getSystemService(AlarmManager::class.java)
        val pending = prefs.pendingUpdate
        return Snap(
            enabled = prefs.trackingEnabled,
            running = TrackerService.isRunning && TrackerService.isForegroundActive,
            runtimeStatus = RuntimeDiagnostics.status(this, prefs),
            lastExitReason = prefs.lastExitReason,
            lastStartFailure = prefs.lastStartFailure,
            hasLocation = Perms.hasLocation(this),
            hasBackgroundLocation = Perms.hasBackgroundLocation(this),
            hasNotif = Perms.hasNotifications(this),
            batteryExempt = Perms.ignoringBatteryOptimizations(this),
            canExact = am == null || Scheduler.canExact(am),
            collectorPerms = collectorPerms(),
            cfg = prefs.config,
            serverUrl = prefs.serverUrl,
            lastPoint = db.lastPoint(),
            lastFixFailAt = prefs.lastFixFailAt,
            pendingPoints = db.pendingCount(),
            pendingRecords = db.pendingRecordCount(),
            lastUploadOkAt = prefs.lastUploadOkAt,
            failCount = prefs.failCount,
            nextAttemptAt = prefs.nextAttemptAt,
            lastError = prefs.lastError,
            recent = db.recent(RECENT_ROWS),
            pluginStates = prefs.pluginStates(),
            pendingUpdate = pending?.takeIf { it.versionCode > BuildConfig.VERSION_CODE },
            canInstall = AppUpdate.canInstall(this),
        ).also { deviceId = prefs.deviceId() }
    }

    private fun render(s: Snap) {
        val sb = StringBuilder()
        sb.append(getString(if (s.running) R.string.status_service_on else R.string.status_service_off))
            .append(" · 运行状态：").append(s.runtimeStatus.label).append('\n')
        s.lastStartFailure?.let { sb.append("最近启动失败：").append(it).append('\n') }
        s.lastExitReason?.let { sb.append("最近进程退出原因：").append(it).append('\n') }
        sb.append(getString(R.string.status_version, BuildConfig.VERSION_NAME)).append('\n')
        sb.append("设备 ID：").append(deviceId).append('\n')
        sb.append("上报地址：").append(s.serverUrl).append('\n')
        sb.append("配置 v").append(s.cfg.version)
            .append("：记录每 ").append(Fmt.duration(s.cfg.recordIntervalSec))
            .append(" / 上报每 ").append(Fmt.duration(s.cfg.uploadIntervalSec))
            .append(" / 定位超时 ").append(s.cfg.fixTimeoutSec).append(" 秒")
            .append(" / 本地保留 ").append(if (s.cfg.retentionDays == 0) "0 天(上报后即删)" else "${s.cfg.retentionDays} 天")
            .append('\n')
        val p = s.lastPoint
        if (p == null) {
            sb.append("最近定位：无")
        } else {
            sb.append("最近定位：").append(Fmt.time(p.ts))
                .append("  ").append(Fmt.coord(p.lat)).append(',').append(Fmt.coord(p.lon))
                .append("  ±").append(p.acc?.toInt() ?: "?").append("m  ").append(p.provider)
        }
        if (s.lastFixFailAt > (p?.ts ?: 0L)) {
            // 最近一次定位采集失败且之后没再成功:多半是系统定位总开关关着
            sb.append("\n最近一次取位失败：").append(Fmt.time(s.lastFixFailAt)).append("（请确认系统的定位开关已打开）")
        }
        sb.append('\n')
        sb.append("待上报：").append(s.pendingPoints + s.pendingRecords).append(" 条（定位 ").append(s.pendingPoints)
            .append(" / 其它插件 ").append(s.pendingRecords).append("）\n")
        sb.append("上报：最近成功 ").append(Fmt.time(s.lastUploadOkAt))
            .append(" · 连续失败 ").append(s.failCount).append(" 次")
            .append(" · 下次尝试 ").append(Fmt.time(s.nextAttemptAt)).append('\n')
        s.lastError?.let { sb.append("最近错误：").append(it).append('\n') }

        sb.append(getString(R.string.status_plugins_title))
        if (s.pluginStates.isEmpty()) sb.append("（尚未加载，开启采集后自动装入内置插件）")
        sb.append('\n')
        for ((name, st) in s.pluginStates.toSortedMap()) {
            sb.append("  ").append(getString(R.string.status_plugin_line, name, st.version, Fmt.time(st.lastRunAt)))
            if (st.disabled) sb.append("  已停用")
            sb.append('\n')
            st.lastError?.let { sb.append(getString(R.string.status_plugin_error, "错误", it)).append('\n') }
        }

        s.pendingUpdate?.let {
            sb.append(getString(R.string.status_version_pending, it.versionName)).append("  ")
            sb.append(if (s.canInstall) "（点下方按钮安装）" else "（需先允许“安装未知应用”）").append('\n')
        }

        sb.append("权限与环境：定位 ").append(ok(s.hasLocation))
            .append(" · 始终允许定位 ").append(ok(s.hasBackgroundLocation))
        for ((name, granted) in s.collectorPerms) sb.append(" · ").append(name).append(' ').append(ok(granted))
        sb.append(" · 通知 ").append(ok(s.hasNotif))
            .append(" · 精确闹钟 ").append(ok(s.canExact))
            .append(" · 电池优化豁免 ").append(ok(s.batteryExempt))
        if (!s.hasBackgroundLocation) sb.append('\n').append(getString(R.string.warn_no_background))
        statusView.text = sb

        btnEnable.visibility = if (s.enabled) View.GONE else View.VISIBLE
        btnDisable.visibility = if (s.enabled) View.VISIBLE else View.GONE
        btnBackground.visibility = if (s.hasLocation && !s.hasBackgroundLocation) View.VISIBLE else View.GONE
        btnPerms.visibility = if (s.collectorPerms.values.any { !it }) View.VISIBLE else View.GONE
        btnNotif.visibility = if (s.hasNotif) View.GONE else View.VISIBLE
        btnBattery.visibility = if (s.batteryExempt) View.GONE else View.VISIBLE
        btnUpdate.visibility = if (s.pendingUpdate != null) View.VISIBLE else View.GONE
        s.pendingUpdate?.let { btnUpdate.text = getString(R.string.btn_install_update, it.versionName) }

        recentView.text = s.recent.joinToString("\n") { r -> describePoint(r.point) + "  " + if (r.synced) "已上报" else "待上报" }
    }

    private fun describePoint(q: LocationPoint): String =
        "${Fmt.time(q.ts)}  ${Fmt.coord(q.lat)},${Fmt.coord(q.lon)}  ±${q.acc?.toInt() ?: "?"}m  ${q.provider}"

    private fun ok(value: Boolean): String = if (value) "✓" else "✗"

    // ---------- 开关、权限与首次引导 ----------

    private fun enableTracking() {
        prefs.trackingEnabled = true
        TrackerService.start(this, TrackerService.ACTION_START)
        com.kaicreator.location.work.Schedule.syncFloor(this, true)
        // 先说明要做哪几步,再逐个弹系统界面;都已就绪则什么都不弹
        if (setupPending()) {
            AlertDialog.Builder(this)
                .setTitle(R.string.setup_title)
                .setMessage(R.string.setup_body)
                .setPositiveButton(R.string.setup_go) { _, _ -> nextSetupStep() }
                .setNegativeButton(R.string.setup_later, null)
                .show()
        }
    }

    private fun setupPending(): Boolean =
        !Perms.hasBackgroundLocation(this) || !Perms.hasNotifications(this) || !Perms.ignoringBatteryOptimizations(this)

    /** 按 后台定位 → 通知 → 电池优化 的顺序推进,跳过已完成的 */
    private fun nextSetupStep() {
        when {
            Perms.hasLocation(this) && !Perms.hasBackgroundLocation(this) -> promptBackgroundLocation()
            !Perms.hasNotifications(this) ->
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            !Perms.ignoringBatteryOptimizations(this) -> promptBatteryOptimization()
        }
    }

    /** 「始终允许」定位:Android 11 起必须在已授予“使用期间”定位之后单独申请,系统会跳到设置页 */
    private fun promptBackgroundLocation() {
        if (Perms.hasBackgroundLocation(this)) return
        requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), REQ_BACKGROUND_LOCATION)
    }

    private fun disableTracking() {
        prefs.userStopped = true
        prefs.trackingEnabled = false
        Scheduler.cancel(this)
        com.kaicreator.location.work.Schedule.cancelAll(this)
        stopService(Intent(this, TrackerService::class.java))
        toast(R.string.toast_disabled)
    }

    private fun promptBatteryOptimization() {
        if (Perms.ignoringBatteryOptimizations(this)) return
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            // 个别 ROM 没有这个对话框:退回到应用详情页,让用户手动设置
            L.w("battery optimization dialog unavailable", e)
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            // 首次开启:一次把采集要用的运行时权限都申请了;只要定位到位就能开始,其余缺失的不影响运行
            REQ_RUNTIME -> if (Perms.hasLocation(this)) enableTracking() else toast(R.string.toast_need_location)
            REQ_BACKGROUND_LOCATION, REQ_NOTIF -> nextSetupStep()
            REQ_PERMS -> if (!missingCollectorPerms().isEmpty()) toast("仍有采集权限未授予，对应数据会缺失")
        }
    }

    // ---------- 宿主更新 ----------

    private fun installPendingUpdate() {
        val info = prefs.pendingUpdate?.takeIf { it.versionCode > BuildConfig.VERSION_CODE } ?: return
        if (!AppUpdate.canInstall(this)) {
            AlertDialog.Builder(this)
                .setTitle(R.string.update_need_permission_title)
                .setMessage(R.string.update_need_permission_body)
                .setPositiveButton(R.string.update_go) { _, _ ->
                    try {
                        startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                    } catch (e: Exception) {
                        L.w("unknown sources settings unavailable", e)
                    }
                }
                .setNegativeButton(R.string.update_later, null)
                .show()
            return
        }
        val apk = AppUpdate.pendingApk(this, info)
        io.execute {
            val error = AppUpdate.install(applicationContext, apk)
            if (error != null) runOnUiThread { toast(getString(R.string.toast_install_failed, error)) }
        }
    }

    // ---------- 服务器设置 ----------

    private fun saveSettings() {
        val url = editUrl.text.toString().trim()
        if (!(url.startsWith("https://") || url.startsWith("http://"))) {
            toast(R.string.toast_bad_url)
            return
        }
        prefs.serverUrl = url
        prefs.token = editToken.text.toString()
        toast(R.string.toast_saved)
        // 立刻发一次上报(没有积压就发空上报):验证新地址/令牌,并拉取服务器配置
        if (Perms.hasLocation(this)) TrackerService.start(this, TrackerService.ACTION_UPLOAD_NOW)
    }

    private fun toast(resId: Int) = Toast.makeText(this, resId, Toast.LENGTH_SHORT).show()

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    companion object {
        private const val REQ_RUNTIME = 1
        private const val REQ_NOTIF = 2
        private const val REQ_BACKGROUND_LOCATION = 3
        private const val REQ_PERMS = 4
        private const val REFRESH_MS = 1000L
        private const val RECENT_ROWS = 20

        /** 界面是否在前台:更新安装时决定系统的确认框是直接弹出,还是挂到通知上 */
        @Volatile
        var isResumed = false
            private set
    }
}
