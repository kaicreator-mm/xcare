package com.kaicreator.location.work

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.kaicreator.location.core.L
import com.kaicreator.location.core.Prefs
import com.kaicreator.location.service.TrackerService

/**
 * 带 CONNECTED 约束的一次性上传通道:离线时系统排队,联网即执行;
 * 实际上报仍由服务的工作线程完成(复用退避/配置/插件同步逻辑),这里只负责"时机"。
 */
class UploadWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    override fun doWork(): Result {
        L.attach(applicationContext.filesDir)
        val prefs = Prefs.get(applicationContext)
        if (!prefs.trackingEnabled) return Result.success()
        return if (TrackerService.start(applicationContext, TrackerService.ACTION_UPLOAD_NOW)) {
            L.i("upload worker: delegated to service")
            Result.success()
        } else {
            L.w("upload worker: service not startable, retry later")
            Result.retry()
        }
    }
}
