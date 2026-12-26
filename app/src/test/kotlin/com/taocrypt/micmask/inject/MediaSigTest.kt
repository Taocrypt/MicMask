package com.taocrypt.micmask.inject

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaSigTest {
    @Test fun sessionsArgsAosp() {
        // android11 → 16：getSessions(ComponentName, int)
        assertEquals(listOf(null, 0), MediaSig.sessionsArgs(listOf("ComponentName", "int"), 0))
        assertNull(MediaSig.sessionsArgs(listOf("int", "ComponentName")))
        assertNull(MediaSig.sessionsArgs(emptyList()))
    }

    @Test fun keyArgsAosp() {
        val a = MediaSig.keyArgs(listOf("String", "boolean", "KeyEvent", "boolean"), "com.android.shell")!!
        assertEquals("com.android.shell", a[0]); assertEquals(false, a[1]); assertSame(MediaSig.KEY, a[2]); assertEquals(false, a[3])
        val o = MediaSig.keyArgs(listOf("KeyEvent", "boolean"))!!   // android 8.x
        assertSame(MediaSig.KEY, o[0]); assertEquals(false, o[1])
        assertNull(MediaSig.keyArgs(listOf("KeyEvent")))
    }

    @Test fun chooseFirstRecognized() {
        val c = listOf("x" to listOf("KeyEvent"), "y" to listOf("String", "boolean", "KeyEvent", "boolean"), "z" to listOf("KeyEvent", "boolean"))
        val r = MediaSig.choose(c) { MediaSig.keyArgs(it) }!!
        assertEquals("y", r.first)
        assertNull(MediaSig.choose(listOf("x" to listOf("int"))) { MediaSig.keyArgs(it) })
    }

    @Test fun dispatchNamesAndCodes() {
        assertEquals("play-pause", MediaSig.dispatchName(MediaCmd.TOGGLE))
        assertEquals("next", MediaSig.dispatchName(MediaCmd.NEXT))
        assertEquals("previous", MediaSig.dispatchName(MediaCmd.PREV))
        assertEquals("play", MediaSig.dispatchName(MediaCmd.PLAY))
        assertEquals("pause", MediaSig.dispatchName(MediaCmd.PAUSE))
        assertNull(MediaSig.dispatchName(MediaCmd.SEEK)); assertNull(MediaSig.dispatchName(MediaCmd.REPEAT))
        assertEquals(85, MediaSig.keyCode(MediaCmd.TOGGLE)); assertEquals(87, MediaSig.keyCode(MediaCmd.NEXT)); assertEquals(88, MediaSig.keyCode(MediaCmd.PREV))
        assertEquals(126, MediaSig.keyCode(MediaCmd.PLAY)); assertEquals(127, MediaSig.keyCode(MediaCmd.PAUSE))
    }

    @Test fun shFailed() {
        assertFalse(MediaSig.shFailed(""))
        assertTrue(MediaSig.shFailed("ERR timeout"))
        assertTrue(MediaSig.shFailed("Exception occurred while executing 'dispatch':"))
        assertTrue(MediaSig.shFailed("Unknown service media_session"))
    }

    @Test fun onceLog() {
        val out = mutableListOf<String>()
        val o = OnceLog { _, m -> out += m }
        o.note("a", false, "a1"); o.note("a", false, "a2"); o.note("a", true, "a3"); o.note("a", true, "a4"); o.note("b", false, "b1")
        assertEquals(listOf("a1", "a3", "b1"), out)
    }
}
