package com.kaicreator.location.core

import android.content.Context
import com.kaicreator.location.data.Db
import com.kaicreator.location.plugin.PluginManager
import com.kaicreator.location.service.TrackerService
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** 统一运行状态快照：服务、权限、调度、电量和退出证据使用同一套状态判断。 */
internal object RuntimeDiagnostics {
    fun status(context: Context, prefs: Prefs): RuntimeStatus = RuntimeState.classify(
        RuntimeStateInput(
            trackingEnabled = prefs.trackingEnabled,
            userStopped = prefs.userStopped,
            hasLocationPermission = Perms.hasLocation(context),
            hasBackgroundLocation = Perms.hasBackgroundLocation(context),
            exactAlarmAllowed = Scheduler.canScheduleExact(context),
            serviceRunning = TrackerService.isRunning,
            serviceForeground = TrackerService.isForegroundActive,
            lastStartFailure = prefs.lastStartFailure,
            lastServiceStartAt = prefs.lastServiceStartAt,
            lastServiceHeartbeatAt = prefs.lastServiceHeartbeatAt,
        )
    )

    fun build(
        context: Context,
        prefs: Prefs,
        db: Db,
        pluginManager: PluginManager?,
    ): JSONObject? = try {
        val power = PowerSnap.read(context)
        val exactAlarm = Scheduler.canScheduleExact(context)
        val status = status(context, prefs)
        val logsPending = if (prefs.config.logLevel == AppConfig.LOG_OFF) 0
            else L.readSince(prefs.logCursor, 36_000, prefs.config.logLevel).first.size
        JSONObject().apply {
            put("runtimeStatus", status.wireName)
            put("trackingEnabled", prefs.trackingEnabled)
            put("userStopped", prefs.userStopped)
            put("serviceRunning", TrackerService.isRunning)
            put("serviceForeground", TrackerService.isForegroundActive)
            put("lastServiceStartAt", prefs.lastServiceStartAt)
            put("lastServiceHeartbeatAt", prefs.lastServiceHeartbeatAt)
            put("lastStartFailure", prefs.lastStartFailure ?: JSONObject.NULL)
            put("lastExitAt", prefs.lastExitAt)
            put("lastExitReason", prefs.lastExitReason ?: JSONObject.NULL)
            put("lastExitDescription", prefs.lastExitDescription ?: JSONObject.NULL)
            put("lastExitImportance", prefs.lastExitImportance)
            put("lastExitStatus", prefs.lastExitStatus)
            put("exactAlarmAllowed", exactAlarm)
            put("bgLoc", Perms.hasBackgroundLocation(context))
            put("battExempt", Perms.ignoringBatteryOptimizations(context))
            put("notif", Perms.hasNotifications(context))
            put("phone", Perms.hasPhoneState(context))
            put("nearby", Perms.hasNearbyDevices(context))
            put("activity", Perms.hasActivityRecognition(context))
            put("canInstall", AppUpdate.canInstall(context))
            put("lastTickAt", prefs.lastTickAt)
            put("lastFixFailAt", prefs.lastFixFailAt)
            put("pendingPoints", db.pendingCount())
            put("pendingRecords", db.pendingRecordCount())
            put("plugins", if (pluginManager?.isInitialized == true) pluginManager.diagnostics() else JSONArray())
            put(
                "pluginsState",
                when {
                    pluginManager == null -> "not_loaded"
                    pluginManager.isInitialized -> "ready"
                    else -> "initializing"
                }
            )
            put("batteryPct", power.pct)
            put("charging", power.charging)
            put("powerSave", power.powerSave)
            put("tier", if (PowerSnap.tier(power) == PowerTier.LOW) "low" else "normal")
            put("highFreq", prefs.highFrequency)
            put("idleDueAt", prefs.idleDueAt)
            put("logsPending", logsPending)
        }
    } catch (e: JSONException) {
        L.w("runtime diagnostics JSON failed", e)
        null
    } catch (e: Exception) {
        L.w("runtime diagnostics failed", e)
        null
    }
}
