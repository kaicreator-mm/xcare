package com.kaicreator.location.work

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.kaicreator.location.core.L
import com.kaicreator.location.core.Perms
import com.kaicreator.location.core.Prefs
import com.kaicreator.location.core.ProcessExitDiagnostics
import com.kaicreator.location.core.SyncCoordinator
import com.kaicreator.location.core.SyncOutcome

/**
 * 独立数据同步通道：只发送已经写入 SQLite 的数据，不启动定位类型前台服务。
 * WorkManager 自身负责 CONNECTED 约束与重试退避；Worker 不应用采集服务的上传时间门。
 */
class UploadWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    override fun doWork(): Result {
        val app = applicationContext
        L.attach(app.filesDir)
        return try {
            val prefs = Prefs.get(app)
            ProcessExitDiagnostics.capture(app, prefs)
            if (!prefs.trackingEnabled || prefs.userStopped || !Perms.hasLocation(app)) return Result.success()
            when (
                SyncCoordinator.run(
                    context = app,
                    force = false,
                    applyControlPlane = false,
                    shouldContinue = { !isStopped && prefs.trackingEnabled && !prefs.userStopped && Perms.hasLocation(app) },
                    ignoreBackoff = true,
                )
            ) {
                SyncOutcome.SUCCESS, SyncOutcome.NO_WORK -> Result.success()
                SyncOutcome.OFFLINE, SyncOutcome.RETRY, SyncOutcome.BUSY -> {
                    L.w("upload worker: data sync deferred; outcome will retry")
                    Result.retry()
                }
            }
        } catch (e: Exception) {
            L.w("upload worker failed before sync completed", e)
            Result.retry()
        }
    }
}
