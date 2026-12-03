package com.kaicreator.location.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.kaicreator.location.core.BootStore
import com.kaicreator.location.core.L
import com.kaicreator.location.core.Scheduler
import com.kaicreator.location.service.TrackerService.Companion.ACTION_START
import com.kaicreator.location.work.Schedule

/**
 * 开机完成 / 应用升级完成后把记录服务拉起来(闹钟重启后会丢,服务的第一个周期会重新排定)。
 *
 * LOCKED_BOOT_COMPLETED(解锁前):凭据加密区不可用,只记日志 + 挂一个短延时装点——
 * TickReceiver 不带 directBootAware,系统会把解锁前的投递顺延到解锁后,等效"解锁立即点火"。
 * 真正的常规拉起仍走解锁后的 BOOT_COMPLETED。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        runCatching { L.attach(context.filesDir) }
        val action = intent.action ?: return
        // 在 Direct Boot 阶段也清除旧版本遗留的设备 ID/服务器地址/令牌镜像；这里只保留 enabled。
        BootStore.clearLegacyMirroredData(context)
        val now = System.currentTimeMillis()
        if (action == Intent.ACTION_LOCKED_BOOT_COMPLETED) {
            L.i("LOCKED_BOOT received; enabled=${BootStore.trackingEnabled(context)} (resume after unlock)")
            if (BootStore.trackingEnabled(context)) {
                Scheduler.scheduleAt(context, now + PRE_UNLOCK_RETRY_MS)
            }
            return
        }
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (!TrackerService.canSelfStart(context)) {
            L.i("$action: tracking off or no location permission, skip")
            return
        }
        L.i("$action: starting tracker")
        Schedule.syncFloor(context, true)
        if (!TrackerService.start(context, ACTION_START)) {
            Scheduler.scheduleAt(context, now + RETRY_MS)
        }
    }

    private companion object {
        const val RETRY_MS = 60_000L
        const val PRE_UNLOCK_RETRY_MS = 90_000L
    }
}
