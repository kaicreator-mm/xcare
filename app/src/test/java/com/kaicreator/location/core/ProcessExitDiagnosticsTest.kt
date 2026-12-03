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
    fun recordsGenericUserRequestedExitWithoutTreatingItAsAnAppPreference() {
        assertEquals("user_requested", ProcessExitDiagnostics.reasonName(ApplicationExitInfo.REASON_USER_REQUESTED))
        assertEquals("user_stopped", ProcessExitDiagnostics.reasonName(ApplicationExitInfo.REASON_USER_STOPPED))
    }

    @Test
    fun preservesUnknownReasonCode() {
        assertEquals("unknown_999", ProcessExitDiagnostics.reasonName(999))
    }
}
