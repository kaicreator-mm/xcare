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

/** 自适应采集参数(v2 协议;全部钳制,异常值回默认) */
data class AdaptiveCfg(
    val enabled: Boolean,
    val movingThresholdMeters: Double,
    val stationaryThresholdMeters: Double,
    val stationaryCountRequired: Int,
    val accuracyFilterMeters: Double,
    /** location v6:两次粗测距离 ≤ gate 且精度 ≤ maxAcc 时跳过 GPS */
    val coarseGateMeters: Double,
    val coarseMaxAccMeters: Double,
) {
    companion object {
        val DEFAULT = AdaptiveCfg(
            enabled = true,
            movingThresholdMeters = 1000.0,
            stationaryThresholdMeters = 200.0,
            stationaryCountRequired = 3,
            accuracyFilterMeters = 200.0,
            coarseGateMeters = 200.0,
            coarseMaxAccMeters = 400.0,
        )
    }
}

/** 各模式采集周期,分钟 */
data class IntervalsCfg(
    val moving: Int,
    val fixedDay: Int,
    val fixedNight: Int,
    val normal: Int,
) {
    companion object {
        val DEFAULT = IntervalsCfg(moving = 1, fixedDay = 30, fixedNight = 120, normal = 15)
    }
}

/** 服务器学习的固定点(家/公司等),命中时走超低频 */
data class FixedPoint(val name: String, val lat: Double, val lon: Double, val radiusMeters: Double)

/**
 * 运行配置:出厂默认值 → 服务器每次上报响应下发覆盖 → 存 SQLite。
 * 所有字段在入口处即钳制到安全范围、异常值回落默认:服务器下发什么都不会让客户端失灵。
 * 协议里的记录/上报频率用分钟(整数),内部统一换算成秒。
 * v2(0.3.0+)新增 adaptive/intervals/fixedLocations/logLevel;v1 服务器不发时保持默认。
 */
data class AppConfig(
    val version: Int,
    val recordIntervalSec: Int,
    val uploadIntervalSec: Int,
    val fixTimeoutSec: Int,
    val retentionDays: Int,
    val plugins: Map<String, PluginSetting>,
    val adaptive: AdaptiveCfg = AdaptiveCfg.DEFAULT,
    val intervals: IntervalsCfg = IntervalsCfg.DEFAULT,
    val fixedLocations: List<FixedPoint> = emptyList(),
    val logLevel: String = LOG_WARN,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("version", version)
        .put("recordIntervalMinutes", recordIntervalSec / 60)
        .put("uploadIntervalMinutes", uploadIntervalSec / 60)
        .put("fixTimeoutSeconds", fixTimeoutSec)
        .put("retentionDays", retentionDays)
        .put("plugins", JSONObject().also { obj -> plugins.forEach { (name, s) -> obj.put(name, s.toJson()) } })
        .put("adaptive", JSONObject()
            .put("enabled", adaptive.enabled)
            .put("movingThresholdMeters", adaptive.movingThresholdMeters)
            .put("stationaryThresholdMeters", adaptive.stationaryThresholdMeters)
            .put("stationaryCountRequired", adaptive.stationaryCountRequired)
            .put("accuracyFilterMeters", adaptive.accuracyFilterMeters)
            .put("coarseGateMeters", adaptive.coarseGateMeters)
            .put("coarseMaxAccMeters", adaptive.coarseMaxAccMeters))
        .put("intervals", JSONObject()
            .put("moving", intervals.moving)
            .put("fixedLocationDay", intervals.fixedDay)
            .put("fixedLocationNight", intervals.fixedNight)
            .put("normal", intervals.normal))
        .put("fixedLocations", org.json.JSONArray().also { arr ->
            fixedLocations.forEach { arr.put(JSONObject().put("name", it.name).put("lat", it.lat).put("lon", it.lon).put("radiusMeters", it.radiusMeters)) }
        })
        .put("logLevel", logLevel)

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

        const val LOG_OFF = "off"
        const val LOG_ERROR = "error"
        const val LOG_WARN = "warn"
        const val LOG_INFO = "info"
        private val LOG_LEVELS = setOf(LOG_OFF, LOG_ERROR, LOG_WARN, LOG_INFO)

        private val DEFAULT_PLUGIN_INTERVAL_MIN = mapOf("cellwifi" to 5, "sensor" to 5, "apps" to 1440)

        val DEFAULT = of(0, null, null, null, null, null)

        fun of(
            version: Any?,
            recordMinutes: Any?,
            uploadMinutes: Any?,
            fixTimeoutSeconds: Any?,
            retentionDays: Any?,
            plugins: JSONObject?,
            adaptive: JSONObject? = null,
            intervals: JSONObject? = null,
            fixedLocations: org.json.JSONArray? = null,
            logLevel: Any? = null,
        ) = AppConfig(
            version = clampInt(version, 0, 0, Int.MAX_VALUE),
            recordIntervalSec = clampInt(recordMinutes, 10, RECORD_MIN, RECORD_MAX) * 60,
            uploadIntervalSec = clampInt(uploadMinutes, 60, UPLOAD_MIN, UPLOAD_MAX) * 60,
            fixTimeoutSec = clampInt(fixTimeoutSeconds, 45, FIX_MIN, FIX_MAX),
            retentionDays = clampInt(retentionDays, 30, RETENTION_MIN, RETENTION_MAX),
            plugins = parsePlugins(plugins),
            adaptive = parseAdaptive(adaptive),
            intervals = parseIntervals(intervals),
            fixedLocations = parseFixedLocations(fixedLocations),
            logLevel = logLevel?.toString()?.lowercase()?.takeIf { it in LOG_LEVELS } ?: LOG_WARN,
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
                obj.optJSONObject("adaptive"),
                obj.optJSONObject("intervals"),
                obj.optJSONArray("fixedLocations"),
                obj.opt("logLevel"),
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

        private fun parseAdaptive(o: JSONObject?): AdaptiveCfg {
            if (o == null) return AdaptiveCfg.DEFAULT
            // 静止阈值必须 < 移动阈值,否则状态机无意义;越界回落默认
            val moving = clampDouble(o.opt("movingThresholdMeters"), 1000.0, 100.0, 50000.0)
            val stationary = clampDouble(o.opt("stationaryThresholdMeters"), 200.0, 10.0, moving)
            return AdaptiveCfg(
                enabled = o.optBoolean("enabled", true),
                movingThresholdMeters = moving,
                stationaryThresholdMeters = stationary,
                // 计数类字段:非正数视为无效回落默认(钳到 1 会让"一次短停即判静止",过于敏感)
                stationaryCountRequired = (o.opt("stationaryCountRequired") as? Number)?.toInt()
                    ?.takeIf { it >= 1 }?.coerceAtMost(20) ?: 3,
                accuracyFilterMeters = clampDouble(o.opt("accuracyFilterMeters"), 200.0, 10.0, 5000.0),
                coarseGateMeters = clampDouble(o.opt("coarseGateMeters"), 200.0, 50.0, 2000.0),
                coarseMaxAccMeters = clampDouble(o.opt("coarseMaxAccMeters"), 400.0, 50.0, 2000.0),
            )
        }

        private fun parseIntervals(o: JSONObject?): IntervalsCfg {
            if (o == null) return IntervalsCfg.DEFAULT
            return IntervalsCfg(
                moving = clampInt(o.opt("moving"), 1, 1, 1440),
                fixedDay = clampInt(o.opt("fixedLocationDay"), 30, 1, 1440),
                fixedNight = clampInt(o.opt("fixedLocationNight"), 120, 1, 1440),
                normal = clampInt(o.opt("normal"), 15, 1, 1440),
            )
        }

        private fun parseFixedLocations(arr: org.json.JSONArray?): List<FixedPoint> {
            if (arr == null) return emptyList()
            val out = ArrayList<FixedPoint>()
            for (i in 0 until minOf(arr.length(), 8)) {  // 与服务器 LearnFixedLocations 上限一致
                val o = arr.optJSONObject(i) ?: continue
                val lat = o.opt("lat").asDoubleOrNull() ?: continue
                val lon = o.opt("lon").asDoubleOrNull() ?: continue
                if (lat < -90 || lat > 90 || lon < -180 || lon > 180) continue
                val radius = clampDouble(o.opt("radiusMeters"), 200.0, 20.0, 5000.0)
                val name = o.optString("name", "fixed${i + 1}").take(32)
                out.add(FixedPoint(name, lat, lon, radius))
            }
            return out
        }

        private fun Any?.asDoubleOrNull(): Double? = when (this) {
            is Number -> toDouble().takeIf { it.isFinite() }
            is String -> trim().toDoubleOrNull()
            else -> null
        }
    }
}

/** 双精度版钳制:NaN/Inf/非数回落默认 */
internal fun clampDouble(raw: Any?, def: Double, min: Double, max: Double): Double {
    val n: Double? = when (raw) {
        is Number -> raw.toDouble()
        is String -> raw.trim().toDoubleOrNull()
        else -> null
    }
    if (n == null || !n.isFinite()) return def.coerceIn(min, max)
    return n.coerceIn(min, max)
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
