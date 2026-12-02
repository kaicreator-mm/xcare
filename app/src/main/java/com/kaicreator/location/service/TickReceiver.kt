package com.kaicreator.location.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.kaicreator.location.core.L
import com.kaicreator.location.core.Scheduler
import com.kaicreator.location.service.TrackerService.Companion.ACTION_TICK

/**
 * 周期闹钟的落点。闹钟不直接指向服务,而是先到这里:开关关着或权限没了就静默收掉闹钟,
 * 免得服务被拉起后因无法以定位类型前台运行而崩溃。
 */
class TickReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Scheduler.ACTION_TICK) return
        if (!TrackerService.canSelfStart(context)) {
            L.i("tick: tracking off or no location permission, cancel alarm")
            Scheduler.cancel(context)
            return
        }
        if (!TrackerService.start(context, ACTION_TICK)) {
            // 闹钟触发本应豁免后台启动限制;万一被拒,一分钟后由闹钟再试,不丢单
            Scheduler.scheduleAt(context, System.currentTimeMillis() + RETRY_MS)
        }
    }

    private companion object {
        const val RETRY_MS = 60_000L
    }
}
