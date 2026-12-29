package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [PcmWrite]：模拟 AudioTrack 流式音轨（不在播放时写入非阻塞、缓冲满返回 0） */
class PcmWriteTest {
    /** 容量 [cap] 的缓冲；播放中每 sleep 一次消耗 [drainPerSleep] 样本；不在播放时不消耗 */
    private class FakeTrack(val cap: Int, val drainPerSleep: Int = 64, var playing0: Boolean = false) : PcmWrite.Sink {
        var fill = 0
        var total = 0
        var plays = 0
        var forced: ArrayDeque<Int> = ArrayDeque()
        override fun write(buf: FloatArray, off: Int, len: Int): Int {
            forced.removeFirstOrNull()?.let { return it }
            val n = minOf(cap - fill, len)
            // 播放中 WRITE_BLOCKING 会等空位：这里用「先写能写的」近似，满了返回 0 由调用方等
            fill += n; total += n
            return n
        }
        override val playing get() = playing0
        override fun play() { plays++; playing0 = true }
        override fun describe() = "fill=$fill playing=$playing0"
        fun sleep() { if (playing0) fill = maxOf(0, fill - drainPerSleep) }
    }

    private val buf = FloatArray(10_000) { it.toFloat() }

    @Test fun notPlayingFullBufferStartsPlaybackInsteadOfDropping() {
        // 真机 write=0 的情形：预缓冲 > 音轨缓冲、还没 play()
        val t = FakeTrack(cap = 1024)
        val problems = ArrayList<String>()
        var zeros = 0
        val n = PcmWrite.writeFully(t, buf, cancelled = { false }, onProblem = { problems += it }, onZero = { zeros++ }, sleep = { t.sleep() })
        assertEquals(buf.size, n)
        assertEquals(buf.size, t.total)
        assertEquals(1, t.plays)
        assertTrue(zeros > 0)
        assertTrue(problems.isEmpty())
    }

    @Test fun playingTrackRetriesUntilDrained() {
        val t = FakeTrack(cap = 512, playing0 = true)
        val n = PcmWrite.writeFully(t, buf, cancelled = { false }, onProblem = { error(it) }, sleep = { t.sleep() })
        assertEquals(buf.size, n)
        assertEquals(0, t.plays)
    }

    @Test fun cancelStopsWriting() {
        val t = FakeTrack(cap = 512, playing0 = true)
        var sleeps = 0
        val n = PcmWrite.writeFully(t, buf, cancelled = { sleeps >= 3 }, onProblem = { error(it) }, sleep = { sleeps++; t.sleep() })
        assertTrue(n < buf.size)
        assertEquals(t.total, n)
    }

    @Test fun errorCodeGivesUpWithLog() {
        val t = FakeTrack(cap = 4096, playing0 = true)
        t.forced.addLast(0)     // 0：满
        t.forced.addLast(-6)                         // ERROR_DEAD_OBJECT
        val problems = ArrayList<String>()
        val n = PcmWrite.writeFully(t, buf, cancelled = { false }, onProblem = { problems += it }, sleep = { t.sleep() })
        assertEquals(0, n)
        assertEquals(1, problems.size)
        assertTrue(problems[0], problems[0].contains("write=-6") && problems[0].contains("playing=true"))
    }

    @Test fun stallWhilePlayingGivesUpAfterTimeout() {
        val t = FakeTrack(cap = 256, drainPerSleep = 0, playing0 = true)
        var slept = 0L
        val problems = ArrayList<String>()
        val n = PcmWrite.writeFully(t, buf, cancelled = { false }, onProblem = { problems += it },
            sleep = { slept += it }, stallTimeoutMs = 100)
        assertEquals(256, n)
        assertEquals(100L, slept)
        assertEquals(1, problems.size)
    }

    @Test fun offsetAndLengthRespected() {
        val t = FakeTrack(cap = 100_000)
        val n = PcmWrite.writeFully(t, buf, off0 = 100, len = 900, cancelled = { false }, onProblem = { error(it) })
        assertEquals(900, n)
        assertEquals(900, t.total)
    }
}
