package com.kaicreator.location.core

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import com.kaicreator.location.work.Schedule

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
            if (isUserInitiatedStop(latest.reason, Build.VERSION.SDK_INT)) {
                // Android 14+ USER_REQUESTED 已不再兼作应用更新原因，可安全视为用户明确停止。
                prefs.userStopped = true
                prefs.trackingEnabled = false
                Scheduler.cancel(context)
                Schedule.cancelAll(context)
                L.w("user requested app stop; tracking and background work disabled until explicit re-enable")
            }
            L.w(
                "previous process exit: reason=$reason at=${latest.timestamp} " +
                    "importance=${latest.importance}" +
                    (description?.let { " description=$it" } ?: "")
            )
        } catch (e: Exception) {
            L.w("historical process exit query failed", e)
        }
    }

    internal fun isUserInitiatedStop(
        reason: Int,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean = reason == ApplicationExitInfo.REASON_USER_REQUESTED &&
        sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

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
