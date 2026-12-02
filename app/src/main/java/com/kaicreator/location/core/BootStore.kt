package com.kaicreator.location.core

import android.content.Context
import android.content.SharedPreferences

/**
 * 解锁前可读的最小调度态镜像(device-protected storage)。
 * 正常路径的写点在 Prefs 里顺带 mirror;LOCKED_BOOT 阶段凭据加密区不可用,
 * BootReceiver 只读这里决定"要不要拉服务/挂闹钟"。
 */
internal object BootStore {
    private const val NAME = "boot-state"

    const val KEY_ENABLED = "enabled"
    const val KEY_DEVICE_ID = "device_id"
    const val KEY_SERVER_URL = "server_url"
    const val KEY_TOKEN = "token"

    private fun prefs(context: Context): SharedPreferences? = try {
        context.createDeviceProtectedStorageContext().getSharedPreferences(NAME, Context.MODE_PRIVATE)
    } catch (t: Throwable) {
        L.w("boot storage unavailable", t)
        null
    }

    fun put(context: Context, key: String, value: String?) {
        val p = prefs(context) ?: return
        try {
            val ed = p.edit()
            if (value == null) ed.remove(key) else ed.putString(key, value)
            ed.apply()
        } catch (t: Throwable) {
            L.w("boot store put $key failed", t)
        }
    }

    fun get(context: Context, key: String): String? = try {
        prefs(context)?.getString(key, null)
    } catch (t: Throwable) {
        L.w("boot store get $key failed", t)
        null
    }

    fun trackingEnabled(context: Context): Boolean = get(context, KEY_ENABLED) == "1"
}
