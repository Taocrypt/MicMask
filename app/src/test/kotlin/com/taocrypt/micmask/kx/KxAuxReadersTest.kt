package com.taocrypt.micmask.kx

import org.junit.Assert.assertEquals
import org.junit.Test

/** 诊断：kX 载入行「引用伴奏输入 KX_FX(0/1) 的插件数」 */
class KxAuxReadersTest {
    private fun img(codes: List<IntArray>, progs: List<Pair<Int, Int>>): IntArray {
        val init = IntArray(20)
        val out = ArrayList<Int>()
        out += listOf(KxCompiler.MAGIC, init.size, codes.size, progs.size, 0, 0, 8, 9, 10, 11, 12, 13, 0, 0, 0, 0)
        out += init.toList()
        for (c in codes) out += c.toList()
        for ((s, l) in progs) { val p = IntArray(KxCompiler.PROG_INTS); p[0] = s; p[1] = l; out += p.toList() }
        return out.toIntArray()
    }

    @Test fun countsPluginsReadingAux() {
        // 插件 0 读 KX_FX(0)（槽 12）；插件 1 只读话筒（槽 8）；插件 2 读 KX_FX(1)（槽 13）
        val codes = listOf(intArrayOf(0, 14, 12, 7, 7), intArrayOf(0, 15, 8, 7, 7), intArrayOf(0, 16, 7, 13, 7))
        assertEquals(2, KxCompiler.auxReaders(img(codes, listOf(0 to 1, 1 to 1, 2 to 1))))
        // 写进 aux 槽（结果操作数）不算读
        assertEquals(0, KxCompiler.auxReaders(img(listOf(intArrayOf(0, 12, 8, 7, 7)), listOf(0 to 1))))
        assertEquals(-1, KxCompiler.auxReaders(IntArray(3)))
    }
}
