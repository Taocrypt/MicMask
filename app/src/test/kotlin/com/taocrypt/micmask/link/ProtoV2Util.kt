package com.taocrypt.micmask.link

/**
 * 协议修订 2 单测的公用小工具（纯 JVM，只用共享协议文件，不调 tr()）。
 * 「旧版对端」用两种办法模拟：① 直接发修订 1 格式的 CAPS（12 字节、没有新能力位，[oldCaps]）；② 用修订 1 的解码规则读新 CAPS（[legacyDecodeCaps]）。
 * 真正的「新旧两份代码互连」另见 files/bug-reports/proto-v2-20261209/compat/（沙箱两个 JVM 跑，非仓库单测）。
 */
internal object PV2 {
    fun waitFor(ms: Long, c: () -> Boolean): Boolean { val e = System.currentTimeMillis() + ms; while (!c() && System.currentTimeMillis() < e) Thread.sleep(10); return c() }

    /** 绕过新能力判断，直接发一条加密内层消息（模拟旧版 / 新版对端发出的原始字节） */
    fun sendCtrlRaw(s: MmSession, inner: ByteArray) {
        val m = MmSession::class.java.getDeclaredMethod("sendCtrl", ByteArray::class.java, Boolean::class.javaPrimitiveType); m.isAccessible = true; m.invoke(s, inner, false)
    }

    fun id(b: Int) = ByteArray(16) { b.toByte() }

    fun cfg(idb: Int, intent: Int, txPref: Int = MmLink.CODEC_OPUS, rxPref: Int = txPref, follow: Boolean = true, extra: Int = MmLink.CAP_MON,
            dyn: () -> Int = { 0 }, allow: () -> Boolean = { false }) =
        MmLinkConfig(id(idb), "dev$idb", "test", intent, txPref, followPeerCodec = follow, extraCaps = extra, rxPreferCodec = rxPref, dynCaps = dyn, voiceCtlAllowed = allow)

    /** 修订 1（2.1.1-alpha.13 … 2.1.4-alpha.5）格式的 CAPS：12 字节，[prefRx] = 是否带 CAP_PREF_RX（false = 2.1.1-alpha.12 及以前） */
    fun oldCaps(intent: Int, prefer: Int, prefRx: Boolean = true, extra: Int = MmLink.CAP_MON): ByteArray =
        BOut().u8(MmLink.M_CAPS).u32(intent or MmLink.CAP_OPUS or MmLink.CAP_PCM or (if (prefRx) MmLink.CAP_PREF_RX else 0) or extra).u8(prefer).u32(48000).u16(480).toBytes()

    /** 修订 1 的 CAPS 解码（只读 4 个字段，不看剩余字节）——旧版收到新 CAPS 时就是这样读的 */
    fun legacyDecodeCaps(inner: ByteArray): Pair<MmCaps, Int> { val i = BIn(inner); i.u8(); return MmCaps(i.u32(), i.u8(), i.u32(), i.u16()) to i.left() }

    fun sine(hz: Double, n: Int, amp: Double = 8000.0, phase0: Int = 0) = ShortArray(n) { (amp * Math.sin((it + phase0) * 2 * Math.PI * hz / 48000)).toInt().toShort() }

    fun interleave(l: ShortArray, r: ShortArray) = ShortArray(l.size * 2) { if (it % 2 == 0) l[it / 2] else r[it / 2] }

    /** Goertzel 能量（单频） */
    fun power(x: ShortArray, off: Int, n: Int, step: Int, hz: Double): Double {
        val k = 2 * Math.cos(2 * Math.PI * hz / 48000); var s1 = 0.0; var s2 = 0.0
        for (i in 0 until n) { val s0 = x[off + i * step] + k * s1 - s2; s2 = s1; s1 = s0 }
        return s1 * s1 + s2 * s2 - k * s1 * s2
    }
}
