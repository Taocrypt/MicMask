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

    @Test fun dumpsysParse() {
        val txt = """
MEDIA SESSION SERVICE (dumpsys media_session)
  Sessions Stack - have 3 sessions:
    MicMask com.taocrypt.micmask/MicMask/1 (userId=0)
      ownerPid=100, ownerUid=10922, userId=0
      package=com.taocrypt.micmask
      active=true
      state=PlaybackState {state=2, position=0, buffered position=0, speed=1.0, updated=10, actions=0, custom actions=[], active item id=-1, error=null}
      metadata: size=0, description=null, null, null
    MusicService com.netease.cloudmusic/MusicService/2 (userId=0)
      ownerPid=200, ownerUid=10100, userId=0
      package=com.netease.cloudmusic
      launchIntent=null
      active=true
      flags=3
      state=PlaybackState {state=3, position=61234, buffered position=0, speed=1.0, updated=987654, actions=3669967, custom actions=[], active item id=5, error=null}
      metadata: size=9, description=晴天, 周杰伦, 叶惠美
      queueTitle=null, size=0
    qq com.tencent.qqmusic/qq/3 (userId=0)
      ownerPid=300, ownerUid=10200, userId=0
      package=com.tencent.qqmusic
      active=false
      state=null
      metadata: size=3, description=A, B, C, D
""".trimIndent()
        val all = DumpSess.parse(txt)
        assertEquals(listOf("com.taocrypt.micmask", "com.netease.cloudmusic", "com.tencent.qqmusic"), all.map { it.pkg })
        val n = all[1]
        assertEquals(3, n.state); assertEquals(61234L, n.posMs); assertEquals(987654L, n.updated); assertEquals(3669967L, n.actions)
        assertEquals("晴天", n.title); assertEquals("周杰伦", n.artist); assertEquals("叶惠美", n.album)
        assertEquals("", all[0].title)
        assertEquals("A, B", all[2].title); assertEquals("C", all[2].artist); assertEquals(0, all[2].state)
        // 选会话：排除本 App，正在播放的优先
        assertEquals("com.netease.cloudmusic", DumpSess.pick(all, "com.tencent.qqmusic", "com.taocrypt.micmask")?.pkg)
        assertEquals("com.tencent.qqmusic", DumpSess.pick(all.filter { it.state != 3 }, "com.tencent.qqmusic", "com.taocrypt.micmask")?.pkg)
        assertNull(DumpSess.pick(all.take(1), "", "com.taocrypt.micmask"))
        assertTrue(DumpSess.parse("").isEmpty())
    }
}
