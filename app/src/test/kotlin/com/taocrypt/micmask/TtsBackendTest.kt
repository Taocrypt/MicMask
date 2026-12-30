package com.taocrypt.micmask

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsBackendTest {
    @Test fun cacheEvictsLeastRecentlyUsed() {
        val c = TtsPcmCache(maxSamples = 10)
        c.put("a", FloatArray(4) { 1f })
        c.put("b", FloatArray(4) { 2f })
        c.get("a")                       // a 变成最近使用
        c.put("c", FloatArray(4) { 3f }) // 超 10，挤掉 b
        assertNull(c.get("b"))
        assertArrayEquals(FloatArray(4) { 1f }, c.get("a"), 0f)
        assertEquals(2, c.size())
        c.put("huge", FloatArray(11))    // 单条超上限不收
        assertNull(c.get("huge"))
    }

    @Test fun cacheReturnsCopies() {
        val c = TtsPcmCache()
        val x = floatArrayOf(1f, 2f)
        c.put("k", x); x[0] = 9f
        val y = c.get("k")!!; y[1] = 9f
        assertArrayEquals(floatArrayOf(1f, 2f), c.get("k"), 0f)
    }

    @Test fun seedAndKey() {
        assertEquals(42L, TtsSeed.base(true, 42L))
        val r = TtsSeed.base(false, 42L, java.util.Random(1))
        assertTrue(r in 0 until Int.MAX_VALUE)
        assertEquals(45L, TtsSeed.forSegment(42L, 3))
        val a = TtsRequest("你好", "calm", 1, 1f, 15, 1f, 1.35f)
        assertEquals(a.cacheKey("gsv"), a.copy().cacheKey("gsv"))
        assertNotEquals(a.cacheKey("gsv"), a.copy(seed = 2).cacheKey("gsv"))
        assertNotEquals(a.cacheKey("gsv"), a.cacheKey("m5"))
    }
}
