package com.kaicreator.location.work

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.kaicreator.location.core.L
import com.kaicreator.location.core.PowerSnap
import com.kaicreator.location.core.Prefs
import com.kaicreator.location.core.ProcessExitDiagnostics
import com.kaicreator.location.core.SyncCoordinator
import com.kaicreator.location.core.Scheduler
import com.kaicreator.location.service.TrackerService

/**
 * 15 分钟地板:
 * 1) 看门狗——服务不在就拉活(拉不动=系统限制,退而挂 60 秒闹钟走闹钟链路,闹钟链路有完整失败兜底);
 * 2) 静止态触发器——静止时宿主不挂精确闹钟(idleDueAt 到期),由这里以 15 分钟粒度点一枪;
 * 3) 充电即采样——低电静止期间插上的充电器应在 15 分钟内恢复正常节奏,不必等几小时后的下一次到期。
 */
class CollectWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    override fun doWork(): Result {
        L.attach(applicationContext.filesDir)
        val prefs = Prefs.get(applicationContext)
        ProcessExitDiagnostics.capture(applicationContext, prefs)
        if (!prefs.trackingEnabled || prefs.userStopped) {
            Scheduler.cancel(applicationContext)
            Schedule.cancelAll(applicationContext)
            return Result.success()
        }
        val now = System.currentTimeMillis()
        val snap = PowerSnap.read(applicationContext)
        val pending = SyncCoordinator.hasPending(applicationContext)
        val uploadDue = pending && now >= prefs.nextAttemptAt
        val serviceActive = TrackerService.isRunning && TrackerService.isForegroundActive
        // 独立数据通道只在到期时排队，不为上传启动定位前台服务。
        if (uploadDue) Schedule.scheduleUpload(applicationContext)
        L.i("floor: running=$serviceActive high=${prefs.highFrequency} idleDueIn=${(prefs.idleDueAt - now) / 1000}s pending=$pending batt=${snap.pct}%${if (snap.charging) "+chg" else ""}")

        if (!serviceActive) {
            if (!TrackerService.start(applicationContext, TrackerService.ACTION_START)) {
                L.w("floor: service start rejected, alarm fallback in 60s")
                Scheduler.scheduleAt(applicationContext, now + 60_000L)
            }
            return Result.success()
        }
        val due = !prefs.highFrequency && prefs.idleDueAt in 1..now
        // 采集到期或充电恢复时触发采集服务；上传由独立 CONNECTED Worker 负责。
        if (due || snap.charging) {
            L.i("floor trigger: collectDue=$due uploadDue=$uploadDue charging=${snap.charging}")
            TrackerService.start(applicationContext, TrackerService.ACTION_TICK)
        }
        return Result.success()
    }
}
