package com.kaicreator.location.core

/**
 * 调度决策,全部是纯函数(便于单测):
 * - 记录周期以“本周期起点”为基准对齐;周期被打断(进程被杀后重启)时,距上次记录满半个周期就立即补记。
 * - 上报失败按 1、2、4 … 分钟退避,封顶 60 分钟;成功后回到正常上报周期。
 */
internal object Plan {
    private const val BACKOFF_BASE_MS = 60_000L
    private const val BACKOFF_MAX_MS = 60 * 60_000L
    private const val MIN_GAP_MS = 10_000L

    /** 是否该采样:[now,lastTickAt] 之外(时钟回拨)、从未采样、或距上次采样已满半个周期 */
    fun shouldTick(lastTickAt: Long, intervalSec: Int, now: Long): Boolean {
        if (lastTickAt <= 0 || now < lastTickAt) return true
        return now - lastTickAt >= intervalSec * 1000L / 2
    }

    /**
     * 下一次记录闹钟的时刻。以 [lastTickAt] 为基准保持周期对齐;
     * 基准过旧(闹钟丢失、服务被重复拉起)或算出来的时刻离现在太近,都从现在重新起算。
     */
    fun nextTickAt(lastTickAt: Long, intervalSec: Int, now: Long): Long {
        val interval = intervalSec * 1000L
        val base = if (lastTickAt <= 0 || now < lastTickAt || now - lastTickAt >= interval) now else lastTickAt
        val at = base + interval
        return if (at < now + MIN_GAP_MS) now + interval else at
    }

    fun uploadDue(pending: Long, nextAttemptAt: Long, now: Long): Boolean =
        pending > 0 && now >= nextAttemptAt

    fun nextAttemptAfterSuccess(now: Long, uploadIntervalSec: Int): Long =
        now + uploadIntervalSec * 1000L

    /** 失败第 [failCount](从 1 起)次后的下次尝试时刻 */
    fun nextAttemptAfterFailure(now: Long, failCount: Int): Long {
        val shift = (failCount - 1).coerceIn(0, 10)
        val delay = (BACKOFF_BASE_MS shl shift).coerceAtMost(BACKOFF_MAX_MS)
        return now + delay
    }
}
