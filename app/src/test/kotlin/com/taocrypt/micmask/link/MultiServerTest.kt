package com.taocrypt.micmask.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** 协议修订 2（B9a）：服务端可选多会话（电脑「多台同时接收」）；默认 1 与以前逐行相同 */
class MultiServerTest {
    private val got = ConcurrentHashMap<String, AtomicLong>()
    private fun server(max: Int): MmLinkServer {
        val s = MmLinkServer(0, PV2.cfg(100, MmLink.CAP_RECV), { "222222" },
            { object : MmSessionListener { override fun onPcm(s: MmSession, pcm: ShortArray) { got.getOrPut(s.peerId) { AtomicLong() }.incrementAndGet() } } }, {}, maxSessions = { max })
        s.start(); return s
    }
    private fun client(srv: MmLinkServer, idb: Int, tcpOnly: Boolean = true) =
        MmLinkClient.connect("127.0.0.1", srv.boundPort, PV2.cfg(idb, MmLink.CAP_SEND), "222222", tcpOnly, object : MmSessionListener {})

    /** max = 1（默认，手机自己的接收端也是）：第二台接管第一台，原因「被新连接接管」（与探针 T6 相同） */
    @Test fun singleTakeover() {
        val srv = server(1)
        try {
            val a = client(srv, 1); assertTrue(PV2.waitFor(2000) { srv.current?.peerCaps != null })
            val b = client(srv, 2)
            assertTrue(PV2.waitFor(2000) { a.closed })
            assertTrue(a.closeReason.contains("被新连接接管"))
            assertFalse(b.closed)
            assertTrue(PV2.waitFor(1500) { srv.sessions().size == 1 })
            b.close()
        } finally { srv.stop() }
    }

    /** max = 3：三台并存各自收到音频（UDP 按 connId 分流不串）；第 4 台握手后收到 BYE「接收端已满」，前三台不受影响 */
    @Test fun multiAndFull() {
        val srv = server(3)
        try {
            val cs = (1..3).map { client(srv, it, tcpOnly = false) }
            assertTrue(PV2.waitFor(3000) { srv.sessions().size == 3 && cs.all { it.peerCaps != null } })
            assertTrue(PV2.waitFor(3000) { cs.all { it.udpTx } })
            val f = PV2.sine(300.0, 480)
            repeat(30) { cs.forEach { c -> c.sendPcm(f) }; Thread.sleep(3) }
            assertTrue(PV2.waitFor(2000) { (1..3).all { (got[MmNet.hex(PV2.id(it))]?.get() ?: 0) >= 25 } })
            assertTrue(srv.sessions().all { it.rxRejected == 0L })
            val d = client(srv, 4)
            assertTrue(PV2.waitFor(2000) { d.closed })
            assertTrue(d.closeReason, d.closeReason.startsWith("对方已断开") && d.closeReason.contains("接收端已满（最多 3 台）"))
            Thread.sleep(200)
            assertTrue(cs.none { it.closed })
            assertEquals(3, srv.sessions().size)
            cs.forEach { it.close() }
        } finally { srv.stop() }
    }

    /** max > 1：同一设备 ID 重连替换旧会话（不占两个名额），别的设备不受影响；USB 下都是 127.0.0.1 也按设备 ID 分 */
    @Test fun sameDeviceReplaces() {
        val srv = server(2)
        try {
            val a = client(srv, 1); val b = client(srv, 2)
            assertTrue(PV2.waitFor(2000) { srv.sessions().size == 2 })
            val a2 = client(srv, 1)
            assertTrue(PV2.waitFor(2000) { a.closed })
            assertTrue(a.closeReason.contains("同一设备重新连接"))
            assertFalse(b.closed); assertFalse(a2.closed)
            assertTrue(PV2.waitFor(2000) { srv.sessions().size == 2 })
            listOf(a2, b).forEach { it.close() }
        } finally { srv.stop() }
    }

    /** stop() 关掉所有会话 */
    @Test fun stopClosesAll() {
        val srv = server(4)
        val cs = (1..3).map { client(srv, it) }
        assertTrue(PV2.waitFor(2000) { srv.sessions().size == 3 })
        srv.stop()
        assertTrue(PV2.waitFor(2000) { cs.all { it.closed } })
    }
}
