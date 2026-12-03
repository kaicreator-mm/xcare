package com.kaicreator.location.core

import java.util.concurrent.locks.ReentrantLock

/** 单进程同步门：不排队重复上传；忙时由调用方按现有退避策略稍后重试。 */
internal class SyncGate {
    private val lock = ReentrantLock()

    fun tryEnter(): Boolean = lock.tryLock()

    fun leave() = lock.unlock()
}

/** 服务端点位 ACK 必须覆盖本批次的 accepted + rejected，才允许本地整批确认。 */
internal object SyncBatchAck {
    fun pointsComplete(expected: Int, accepted: Int, rejected: Int): Boolean =
        expected >= 0 && accepted >= 0 && rejected >= 0 &&
            accepted.toLong() + rejected.toLong() == expected.toLong()
}

/** 只有服务端显式拒绝才进入快速退避；旧协议缺少 ACK 字段时保留本地数据但不制造无效重试。 */
internal object SyncAckPolicy {
    fun retryRecords(count: Int, ackPresent: Boolean, accepted: Boolean): Boolean =
        count > 0 && ackPresent && !accepted

    fun retryLogs(count: Int, ackPresent: Boolean, accepted: Boolean): Boolean =
        count > 0 && ackPresent && !accepted
}
