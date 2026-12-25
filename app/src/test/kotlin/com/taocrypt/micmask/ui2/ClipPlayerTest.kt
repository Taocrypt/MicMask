package com.taocrypt.micmask.ui2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 阶段 B13（用户 12-23 16:02：试听切到另一个文件，之前那条还在响、停不下来）：试听播放器状态机。
 * 假引擎记下每次打开的播放器，检查任何时候最多一个没释放、按钮状态和进度跟着当前那一条。
 */
class ClipPlayerTest {

    private class Fake : ClipEngine {
        inner class H(val src: String, var pos: Int, val dur: Int, val done: (ClipEngine.Handle) -> Unit) : ClipEngine.Handle {
            var released = false
            override fun position() = pos
            override fun duration() = dur
            override fun seekTo(ms: Int) { pos = ms }
            override fun release() { check(!released) { "重复释放" }; released = true }
            fun finish() = done(this)
        }
        val opened = ArrayList<H>()
        var failNext = false
        var fails = 0
        override fun start(ctx: android.content.Context?, src: String, startMs: Int, onDone: (ClipEngine.Handle) -> Unit): ClipEngine.Handle {
            if (failNext) { failNext = false; throw IllegalStateException("打不开") }
            return H(src, startMs, 10_000, onDone).also { opened += it }
        }
        override fun fail(ctx: android.content.Context?, t: Throwable) { fails++ }
        fun alive() = opened.count { !it.released }
    }

    private val a = File("/x/a_mix.wav"); private val v = File("/x/a_vocal.wav")
    private val o = File("/x/a_vocal_orig.wav"); private val i = File("/x/a_inst.wav")

    @Test fun switchingStopsAndReleasesPrevious() {
        val e = Fake(); val p = ClipPlayer(e)
        val tracks = listOf(a, v, o, i)
        // 结果区四条依次点「试听」：每次只有一个播放器活着，按钮只在当前那条显示「停止」
        for (f in tracks) {
            val k = ClipKeys.fileResult(f)
            p.toggle(null, k, f)
            assertEquals(1, e.alive())
            assertTrue(p.isPlaying(k))
            for (g in tracks - f) assertFalse(p.isPlaying(ClipKeys.fileResult(g)))
        }
        assertEquals(4, e.opened.size)
        assertEquals(ClipPlayer.fileSrc(i), e.opened.last().src)
        // 再点当前那条 = 停，全部释放
        p.toggle(null, ClipKeys.fileResult(i), i)
        assertEquals(0, e.alive()); assertNull(p.playingKey)
    }

    @Test fun inputResultAndHistoryShareOnePlayer() {
        val e = Fake(); val p = ClipPlayer(e)
        val in1 = ClipKeys.fileInput("content://doc/1"); val in2 = ClipKeys.fileInput("content://doc/2")
        assertNotEquals(in1, in2)                                    // 换了输入文件就不是同一条
        p.play(null, in1, "content://doc/1", 0)
        p.toggle(null, ClipKeys.fileResult(a), a)                    // 输入在播时点结果试听
        assertEquals(1, e.alive()); assertTrue(p.isPlaying(ClipKeys.fileResult(a)))
        p.play(null, in2, "content://doc/2", 3000)                   // 从历史输入换了一条，拖到 3 s 开始播
        assertEquals(1, e.alive()); assertFalse(p.isPlaying(in1)); assertTrue(p.isPlaying(in2))
        assertEquals(3000, p.positionMs())                           // 进度读的是当前这条
        p.seekTo(5000); assertEquals(5000, p.positionMs())
        // 文字转语音页也是同一个播放器
        p.toggle(null, ClipKeys.ttsLib(File("/t/lib1.wav")), File("/t/lib1.wav"))
        assertEquals(1, e.alive()); assertFalse(p.isPlaying(in2))
    }

    @Test fun keepOnlyStopsWhatLeftThePage() {
        val e = Fake(); val p = ClipPlayer(e)
        val in1 = ClipKeys.fileInput("content://doc/1")
        p.play(null, ClipKeys.fileResult(v), ClipPlayer.fileSrc(v), 0)
        // 选了新音频：结果卡片收起（resultFile = null），输入在解码 → 页面上没有这条了
        p.keepOnly(ClipKeys.FILE, listOf(in1))
        assertEquals(0, e.alive()); assertNull(p.playingKey)
        // 还在页面上的不停
        p.play(null, in1, "content://doc/1", 0)
        p.keepOnly(ClipKeys.FILE, listOf(in1, ClipKeys.fileResult(a)))
        assertTrue(p.isPlaying(in1))
        // 别的页的 key 不归文件页管
        p.keepOnly(ClipKeys.TTS, emptyList())
        assertTrue(p.isPlaying(in1))
    }

    @Test fun leavingPageStopsOnlyOwnKeys() {
        val e = Fake(); val p = ClipPlayer(e)
        p.play(null, ClipKeys.ttsResult(File("/t/r.wav")), "file:///t/r.wav", 0)
        p.stopIf { it.startsWith(ClipKeys.FILE) }                    // 文件页退出时，文字转语音页的不停
        assertEquals(1, e.alive())
        p.stopIf { it.startsWith(ClipKeys.TTS) }
        assertEquals(0, e.alive())
        p.stop(); p.stop()                                          // 没在播时停也没事，不重复释放
    }

    @Test fun completionAndFailure() {
        val e = Fake(); val p = ClipPlayer(e)
        val k = ClipKeys.fileResult(a)
        p.toggle(null, k, a)
        val h1 = e.opened.last()
        e.opened.last().finish()                                     // 播完：按钮回到「试听」，播放器释放
        assertNull(p.playingKey); assertTrue(h1.released); assertEquals(0, p.positionMs())
        // 播完回调来自已经被换掉的旧播放器（不会发生，但要保证不把当前那条的状态清掉）
        p.toggle(null, k, a); val h2 = e.opened.last()
        p.toggle(null, ClipKeys.fileResult(v), v)
        assertTrue(h2.released)
        h2.finish()
        assertTrue(p.isPlaying(ClipKeys.fileResult(v))); assertEquals(1, e.alive())
        // 打不开：上一条照样停掉，不留播放器，提示一次
        e.failNext = true
        assertFalse(p.play(null, ClipKeys.fileResult(o), ClipPlayer.fileSrc(o), 0))
        assertEquals(0, e.alive()); assertNull(p.playingKey); assertEquals(1, e.fails)
    }

    @Test fun keysCarryTheFile() {
        assertEquals("file:res|/x/a_mix.wav", ClipKeys.fileResult(a))
        assertNotEquals(ClipKeys.fileResult(a), ClipKeys.fileResult(File("/y/a_mix.wav")))
        assertTrue(ClipKeys.fileInput("content://x").startsWith(ClipKeys.FILE))
        assertTrue(ClipKeys.ttsResult(a).startsWith(ClipKeys.TTS))
        assertEquals("file:///x/a_mix.wav", ClipPlayer.fileSrc(a))
    }
}
