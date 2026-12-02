package com.kaicreator.location.plugin.location

import org.junit.Assert.assertEquals
import org.junit.Test

/** v6 粗测先行判定矩阵(纯函数) */
class CoarsePolicyTest {
    private fun decide(hasLast: Boolean = true, dist: Double = 100.0, acc: Double? = 50.0, gate: Double = 200.0, maxAcc: Double = 400.0) =
        CoarsePolicy.decide(hasLast, dist, acc, gate, maxAcc)

    @Test fun noHistoryNeedsFirstPreciseFix() {
        assertEquals(CoarseVerdict.NO_HISTORY, decide(hasLast = false))
    }

    @Test fun stableCoarseSkipsGps() {
        assertEquals(CoarseVerdict.SKIP_GPS, decide(dist = 50.0, acc = 30.0))
        assertEquals(CoarseVerdict.SKIP_GPS, decide(dist = 200.0, acc = 100.0)) // 边界:等于 gate 仍算静止
    }

    @Test fun suspectedMoveWakesGps() {
        assertEquals(CoarseVerdict.NEED_PRECISE, decide(dist = 201.0, acc = 100.0))
        assertEquals(CoarseVerdict.NEED_PRECISE, decide(dist = 5000.0, acc = 20.0))
    }

    @Test fun unreliableCoarseNeverWakesGpsNorClaimsStationary() {
        // 基站漂移 800m > maxAcc → 记粗点交给宿主状态机弱处理,不点 GPS
        assertEquals(CoarseVerdict.UNRELIABLE_COARSE, decide(dist = 5000.0, acc = 800.0))
        // 粗测没有精度字段同理
        assertEquals(CoarseVerdict.UNRELIABLE_COARSE, decide(dist = 10.0, acc = null))
    }

    @Test fun accuracyBoundaryInclusive() {
        assertEquals(CoarseVerdict.SKIP_GPS, decide(dist = 0.0, acc = 400.0))   // acc == maxAcc 仍算可靠
        assertEquals(CoarseVerdict.UNRELIABLE_COARSE, decide(dist = 0.0, acc = 400.1))
    }
}
