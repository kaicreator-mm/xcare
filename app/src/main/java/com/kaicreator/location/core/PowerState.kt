package com.kaicreator.location.core

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager

/** 一次电量快照;充电时视为不受低电策略约束 */
data class PowerSnap(val pct: Int, val charging: Boolean, val powerSave: Boolean) {
    val low: Boolean get() = powerSave || (pct in 0..LOW_PCT && !charging)

    companion object {
        const val LOW_PCT = 15

        /** 粘性广播读取,无需常驻 receiver;任何时刻可用,失败返回"未知"并按正常档处理 */
        fun read(context: Context): PowerSnap {
            var pct = -1
            var charging = false
            try {
                val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                if (intent != null) {
                    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                    if (level >= 0 && scale > 0) pct = level * 100 / scale
                    val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
                }
            } catch (t: Throwable) {
                L.w("battery read failed", t)
            }
            val saver = try {
                context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
            } catch (t: Throwable) {
                false
            }
            return PowerSnap(pct, charging, saver)
        }

        fun tier(snap: PowerSnap): PowerTier = if (snap.low) PowerTier.LOW else PowerTier.NORMAL

        fun hourOfDay(): Int = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
    }
}

