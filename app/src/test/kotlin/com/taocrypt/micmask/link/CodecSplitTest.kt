package com.taocrypt.micmask.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 协议修订 2（A11）：发送编码与接收偏好分开；会话中改接收偏好立即生效；发送编码锁不被对方重发 CAPS 改回 */
class CodecSplitTest {
    private val O = MmLink.CODEC_OPUS
    private val P = MmLink.CODEC_PCM16
    private fun rx(opus: Boolean, prefRx: Boolean, pref: Int) =
        MmCaps(MmLink.CAP_RECV or MmLink.CAP_PCM or (if (opus) MmLink.CAP_OPUS else 0) or (if (prefRx) MmLink.CAP_PREF_RX else 0), pref, 48000)

    /** 新签名的组合（Opus 支持 × 锁 × 跟随 × 对方有无 PREF_RX） */
    @Test fun pickCodecMatrix() {
        // 任一方不支持 Opus → PCM（锁 Opus 也一样）
        assertEquals(P, MmCaps.pickCodec(O, false, rx(true, true, O), true))
        assertEquals(P, MmCaps.pickCodec(O, true, rx(false, true, O), true, lock = O))
        // 锁优先于跟随
        assertEquals(O, MmCaps.pickCodec(P, true, rx(true, true, P), true, lock = O))
        assertEquals(P, MmCaps.pickCodec(O, true, rx(true, true, O), true, lock = P))
        // 跟随 + 对方带 PREF_RX → 对方接收偏好
        assertEquals(P, MmCaps.pickCodec(O, true, rx(true, true, P), true))
        assertEquals(O, MmCaps.pickCodec(P, true, rx(true, true, O), true))
        // 跟随但对方是更旧版（无 PREF_RX）→ 本端发送偏好
        assertEquals(P, MmCaps.pickCodec(P, true, rx(true, false, O), true))
        assertEquals(O, MmCaps.pickCodec(O, true, rx(true, false, P), true))
        // 不跟随且没锁 → 本端发送偏好
        assertEquals(O, MmCaps.pickCodec(O, true, rx(true, true, P), false))
        assertEquals(P, MmCaps.pickCodec(P, true, rx(true, true, O), false))
        // 旧签名保持旧语义（tools/linktest、电脑 SelfTest 仍在用）
        val snd = MmCaps(MmLink.CAP_SEND or MmLink.CAP_OPUS or MmLink.CAP_PCM or MmLink.CAP_PREF_RX, O, 48000)
        assertEquals(P, MmCaps.pickCodec(snd, rx(true, true, P)))
        assertEquals(O, MmCaps.pickCodec(snd, rx(true, false, P)))
        assertEquals(O, MmCaps.pickCodec(snd, rx(true, true, P), false))
    }

    /** CAPS 修订号：新编码 13 字节、旧 12 字节都能解；旧解码器读新 CAPS 字段正确、只剩 1 个尾字节（探针 T1 的单测版） */
    @Test fun capsRevCompat() {
        val c = MmCaps(MmLink.CAP_SEND or MmLink.CAP_VOICE or MmLink.CAP_STEREO_RX, P, 48000)
        val b = c.encode()
        assertEquals(13, b.size)
        val d = MmCaps.decode(BIn(b, 1))
        assertEquals(MmLink.REV, d.rev); assertEquals(c.flags, d.flags); assertEquals(P, d.preferCodec)
        val old = PV2.oldCaps(MmLink.CAP_SEND, O)
        assertEquals(12, old.size)
        val d1 = MmCaps.decode(BIn(old, 1))
        assertEquals(1, d1.rev); assertEquals(O, d1.preferCodec)
        val (lg, left) = PV2.legacyDecodeCaps(b)
        assertEquals(c.flags, lg.flags); assertEquals(P, lg.preferCodec); assertEquals(48000, lg.opusBitrate); assertEquals(480, lg.frameSamples); assertEquals(1, left)
    }

    /** 不传 rxPreferCodec 时 CAPS 与修订 1 逐字节相同（除末尾修订号）→ 旧调用方行为不变 */
    @Test fun configDefaultSameAsBefore() {
        for (pref in listOf(O, P)) {
            val cfg = MmLinkConfig(PV2.id(1), "a", "test", MmLink.CAP_RECV, pref, extraCaps = MmLink.CAP_MON)
            val now = cfg.caps.encode()
            val before = BOut().u8(MmLink.M_CAPS).u32(MmLink.CAP_RECV or MmLink.CAP_OPUS or MmLink.CAP_PCM or MmLink.CAP_PREF_RX or MmLink.CAP_MON).u8(pref).u32(48000).u16(480).toBytes()
            assertTrue(now.copyOf(12).contentEquals(before)); assertEquals(MmLink.REV, now[12].toInt())
        }
    }

    private fun pair(srvCfg: MmLinkConfig, cliCfg: MmLinkConfig, onSrvPcm: (MmSession) -> Unit = {}): Triple<MmLinkServer, MmSession, MmSession> {
        var ss: MmSession? = null
        val srv = MmLinkServer(0, srvCfg, { "123456" }, { object : MmSessionListener { override fun onPcm(s: MmSession, pcm: ShortArray) = onSrvPcm(s) } }, { ss = it })
        srv.start()
        val c = MmLinkClient.connect("127.0.0.1", srv.boundPort, cliCfg, "123456", true, object : MmSessionListener {})
        assertTrue(PV2.waitFor(3000) { ss?.peerCaps != null && c.peerCaps != null })
        return Triple(srv, ss!!, c)
    }

    /** 电脑（服务端）发送固定 Opus、接收偏好 PCM；手机（客户端）跟随 → 手机发 PCM、电脑发 Opus，各管各 */
    @Test fun loopbackSplit() {
        val (srv, pc, phone) = pair(PV2.cfg(1, MmLink.CAP_RECV or MmLink.CAP_SEND, txPref = O, rxPref = P, follow = false),
                                    PV2.cfg(2, MmLink.CAP_SEND or MmLink.CAP_RECV, txPref = O, follow = true))
        try {
            assertEquals(P, phone.txCodec)
            assertEquals(O, pc.txCodec)
        } finally { phone.close(); srv.stop() }
    }

    /** lockTxCodec(Opus) 后对端重发 CAPS（接收偏好 PCM）：发送编码仍是 Opus（修 12-08 遗留，探针 T4 的反面）；解锁后跟随 → PCM */
    @Test fun lockSurvivesPeerCaps() {
        val (srv, pc, phone) = pair(PV2.cfg(1, MmLink.CAP_RECV, rxPref = O), PV2.cfg(2, MmLink.CAP_SEND))
        try {
            assertEquals(O, phone.txCodec)
            assertEquals(O, phone.setTxCodec(O))
            assertTrue(pc.setRxPrefer(P))
            Thread.sleep(400)
            assertEquals(O, phone.txCodec)
            // 旧版对端重发修订 1 格式的 CAPS 也一样
            PV2.sendCtrlRaw(pc, PV2.oldCaps(MmLink.CAP_RECV, P))
            Thread.sleep(300)
            assertEquals(O, phone.txCodec)
            phone.lockTxCodec(-1)
            assertTrue(PV2.waitFor(1000) { phone.txCodec == P })
        } finally { phone.close(); srv.stop() }
    }

    /** 会话中 setRxPrefer(PCM)：对端下一批帧 codec=0，接收端 0 拒收；Opus 与 PCM 都解出 */
    @Test fun rxPreferMidSession() {
        val codecs = java.util.Collections.synchronizedSet(HashSet<Int>())
        val (srv, pc, phone) = pair(PV2.cfg(1, MmLink.CAP_RECV, rxPref = O), PV2.cfg(2, MmLink.CAP_SEND)) { codecs += it.rxCodec }
        try {
            val f = PV2.sine(440.0, 480)
            repeat(20) { phone.sendPcm(f); Thread.sleep(2) }
            assertTrue(PV2.waitFor(1500) { codecs.contains(O) })
            assertTrue(pc.setRxPrefer(P))
            assertTrue(!pc.setRxPrefer(P))   // 没变不重发
            assertTrue(PV2.waitFor(1500) { phone.txCodec == P })
            repeat(20) { phone.sendPcm(f); Thread.sleep(2) }
            assertTrue(PV2.waitFor(1500) { codecs.contains(P) })
            assertEquals(0L, pc.rxRejected)
            assertEquals(P, pc.rxPrefer)
        } finally { phone.close(); srv.stop() }
    }

    /** 对方是更旧版（CAPS 没有 PREF_RX）：本端按自己的发送偏好发；setTxPrefer 会话中改立即生效 */
    @Test fun olderPeerUsesTxPrefer() {
        val (srv, pc, phone) = pair(PV2.cfg(1, MmLink.CAP_RECV), PV2.cfg(2, MmLink.CAP_SEND, txPref = P, rxPref = O))
        try {
            PV2.sendCtrlRaw(pc, PV2.oldCaps(MmLink.CAP_RECV, O, prefRx = false))
            assertTrue(PV2.waitFor(1000) { phone.peerCaps?.prefRx == false })
            assertEquals(P, phone.txCodec)
            phone.setTxPrefer(O)
            assertEquals(O, phone.txCodec)
            assertEquals(1, phone.peerCaps!!.rev)
        } finally { phone.close(); srv.stop() }
    }
}
