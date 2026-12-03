package com.kaicreator.location.core

/** 运行状态描述当前实际能力，不把持久化的旧 RUNNING 标志当作事实。 */
internal enum class RuntimeStatus(val wireName: String, val label: String) {
    DISABLED("disabled", "未启用"),
    USER_STOPPED("user_stopped", "用户已停止"),
    PERMISSION_REQUIRED("permission_required", "缺少定位权限"),
    START_PENDING("start_pending", "等待启动"),
    SYSTEM_INTERRUPTED("system_interrupted", "服务中断"),
    DEGRADED("degraded", "受系统限制"),
    RUNNING("running", "运行中"),
}

internal data class RuntimeStateInput(
    val trackingEnabled: Boolean,
    val userStopped: Boolean = false,
    val hasLocationPermission: Boolean = true,
    val hasBackgroundLocation: Boolean = true,
    val exactAlarmAllowed: Boolean = true,
    val serviceRunning: Boolean = false,
    val serviceForeground: Boolean = false,
    val lastStartFailure: String? = null,
    val lastServiceStartAt: Long = 0L,
    val lastServiceHeartbeatAt: Long = 0L,
)

internal object RuntimeState {
    fun classify(input: RuntimeStateInput): RuntimeStatus {
        if (!input.trackingEnabled) {
            return if (input.userStopped) RuntimeStatus.USER_STOPPED else RuntimeStatus.DISABLED
        }
        if (!input.hasLocationPermission) return RuntimeStatus.PERMISSION_REQUIRED
        if (!input.hasBackgroundLocation || !input.exactAlarmAllowed) return RuntimeStatus.DEGRADED
        if (input.serviceRunning) {
            return if (
                !input.serviceForeground ||
                !input.hasBackgroundLocation ||
                !input.exactAlarmAllowed
            ) RuntimeStatus.DEGRADED else RuntimeStatus.RUNNING
        }
        if (!input.lastStartFailure.isNullOrBlank()) return RuntimeStatus.DEGRADED
        if (input.lastServiceHeartbeatAt > 0L || input.lastServiceStartAt > 0L) {
            return RuntimeStatus.SYSTEM_INTERRUPTED
        }
        return RuntimeStatus.START_PENDING
    }
}
