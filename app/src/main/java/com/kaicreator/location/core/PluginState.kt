package com.kaicreator.location.core

import org.json.JSONArray
import org.json.JSONObject

/** 一个采集插件的运行状态。整块状态以 JSON 存在 SQLite 的 meta 表里。 */
class PluginState {
    /** 当前生效的插件版本;0=未安装或已停用 */
    var version = 0

    /** 回滚目标:上一个正常工作的版本 */
    var prev = 0

    /** 连续失败次数 */
    var fail = 0

    var lastRunAt = 0L

    /** 最近一次失败的原因;null=没有 */
    var lastError: String? = null

    /** 连续失败且无处可退:停用,直到服务器下发更新的版本 */
    var disabled = false

    /** 加载失败或运行异常的版本,不再安装 */
    val bad = HashSet<Int>()

    fun toJson(): JSONObject = JSONObject()
        .put("version", version)
        .put("prev", prev)
        .put("fail", fail)
        .put("lastRunAt", lastRunAt)
        .put("lastError", lastError ?: JSONObject.NULL)
        .put("disabled", disabled)
        .put("bad", JSONArray(bad.sorted()))

    companion object {
        fun fromJson(o: JSONObject): PluginState = PluginState().apply {
            version = o.optInt("version", 0)
            prev = o.optInt("prev", 0)
            fail = o.optInt("fail", 0)
            lastRunAt = o.optLong("lastRunAt", 0L)
            lastError = if (o.isNull("lastError")) null else o.optString("lastError")
            disabled = o.optBoolean("disabled", false)
            o.optJSONArray("bad")?.let { arr -> for (i in 0 until arr.length()) bad.add(arr.optInt(i, -1)) }
        }
    }
}
