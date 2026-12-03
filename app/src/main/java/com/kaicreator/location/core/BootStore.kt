package com.kaicreator.location.core

import android.content.Context
import android.content.SharedPreferences

/**
 * 解锁前可读的最小调度态镜像(device-protected storage)。
 * 这里只镜像 trackingEnabled 等启动判定，不保存服务器地址、令牌等凭据。
 * LOCKED_BOOT 阶段 BootReceiver 只读这里决定"要不要拉服务/挂闹钟"。
 */
internal object BootStore {
    private const val NAME = "boot-state"

    const val KEY_ENABLED = "enabled"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_SERVER_URL = "server_url"
    private const val KEY_TOKEN = "token"

    private fun prefs(context: Context): SharedPreferences? = try {
        context.createDeviceProtectedStorageContext().getSharedPreferences(NAME, Context.MODE_PRIVATE)
    } catch (e: Exception) {
        L.w("boot storage unavailable", e)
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

    /** 旧版本曾把服务器地址和令牌镜像到 DP；锁屏前启动只需要 enabled，清除多余凭据。 */
    fun clearLegacyMirroredData(context: Context) {
        val p = prefs(context) ?: return
        try {
            p.edit().remove(KEY_DEVICE_ID).remove(KEY_SERVER_URL).remove(KEY_TOKEN).apply()
        } catch (e: Exception) {
            L.w("boot store credential migration failed", e)
        }
    }

    fun trackingEnabled(context: Context): Boolean = get(context, KEY_ENABLED) == "1"
}
