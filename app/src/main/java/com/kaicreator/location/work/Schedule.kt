package com.kaicreator.location.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/**
 * WorkManager 调度层(0.3.0 省电方案的"地板"):
 * - COLLECT_FLOOR 周期 15 分钟:看门狗(服务死了拉活)+ 静止态到点触发(静止时不挂精确闹钟,
 *   由这里以 15 分钟粒度检查到期);移动高频态由宿主的每分钟精确闹钟驱动,worker 只做兜底。
 * - UPLOAD_NET 一次性:带 CONNECTED 约束的重试通道,离线时由系统排队,联网自动跑。
 * WorkManager 的任务落盘,重启/清闹钟后由系统恢复——这是相比 0.2.0 手写闹钟的保活增强。
 */
internal object Schedule {
    const val FLOOR_WORK = "collect-floor"
    const val UPLOAD_WORK = "upload-net"
    // 与 TrackerService.FLOOR_PERIOD_SEC 单一来源;低于此周期的静止档走精确闹钟
    private val FLOOR_MINUTES = com.kaicreator.location.service.TrackerService.FLOOR_PERIOD_SEC / 60L

    fun syncFloor(context: Context, enabled: Boolean) {
        try {
            val wm = WorkManager.getInstance(context)
            if (!enabled) {
                wm.cancelUniqueWork(FLOOR_WORK)
                return
            }
            val req = PeriodicWorkRequestBuilder<CollectWorker>(FLOOR_MINUTES, TimeUnit.MINUTES)
                .setInitialDelay(2, TimeUnit.MINUTES)
                .addTag("xcare")
                .build()
            // KEEP:地板周期固定，重复启动不重置初始延迟或制造调度抖动
            wm.enqueueUniquePeriodicWork(FLOOR_WORK, ExistingPeriodicWorkPolicy.KEEP, req)
        } catch (t: Throwable) {
            com.kaicreator.location.core.L.w("work floor schedule failed", t)
        }
    }

    /** 上传失败退避后交给系统约束通道;成功后 cancel,避免空转 */
    fun scheduleUpload(context: Context, initialDelayMs: Long = 0L) {
        try {
            val builder = OneTimeWorkRequestBuilder<UploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 2, TimeUnit.MINUTES)
            if (initialDelayMs > 0L) builder.setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
            val req = builder.build()
            WorkManager.getInstance(context).enqueueUniqueWork(UPLOAD_WORK, ExistingWorkPolicy.KEEP, req)
        } catch (t: Throwable) {
            com.kaicreator.location.core.L.w("work upload schedule failed", t)
        }
    }

    fun uploadDone(context: Context) {
        try {
            WorkManager.getInstance(context).cancelUniqueWork(UPLOAD_WORK)
        } catch (_: Throwable) {
        }
    }

    fun cancelAll(context: Context) {
        try {
            val wm = WorkManager.getInstance(context)
            wm.cancelUniqueWork(FLOOR_WORK)
            wm.cancelUniqueWork(UPLOAD_WORK)
        } catch (_: Throwable) {
        }
    }
}
