package com.kaicreator.location.core

import android.app.ApplicationExitInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class ProcessExitDiagnosticsTest {
    @Test
    fun mapsCommonSystemExitReasons() {
        assertEquals("low_memory", ProcessExitDiagnostics.reasonName(ApplicationExitInfo.REASON_LOW_MEMORY))
        assertEquals("crash", ProcessExitDiagnostics.reasonName(ApplicationExitInfo.REASON_CRASH))
        assertEquals("anr", ProcessExitDiagnostics.reasonName(ApplicationExitInfo.REASON_ANR))
        assertEquals("user_stopped", ProcessExitDiagnostics.reasonName(ApplicationExitInfo.REASON_USER_STOPPED))
        assertEquals("package_updated", ProcessExitDiagnostics.reasonName(ApplicationExitInfo.REASON_PACKAGE_UPDATED))
        assertEquals("freezer", ProcessExitDiagnostics.reasonName(ApplicationExitInfo.REASON_FREEZER))
    }

    @Test
    fun onlyUnambiguousAndroid14UserRequestDisablesTracking() {
        assertEquals(true, ProcessExitDiagnostics.isUserInitiatedStop(ApplicationExitInfo.REASON_USER_REQUESTED, 34))
        // Android 13 and earlier also used USER_REQUESTED for app updates.
        assertEquals(false, ProcessExitDiagnostics.isUserInitiatedStop(ApplicationExitInfo.REASON_USER_REQUESTED, 33))
        // USER_STOPPED means the Android multi-user profile stopped, not this app's stop button.
        assertEquals(false, ProcessExitDiagnostics.isUserInitiatedStop(ApplicationExitInfo.REASON_USER_STOPPED, 34))
        assertEquals(false, ProcessExitDiagnostics.isUserInitiatedStop(ApplicationExitInfo.REASON_LOW_MEMORY, 34))
    }

    @Test
    fun preservesUnknownReasonCode() {
        assertEquals("unknown_999", ProcessExitDiagnostics.reasonName(999))
    }
}
