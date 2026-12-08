package com.taocrypt.micmask.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 协议修订 2（E8）：音色控制消息编解码、截断，以及加密会话里的请求 / 拒绝 / 限速 / 推送全链路 */
class VoiceMsgTest {
    @Test fun roundTrip() {
        val r = MmVoiceReq(MmVoiceReq.OP_SWITCH, 0x7fff0001, "甜妹😊")
        val rb = r.encode(); assertEquals(MmLink.M_VOICE_REQ, rb[0].toInt())
        assertEquals(r, MmVoiceReq.decode(BIn(rb, 1)))
        // 非切换请求的 id 一律发空串
        assertEquals("", MmVoiceReq.decode(BIn(MmVoiceReq(MmVoiceReq.OP_LIST, 3, "x").encode(), 1)).id)
        val info = MmVoiceInfo(MmVoiceInfo.KIND_REPLY, 9, MmVoiceInfo.R_OK, MmVoiceInfo.ST_LIVE, "甜妹😊", "甜妹 · 软萌",
            listOf(MmVoiceItem("default", "默认音色", MmVoiceInfo.VF_BUILTIN), MmVoiceItem("甜妹😊", "甜妹 · 软萌", MmVoiceInfo.VF_CURRENT or MmVoiceInfo.VF_CFG)))
        val ib = info.encode(); assertEquals(MmLink.M_VOICE_INFO, ib[0].toInt())
        assertEquals(info, MmVoiceInfo.decode(BIn(ib, 1)))
    }

    @Test fun fitTruncatesAndSkipsLongIds() {
        val long = "长".repeat(100)                       // 300 字节 > 255：跳过，不截断
        val items = listOf(MmVoiceItem(long, "x")) + List(3000) { MmVoiceItem("voice_%04d_%s".format(it, "音色名字很长".repeat(2)), "显示名".repeat(3)) }
        val f = MmVoiceInfo(MmVoiceInfo.KIND_REPLY, 1, 0, 0, "a", "b", items).fit()
        assertTrue(f.state and MmVoiceInfo.ST_TRUNCATED != 0)
        assertTrue(f.items.none { it.id == long })
        assertTrue(f.encode().size <= MmVoiceInfo.MAX_BYTES)
        assertTrue(f.items.size in 100 until 3000)
        assertEquals(f, MmVoiceInfo.decode(BIn(f.encode(), 1)))
        val small = MmVoiceInfo(MmVoiceInfo.KIND_REPLY, 1, 0, 0, "a", "b", items.drop(1).take(10))
        assertEquals(small, small.fit())
    }

    private class Phone(val allow: AtomicBoolean) : MmSessionListener {
        val reqs = CopyOnWriteArrayList<MmVoiceReq>()
        val denied = CopyOnWriteArrayList<Int>()
        override fun onVoiceReq(s: MmSession, req: MmVoiceReq) {
            reqs += req
            when (req.op) {
                MmVoiceReq.OP_LIST -> s.sendVoiceInfo(MmVoiceInfo(MmVoiceInfo.KIND_REPLY, req.reqId, MmVoiceInfo.R_OK, 0, "default", "默认音色",
                    listOf(MmVoiceItem("default", "默认音色", MmVoiceInfo.VF_BUILTIN or MmVoiceInfo.VF_CURRENT), MmVoiceItem("甜妹", "甜妹"))))
                MmVoiceReq.OP_SWITCH -> {
                    s.sendVoiceInfo(MmVoiceInfo(MmVoiceInfo.KIND_REPLY, req.reqId, MmVoiceInfo.R_STARTED))
                    s.sendVoiceInfo(MmVoiceInfo(MmVoiceInfo.KIND_PUSH, 0, MmVoiceInfo.R_OK, 0, req.id, req.id))
                }
                else -> s.sendVoiceInfo(MmVoiceInfo(MmVoiceInfo.KIND_REPLY, req.reqId, MmVoiceInfo.R_OK, 0, "default", "默认音色"))
            }
        }
        override fun onVoiceDenied(s: MmSession, req: MmVoiceReq, result: Int) { denied += result }
    }

    private class Pc : MmSessionListener {
        val infos = CopyOnWriteArrayList<MmVoiceInfo>()
        override fun onVoiceInfo(s: MmSession, info: MmVoiceInfo) { infos += info }
    }

    /** 手机 = 服务端（接收 / 为对方变声监听端），电脑 = 客户端；[phoneVoice] = 手机声明 CAP_VOICE（新版）与否 */
    private fun setup(allow: AtomicBoolean, phoneVoice: Boolean = true, pcVoice: Boolean = true): Triple<MmLinkServer, Pair<Phone, () -> MmSession>, Pair<Pc, MmSession>> {
        val ph = Phone(allow); var ss: MmSession? = null
        val srv = MmLinkServer(0, PV2.cfg(1, MmLink.CAP_RECV, extra = MmLink.CAP_MON or (if (phoneVoice) MmLink.CAP_VOICE else 0),
            dyn = { if (allow.get()) MmLink.CAP_VOICE_CTL else 0 }, allow = { allow.get() }), { "123456" }, { ph }, { ss = it })
        srv.start()
        val pc = Pc()
        val c = MmLinkClient.connect("127.0.0.1", srv.boundPort, PV2.cfg(2, MmLink.CAP_SEND, extra = if (pcVoice) MmLink.CAP_VOICE else 0), "123456", true, pc)
        assertTrue(PV2.waitFor(3000) { ss?.peerCaps != null && c.peerCaps != null })
        return Triple(srv, ph to { ss!! }, pc to c)
    }

    @Test fun allowedListSwitchPush() {
        val allow = AtomicBoolean(true)
        val (srv, phone, pcp) = setup(allow)
        val (pc, c) = pcp
        try {
            assertTrue(c.peerVoice); assertTrue(c.peerVoiceCtl)
            assertTrue(c.sendVoiceReq(MmVoiceReq(MmVoiceReq.OP_LIST, 1)))
            assertTrue(PV2.waitFor(1500) { pc.infos.any { it.reqId == 1 } })
            assertEquals(2, pc.infos.first { it.reqId == 1 }.items.size)
            assertTrue(c.sendVoiceReq(MmVoiceReq(MmVoiceReq.OP_SWITCH, 2, "甜妹")))
            assertTrue(PV2.waitFor(1500) { pc.infos.any { it.kind == MmVoiceInfo.KIND_PUSH && it.cur == "甜妹" } })
            assertEquals(MmVoiceInfo.R_STARTED, pc.infos.first { it.reqId == 2 }.result)
            // 1.5 s 内第二次切换：共享层回「太频繁」，不交给 App
            val n0 = phone.first.reqs.size
            c.sendVoiceReq(MmVoiceReq(MmVoiceReq.OP_SWITCH, 3, "default"))
            assertTrue(PV2.waitFor(1500) { pc.infos.any { it.reqId == 3 } })
            assertEquals(MmVoiceInfo.R_TOO_FAST, pc.infos.first { it.reqId == 3 }.result)
            assertEquals(n0, phone.first.reqs.size)
            assertTrue(PV2.waitFor(500) { phone.first.denied.isNotEmpty() })
            assertEquals(listOf(MmVoiceInfo.R_TOO_FAST), phone.first.denied.toList())
        } finally { c.close(); srv.stop() }
    }

    /** 手机没允许：共享层直接回 2（不给列表、不调 App）；手机打开开关并重发能力后，电脑看到 CAP_VOICE_CTL，请求被交给 App */
    @Test fun deniedThenAllowedByResendCaps() {
        val allow = AtomicBoolean(false)
        val (srv, phone, pcp) = setup(allow)
        val (pc, c) = pcp
        try {
            assertTrue(c.peerVoice); assertFalse(c.peerVoiceCtl)
            c.sendVoiceReq(MmVoiceReq(MmVoiceReq.OP_LIST, 5))
            assertTrue(PV2.waitFor(1500) { pc.infos.any { it.reqId == 5 } })
            val r = pc.infos.first { it.reqId == 5 }
            assertEquals(MmVoiceInfo.R_DENIED, r.result); assertTrue(r.items.isEmpty()); assertEquals("", r.cur)
            assertTrue(phone.first.reqs.isEmpty())
            assertTrue(PV2.waitFor(500) { phone.first.denied.isNotEmpty() })
            assertEquals(listOf(MmVoiceInfo.R_DENIED), phone.first.denied.toList())
            allow.set(true); phone.second().resendCaps()
            assertTrue(PV2.waitFor(1500) { c.peerVoiceCtl })
            c.sendVoiceReq(MmVoiceReq(MmVoiceReq.OP_LIST, 6))
            assertTrue(PV2.waitFor(1500) { pc.infos.any { it.reqId == 6 && it.result == MmVoiceInfo.R_OK } })
            assertEquals(1, phone.first.reqs.size)
        } finally { c.close(); srv.stop() }
    }

    /** 对方（旧手机）没声明 CAP_VOICE：sendVoiceReq 返回 false、线上没有帧；手机这边也不会推送给不认识的对方 */
    @Test fun oldPeerGetsNothing() {
        val allow = AtomicBoolean(true)
        val (srv, phone, pcp) = setup(allow, phoneVoice = false, pcVoice = false)
        val (pc, c) = pcp
        try {
            assertFalse(c.peerVoice)
            assertFalse(c.sendVoiceReq(MmVoiceReq(MmVoiceReq.OP_LIST, 1)))
            assertFalse(phone.second().sendVoiceInfo(MmVoiceInfo(MmVoiceInfo.KIND_PUSH, 0, 0, 0, "x", "x")))
            Thread.sleep(300)
            assertTrue(phone.first.reqs.isEmpty()); assertTrue(pc.infos.isEmpty())
            assertFalse(c.closed); assertFalse(phone.second().closed)
        } finally { c.close(); srv.stop() }
    }

    /** 格式不对 / 截断的音色消息：忽略，不断连（未知内层消息 0x2C–0x2F 同样忽略） */
    @Test fun malformedIgnored() {
        val allow = AtomicBoolean(true)
        val (srv, phone, pcp) = setup(allow)
        val (_, c) = pcp
        try {
            PV2.sendCtrlRaw(c, byteArrayOf(MmLink.M_VOICE_REQ.toByte(), 1))
            PV2.sendCtrlRaw(phone.second(), byteArrayOf(MmLink.M_VOICE_INFO.toByte(), 0, 0))
            for (t in 0x2C..0x2F) PV2.sendCtrlRaw(c, BOut().u8(t).u32(7).toBytes())
            Thread.sleep(400)
            assertFalse(c.closed); assertFalse(phone.second().closed)
            assertTrue(phone.first.reqs.isEmpty())
        } finally { c.close(); srv.stop() }
    }
}
