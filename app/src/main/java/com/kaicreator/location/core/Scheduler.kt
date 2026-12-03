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

    fun scheduleAt(context: Context, triggerAtMs: Long): Boolean {
        val am = context.getSystemService(AlarmManager::class.java) ?: return false
        val pi = pendingIntent(context)
        val safeTriggerAt = triggerAtMs.coerceAtLeast(System.currentTimeMillis() + 1_000L)
        return try {
            if (canExact(am)) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, safeTriggerAt, pi)
                L.d("exact tick scheduled at=$safeTriggerAt")
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, safeTriggerAt, pi)
                L.d("inexact tick scheduled at=$safeTriggerAt")
            }
            true
        } catch (e: SecurityException) {
            // 精确闹钟权限被关闭时退化为非精确闹钟；退化本身不代表准时执行。
            L.w("exact alarm not permitted, falling back to inexact", e)
            runCatching {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, safeTriggerAt, pi)
                true
            }.getOrElse {
                L.w("inexact alarm scheduling failed", it)
                false
            }
        } catch (e: Exception) {
            L.w("alarm scheduling failed", e)
            false
        }
    }

    fun cancel(context: Context) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        am.cancel(pendingIntent(context))
    }

    fun canExact(am: AlarmManager): Boolean =
        Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()

    fun canScheduleExact(context: Context): Boolean =
        context.getSystemService(AlarmManager::class.java)?.let(::canExact) ?: false

    private fun pendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context, REQ_TICK,
            Intent(context, TickReceiver::class.java).setAction(ACTION_TICK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
}
