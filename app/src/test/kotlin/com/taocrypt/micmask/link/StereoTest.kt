package com.taocrypt.micmask.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** 协议修订 2（B9b）：立体声帧、能力协商、默认混单声道、多声道播放缓冲 */
class StereoTest {
    private val L = PV2.sine(440.0, 480 * 100)
    private val R = PV2.sine(1000.0, 480 * 100)

    /** 立体声 Opus 编解码往返：左右分离（各自频率的能量比 > 20 dB） */
    @Test fun opusStereoSeparation() {
        val enc = MmOpusEncoder(MmLink.STEREO_BITRATE, channels = 2); val dec = MmOpusDecoder(2)
        val st = PV2.interleave(L, R)
        val out = ArrayList<Short>()
        for (k in 0 until 100) { val p = enc.encode(st, k * 960); assertTrue(p.size + MmLink.UDP_AUDIO_HDR + MmLink.TAG <= MmLink.MAX_UDP_DATAGRAM); dec.decode(p).forEach { out += it } }
        val o = out.toShortArray(); assertEquals(480 * 100 * 2, o.size)
        // 编码器头几百毫秒在适应（实测前 10 帧后约 11 dB、30 帧后约 30 dB），从第 30 帧起量
        val off = 960 * 30; val n = 480 * 60
        val lRatio = PV2.power(o, off, n, 2, 440.0) / PV2.power(o, off, n, 2, 1000.0)
        val rRatio = PV2.power(o, off + 1, n, 2, 1000.0) / PV2.power(o, off + 1, n, 2, 440.0)
        assertTrue("L $lRatio", lRatio > 100); assertTrue("R $rRatio", rRatio > 100)
        // 单声道解码器解双声道包 → 480 样本（旧接收端的行为，探针 T5a）
        assertEquals(480, MmOpusDecoder().decode(MmOpusEncoder(MmLink.STEREO_BITRATE, channels = 2).encode(st, 0)).size)
    }

    private class Rx(val overrideCh: Boolean) : MmSessionListener {
        val mono = CopyOnWriteArrayList<ShortArray>(); val multi = CopyOnWriteArrayList<ShortArray>()
        override fun onPcm(s: MmSession, pcm: ShortArray) { mono += pcm }
        override fun onPcmCh(s: MmSession, pcm: ShortArray, ch: Int) { if (overrideCh) multi += pcm else super.onPcmCh(s, pcm, ch) }
    }

    private fun link(rxStereo: Boolean, rx: Rx, codec: Int, tcpOnly: Boolean = true): Triple<MmLinkServer, MmSession, MmSession> {
        var ss: MmSession? = null
        val srv = MmLinkServer(0, PV2.cfg(1, MmLink.CAP_RECV, rxPref = codec, extra = MmLink.CAP_MON or (if (rxStereo) MmLink.CAP_STEREO_RX else 0)), { "333333" }, { rx }, { ss = it })
        srv.start()
        val c = MmLinkClient.connect("127.0.0.1", srv.boundPort, PV2.cfg(2, MmLink.CAP_SEND), "333333", tcpOnly, object : MmSessionListener {})
        assertTrue(PV2.waitFor(3000) { ss?.peerCaps != null && c.peerCaps != null && (tcpOnly || c.udpTx) })
        return Triple(srv, ss!!, c)
    }

    private fun sendStereo(c: MmSession, frames: Int) { val st = PV2.interleave(L, R); for (k in 0 until frames) { c.sendPcmCh(st, k * 960, 960, 2); Thread.sleep(2) } }

    /** 双方新版、接收端声明 CAP_STEREO_RX：PCM 立体声逐样本原样到达（onPcmCh ch=2，L/R 不串） */
    @Test fun pcmStereoLoopback() {
        val rx = Rx(true)
        val (srv, ss, c) = link(true, rx, MmLink.CODEC_PCM16)
        try {
            assertTrue(c.peerStereoRx)
            sendStereo(c, 20)
            assertTrue(PV2.waitFor(2000) { rx.multi.size >= 20 })
            assertEquals(2, c.txChannels); assertEquals(2, ss.rxChannels); assertEquals(0L, ss.rxRejected)
            val f = rx.multi[3]; assertEquals(960, f.size)
            for (i in 0 until 480) { assertEquals(L[3 * 480 + i], f[2 * i]); assertEquals(R[3 * 480 + i], f[2 * i + 1]) }
            assertTrue(rx.mono.isEmpty())
        } finally { c.close(); srv.stop() }
    }

    /** 接收端没声明 CAP_STEREO_RX（旧版 / 手机）：发送方先混单声道，线上只有单声道帧，0 拒收 */
    @Test fun noStereoCapSendsMono() {
        val rx = Rx(true)
        val (srv, ss, c) = link(false, rx, MmLink.CODEC_PCM16)
        try {
            sendStereo(c, 20)
            assertTrue(PV2.waitFor(2000) { rx.mono.size >= 20 })
            assertEquals(1, c.txChannels); assertEquals(1, ss.rxChannels); assertEquals(0L, ss.rxRejected); assertTrue(rx.multi.isEmpty())
            val f = rx.mono[3]
            for (i in 0 until 480) assertEquals(((L[3 * 480 + i] + R[3 * 480 + i]) / 2).toShort(), f[i])
        } finally { c.close(); srv.stop() }
    }

    /** 接收端声明了立体声但 listener 只实现 onPcm（手机等现有调用方）：默认实现混单声道交给 onPcm；Opus 走 UDP */
    @Test fun defaultOnPcmChDownmixesOpusUdp() {
        val rx = Rx(false)
        val (srv, ss, c) = link(true, rx, MmLink.CODEC_OPUS, tcpOnly = false)
        try {
            sendStereo(c, 30)
            assertTrue(PV2.waitFor(2000) { rx.mono.size >= 25 })
            assertTrue(rx.mono.all { it.size == 480 }); assertEquals(0L, ss.rxRejected); assertTrue(ss.rxViaUdp); assertEquals(2, ss.rxChannels)
        } finally { c.close(); srv.stop() }
    }

    /** PCM 立体声数据报 1960 字节超过 UDP 上限：这类帧改走 TCP，照样到达；同一会话随后切回单声道，ts 连续不拒收 */
    @Test fun pcmStereoOverUdpLimitGoesTcpThenMono() {
        val rx = Rx(true)
        val (srv, ss, c) = link(true, rx, MmLink.CODEC_PCM16, tcpOnly = false)
        try {
            sendStereo(c, 15)
            assertTrue(PV2.waitFor(2000) { rx.multi.size >= 15 })
            assertTrue(!ss.rxViaUdp)
            repeat(15) { c.sendPcm(L, it * 480, 480); Thread.sleep(2) }
            assertTrue(PV2.waitFor(2000) { rx.mono.size >= 15 })
            assertEquals(0L, ss.rxRejected); assertEquals(1, c.txChannels)
        } finally { c.close(); srv.stop() }
    }

    /** 旧接收规则：没声明立体声的接收端收到 PCM 立体声帧（有人误发）→ 拒收计数、不断连（探针 T5c） */
    @Test fun pcmStereoRejectedWithoutCap() {
        val rx = Rx(true)
        val (srv, ss, c) = link(false, rx, MmLink.CODEC_PCM16)
        try {
            repeat(5) { PV2.sendCtrlRaw(c, MmWire.tcpAudio(MmAudio(it, it * 480, MmLink.CODEC_PCM16, MmLink.AF_STEREO, 480, ByteArray(1920)))) }
            assertTrue(PV2.waitFor(1000) { ss.rxRejected >= 5 })
            assertTrue(!ss.closed && !c.closed)
        } finally { c.close(); srv.stop() }
    }

    /** MmPlayoutN：漂移裁剪 / 插入（含有声段平滑拼接）在所有声道同一位置执行：L=R 的输入输出仍 L=R，R=−L 的仍 R=−L */
    @Test fun playoutNKeepsChannelsAligned() {
        for (mode in 0..1) {
            val p = MmPlayoutN(2, targetMs = 60)
            val src = PV2.sine(220.0, 48000 * 6, 9000.0)
            val dst = ShortArray(960)
            var w = 0; var reads = 0
            val t0 = p.drift
            fun push(frames: Int) { val st = ShortArray(frames * 2) { val v = src[(w + it / 2) % src.size]; if (it % 2 == 0) v else (if (mode == 0) v else (-v).toShort()) }; p.write(st, 0, frames); w += frames }
            push(48000 * 300 / 1000)    // 预先堆 300 ms → 持续偏高，要丢
            repeat(400) {
                push(if (it < 200) 480 else (if (it % 3 == 0) 0 else 480))   // 后半段供给不足 → 偏低，要插
                p.read(dst, 480); reads++
                for (i in 0 until 480) { val l = dst[2 * i].toInt(); val r = dst[2 * i + 1].toInt(); if (mode == 0) assertEquals(l, r) else assertTrue(kotlin.math.abs(l + r) <= 1) }
            }
            // mode 0（L=R）中声道有声 → 有声段平滑拼接；mode 1（R=−L）中声道为 0 → 按低能量整帧丢 / 插。两种都必须真的动过
            assertTrue("trim ${p.trimmedMs} ins ${p.insertedMs} smooth ${p.smoothOps}", p.trimmedMs > 0 && (mode == 1 || p.smoothOps > 0))
            assertTrue(t0 === p.drift)
        }
    }

    /** MmDsp.downmix：平均、不溢出 */
    @Test fun downmix() {
        val d = MmDsp.downmix(shortArrayOf(32767, 32767, -32768, -32768, 100, -100), 0, 3, 2)
        assertEquals(listOf<Short>(32767, -32768, 0), d.toList())
    }
}
