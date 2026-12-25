package micmask.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 阶段 B14：[AacLoop] 用假编码器跑。假编码器：[bufs] 个输入缓冲、每个装 [cap] 帧；每送一块数据生成若干个 1024 帧的输出，
 * 在 [latMs]（假时钟）之后才能取；这块的输出没被取完之前，它占的输入缓冲不还（模拟「输出满了就不收输入」）。
 * 假时钟只在 dequeue 带超时等待时前进（等多久走多久）。
 */
class AacLoopTest {
    private class Fake(
        val total: Long, val rate: Int = 44100, val bufs: Int = 4, val cap: Int = 8192, val latMs: Long = 5,
        val eosExtraMs: Long = 0, val eosNever: Boolean = false, val formatFirst: Boolean = true, val formatTwice: Boolean = false,
        val configBuf: Boolean = true, val noOutputAtAll: Boolean = false,
    ) : AacLoop.Enc {
        var clock = 0L
        var src = 0L
        val freeIn = ArrayDeque<Int>().apply { repeat(bufs) { addLast(it) } }
        class P(val size: Int, val pts: Long, val eos: Boolean, val config: Boolean, val ready: Long, val slot: Int, val lastOfSlot: Boolean)
        val pend = ArrayDeque<P>()
        var formatSent = false; var formats = 0; var muxStarted = 0; var written = 0; var bytes = 0L
        var eosQueued = false
        val held = HashMap<Int, P>()
        var nextIdx = 100

        override fun dequeueIn(timeoutUs: Long): Int {
            if (freeIn.isEmpty()) { clock += timeoutUs / 1000; return -1 }
            return freeIn.removeFirst()
        }
        override fun feed(idx: Int, ptsUs: Long): Int {
            val n = minOf(cap.toLong(), total - src).toInt()
            if (n <= 0) return 0
            src += n
            if (!noOutputAtAll) {
                val k = (n + 1023) / 1024
                for (i in 0 until k) pend.addLast(P(64, ptsUs + i * 1024L * 1_000_000 / rate, false, false, clock + latMs, idx, i == k - 1))
            } else freeIn.addLast(idx)
            return n
        }
        override fun queueEos(idx: Int, ptsUs: Long) {
            eosQueued = true
            if (!eosNever && !noOutputAtAll) pend.addLast(P(0, ptsUs, true, false, clock + latMs + eosExtraMs, idx, true))
        }
        override fun dequeueOut(o: AacLoop.Out, timeoutUs: Long): Int {
            fun ready() = pend.firstOrNull()?.takeIf { it.ready <= clock }
            if (!noOutputAtAll && formatFirst && !formatSent && pend.isNotEmpty() && pend.first().ready <= clock + timeoutUs / 1000) {
                clock = maxOf(clock, pend.first().ready); formatSent = true; formats++; return AacLoop.FORMAT_CHANGED
            }
            if (formatTwice && formatSent && formats == 1 && written >= 3) { formats++; return AacLoop.FORMAT_CHANGED }
            var p = ready()
            if (p == null && timeoutUs > 0) {
                val f = pend.firstOrNull()
                if (f != null && f.ready <= clock + timeoutUs / 1000) { clock = f.ready; p = f } else clock += timeoutUs / 1000
            }
            if (p == null) return AacLoop.TRY_AGAIN
            pend.removeFirst()
            if (configBuf && written == 0 && !p.eos && held.isEmpty() && o.size >= 0 && !configSent) {
                configSent = true; pend.addFirst(p)
                o.size = 2; o.ptsUs = 0; o.eos = false; o.config = true
                val i = nextIdx++; held[i] = P(2, 0, false, true, 0, -1, false); return i
            }
            o.size = p.size; o.ptsUs = p.pts; o.eos = p.eos; o.config = p.config
            val i = nextIdx++; held[i] = p; return i
        }
        var configSent = false
        override fun startMux() { muxStarted++ }
        override fun write(idx: Int, o: AacLoop.Out) { check(muxStarted == 1); written++; bytes += o.size }
        override fun releaseOut(idx: Int) { val p = held.remove(idx)!!; if (p.lastOfSlot && p.slot >= 0) freeIn.addLast(p.slot) }
    }

    @Test fun encodesWholeSongWithFewWaits() {
        // ph-1708：217.36 s、44.1 kHz 单声道
        val total = (217.36 * 44100).toLong()
        val f = Fake(total)
        val ps = ArrayList<Float>()
        val st = AacLoop.run(f, 44100, total, { f.clock }, progress = { ps.add(it) })
        assertEquals(total, st.fedFrames)
        assertEquals(total, st.encodedFrames)
        assertEquals(f.written, st.outBuffers)
        assertTrue(st.outBuffers >= total / 1024)
        assertEquals(1, f.muxStarted)
        // 每轮把现成的输出一次取完、输入一次填满，只在什么都没动时等：等待次数远少于输出帧数
        assertTrue("等待 ${st.waits} 次，输出 ${st.outBuffers} 帧", st.waits * 8 <= st.outBuffers + 16)
        assertTrue("假时钟用时 ${st.ms} ms，应在几秒内", st.ms < 5_000)
        // 进度单调、到 1
        assertEquals(1f, ps.last(), 0f)
        for (i in 1 until ps.size) assertTrue(ps[i] >= ps[i - 1])
        assertTrue("进度至少报几十次", ps.size >= 50)
    }

    @Test fun eosLateIsNotAFailure() {
        // EOS 迟到 20 秒：一直没输出但没过 30 秒，不判失败
        val f = Fake(100_000, eosExtraMs = 20_000)
        val st = AacLoop.run(f, 44100, 100_000, { f.clock })
        assertEquals(100_000L, st.encodedFrames)
        assertTrue(f.eosQueued)
    }

    @Test fun eosNeverTriggersWatchdog() {
        val f = Fake(100_000, eosNever = true)
        try { AacLoop.run(f, 44100, 100_000, { f.clock }); fail() } catch (e: AacLoop.Stall) {
            assertTrue(e.message!!, e.message!!.contains("EOS 已送") && e.message!!.contains("已开始写文件"))
            assertTrue("30 秒后才判（假时钟 ${f.clock}）", f.clock >= 30_000)
        }
    }

    @Test fun slowButSteadyOutputIsNotStall() {
        // 每块输出要 2 秒才出来（很慢），总时间远超 30 秒，但一直有输出：不能误判
        val f = Fake(44100L * 60, latMs = 2_000)
        val st = AacLoop.run(f, 44100, 44100L * 60, { f.clock })
        assertTrue(st.ms > 30_000)
        assertEquals(44100L * 60, st.encodedFrames)
    }

    @Test fun noOutputAtAllFailsAfter30s() {
        val f = Fake(44100L * 600, noOutputAtAll = true)
        try { AacLoop.run(f, 44100, 44100L * 600, { f.clock }); fail() } catch (e: AacLoop.Stall) {
            assertTrue(e.message!!, e.message!!.contains("还没给输出格式"))
        }
    }

    @Test fun outputFullBlocksInputUntilDrained() {
        // 只有 1 个输入缓冲、每块 1024 帧：输出不取走就拿不到输入；循环要先取输出，不能死等输入
        val f = Fake(50_000, bufs = 1, cap = 1024, latMs = 1)
        val st = AacLoop.run(f, 44100, 50_000, { f.clock })
        assertEquals(50_000L, st.fedFrames)
        assertEquals(((50_000 + 1023) / 1024), st.outBuffers)
    }

    @Test fun formatChangeHandling() {
        // 带 CODEC_CONFIG 的缓冲不写进文件
        val f = Fake(20_000)
        val st = AacLoop.run(f, 44100, 20_000, { f.clock })
        assertTrue(f.configSent)
        assertEquals(st.outBuffers, f.written)
        // 输出格式没来就出数据：失败
        val g = Fake(20_000, formatFirst = false, configBuf = false)
        try { AacLoop.run(g, 44100, 20_000, { g.clock }); fail() } catch (e: IllegalStateException) { assertTrue(e.message!!.contains("输出格式")) }
        // 格式变两次：失败
        val h = Fake(200_000, formatTwice = true)
        try { AacLoop.run(h, 44100, 200_000, { h.clock }); fail() } catch (e: IllegalStateException) { assertTrue(e.message!!.contains("两次")) }
    }

    @Test fun cancelStopsPromptly() {
        val f = Fake(44100L * 200)
        var n = 0
        try { AacLoop.run(f, 44100, 44100L * 200, { f.clock }, cancelled = { ++n > 5 }); fail() } catch (_: AacLoop.Cancelled) {}
        assertTrue(f.src < 44100L * 200)
    }
}
