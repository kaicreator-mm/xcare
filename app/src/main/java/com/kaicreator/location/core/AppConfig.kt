package com.kaicreator.location.core

import org.json.JSONException
import org.json.JSONObject

/** 单个采集插件的设置。[intervalMinutes]=0 表示跟随全局记录周期 */
data class PluginSetting(val enabled: Boolean, val intervalMinutes: Int) {
    fun toJson(): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("intervalMinutes", intervalMinutes)

    companion object {
        fun fromJson(o: JSONObject) = PluginSetting(
            enabled = o.optBoolean("enabled", true),
            intervalMinutes = clampInt(o.opt("intervalMinutes"), 0, 0, 1440),
        )
    }
}

/**
 * 运行配置:出厂默认值 → 服务器每次上报响应下发覆盖 → 存 SQLite。
 * 所有字段在入口处即钳制到安全范围、异常值回落默认:服务器下发什么都不会让客户端失灵。
 * 协议里的记录/上报频率用分钟(整数),内部统一换算成秒。
 */
data class AppConfig(
    val version: Int,
    val recordIntervalSec: Int,
    val uploadIntervalSec: Int,
    val fixTimeoutSec: Int,
    val retentionDays: Int,
    val plugins: Map<String, PluginSetting>,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("version", version)
        .put("recordIntervalMinutes", recordIntervalSec / 60)
        .put("uploadIntervalMinutes", uploadIntervalSec / 60)
        .put("fixTimeoutSeconds", fixTimeoutSec)
        .put("retentionDays", retentionDays)
        .put("plugins", JSONObject().also { obj -> plugins.forEach { (name, s) -> obj.put(name, s.toJson()) } })

    /** 插件是否启用(没有配置就是启用) */
    fun pluginEnabled(name: String): Boolean = plugins[name]?.enabled ?: true

    /**
     * 插件的采集周期(秒)。优先用服务器下发的配置;没配置就用按插件类型的默认值
     * (基站/传感器这类没必要每分钟采,应用列表每天一次就够);都没有就跟随全局记录周期。
     */
    fun pluginIntervalSec(name: String): Int {
        plugins[name]?.intervalMinutes?.takeIf { it > 0 }?.let { return it * 60 }
        DEFAULT_PLUGIN_INTERVAL_MIN[name]?.let { return it * 60 }
        return recordIntervalSec
    }

    companion object {
        const val RECORD_MIN = 1           // 分钟/次
        const val RECORD_MAX = 1440
        const val UPLOAD_MIN = 1           // 分钟/次
        const val UPLOAD_MAX = 7 * 1440
        const val FIX_MIN = 5              // 秒
        const val FIX_MAX = 300
        const val RETENTION_MIN = 0        // 天;0=上报成功后即删本地副本
        const val RETENTION_MAX = 3650

        private val DEFAULT_PLUGIN_INTERVAL_MIN = mapOf("cellwifi" to 5, "sensor" to 5, "apps" to 1440)

        val DEFAULT = of(0, null, null, null, null, null)

        fun of(
            version: Any?,
            recordMinutes: Any?,
            uploadMinutes: Any?,
            fixTimeoutSeconds: Any?,
            retentionDays: Any?,
            plugins: JSONObject?,
        ) = AppConfig(
            version = clampInt(version, 0, 0, Int.MAX_VALUE),
            recordIntervalSec = clampInt(recordMinutes, 10, RECORD_MIN, RECORD_MAX) * 60,
            uploadIntervalSec = clampInt(uploadMinutes, 60, UPLOAD_MIN, UPLOAD_MAX) * 60,
            fixTimeoutSec = clampInt(fixTimeoutSeconds, 45, FIX_MIN, FIX_MAX),
            retentionDays = clampInt(retentionDays, 30, RETENTION_MIN, RETENTION_MAX),
            plugins = parsePlugins(plugins),
        )

        /** 上报响应里的 config 对象;缺失时返回 null,调用方保持现有配置 */
        fun fromJson(obj: JSONObject?): AppConfig? {
            if (obj == null) return null
            return of(
                obj.opt("version"),
                obj.opt("recordIntervalMinutes"),
                obj.opt("uploadIntervalMinutes"),
                obj.opt("fixTimeoutSeconds"),
                obj.opt("retentionDays"),
                obj.optJSONObject("plugins"),
            )
        }

        /** 本地存储的 JSON 串;损坏时返回 null,调用方回落默认配置 */
        fun parse(text: String?): AppConfig? = try {
            fromJson(JSONObject(text ?: ""))
        } catch (e: JSONException) {
            null
        }

        private fun parsePlugins(obj: JSONObject?): Map<String, PluginSetting> {
            if (obj == null) return emptyMap()
            val out = LinkedHashMap<String, PluginSetting>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (!key.matches(Regex("[a-z0-9_-]{1,32}"))) continue
                obj.optJSONObject(key)?.let { out[key] = PluginSetting.fromJson(it) }
            }
            return out
        }
    }
}

/**
 * 把 JSON 里的任意值收敛为 [min,max] 内的整数。整数、小数、数字字符串都接受;
 * 其余(空、布尔、NaN、乱码)用默认值。JSON 库给出的数字可能是 Int/Long/Double,所以入参是 Any?。
 */
internal fun clampInt(raw: Any?, def: Int, min: Int, max: Int): Int {
    val n: Double? = when (raw) {
        is Number -> raw.toDouble()
        is String -> raw.trim().toDoubleOrNull()
        else -> null
    }
    if (n == null || !n.isFinite()) return def.coerceIn(min, max)
    val rounded = Math.round(n)
    val v = when {
        rounded > Int.MAX_VALUE -> Int.MAX_VALUE
        rounded < Int.MIN_VALUE -> Int.MIN_VALUE
        else -> rounded.toInt()
    }
    return v.coerceIn(min, max)
}
