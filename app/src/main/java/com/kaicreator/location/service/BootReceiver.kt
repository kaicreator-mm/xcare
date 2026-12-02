package com.kaicreator.location.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.kaicreator.location.core.L
import com.kaicreator.location.core.Scheduler
import com.kaicreator.location.service.TrackerService.Companion.ACTION_START

/** 开机完成、应用升级完成后把记录服务拉起来(闹钟重启后会丢,服务的第一个周期会重新排定) */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (!TrackerService.canSelfStart(context)) {
            L.i("$action: tracking off or no location permission, skip")
            return
        }
        L.i("$action: starting tracker")
        if (!TrackerService.start(context, ACTION_START)) {
            Scheduler.scheduleAt(context, System.currentTimeMillis() + RETRY_MS)
        }
    }

    private companion object {
        const val RETRY_MS = 60_000L
    }
}
