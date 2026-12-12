package com.taocrypt.micmask

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** mtknpu8：自动档按 NPU 余量直接用 0.25s 的判定 */
class AutoCutTest {
    /** MT6991 mtknpu4 实测：特征 p50 ~75 ms、合成 ~60 ms（并行）→ 用 0.25s */
    @Test fun npuParallelFits() = assertTrue(RvcAutoCut.fits(75, 60, serial = false))

    /** 8 Gen3 HuBERT 还在 CPU 时特征 ~118 ms 也能过并行线；超过一半块长就不改 */
    @Test fun parallelLimit() {
        assertTrue(RvcAutoCut.fits(125, 60, serial = false))
        assertFalse(RvcAutoCut.fits(126, 60, serial = false))
        assertFalse(RvcAutoCut.fits(60, 140, serial = false))
    }

    @Test fun serialUsesSum() {
        assertTrue(RvcAutoCut.fits(75, 100, serial = true))
        assertFalse(RvcAutoCut.fits(100, 80, serial = true))
    }

    @Test fun missingBenchKeepsStandard() {
        assertFalse(RvcAutoCut.fits(0, 60, serial = false))
        assertFalse(RvcAutoCut.fits(60, -1, serial = false))
    }
}
