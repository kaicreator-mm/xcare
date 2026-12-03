package com.kaicreator.location.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UploaderAckTest {
    private val uploader = Uploader("https://example.invalid/report", "test-token")

    @Test
    fun falseAcknowledgementsAreNotTreatedAsFieldPresence() {
        val result = uploader.parseResponse(
            200,
            """{"ok":true,"accepted":1,"rejected":0,"recordsAccepted":false,"logsAccepted":false}""",
            1,
        ) as UploadResult.Success
        assertFalse(result.recordsAccepted)
        assertFalse(result.logsAccepted)
    }

    @Test
    fun onlyExplicitTrueAcknowledgesRecordsAndLogs() {
        val result = uploader.parseResponse(
            200,
            """{"ok":true,"accepted":1,"rejected":0,"recordsAccepted":true,"logsAccepted":true}""",
            1,
        ) as UploadResult.Success
        assertTrue(result.recordsAccepted)
        assertTrue(result.logsAccepted)
    }

    @Test
    fun missingOkFlagFailsClosed() {
        val result = uploader.parseResponse(200, """{"accepted":1,"rejected":0}""", 1)
        assertTrue(result is UploadResult.Failure)
    }
}
