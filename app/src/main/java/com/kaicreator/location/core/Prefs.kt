package com.kaicreator.location.core

import android.content.Context
import android.provider.Settings
import com.kaicreator.location.BuildConfig
import com.kaicreator.location.data.Db
import java.util.UUID
import org.json.JSONArray

/**
 * 持久化状态(落在 SQLite 的 meta 表),可在任意线程读写:
 * 设备标识、服务器地址/令牌、服务器下发配置、调度状态。
 * 0.3.0:设备 ID 改为 ANDROID_ID 派生(同签名密钥下卸载重装不变),旧随机 ID
 * 记入 legacy 列表由服务器一次性归并;关键项顺带镜像到 BootStore(锁屏前可读)。
 */
class Prefs private constructor(private val db: Db, private val context: Context) {

    init {
        // 迁移并清除旧版写入 Device Protected Storage 的凭据；解锁前只需要 trackingEnabled。
        BootStore.clearCredentials(context)
    }

    companion object {
        @Volatile
        private var instance: Prefs? = null

        fun get(context: Context): Prefs = instance ?: synchronized(this) {
            instance ?: Prefs(Db.get(context), context.applicationContext).also { instance = it }
        }

        private const val K_DEVICE_ID = "device_id"
        private const val K_LEGACY_IDS = "legacy_device_ids"
        private const val K_SERVER_URL = "server_url"
        private const val K_TOKEN = "token"
        private const val K_CONFIG = "config"
        private const val K_ENABLED = "enabled"
        private const val K_USER_STOPPED = "user_stopped"
        private const val K_LAST_SERVICE_START = "last_service_start_at"
        private const val K_LAST_SERVICE_HEARTBEAT = "last_service_heartbeat_at"
        private const val K_LAST_START_FAILURE = "last_start_failure"
        private const val K_LAST_EXIT_AT = "last_exit_at"
        private const val K_LAST_EXIT_REASON = "last_exit_reason"
        private const val K_LAST_EXIT_DESCRIPTION = "last_exit_description"
        private const val K_LAST_EXIT_IMPORTANCE = "last_exit_importance"
        private const val K_LAST_EXIT_STATUS = "last_exit_status"
        private const val K_LAST_TICK = "last_tick_at"
        private const val K_LAST_RECORD = "last_record_at"
        private const val K_LAST_FIX_FAIL = "last_fix_fail_at"
        private const val K_LAST_UPLOAD_OK = "last_upload_ok_at"
        private const val K_NEXT_ATTEMPT = "next_attempt_at"
        private const val K_FAIL_COUNT = "fail_count"
        private const val K_LAST_ERROR = "last_error"
        private const val K_UPDATE_SEEN = "update_seen_code"
        private const val K_PENDING_UPDATE = "pending_update"
        private const val K_PLUGINS = "plugins_state"
        // 0.3.0 日志与自适应调度状态
        private const val K_LOG_CURSOR = "log_cursor"
        private const val K_LAST_FIX_LAT = "last_fix_lat"
        private const val K_LAST_FIX_LON = "last_fix_lon"
        private const val K_LAST_FIX_ACC = "last_fix_acc"
        private const val K_LAST_FIX_TS = "last_fix_ts"
        private const val K_STATIONARY_COUNT = "stationary_count"
        private const val K_HIGH_FREQ = "high_freq"
        private const val K_IDLE_DUE_AT = "idle_due_at"
        private const val K_IDLE_INTERVAL = "idle_interval_min"

        /** Galaxy S5/S6 时代全设备撞车的著名坏 ANDROID_ID */
        private const val BAD_ANDROID_ID = "9774d56d682e549c"
    }

    @Volatile
    private var cachedDeviceId: String? = null

    /**
     * 稳定设备 ID:`a-` 前缀 = ANDROID_ID 派生(重装不变),`r-` = 随机回落(旧行为)。
     * 从旧随机 ID 升级时,旧值进 [legacyDeviceIds],由服务器 merge 后回执清理。
     */
    fun deviceId(): String = cachedDeviceId ?: synchronized(this) {
        cachedDeviceId ?: resolveDeviceId().also { cachedDeviceId = it }
    }

    private fun resolveDeviceId(): String {
        val stored = db.getMeta(K_DEVICE_ID)?.takeIf { it.isNotBlank() }
        val android = try {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        } catch (t: Throwable) {
            L.w("android_id read failed", t)
            null
        }
        val usable = android?.takeIf {
            it.length in 12..32 && it != BAD_ANDROID_ID && it.all { c -> c.isLetterOrDigit() }
        }
        val stable = usable?.let { "a-" + it.lowercase() }
        if (stored == null) {
            val id = stable ?: ("r-" + UUID.randomUUID())
            db.putMeta(K_DEVICE_ID, id)
            BootStore.put(context, BootStore.KEY_DEVICE_ID, id)
            L.i("device id assigned: $id (source=${if (stable != null) "android_id" else "random"})")
            return id
        }
        if (stable != null && stored != stable) {
            // 0.2.0 时代的随机 UUID(或更早回落)→ 稳定 ID,一次性登记 legacy 供服务器归并
            val legacy = legacyDeviceIds().toMutableList()
            if (stored !in legacy) legacy += stored
            db.putMeta(K_LEGACY_IDS, JSONArray(legacy).toString())
            db.putMeta(K_DEVICE_ID, stable)
            BootStore.put(context, BootStore.KEY_DEVICE_ID, stable)
            L.i("device id migrated: $stored -> $stable (legacy registered)")
            return stable
        }
        return stored
    }

    /** 待服务器归并的旧设备 ID(上报携带,收到 mergedDevices 回执后移除) */
    fun legacyDeviceIds(): List<String> = try {
        db.getMeta(K_LEGACY_IDS)?.let { text ->
            val arr = JSONArray(text)
            (0 until arr.length()).map { arr.getString(it) }
        } ?: emptyList()
    } catch (e: org.json.JSONException) {
        L.w("legacy ids corrupted", e)
        emptyList()
    }

    fun ackMergedDevices(ids: List<String>) {
        if (ids.isEmpty()) return
        val rest = legacyDeviceIds().filterNot { it in ids }
        db.putMeta(K_LEGACY_IDS, if (rest.isEmpty()) null else JSONArray(rest).toString())
    }

    var serverUrl: String
        get() = db.getMeta(K_SERVER_URL)?.takeIf { it.isNotBlank() } ?: BuildConfig.DEFAULT_SERVER_URL
        set(value) {
            db.putMeta(K_SERVER_URL, value.trim())
        }

    var token: String
        get() = db.getMeta(K_TOKEN) ?: BuildConfig.DEFAULT_INGEST_TOKEN
        set(value) {
            db.putMeta(K_TOKEN, value.trim())
        }

    var config: AppConfig
        get() = AppConfig.parse(db.getMeta(K_CONFIG)) ?: AppConfig.DEFAULT
        set(value) = db.putMeta(K_CONFIG, value.toJson().toString())

    /** 用户总开关:开启后才会开机自启、按周期记录 */
    var trackingEnabled: Boolean
        get() = db.getMeta(K_ENABLED) == "1"
        set(value) {
            db.putMeta(K_ENABLED, if (value) "1" else "0")
            if (value) db.putMeta(K_USER_STOPPED, "0")
            BootStore.put(context, BootStore.KEY_ENABLED, if (value) "1" else "0")
        }

    /** 用户主动关闭采集；与系统回收/崩溃区分。 */
    var userStopped: Boolean
        get() = db.getMeta(K_USER_STOPPED) == "1"
        set(value) = db.putMeta(K_USER_STOPPED, if (value) "1" else "0")

    var lastServiceStartAt: Long
        get() = long(K_LAST_SERVICE_START)
        set(value) = db.putMeta(K_LAST_SERVICE_START, value.toString())

    var lastServiceHeartbeatAt: Long
        get() = long(K_LAST_SERVICE_HEARTBEAT)
        set(value) = db.putMeta(K_LAST_SERVICE_HEARTBEAT, value.toString())

    var lastStartFailure: String?
        get() = db.getMeta(K_LAST_START_FAILURE)
        set(value) = db.putMeta(K_LAST_START_FAILURE, value?.take(160))

    var lastExitAt: Long
        get() = long(K_LAST_EXIT_AT)
        set(value) = db.putMeta(K_LAST_EXIT_AT, value.toString())

    var lastExitReason: String?
        get() = db.getMeta(K_LAST_EXIT_REASON)
        set(value) = db.putMeta(K_LAST_EXIT_REASON, value?.take(64))

    var lastExitDescription: String?
        get() = db.getMeta(K_LAST_EXIT_DESCRIPTION)
        set(value) = db.putMeta(K_LAST_EXIT_DESCRIPTION, value?.take(180))

    var lastExitImportance: Int
        get() = db.getMeta(K_LAST_EXIT_IMPORTANCE)?.toIntOrNull() ?: 0
        set(value) = db.putMeta(K_LAST_EXIT_IMPORTANCE, value.toString())

    var lastExitStatus: Int
        get() = db.getMeta(K_LAST_EXIT_STATUS)?.toIntOrNull() ?: 0
        set(value) = db.putMeta(K_LAST_EXIT_STATUS, value.toString())

    /** 最近一个记录周期的起点时刻 */
    var lastTickAt: Long
        get() = long(K_LAST_TICK)
        set(value) = db.putMeta(K_LAST_TICK, value.toString())

    var lastRecordAt: Long
        get() = long(K_LAST_RECORD)
        set(value) = db.putMeta(K_LAST_RECORD, value.toString())

    /** 最近一次“没取到定位”的时刻;0=没有 */
    var lastFixFailAt: Long
        get() = long(K_LAST_FIX_FAIL)
        set(value) = db.putMeta(K_LAST_FIX_FAIL, value.toString())

    var lastUploadOkAt: Long
        get() = long(K_LAST_UPLOAD_OK)
        set(value) = db.putMeta(K_LAST_UPLOAD_OK, value.toString())

    /** 下一次允许尝试上报的时刻(正常周期或退避) */
    var nextAttemptAt: Long
        get() = long(K_NEXT_ATTEMPT)
        set(value) = db.putMeta(K_NEXT_ATTEMPT, value.toString())

    var failCount: Int
        get() = db.getMeta(K_FAIL_COUNT)?.toIntOrNull() ?: 0
        set(value) = db.putMeta(K_FAIL_COUNT, value.toString())

    /** 最近一次上报失败的说明;null=没有 */
    var lastError: String?
        get() = db.getMeta(K_LAST_ERROR)
        set(value) = db.putMeta(K_LAST_ERROR, value)

    /** 已处理过(下载并提示过)的更新版本号 */
    var updateSeenCode: Int
        get() = db.getMeta(K_UPDATE_SEEN)?.toIntOrNull() ?: 0
        set(value) = db.putMeta(K_UPDATE_SEEN, value.toString())

    /** 已下载、等待安装的更新;null=没有 */
    internal var pendingUpdate: UpdateInfo?
        get() = db.getMeta(K_PENDING_UPDATE)?.let { text ->
            try {
                UpdateInfo.fromJson(org.json.JSONObject(text))
            } catch (e: org.json.JSONException) {
                null
            }
        }
        set(value) = db.putMeta(K_PENDING_UPDATE, value?.toJson()?.toString())

    /** 各插件的状态,整块存为一个 JSON */
    fun pluginStates(): MutableMap<String, PluginState> {
        val out = LinkedHashMap<String, PluginState>()
        val text = db.getMeta(K_PLUGINS) ?: return out
        try {
            val obj = org.json.JSONObject(text)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val name = keys.next()
                obj.optJSONObject(name)?.let { out[name] = PluginState.fromJson(it) }
            }
        } catch (e: org.json.JSONException) {
            L.w("plugin states corrupted, starting fresh", e)
        }
        return out
    }

    fun savePluginStates(states: Map<String, PluginState>) {
        val obj = org.json.JSONObject()
        states.forEach { (name, s) -> obj.put(name, s.toJson()) }
        db.putMeta(K_PLUGINS, obj.toString())
    }

    // ---- 0.3.0:日志上传游标 ----

    /** 已成功上传的最大日志 seq;只增不减 */
    var logCursor: Long
        get() = long(K_LOG_CURSOR)
        set(value) {
            if (value > logCursor) db.putMeta(K_LOG_CURSOR, value.toString())
        }

    // ---- 0.3.0:宿主侧自适应调度状态(从插件内存态迁来,进程重启不丢) ----

    /** 最近一次有效定位;lat=0&lon=0 表示没有 */
    var lastFixLat: Double
        get() = db.getMeta(K_LAST_FIX_LAT)?.toDoubleOrNull() ?: 0.0
        set(value) = db.putMeta(K_LAST_FIX_LAT, value.toString())

    var lastFixLon: Double
        get() = db.getMeta(K_LAST_FIX_LON)?.toDoubleOrNull() ?: 0.0
        set(value) = db.putMeta(K_LAST_FIX_LON, value.toString())

    var lastFixAcc: Double
        get() = db.getMeta(K_LAST_FIX_ACC)?.toDoubleOrNull() ?: -1.0
        set(value) = db.putMeta(K_LAST_FIX_ACC, value.toString())

    var lastFixTs: Long
        get() = long(K_LAST_FIX_TS)
        set(value) = db.putMeta(K_LAST_FIX_TS, value.toString())

    /** 连续"位移小于静止阈值"的次数,达到 stationaryCountRequired 判定静止 */
    var stationaryCount: Int
        get() = db.getMeta(K_STATIONARY_COUNT)?.toIntOrNull() ?: 0
        set(value) = db.putMeta(K_STATIONARY_COUNT, value.coerceAtLeast(0).toString())

    /** true=高频(移动)模式 */
    var highFrequency: Boolean
        get() = db.getMeta(K_HIGH_FREQ) == "1"
        set(value) = db.putMeta(K_HIGH_FREQ, if (value) "1" else "0")

    /** 静止态下一次采集的计划时刻(不挂精确闹钟,由 15 分钟 WorkManager 地板到点触发);0=不在静止态 */
    var idleDueAt: Long
        get() = long(K_IDLE_DUE_AT)
        set(value) = db.putMeta(K_IDLE_DUE_AT, value.toString())

    /** 静止态采集周期(分钟),由状态机决定 */
    var idleIntervalMin: Int
        get() = db.getMeta(K_IDLE_INTERVAL)?.toIntOrNull() ?: 15
        set(value) = db.putMeta(K_IDLE_INTERVAL, value.coerceIn(1, 1440).toString())

    private fun long(key: String): Long = db.getMeta(key)?.toLongOrNull() ?: 0L
}
