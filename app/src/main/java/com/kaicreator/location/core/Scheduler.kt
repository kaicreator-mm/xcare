package com.kaicreator.location.core

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.kaicreator.location.service.TickReceiver

/**
 * 周期闹钟:每个记录周期一个精确闹钟。它同时承担两件事——
 * 1. 灭屏休眠时把 CPU 叫醒,按时采样;
 * 2. 看门狗:进程被杀后由闹钟把前台服务重新拉起。
 * 闹钟由系统保存,进程死亡不影响;重启后由 BootReceiver 重新排定。
 */
internal object Scheduler {
    const val ACTION_TICK = "com.kaicreator.location.TICK"
    private const val REQ_TICK = 1001

    fun scheduleAt(context: Context, triggerAtMs: Long) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = pendingIntent(context)
        try {
            if (canExact(am)) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
        } catch (e: SecurityException) {
            // 精确闹钟权限在 31-32 上可被用户关闭:退化为非精确,间隔会拉长但仍能工作
            L.w("exact alarm not permitted, falling back to inexact", e)
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
        }
    }

    fun cancel(context: Context) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        am.cancel(pendingIntent(context))
    }

    fun canExact(am: AlarmManager): Boolean =
        Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()

    private fun pendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context, REQ_TICK,
            Intent(context, TickReceiver::class.java).setAction(ACTION_TICK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
}
