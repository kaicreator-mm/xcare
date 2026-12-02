package com.kaicreator.location.core

import android.content.Context
import com.kaicreator.location.BuildConfig
import com.kaicreator.location.data.Db
import java.util.UUID

/**
 * 持久化状态(落在 SQLite 的 meta 表),可在任意线程读写:
 * 设备标识、服务器地址/令牌、服务器下发配置、调度状态。
 */
class Prefs private constructor(private val db: Db) {

    companion object {
        @Volatile
        private var instance: Prefs? = null

        fun get(context: Context): Prefs = instance ?: synchronized(this) {
            instance ?: Prefs(Db.get(context)).also { instance = it }
        }

        private const val K_DEVICE_ID = "device_id"
        private const val K_SERVER_URL = "server_url"
        private const val K_TOKEN = "token"
        private const val K_CONFIG = "config"
        private const val K_ENABLED = "enabled"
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
    }

    /** 首次调用时生成并落库;只有清除应用数据或卸载重装才会变化 */
    @Synchronized
    fun deviceId(): String =
        db.getMeta(K_DEVICE_ID) ?: UUID.randomUUID().toString().also { db.putMeta(K_DEVICE_ID, it) }

    var serverUrl: String
        get() = db.getMeta(K_SERVER_URL)?.takeIf { it.isNotBlank() } ?: BuildConfig.DEFAULT_SERVER_URL
        set(value) = db.putMeta(K_SERVER_URL, value.trim())

    var token: String
        get() = db.getMeta(K_TOKEN) ?: BuildConfig.DEFAULT_INGEST_TOKEN
        set(value) = db.putMeta(K_TOKEN, value.trim())

    var config: AppConfig
        get() = AppConfig.parse(db.getMeta(K_CONFIG)) ?: AppConfig.DEFAULT
        set(value) = db.putMeta(K_CONFIG, value.toJson().toString())

    /** 用户总开关:开启后才会开机自启、按周期记录 */
    var trackingEnabled: Boolean
        get() = db.getMeta(K_ENABLED) == "1"
        set(value) = db.putMeta(K_ENABLED, if (value) "1" else "0")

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

    private fun long(key: String): Long = db.getMeta(key)?.toLongOrNull() ?: 0L
}
