package com.kaicreator.location.core

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncPrimitivesTest {
    @Test
    fun gateRejectsConcurrentUploaderAndReopensAfterOwnerLeaves() {
        val gate = SyncGate()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val first = executor.submit<Boolean> {
                if (!gate.tryEnter()) return@submit false
                try {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    true
                } finally {
                    gate.leave()
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(gate.tryEnter())
            release.countDown()
            assertTrue(first.get(5, TimeUnit.SECONDS))
            assertTrue(gate.tryEnter())
            gate.leave()
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun explicitNegativeAcksRetryButMissingLegacyAcksDoNot() {
        assertTrue(SyncAckPolicy.retryRecords(2, ackPresent = true, accepted = false))
        assertFalse(SyncAckPolicy.retryRecords(2, ackPresent = false, accepted = false))
        assertTrue(SyncAckPolicy.retryLogs(3, ackPresent = true, accepted = false))
        assertFalse(SyncAckPolicy.retryLogs(3, ackPresent = false, accepted = false))
        assertFalse(SyncAckPolicy.retryLogs(0, ackPresent = true, accepted = false))
    }

    @Test
    fun batchAckRequiresEveryPointToBeAccountedFor() {
        assertTrue(SyncBatchAck.pointsComplete(expected = 10, accepted = 9, rejected = 1))
        assertFalse(SyncBatchAck.pointsComplete(expected = 10, accepted = 9, rejected = 0))
        assertFalse(SyncBatchAck.pointsComplete(expected = 10, accepted = 10, rejected = -1))
        assertFalse(SyncBatchAck.pointsComplete(expected = 10, accepted = 10, rejected = 1))
        assertFalse(SyncBatchAck.pointsComplete(expected = 10, accepted = -1, rejected = 11))
        assertTrue(SyncBatchAck.pointsComplete(expected = 0, accepted = 0, rejected = 0))
    }
}
