package com.kaicreator.location.contract

import android.content.Context
import org.json.JSONObject

/** 契约版本:宿主与插件必须一致,不一致时宿主拒绝加载 */
const val CONTRACT_VERSION = 1

/** 宿主暴露给插件的接口。实现类在宿主里;插件只应依赖本模块。 */
interface HostApi {
    /** 宿主的 application context */
    val context: Context

    /** 本插件的设置(服务器下发的全局与插件配置),没有返回 null */
    fun settings(): JSONObject?

    /** 写宿主日志(`adb logcat -s LocTracker` 可见) */
    fun log(message: String)
}

/** 一条采集记录:ts 为采集时刻(UTC 毫秒),data 为插件自定义的 JSON */
class CollectRecord(val ts: Long, val data: JSONObject)

/** 采集插件入口。实现类必须有无参构造;一个插件包可以包含多个实现类。 */
interface Collector {
    /** 采集一次。抛出的异常由宿主记录并计数,连续失败会触发回滚到上一版。 */
    fun collect(host: HostApi): List<CollectRecord>
}
