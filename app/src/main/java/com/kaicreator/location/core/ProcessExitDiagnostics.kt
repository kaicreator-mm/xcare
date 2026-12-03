package com.kaicreator.location.core

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build

/** API 30+ 的系统进程退出证据。只记录最新且尚未处理的一条，避免重复上报。 */
internal object ProcessExitDiagnostics {
    fun capture(context: Context, prefs: Prefs) {
        if (Build.VERSION.SDK_INT < 30) return
        try {
            val manager = context.getSystemService(ActivityManager::class.java) ?: return
            val latest = manager.getHistoricalProcessExitReasons(context.packageName, 0, 8)
                .maxByOrNull { it.timestamp } ?: return
            if (latest.timestamp <= prefs.lastExitAt) return

            val reason = reasonName(latest.reason)
            val description = latest.description
                ?.replace(Regex("[\\r\\n\\t]+"), " ")
                ?.take(180)
            prefs.lastExitAt = latest.timestamp
            prefs.lastExitReason = reason
            prefs.lastExitDescription = description
            prefs.lastExitImportance = latest.importance
            prefs.lastExitStatus = latest.status
            // USER_REQUESTED 同时覆盖 force-stop 与从 Recents 移除任务，公开 API 不提供稳定的子原因。
            // 只记录退出证据；不据此永久关闭采集。应用内显式停止仍由 userStopped 持久化，
            // force-stop/Task Manager 的后台限制则由 Android 自身执行。
            L.w(
                "previous process exit: reason=$reason at=${latest.timestamp} " +
                    "importance=${latest.importance}" +
                    (description?.let { " description=$it" } ?: "")
            )
        } catch (e: Exception) {
            L.w("historical process exit query failed", e)
        }
    }

    internal fun reasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_UNKNOWN -> "unknown"
        ApplicationExitInfo.REASON_EXIT_SELF -> "exit_self"
        ApplicationExitInfo.REASON_SIGNALED -> "signaled"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "low_memory"
        ApplicationExitInfo.REASON_CRASH -> "crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "crash_native"
        ApplicationExitInfo.REASON_ANR -> "anr"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "initialization_failure"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission_change"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive_resource_usage"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "user_requested"
        ApplicationExitInfo.REASON_USER_STOPPED -> "user_stopped"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependency_died"
        ApplicationExitInfo.REASON_OTHER -> "other"
        ApplicationExitInfo.REASON_FREEZER -> "freezer"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "package_state_change"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "package_updated"
        else -> "unknown_$reason"
    }
}
