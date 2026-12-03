package com.kaicreator.location.core

import org.junit.Assert.assertEquals
import org.junit.Test

class RuntimeStateTest {
    @Test
    fun distinguishesDisabledAndExplicitUserStop() {
        assertEquals(RuntimeStatus.DISABLED, RuntimeState.classify(RuntimeStateInput(trackingEnabled = false)))
        assertEquals(
            RuntimeStatus.USER_STOPPED,
            RuntimeState.classify(RuntimeStateInput(trackingEnabled = false, userStopped = true)),
        )
    }

    @Test
    fun missingLocationPermissionTakesPrecedence() {
        assertEquals(
            RuntimeStatus.PERMISSION_REQUIRED,
            RuntimeState.classify(RuntimeStateInput(trackingEnabled = true, hasLocationPermission = false)),
        )
    }

    @Test
    fun onlyForegroundServiceWithRecoveryCapabilitiesIsRunning() {
        val healthy = RuntimeStateInput(
            trackingEnabled = true,
            serviceRunning = true,
            serviceForeground = true,
        )
        assertEquals(RuntimeStatus.RUNNING, RuntimeState.classify(healthy))
        assertEquals(
            RuntimeStatus.DEGRADED,
            RuntimeState.classify(healthy.copy(hasBackgroundLocation = false)),
        )
        assertEquals(
            RuntimeStatus.DEGRADED,
            RuntimeState.classify(healthy.copy(exactAlarmAllowed = false)),
        )
        assertEquals(
            RuntimeStatus.DEGRADED,
            RuntimeState.classify(healthy.copy(serviceForeground = false)),
        )
    }

    @Test
    fun reportsMissingBackgroundCapabilityEvenWhenServiceIsNotRunning() {
        assertEquals(
            RuntimeStatus.DEGRADED,
            RuntimeState.classify(RuntimeStateInput(trackingEnabled = true, hasBackgroundLocation = false)),
        )
        assertEquals(
            RuntimeStatus.DEGRADED,
            RuntimeState.classify(RuntimeStateInput(trackingEnabled = true, exactAlarmAllowed = false)),
        )
    }

    @Test
    fun distinguishesStartFailureFromPreviouslyRunningServiceInterruption() {
        assertEquals(
            RuntimeStatus.DEGRADED,
            RuntimeState.classify(RuntimeStateInput(trackingEnabled = true, lastStartFailure = "start_denied")),
        )
        assertEquals(
            RuntimeStatus.SYSTEM_INTERRUPTED,
            RuntimeState.classify(RuntimeStateInput(trackingEnabled = true, lastServiceHeartbeatAt = 10L)),
        )
        assertEquals(
            RuntimeStatus.START_PENDING,
            RuntimeState.classify(RuntimeStateInput(trackingEnabled = true)),
        )
    }
}
