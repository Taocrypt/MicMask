package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Test

class PlayModeTest {
    @Test fun session() {
        assertEquals(PlayMode.UNKNOWN, PlayMode.fromSession(-1, -1))
        assertEquals(PlayMode.LIST, PlayMode.fromSession(2, 0))
        assertEquals(PlayMode.LIST, PlayMode.fromSession(3, -1))
        assertEquals(PlayMode.ONE, PlayMode.fromSession(1, 0))
        assertEquals(PlayMode.SHUFFLE, PlayMode.fromSession(2, 1))
        assertEquals(PlayMode.SHUFFLE, PlayMode.fromSession(-1, 2))
        assertEquals(PlayMode.SEQ, PlayMode.fromSession(0, 0))
        assertEquals(PlayMode.UNKNOWN, PlayMode.fromSession(-1, 0))
        // 往返
        for (m in listOf(PlayMode.LIST, PlayMode.ONE, PlayMode.SHUFFLE, PlayMode.SEQ)) { val (r, s) = PlayMode.toSession(m); assertEquals(m, PlayMode.fromSession(r, s)) }
    }

    @Test fun cycle() {
        var m = PlayMode.UNKNOWN
        val seen = ArrayList<Int>()
        repeat(5) { m = PlayMode.next(m); seen += m }
        assertEquals(listOf(PlayMode.LIST, PlayMode.ONE, PlayMode.SHUFFLE, PlayMode.SEQ, PlayMode.LIST), seen)
        assertEquals(PlayMode.SEQ, PlayMode.next(PlayMode.ONE, shuffle = false))
    }

    @Test fun acc() {
        assertEquals(AccLoop.REPEAT_ONE, PlayMode.nextAcc(AccLoop.REPEAT_ALL))
        assertEquals(AccLoop.ONE, PlayMode.nextAcc(AccLoop.REPEAT_ONE))
        assertEquals(AccLoop.REPEAT_ALL, PlayMode.nextAcc(AccLoop.ONE))
        assertEquals(PlayMode.SEQ, PlayMode.fromAcc(AccLoop.ONE))
    }
}
