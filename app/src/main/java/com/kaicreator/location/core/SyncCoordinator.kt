package com.kaicreator.location.core

import android.content.Context
import android.os.Build
import com.kaicreator.location.data.Db
import com.kaicreator.location.plugin.PluginManager

internal enum class SyncOutcome {
    SUCCESS,
    NO_WORK,
    OFFLINE,
    RETRY,
    BUSY,
}

/**
 * 统一数据同步通道。TrackerService 可处理控制面更新；UploadWorker 只发送已落库数据，
 * 不启动定位前台服务，也不安装 APK 或更新插件运行时。
 *
 * Service 与 Worker 在同一应用进程内通过单一 gate 串行化，避免并发重复发送同一批次。
 */
internal object SyncCoordinator {
    private val gate = SyncGate()
    private const val BATCH_SIZE = 500
    private const val MAX_ROUNDS = 10
    private const val LOG_BUDGET_BYTES = 36_000

    fun hasPending(context: Context): Boolean {
        val app = context.applicationContext
        val prefs = Prefs.get(app)
        val db = Db.get(app)
        if (db.pendingCount() > 0 || db.pendingRecordCount() > 0) return true
        return prefs.config.logLevel != AppConfig.LOG_OFF &&
            L.readSince(prefs.logCursor, LOG_BUDGET_BYTES, prefs.config.logLevel).first.isNotEmpty()
    }

    fun run(
        context: Context,
        force: Boolean,
        applyControlPlane: Boolean,
        pluginManager: PluginManager? = null,
        onConfigApplied: ((AppConfig) -> Unit)? = null,
        shouldContinue: () -> Boolean = { true },
        ignoreBackoff: Boolean = false,
        maxRounds: Int = MAX_ROUNDS,
    ): SyncOutcome {
        if (!gate.tryEnter()) return SyncOutcome.BUSY
        try {
            val app = context.applicationContext
            val prefs = Prefs.get(app)
            val db = Db.get(app)
            val cfg = prefs.config
            val (logEntries, logMaxSeq) = if (cfg.logLevel == AppConfig.LOG_OFF) {
                emptyList<L.Entry>() to prefs.logCursor
            } else {
                L.readSince(prefs.logCursor, LOG_BUDGET_BYTES, cfg.logLevel)
            }
            val pending = db.pendingCount() + db.pendingRecordCount() + logEntries.size
            if (!force && pending == 0L) return SyncOutcome.NO_WORK
            val now = System.currentTimeMillis()
            if (!force && !ignoreBackoff && !Plan.uploadDue(pending, prefs.nextAttemptAt, now)) {
                return SyncOutcome.NO_WORK
            }
            if (!Net.online(app)) {
                L.d("sync: offline; queued data remains local")
                return SyncOutcome.OFFLINE
            }

            val uploader = Uploader(prefs.serverUrl, prefs.token)
            val legacy = prefs.legacyDeviceIds()
            var rounds = 0
            val roundLimit = maxRounds.coerceIn(1, MAX_ROUNDS)
            var handledControlPlane = false
            var recordsAcceptedThisRun = true
            var logsAcceptedThisRun = false
            var explicitAckFailure = false
            var sentAny = false

            while (rounds++ < roundLimit) {
                if (!shouldContinue()) break
                val points = db.pending(BATCH_SIZE)
                val records = if (recordsAcceptedThisRun) db.pendingRecords(BATCH_SIZE) else emptyList()
                val logsJson = if (rounds == 1 && logEntries.isNotEmpty()) L.toJsonArray(logEntries) else null
                val forcedEmptyReport = force && rounds == 1
                if (points.isEmpty() && records.isEmpty() && logsJson == null && !forcedEmptyReport) break

                when (val result = uploader.report(
                    prefs.deviceId(),
                    deviceName(),
                    points,
                    records,
                    cfg,
                    RuntimeDiagnostics.build(app, prefs, db, pluginManager),
                    if (rounds == 1) legacy else emptyList(),
                    logsJson,
                )) {
                    is UploadResult.Failure -> {
                        recordFailure(prefs, result.message)
                        return SyncOutcome.RETRY
                    }

                    is UploadResult.Success -> {
                        if (!SyncBatchAck.pointsComplete(points.size, result.accepted, result.rejected)) {
                            recordFailure(prefs, "incomplete point acknowledgement")
                            L.w("sync response did not acknowledge the complete point batch")
                            return SyncOutcome.RETRY
                        }

                        val doneAt = System.currentTimeMillis()
                        if (points.isNotEmpty()) db.markSynced(points.map { it.ts }, doneAt)
                        recordsAcceptedThisRun = result.recordsAccepted
                        if (SyncAckPolicy.retryRecords(records.size, result.recordsAckPresent, result.recordsAccepted)) {
                            explicitAckFailure = true
                        }
                        if (SyncAckPolicy.retryLogs(logEntries.size, result.logsAckPresent, result.logsAccepted)) {
                            explicitAckFailure = true
                        }
                        if (result.recordsAccepted && records.isNotEmpty()) {
                            db.markRecordsSynced(records, doneAt)
                        }
                        val uploadInterval = if (applyControlPlane) {
                            result.config?.uploadIntervalSec ?: cfg.uploadIntervalSec
                        } else {
                            cfg.uploadIntervalSec
                        }
                        prefs.nextAttemptAt = Plan.nextAttemptAfterSuccess(doneAt, uploadInterval)
                        if (!explicitAckFailure) {
                            prefs.failCount = 0
                            prefs.lastError = null
                        }
                        prefs.lastUploadOkAt = doneAt

                        if (logsJson != null) {
                            if (result.logsAckPresent && result.logsAccepted && logMaxSeq > prefs.logCursor) {
                                logsAcceptedThisRun = true
                                prefs.logCursor = logMaxSeq
                                L.i("logs shipped: ${logEntries.size} (cursor -> $logMaxSeq)")
                            } else if (!result.logsAccepted) {
                                L.w("server did not acknowledge logs; log cursor retained")
                            }
                        }
                        if (result.mergedDevices.isNotEmpty()) {
                            prefs.ackMergedDevices(result.mergedDevices)
                            L.i("legacy devices merged on server: ${result.mergedDevices}")
                        }
                        L.i(
                            "upload ok: points=${points.size} records=${records.size}" +
                                if (records.isNotEmpty() && !result.recordsAccepted) {
                                    " (server did not acknowledge plugin records; kept local)"
                                } else ""
                        )

                        if (applyControlPlane && !handledControlPlane && shouldContinue()) {
                            handledControlPlane = true
                            result.config?.let { newConfig ->
                                if (shouldContinue() && newConfig != prefs.config) {
                                    if (onConfigApplied != null) onConfigApplied(newConfig)
                                    else prefs.config = newConfig
                                }
                            }
                            if (shouldContinue()) AppUpdate.onReport(app, result.app)
                            if (shouldContinue() && result.plugins.isNotEmpty() && pluginManager?.isInitialized == true) {
                                pluginManager.sync(result.plugins, prefs.serverUrl, prefs.token)
                            }
                        }
                        sentAny = true
                    }
                }

                if (points.isEmpty() && records.isEmpty()) break
                if (!shouldContinue()) break
            }
            if (explicitAckFailure) {
                recordFailure(prefs, "server explicitly rejected plugin records or application logs")
                return SyncOutcome.RETRY
            }
            val remainingPoints = db.pendingCount() > 0
            val remainingRecords = recordsAcceptedThisRun && db.pendingRecordCount() > 0
            val remainingLogs = logsAcceptedThisRun &&
                prefs.config.logLevel != AppConfig.LOG_OFF &&
                L.readSince(prefs.logCursor, LOG_BUDGET_BYTES, prefs.config.logLevel).first.isNotEmpty()
            if (remainingPoints || remainingRecords || remainingLogs) {
                // 当前轮次已确认的数据安全落库；剩余批次交给 WorkManager 继续处理。
                prefs.nextAttemptAt = System.currentTimeMillis()
                return SyncOutcome.RETRY
            }
            return if (sentAny) SyncOutcome.SUCCESS else SyncOutcome.NO_WORK
        } catch (e: Exception) {
            val prefs = Prefs.get(context.applicationContext)
            recordFailure(prefs, e.toString())
            L.w("sync coordinator failed", e)
            return SyncOutcome.RETRY
        } finally {
            gate.leave()
        }
    }

    private fun recordFailure(prefs: Prefs, message: String) {
        val count = prefs.failCount + 1
        prefs.failCount = count
        prefs.nextAttemptAt = Plan.nextAttemptAfterFailure(System.currentTimeMillis(), count)
        prefs.lastError = message.take(200)
        L.w("upload failed ($count): ${message.take(160)}")
    }

    private fun deviceName(): String = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
}
