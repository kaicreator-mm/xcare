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
        assertTrue(result.recordsAckPresent)
        assertFalse(result.logsAccepted)
        assertTrue(result.logsAckPresent)
    }

    @Test
    fun onlyExplicitTrueAcknowledgesRecordsAndLogs() {
        val result = uploader.parseResponse(
            200,
            """{"ok":true,"accepted":1,"rejected":0,"recordsAccepted":true,"logsAccepted":true}""",
            1,
        ) as UploadResult.Success
        assertTrue(result.recordsAccepted)
        assertTrue(result.recordsAckPresent)
        assertTrue(result.logsAccepted)
        assertTrue(result.logsAckPresent)
    }

    @Test
    fun missingOrIncompletePointAcknowledgementFailsClosed() {
        assertTrue(
            uploader.parseResponse(200, """{"ok":true,"rejected":0}""", 1) is UploadResult.Failure
        )
        assertTrue(
            uploader.parseResponse(200, """{"ok":true,"accepted":1,"rejected":0}""", 2) is UploadResult.Failure
        )
        assertTrue(
            uploader.parseResponse(200, """{"ok":true,"accepted":2,"rejected":0}""", 1) is UploadResult.Failure
        )
    }

    @Test
    fun missingOptionalAckFieldsAreNotTreatedAsAccepted() {
        val result = uploader.parseResponse(
            200,
            """{"ok":true,"accepted":0,"rejected":0}""",
            0,
        ) as UploadResult.Success
        assertFalse(result.recordsAccepted)
        assertFalse(result.recordsAckPresent)
        assertFalse(result.logsAccepted)
        assertFalse(result.logsAckPresent)
    }

    @Test
    fun missingOkFlagFailsClosed() {
        val result = uploader.parseResponse(200, """{"accepted":1,"rejected":0}""", 1)
        assertTrue(result is UploadResult.Failure)
    }
}
