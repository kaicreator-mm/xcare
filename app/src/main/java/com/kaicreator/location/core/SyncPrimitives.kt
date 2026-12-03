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
        expected >= 0 && accepted >= 0 && rejected >= 0 && accepted + rejected >= expected
}
