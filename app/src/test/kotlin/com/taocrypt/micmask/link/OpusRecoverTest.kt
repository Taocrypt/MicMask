package com.taocrypt.micmask.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 12-09 真机：Concentus 编码抛 AssertionError 打断发送。纯 JVM，只用共享协议文件，不调 tr()。
 * 满幅 1500 Hz 方波在 Concentus 1.0.2 上稳定触发内部断言（沙箱实测：第 74 帧起，之后同一编码器每帧都抛）。
 */
class OpusRecoverTest {
    private fun square(hz: Double, frames: Int): ShortArray { var ph = 0.0; return ShortArray(480 * frames) { ph += hz / 48000; if (ph % 1 < 0.5) 32767 else -32768 } }

    /** 复现：裸 encode 会抛 AssertionError 且之后一直抛；encodeSafe 不抛、每帧都有包、包能解 */
    @Test fun encodeSafeRecovers() {
        val x = square(1500.0, 300)
        val raw = MmOpusEncoder()
        var firstFail = -1; var fails = 0
        for (k in 0 until 300) try { raw.encode(x, k * 480) } catch (t: AssertionError) { if (firstFail < 0) firstFail = k; fails++ }
        assertTrue("应能复现 Concentus 断言（firstFail=$firstFail）", firstFail in 1..299)
        assertEquals("出错后旧编码器每帧都抛", 300 - firstFail, fails)

        val enc = MmOpusEncoder(); val dec = MmOpusDecoder()
        for (k in 0 until 300) { val p = enc.encodeSafe(x, k * 480); assertNotNull(p); assertEquals(480, dec.decode(p!!).size) }
        assertTrue(enc.errors in 1..10)
        assertTrue(enc.lastError is AssertionError)
    }

    /** 参数与改动前逐项相同：与直接用 Concentus 按原参数（48 kbps / 复杂度 5 / VOIP / FEC / 丢包 10% / DTX 关 / VOICE）编出的字节完全一致 */
    @Test fun paramsUnchanged() {
        val raw = io.github.jaredmdobson.concentus.OpusEncoder(48000, 1, io.github.jaredmdobson.concentus.OpusApplication.OPUS_APPLICATION_VOIP).apply {
            setBitrate(48_000); setComplexity(5); setUseInbandFEC(true); setPacketLossPercent(10); setUseDTX(false)
            setSignalType(io.github.jaredmdobson.concentus.OpusSignal.OPUS_SIGNAL_VOICE)
        }
        val mm = MmOpusEncoder(); val x = PV2.sine(440.0, 480 * 50); val o = ByteArray(1500)
        for (k in 0 until 50) { val n = raw.encode(x, k * 480, 480, o, 0, o.size); assertTrue(o.copyOf(n).contentEquals(mm.encodeSafe(x, k * 480)!!)) }
    }

    /** 解码出错 → reset 后照常解码 */
    @Test fun decoderReset() {
        val enc = MmOpusEncoder(); val dec = MmOpusDecoder()
        val p = enc.encode(PV2.sine(440.0, 480))
        dec.testFailNext = 1
        assertTrue(runCatching { dec.decode(p) }.isFailure)
        dec.reset(); assertEquals(1L, dec.errors)
        assertEquals(480, dec.decode(enc.encode(PV2.sine(440.0, 480, phase0 = 480))).size)
    }

    private class Rx : MmSessionListener { val n = AtomicInteger(); override fun onPcm(s: MmSession, pcm: ShortArray) { n.incrementAndGet() } }

    private fun link(rx: Rx, logs: MutableList<String>): Triple<MmLinkServer, MmSession, MmSession> {
        var ss: MmSession? = null
        val srv = MmLinkServer(0, PV2.cfg(1, MmLink.CAP_RECV, rxPref = MmLink.CODEC_OPUS), { "333333" }, { rx }, { ss = it })
        srv.start()
        val c = MmLinkClient.connect("127.0.0.1", srv.boundPort, PV2.cfg(2, MmLink.CAP_SEND), "333333", true, object : MmSessionListener {}, { logs += it })
        assertTrue(PV2.waitFor(3000) { ss?.peerCaps != null && c.peerCaps != null })
        return Triple(srv, ss!!, c)
    }

    /** 会话层：持续触发断言的输入照常发送，会话不结束；有 W 级日志行（isWarn）且限频 */
    @Test fun sessionSurvivesEncoderAssert() {
        val rx = Rx(); val logs = CopyOnWriteArrayList<String>()
        val (srv, _, c) = link(rx, logs)
        try {
            assertEquals(MmLink.CODEC_OPUS, c.txCodec)
            val x = square(1500.0, 300)
            for (k in 0 until 300) { c.sendPcm(x, k * 480, 480); Thread.sleep(1) }
            assertTrue(PV2.waitFor(3000) { rx.n.get() >= 290 })
            assertFalse(c.closed)
            assertTrue(c.txCodecErrors >= 1)
            val warns = logs.filter { MmSession.isWarn(it) }
            assertTrue("W 行：$warns", warns.isNotEmpty() && warns.size <= 2)
        } finally { c.close(); srv.stop() }
    }

    /** 连续出错（5 秒内 50 次）才结束会话，原因写明 */
    @Test fun sessionClosesAfterRepeatedFailures() {
        val rx = Rx(); val logs = CopyOnWriteArrayList<String>()
        val (srv, _, c) = link(rx, logs)
        try {
            c.testEncFail = 49
            val x = PV2.sine(440.0, 480 * 60)
            for (k in 0 until 49) c.sendPcm(x, k * 480, 480)
            assertFalse("49 次还不该结束", c.closed)
            c.testEncFail = 1
            c.sendPcm(x, 49 * 480, 480)
            assertTrue(c.closed)
            assertTrue(c.closeReason, c.closeReason.startsWith("Opus 编码连续出错"))
        } finally { c.close(); srv.stop() }
    }
}
