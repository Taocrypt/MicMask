package micmask.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InputHistoryTest {
    private fun e(u: String, t: Long, n: String = "n$u") = InputHistory.Ext("content://x/$u", n, 1000L * t, t)

    @Test fun addDedupMovesToTop() {
        var l = emptyList<InputHistory.Ext>()
        l = InputHistory.add(l, e("a", 1)).first
        l = InputHistory.add(l, e("b", 2)).first
        l = InputHistory.add(l, e("a", 3, "新名字")).first
        assertEquals(listOf("content://x/a", "content://x/b"), l.map { it.uri })
        assertEquals("新名字", l[0].name); assertEquals(3L, l[0].time)
    }

    @Test fun trimToMax() {
        var l = emptyList<InputHistory.Ext>()
        var dropped = emptyList<InputHistory.Ext>()
        for (i in 1..5) InputHistory.add(l, e("f$i", i.toLong()), max = 3).let { l = it.first; dropped = dropped + it.second }
        assertEquals(listOf("content://x/f5", "content://x/f4", "content://x/f3"), l.map { it.uri })
        assertEquals(setOf("content://x/f1", "content://x/f2"), dropped.map { it.uri }.toSet())
    }

    @Test fun removeAndUpdate() {
        val l = listOf(e("a", 3), e("b", 2), e("c", 1))
        val r = InputHistory.remove(l, listOf("content://x/b"))
        assertEquals(listOf("content://x/a", "content://x/c"), r.map { it.uri })
        val u = InputHistory.update(r, "content://x/c", name = "改", durMs = 42)
        assertEquals("改", u[1].name); assertEquals(42L, u[1].durMs); assertEquals(l[0], u[0])
    }

    @Test fun encodeDecodeRoundTrip() {
        val l = listOf(e("a", 3, "名\t字\n有换行"), e("b", 2))
        val d = InputHistory.decode(InputHistory.encode(l))
        assertEquals(2, d.size); assertEquals("名 字 有换行", d[0].name); assertEquals(l[1], d[1])
        // 坏行、重复 URI、乱序
        val raw = "x\t1\tu\tn\n5\t1\tcontent://x/q\tq\n9\t2\tcontent://x/q\tq2\n7\t3\tcontent://x/r\tr\n\n1\t2"
        val d2 = InputHistory.decode(raw)
        assertEquals(listOf("content://x/q", "content://x/r"), d2.map { it.uri }); assertEquals("q2", d2[0].name)
        assertTrue(InputHistory.decode(null).isEmpty())
    }

    @Test fun reachable() {
        assertTrue(InputHistory.reachable { true })
        assertFalse(InputHistory.reachable { null })
        assertFalse(InputHistory.reachable { throw java.io.FileNotFoundException("gone") })
        assertFalse(InputHistory.reachable { throw SecurityException("no permission") })
    }
}
