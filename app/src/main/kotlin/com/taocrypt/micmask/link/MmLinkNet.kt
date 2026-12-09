package com.taocrypt.micmask.link

import java.io.DataInputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap

/*
 * MicMask Link v1 网络层（只用 java.net，不依赖 Android；手机端与电脑端共用）。
 * 一条会话 = 一条 TCP（握手、控制、必要时音频）+ 一条 UDP 路径（音频），双向：任一端都可以发也可以收，由 CAPS 声明。
 * 监听方 = 服务端（显示配对码），发起方 = 客户端（输入配对码）。规范见 docs/link-protocol.md。
 */

private fun nowMs() = System.currentTimeMillis()

/** 本端身份与偏好 */
class MmLinkConfig(
    val deviceId: ByteArray,
    val name: String,
    val platform: String,
    /** MmLink.CAP_SEND / CAP_RECV 组合；CAP_OPUS、CAP_PCM 自动加上 */
    val intent: Int,
    /**
     * 本端**发送**偏好：[followPeerCodec] = false（固定编码）或对方是 2.1.1-alpha.12 及以前（没有 CAP_PREF_RX）时用。
     * 修订 2（A11）前它同时兼作接收偏好；现在接收偏好是 [rxPreferCodec]，不传时等于本字段 → 旧调用方行为不变。
     */
    val preferCodec: Int = MmLink.CODEC_OPUS,
    val opusBitrate: Int = MmOpusEncoder.DEFAULT_BITRATE,
    /** 发送编码跟随接收方偏好（默认，「接收方偏好优先」）；false = 固定用本端 [preferCodec] */
    val followPeerCodec: Boolean = true,
    /** 「隧道内不加密」（第 6 轮）：只有这条连接确实在 VPN / tailnet 隧道里（[MmNet.tunnelOf]）才声明 CAP_PLAIN；双方都声明才走明文 */
    val plainInTunnel: Boolean = false,
    /** 额外能力位（第 6 轮：CAP_MON = 支持回传监听流；修订 2：CAP_VOICE、CAP_STEREO_RX） */
    val extraCaps: Int = 0,
    /** 修订 2（A11）：本端**接收**偏好，填进 CAPS 的 preferCodec（对方带 CAP_PREF_RX 时照它发）；会话中可用 [MmSession.setRxPrefer] 改 */
    val rxPreferCodec: Int = preferCodec,
    /** 修订 2：会随设置变化的能力位（例：手机「允许已配对设备切换本机音色」→ CAP_VOICE_CTL），每次发 CAPS 时现取；变了由上层调 [MmSession.resendCaps] */
    val dynCaps: () -> Int = { 0 },
    /** 修订 2（E8）：现在是否允许对方切换本机音色；false 时共享层直接回「拒绝」，不调用 [MmSessionListener.onVoiceReq] */
    val voiceCtlAllowed: () -> Boolean = { false },
    /** 修订 2（B9b）：立体声发送的 Opus 码率 */
    val stereoBitrate: Int = MmLink.STEREO_BITRATE,
) {
    val caps get() = capsFor(intent)
    fun capsFor(intent: Int) = MmCaps(intent or MmLink.CAP_OPUS or MmLink.CAP_PCM or MmLink.CAP_PREF_RX or extraCaps or dynCaps(), rxPreferCodec, opusBitrate)
}

/**
 * Tailscale 在线插件预留接口（2.1.1-alpha.13 只定义接口，默认空实现 [None]；插件下载、库加载与实现由插件子任务提供，最后集成）。
 * 纯 Kotlin，两端共用。启用后：
 *  - [tailnetAddrs]：本机在 tailnet 里的地址（100.64.0.0/10、fd7a:115c:a1e0::/48），并入「本机地址」与二维码；
 *  - [expose]：把本机监听端口（TCP + UDP 同号）暴露到 tailnet（userspace / tsnet 模式需要；内核 TUN 模式直接监听 0.0.0.0 就够，返回 true）；
 *  - [route]：要连 tailnet 地址时给出本地代理端口（userspace 模式没有系统路由）；返回 null = 直接连（系统路由可达或不是 tailnet 地址）。
 * 所有方法要快速返回、不抛异常（实现内部自己兜底），可在任意线程调用。
 */
interface TsBridge {
    /** 本地代理路由：TCP 连 [tcpHost]:[tcpPort]；UDP 发往 [udpHost]:[udpPort]（null = 代理不转 UDP，音频走 TCP） */
    data class Route(val tcpHost: String, val tcpPort: Int, val udpHost: String?, val udpPort: Int)
    val enabled: Boolean
    fun tailnetAddrs(): List<String>
    fun expose(port: Int): Boolean
    fun unexpose(port: Int)
    fun route(host: String, port: Int): Route?

    object None : TsBridge {
        override val enabled get() = false
        override fun tailnetAddrs() = emptyList<String>()
        override fun expose(port: Int) = false
        override fun unexpose(port: Int) {}
        override fun route(host: String, port: Int): Route? = null
    }
    companion object {
        /** 当前实现；插件加载成功后替换，停用时设回 [None] */
        @Volatile var current: TsBridge = None
    }
}

/** 会话回调 */
interface MmSessionListener {
    /** 按序、已解码（含 FEC/PLC 补帧）的 48 kHz 单声道 10 ms PCM；在网络线程回调，不要阻塞 */
    fun onPcm(s: MmSession, pcm: ShortArray) {}
    fun onCaps(s: MmSession, peer: MmCaps) {}
    /** 对方（推理节点）发来的状态（第 5 轮 M_VC） */
    fun onVc(s: MmSession, st: MmVcStat) {}
    /** 推理节点延迟打点（第 6 轮 M_VC_MARK；请求方收到回应 / 节点收到请求） */
    fun onVcMark(s: MmSession, m: MmVcMark) {}
    /** 请求方发来的声纹门限参数（第 6 轮 M_VC_VP，节点收） */
    fun onVcVp(s: MmSession, vp: MmVcVp) {}
    /** 对方回传的监听流（第 6 轮，AF_MON 帧，已解码 10 ms）：只当耳返，不注入 / 不外放。[originTs] = 本端当初发出时的样本位置 */
    fun onMonitor(s: MmSession, pcm: ShortArray, originTs: Int) {}
    fun onClosed(s: MmSession, reason: String) {}
    /**
     * 修订 2（B9b）：多声道 PCM（[ch] = 2 时 L/R 交错，每声道 480 样本）。只在本端声明了 CAP_STEREO_RX、对方真发双声道时出现；
     * 默认实现 = 混成单声道后调 [onPcm] → 不覆盖它的调用方（手机等）零改动
     */
    fun onPcmCh(s: MmSession, pcm: ShortArray, ch: Int) { onPcm(s, if (ch == 1) pcm else MmDsp.downmix(pcm, 0, pcm.size / ch, ch)) }
    /**
     * 修订 2（E8，被控方）：对方的音色请求。共享层已检查过：会话已交换 CAPS、本端允许（[MmLinkConfig.voiceCtlAllowed]）、切换不太频繁。
     * 实现方用 [MmSession.sendVoiceInfo] 回应（reqId 对上）。在网络线程回调，不要阻塞
     */
    fun onVoiceReq(s: MmSession, req: MmVoiceReq) {}
    /** 修订 2（E8，控制方）：对方的音色回应 / 推送 */
    fun onVoiceInfo(s: MmSession, info: MmVoiceInfo) {}
    /** 修订 2（E8，被控方）：共享层替本端拒绝了一个请求（[result] = R_DENIED 未允许 / R_TOO_FAST 太频繁），只供日志 / 提示 */
    fun onVoiceDenied(s: MmSession, req: MmVoiceReq, result: Int) {}
}

class MmSession internal constructor(
    private val sock: Socket,
    private val inp: DataInputStream,
    val isClient: Boolean,
    private val keys: MmKeys,
    val peerHello: MmHello,
    val connId: Int,
    val version: Int,
    private val cfg: MmLinkConfig,
    private val tcpOnly: Boolean,
    private val listener: MmSessionListener,
    private val log: (String) -> Unit,
) {
    val peerName get() = peerHello.name
    /** 对端设备 ID（HELLO 里的 16 字节，十六进制 32 位）：地址变了也能认出是同一台设备 */
    val peerId: String get() = MmNet.hex(peerHello.deviceId)
    val peerPlatform get() = peerHello.platform
    val peerIp: InetAddress = sock.inetAddress
    @Volatile var peerCaps: MmCaps? = null; private set
    @Volatile var closed = false; private set
    @Volatile var closeReason = ""; private set
    @Volatile var rttMs = -1; private set
    @Volatile var peerStats: MmStats? = null; private set
    /** 对方（推理节点）最近一次发来的状态；没有 = 对方不是节点或旧版 */
    @Volatile var peerVc: MmVcStat? = null; private set
    @Volatile var peerVcMs = 0L; private set
    @Volatile var lastRxMs = nowMs(); private set
    /** 本端发音频走 UDP（true）还是 TCP */
    @Volatile var udpTx = false; private set
    @Volatile var txCodec = -1; private set
    @Volatile var rxCodec = -1; private set
    /** 修订 2（A11）：本端当前接收偏好（填进 CAPS）；[setRxPrefer] 改后重发 CAPS */
    @Volatile var rxPrefer = cfg.rxPreferCodec; private set
    /** 修订 2（A11）：本端当前发送偏好（固定编码 / 对方是更旧版时用）；[setTxPrefer] 改 */
    @Volatile var txPrefer = cfg.preferCodec; private set
    /** 修订 2（A11）：发送编码锁（−1 = 不锁，按规则；0/1 = 固定 PCM / Opus，对方重发 CAPS 不改） */
    @Volatile var txLock = -1; private set
    /** 修订 2（B9b）：最近发出的音频帧声道数（1 / 2） */
    @Volatile var txChannels = 1; private set
    /** 修订 2（B9b）：最近收到的（非监听流）音频帧声道数 */
    @Volatile var rxChannels = 1; private set
    /** 本端当前声明的意图（CAP_SEND / CAP_RECV）；可在会话中用 [updateIntent] 改（同一条会话双向） */
    @Volatile var intent = cfg.intent; private set
    /** 最近一帧收到的音频走的是 UDP（true）还是 TCP 内层 AUDIO（false） */
    @Volatile var rxViaUdp = false; private set
    /** TCP 发送队列积压时丢掉的旧音频帧数（链路卡住时不让延迟越积越大） */
    @Volatile var tcpAudioDropped = 0L; private set
    /** 当前心跳超时（毫秒）：max(5 s, 8 × 最近 30 s 最大 RTT)，音频走 TCP 时至少 10 s，最多 20 s */
    @Volatile var heartbeatMs = HEARTBEAT_MS; private set
    @Volatile var udpProbesTx = 0L; private set
    @Volatile var udpProbesRx = 0L; private set
    /** 这条连接所在的隧道（Tailscale / ZeroTier / EasyTier / VPN），空 = 局域网 / 公网直连（第 6 轮） */
    val tunnel: String = testTunnel ?: runCatching { MmNet.tunnelOf(sock.inetAddress, sock.localAddress) }.getOrDefault("")
    /** 本端声明了 CAP_PLAIN（用户允许 + 确实在隧道里） */
    val plainAllowed get() = cfg.plainInTunnel && tunnel.isNotEmpty()
    /** 音频实际走明文：双方都声明 CAP_PLAIN */
    val plain get() = plainAllowed && peerCaps?.let { it.flags and MmLink.CAP_PLAIN != 0 } == true
    val encrypted get() = !plain
    /** 本端最近发出的一帧之后的样本位置（发送端 ts） */
    val txPos get() = tsSamples
    /** 最近交给 [MmSessionListener.onPcm] 那一帧的结束位置（对方发送端 ts；PLC 补的帧按 +10 ms 推算） */
    @Volatile var rxPos = 0; private set
    /** 每发出一帧回调（发送线程，[pos] = 这帧起始位置）：推理节点打点用，不要阻塞 */
    @Volatile var txHook: ((pos: Int, tMs: Long) -> Unit)? = null
    /** 监听流（耳返）往返：本端发出 → 对方回传到达（毫秒，最近值）；没有 −1 */
    @Volatile var monLatencyMs = -1; private set
    @Volatile var monFrames = 0L; private set
    @Volatile var monTxFrames = 0L; private set

    // 统计
    @Volatile var txPackets = 0L; private set
    @Volatile var txBytes = 0L; private set
    @Volatile var rxPackets = 0L; private set
    @Volatile var rxBytes = 0L; private set
    @Volatile var rxRejected = 0L; private set
    @Volatile var lastAudioMs = 0L; private set
    val rxLost get() = reorder.lost
    val rxLate get() = reorder.late
    val rxReordered get() = reorder.reordered
    val jitterMs get() = jitter.jitterMs
    val plcFrames get() = opusDec?.plcFrames ?: 0L
    val fecFrames get() = opusDec?.fecFrames ?: 0L
    /** 由上层设置：本端接收缓冲（毫秒），随 STATS 回给发送端 */
    @Volatile var localBufMs: () -> Int = { 0 }

    private val out: OutputStream = sock.getOutputStream()
    private val wLock = Any()
    // TCP 发送队列：调用方（音频线程）只入队不阻塞，写线程负责写 socket；音频积压超过 TCP_AUDIO_Q 帧就丢最旧的音频
    private class OutFrame(val b: ByteArray, val audio: Boolean)
    private val outQ = java.util.ArrayDeque<OutFrame>()
    private val qLock = Object()
    private var outAudioN = 0
    @Volatile private var writer: Thread? = null
    private val closing = java.util.concurrent.atomic.AtomicBoolean(false)
    private val rttHist = java.util.ArrayDeque<Pair<Long, Int>>()
    private var ctrlCtr = 0L
    private val ctrlReplay = ReplayWindow()
    private val udpReplay = ReplayWindow()
    private var udpPn = 0
    private var seq = 0
    private var tsSamples = 0
    private val pend = ShortArray(MmLink.FRAME)
    private var pendN = 0
    private var opusEnc: MmOpusEncoder? = null
    @Volatile private var opusDec: MmOpusDecoder? = null
    private val reorder = SeqReorder<MmAudio>()
    private val jitter = JitterMeter()
    private val rxLock = Any()

    // UDP：客户端自己的 socket；服务端共用监听 socket（udpShared）
    internal var udp: DatagramSocket? = null
    @Volatile internal var udpPeer: SocketAddress? = null
    @Volatile private var probeAcked = false
    private val startMs = nowMs()
    /** 客户端：最近一次收到探测回应；服务端：最近一次收到探测 */
    @Volatile private var lastProbeRxMs = 0L
    /** 服务端：UDP_OK 之后又收到的探测数（新版客户端会持续保活探测；老版本打通后就不再探测，不能据此判断 UDP 断了） */
    @Volatile private var probesAfterOk = 0
    @Volatile private var udpFallbackLogged = false
    @Volatile private var oversizeLogged = false
    @Volatile private var plainLogged = false

    internal fun start(clientUdp: DatagramSocket?, serverUdpAddr: SocketAddress?) {
        sock.soTimeout = 1000
        if (isClient && !tcpOnly && clientUdp != null) { udp = clientUdp; udpPeer = serverUdpAddr; Thread({ clientUdpLoop(clientUdp) }, "mml-udp").apply { isDaemon = true }.start() }
        writer = Thread({ writeLoop() }, "mml-wr").apply { isDaemon = true; start() }
        sendCtrl(myCaps(intent).encode())
        if (cfg.plainInTunnel) log(if (tunnel.isNotEmpty()) "连接在隧道里（$tunnel），本端允许音频不加密（等对方也允许）" else "连接不在 VPN 隧道里：不允许不加密，音频照常加密")
        Thread({ readLoop() }, "mml-rd").apply { isDaemon = true }.start()
        Thread({ tick() }, "mml-tick").apply { isDaemon = true }.start()
    }

    // ------------------------------------------------------------------ 控制

    private fun sendCtrl(inner: ByteArray, audio: Boolean = false) {
        synchronized(wLock) {
            if (closed) return
            val f = MmWire.seal(keys.txCtrl, ctrlCtr++, inner)
            synchronized(qLock) {
                if (audio && outAudioN >= TCP_AUDIO_Q) {
                    val it = outQ.iterator()
                    while (it.hasNext()) { if (it.next().audio) { it.remove(); outAudioN--; tcpAudioDropped++; break } }
                }
                outQ.addLast(OutFrame(f, audio)); if (audio) outAudioN++
                qLock.notifyAll()
            }
        }
    }

    /** 写线程：按入队顺序写 socket（SEALED 计数因此保持递增；被丢掉的音频帧只造成计数空洞，接收端滑动窗口接受） */
    private fun writeLoop() {
        try {
            while (true) {
                val f = synchronized(qLock) {
                    if (outQ.isEmpty()) { if (closed) return; qLock.wait(200) }
                    outQ.pollFirst()?.also { if (it.audio) outAudioN-- }
                } ?: continue
                out.write(f.b)
                if (synchronized(qLock) { outQ.isEmpty() }) out.flush()
            }
        } catch (t: Throwable) {
            if (!closed) close("发送失败：${t.message ?: t.javaClass.simpleName}", sendBye = false)
        }
    }

    /** 会话中改本端意图（例：发送中打开了「接收」→ 同一条会话也收）；重发 CAPS。旧版对端收到第二个 CAPS 也只是更新能力 */
    fun updateIntent(newIntent: Int) {
        if (closed || newIntent == intent) return
        intent = newIntent
        resendCaps()
        log("本端意图改为：${intentText(newIntent)}")
    }

    /**
     * 修订 2：意图不变也重发 CAPS（接收偏好 / 动态能力位变了时）。旧版对端收到第二个 CAPS 只是更新 peerCaps 并重算发送编码
     * （2.1.1-alpha.13 起的发送方据此当场换编码，实测探针 T3）
     */
    fun resendCaps() { if (!closed) runCatching { sendCtrl(myCaps(intent).encode()) } }

    /** 修订 2（A11）：会话中改本端接收偏好 → 重发 CAPS，对方（2.1.1-alpha.13 起）当场改用它发。返回是否真的变了 */
    fun setRxPrefer(c: Int): Boolean {
        val v = if (c == MmLink.CODEC_PCM16) MmLink.CODEC_PCM16 else MmLink.CODEC_OPUS
        if (closed || v == rxPrefer) return false
        rxPrefer = v
        resendCaps()
        log("本端接收偏好改为 ${codecName(v)}，已重发能力${peerCaps?.let { if (it.prefRx) "（对方按它发）" else "（对方是旧版，仍按它自己的偏好发）" } ?: ""}")
        return true
    }

    /** 修订 2（A11）：会话中改本端发送偏好（只在固定编码且没锁、或对方是更旧版时起作用），立即重算发送编码 */
    fun setTxPrefer(c: Int) {
        val v = if (c == MmLink.CODEC_PCM16) MmLink.CODEC_PCM16 else MmLink.CODEC_OPUS
        if (closed || v == txPrefer) return
        txPrefer = v
        recomputeTx("本端发送偏好改为 ${codecName(v)}")
    }

    /**
     * 修订 2（A11）：锁住本会话发送编码（[codec] = 0/1），对方之后重发 CAPS 也不改；−1 = 解锁，按规则（跟随接收方 / 发送偏好）重算。
     * 对方不支持 Opus 时锁 Opus 实际是 PCM。返回实际生效的编码
     */
    fun lockTxCodec(codec: Int): Int {
        if (codec < 0) { txLock = -1; recomputeTx("发送编码解锁"); return txCodec }
        val want = if (codec == MmLink.CODEC_OPUS) MmLink.CODEC_OPUS else MmLink.CODEC_PCM16
        txLock = want
        val c = if (want == MmLink.CODEC_OPUS && peerCaps?.opus != false) MmLink.CODEC_OPUS else MmLink.CODEC_PCM16
        if (c != txCodec) { txCodec = c; log("发送编码改为 ${codecName(c)}（会话锁定）") }
        return c
    }

    private fun recomputeTx(why: String) {
        val pc = peerCaps ?: return
        val c = MmCaps.pickCodec(txPrefer, true, pc, cfg.followPeerCodec, txLock)
        if (c != txCodec) { txCodec = c; log("$why：发送编码改为 ${codecName(c)}") }
    }

    // ------------------------------------------------------------------ 修订 2（E8）：音色控制

    /** 对方认识音色控制消息 */
    val peerVoice get() = peerCaps?.voice == true
    /** 对方允许本端切换它的音色 */
    val peerVoiceCtl get() = peerCaps?.voiceCtl == true
    @Volatile private var voiceSwitchMs = 0L

    /** 控制方：发音色请求。对方没声明 CAP_VOICE（旧版）时不发，返回 false */
    fun sendVoiceReq(req: MmVoiceReq): Boolean {
        if (closed || !peerVoice) return false
        return runCatching { sendCtrl(req.encode()) }.isSuccess
    }

    /** 被控方：发音色回应 / 推送（自动 [MmVoiceInfo.fit] 截断）。对方没声明 CAP_VOICE 时不发，返回 false */
    fun sendVoiceInfo(info: MmVoiceInfo): Boolean {
        if (closed || !peerVoice) return false
        return runCatching { sendCtrl(info.fit().encode()) }.isSuccess
    }

    private fun onVoiceReqIn(r: MmVoiceReq) {
        if (peerCaps == null) return   // 还没交换能力：不处理
        fun deny(code: Int) {
            runCatching { listener.onVoiceDenied(this, r, code) }   // 先记日志再回，回应到达对方时本端日志已写
            runCatching { sendCtrl(MmVoiceInfo(MmVoiceInfo.KIND_REPLY, r.reqId, code).encode()) }
        }
        if (!runCatching { cfg.voiceCtlAllowed() }.getOrDefault(false)) { deny(MmVoiceInfo.R_DENIED); return }
        if (r.op == MmVoiceReq.OP_SWITCH) {
            val now = nowMs()
            if (now - voiceSwitchMs < MmVoiceInfo.SWITCH_MIN_MS) { deny(MmVoiceInfo.R_TOO_FAST); return }
            voiceSwitchMs = now
        }
        listener.onVoiceReq(this, r)
    }

    /** 推理节点（第 5 轮）：给请求方发状态。对方是旧版时它会忽略这条消息 */
    fun sendVc(st: MmVcStat) { if (!closed) runCatching { sendCtrl(st.encode()) } }
    /** 推理节点延迟打点 / 回应（第 6 轮） */
    fun sendVcMark(m: MmVcMark) { if (!closed) runCatching { sendCtrl(m.encode()) } }
    /** 请求方声纹门限参数（第 6 轮） */
    fun sendVcVp(v: MmVcVp) { if (!closed) runCatching { sendCtrl(v.encode()) } }

    /** 本端 CAPS：意图 + 编码能力 + 额外能力 + 允许不加密时 CAP_PLAIN */
    private fun myCaps(i: Int): MmCaps = cfg.capsFor(i).copy(preferCodec = rxPrefer).let { if (plainAllowed) it.copy(flags = it.flags or MmLink.CAP_PLAIN) else it }

    /**
     * 改发送编码（例：上层要固定 PCM / Opus）；对方不支持 Opus 时只能 PCM。返回实际生效的编码。
     * 修订 2（A11）起语义是「锁住」（= [lockTxCodec]）：以前对方之后重发 CAPS 会把它改回去（探针 T4），现在保持
     */
    fun setTxCodec(codec: Int): Int = lockTxCodec(if (codec == MmLink.CODEC_OPUS) MmLink.CODEC_OPUS else MmLink.CODEC_PCM16)

    private fun readLoop() {
        try {
            while (!closed) {
                val (t, body) = try { MmWire.readFrame(inp) } catch (_: SocketTimeoutException) { continue }
                lastRxMs = nowMs()
                when (t) {
                    MmLink.T_SEALED -> onCtrl(MmWire.open(keys.rxCtrl, body, ctrlReplay))
                    MmLink.T_PLAIN_AUDIO -> if (plainAllowed) { val i = BIn(body); i.u8(); rxViaUdp = false; onAudio(MmWire.tcpAudioDecode(i)) } else rxRejected++
                    MmLink.T_ERROR -> { val i = BIn(body); val c = i.u8(); throw MmLinkException(c, "对方报错：${runCatching { i.str8() }.getOrDefault("")}") }
                    else -> throw MmLinkException(MmLink.E_PROTOCOL, "握手后收到未知帧 $t")
                }
            }
        } catch (t: Throwable) { close(if (closed) closeReason else "连接断开：${t.message ?: t.javaClass.simpleName}", sendBye = false) }
    }

    private fun onCtrl(m: ByteArray) {
        val i = BIn(m)
        when (i.u8()) {
            MmLink.M_CAPS -> {
                val c = MmCaps.decode(i); val wasPlain = plain; peerCaps = c
                val lock = txLock
                txCodec = MmCaps.pickCodec(txPrefer, true, c, cfg.followPeerCodec, lock)
                if (plain != wasPlain || (plainAllowed && peerCaps != null && !plain && !plainLogged)) { plainLogged = true
                    log(if (plain) "双方都允许不加密：音频改走明文（隧道 $tunnel；握手与控制消息仍加密）" else "对方不允许不加密（或旧版），音频照常加密") }
                log("对端能力：${intentText(c.flags)} 偏好=${codecName(c.preferCodec)}${if (c.prefRx) "（接收偏好）" else "（旧版）"}${revText(c)}；" +
                    "本端发送编码=${codecName(txCodec)}${if (lock >= 0) "" else if (cfg.followPeerCodec && c.prefRx) "（跟随接收方）" else ""}")
                if (lock >= 0) log("发送编码保持固定 ${codecName(txCodec)}（会话锁定，对方重发能力不改）")
                listener.onCaps(this, c)
            }
            MmLink.M_PING -> sendCtrl(BOut().u8(MmLink.M_PONG).u64(i.u64()).toBytes())
            MmLink.M_PONG -> { val r = (nowMs() - i.u64()).toInt(); if (r in 0..60_000) { rttMs = r; synchronized(rttHist) { rttHist.addLast(nowMs() to r) } } }
            MmLink.M_STATS -> peerStats = MmStats.decode(i)
            MmLink.M_BYE -> close("对方已断开：${runCatching { i.str8() }.getOrDefault("")}", sendBye = false)
            MmLink.M_AUDIO -> { rxViaUdp = false; onAudio(MmWire.tcpAudioDecode(i)) }
            MmLink.M_VC -> { val v = MmVcStat.decode(i); peerVc = v; peerVcMs = nowMs(); listener.onVc(this, v) }
            MmLink.M_VC_MARK -> listener.onVcMark(this, MmVcMark.decode(i))
            MmLink.M_VC_VP -> listener.onVcVp(this, MmVcVp.decode(i))
            MmLink.M_VOICE_REQ -> runCatching { MmVoiceReq.decode(i) }.getOrNull()?.let { onVoiceReqIn(it) }   // 格式不对忽略（不断连）
            MmLink.M_VOICE_INFO -> runCatching { MmVoiceInfo.decode(i) }.getOrNull()?.let { listener.onVoiceInfo(this, it) }
            MmLink.M_UDP_OK -> { if (!isClient && udpPeer != null && !udpTx) { udpTx = true; probesAfterOk = 0; lastProbeRxMs = nowMs(); log("UDP 双向已通，音频改走 UDP") } }
            else -> {}  // 未知消息忽略（向前兼容）
        }
    }

    /** 每秒：ping、给发送方回 STATS、心跳检查、客户端 UDP 探测 */
    private fun tick() {
        var n = 0
        while (!closed) {
            try { Thread.sleep(250) } catch (_: InterruptedException) { break }
            n++
            if (isClient && !tcpOnly) clientProbeTick(n)
            if (!isClient && udpTx && probesAfterOk >= 2 && nowMs() - lastProbeRxMs > MmLink.UDP_DEAD_MS) {
                udpTx = false; probesAfterOk = 0
                log("UDP 路径 ${MmLink.UDP_DEAD_MS / 1000.0} 秒没有探测，音频改走 TCP（UDP 恢复后自动切回）")
            }
            if (n % 4 != 0) continue
            runCatching {
                sendCtrl(BOut().u8(MmLink.M_PING).u64(nowMs()).toBytes())
                if (rxPackets > 0) {
                    val total = rxPackets + rxLost
                    val buf = localBufMs()
                    sendCtrl(MmStats(rttMs.coerceAtLeast(0), jitter.jitterMs, if (total > 0) rxLost.toFloat() / total else 0f, buf, buf + rttMs.coerceAtLeast(0) / 2 + 10).encode())
                }
            }.onFailure { close("发送控制消息失败：${it.message}", sendBye = false) }
            heartbeatMs = adaptiveHeartbeat()
            if (nowMs() - lastRxMs > heartbeatMs) close("心跳超时（${heartbeatMs / 1000.0} 秒没收到对方消息，最近 RTT ${rttMs} ms）", sendBye = false)
        }
    }

    // ------------------------------------------------------------------ UDP

    /** 心跳超时随链路自适应：偶发 RTT 尖峰（隧道重传）不断线，真断了最多 20 s 发现 */
    private fun adaptiveHeartbeat(): Long {
        val now = nowMs()
        val maxRtt = synchronized(rttHist) { while (rttHist.isNotEmpty() && now - rttHist.first().first > 30_000) rttHist.removeFirst(); rttHist.maxOfOrNull { it.second } ?: 0 }
        val tcpAudio = (lastAudioMs > 0 && !rxViaUdp) || (txPackets > 0 && !udpTx)
        return heartbeatFor(maxRtt, tcpAudio)
    }

    /**
     * 客户端探测节奏（每 250 ms 调一次）：未通时前 1.5 s 每 0.5 s 一次，之后每 2 s 一次（音频一直走 TCP，不中断）；
     * 已通后每 1 s 保活一次，连续 UDP_DEAD_MS 收不到回应就切回 TCP，回应恢复后再切回 UDP（重发 UDP_OK）。
     */
    private fun clientProbeTick(n: Int) {
        val now = nowMs()
        if (!probeAcked) {
            val early = now - startMs < MmLink.UDP_FALLBACK_MS
            if (!early && !udpFallbackLogged) { udpFallbackLogged = true; log("UDP ${MmLink.UDP_FALLBACK_MS / 1000.0} 秒内没有回应（已发探测 $udpProbesTx 个，收到 $udpProbesRx 个；目标 $udpPeer），音频走 TCP（继续低频探测，通了自动切到 UDP）") }
            if (if (early) n % 2 == 0 else n % 8 == 0) sendProbe(false)
        } else {
            if (n % 4 == 0) sendProbe(false)
            if (udpTx && now - lastProbeRxMs > MmLink.UDP_DEAD_MS) {
                udpTx = false
                log("UDP 路径 ${MmLink.UDP_DEAD_MS / 1000.0} 秒没有回应（隧道切换 / NAT 映射过期？），音频改走 TCP")
            }
        }
    }

    private fun sendProbe(ack: Boolean) {
        val u = udp ?: return; val a = udpPeer ?: return
        val d = synchronized(wLock) { MmWire.udpProbe(keys.txAudio, connId, udpPn++, ack, nowMs()) }
        runCatching { u.send(DatagramPacket(d, d.size, a)); udpProbesTx++ }.onFailure { if (udpProbesTx == 0L) log("UDP 探测发送失败（$a）：${it.message}") }
    }

    private fun clientUdpLoop(u: DatagramSocket) {
        val buf = ByteArray(2048); val dp = DatagramPacket(buf, buf.size)
        u.soTimeout = 1000
        while (!closed) {
            try { dp.setData(buf); u.receive(dp) } catch (_: SocketTimeoutException) { continue } catch (t: Throwable) { if (!closed) log("UDP 接收出错：${t.message}"); break }
            onDatagram(buf, dp.length, dp.socketAddress)
        }
    }

    /** 服务端分发器或客户端 UDP 线程调用 */
    internal fun onDatagram(d: ByteArray, len: Int, from: SocketAddress) {
        val h = MmWire.udpPeek(d, len) ?: return
        if (h.second != connId) { rxRejected++; return }
        val pn = h.third.toLong() and 0xffffffffL
        when (h.first) {
            MmLink.U_AUDIO, MmLink.U_AUDIO_PLAIN -> {
                val a = (if (h.first == MmLink.U_AUDIO_PLAIN) { if (!plainAllowed) { rxRejected++; return }; MmWire.udpOpenAudioPlain(d, len) }
                         else MmWire.udpOpenAudio(keys.rxAudio, d, len)) ?: run { rxRejected++; return }
                if (!udpReplay.accept(pn)) { rxRejected++; return }
                if (!isClient) udpPeer = from
                lastRxMs = nowMs(); rxViaUdp = true
                onAudio(a)
            }
            MmLink.U_PROBE, MmLink.U_PROBE_ACK -> {
                MmWire.udpOpenProbe(keys.rxAudio, d, len) ?: run { rxRejected++; return }
                if (!udpReplay.accept(pn)) { rxRejected++; return }
                udpProbesRx++; lastRxMs = nowMs()
                if (!isClient && h.first == MmLink.U_PROBE) {
                    val first = udpPeer == null; udpPeer = from; lastProbeRxMs = nowMs(); if (udpTx) probesAfterOk++
                    sendProbe(true)
                    if (first) log("收到 UDP 探测 $from${if ((from as? InetSocketAddress)?.address != peerIp) "（来源与 TCP 对端 ${peerIp.hostAddress} 不同：隧道 / 代理把 TCP 换了源地址，按认证接受，回包发往 $from）" else ""}")
                }
                if (isClient && h.first == MmLink.U_PROBE_ACK) {
                    lastProbeRxMs = nowMs()
                    if (!probeAcked || !udpTx) {
                        val again = probeAcked
                        probeAcked = true; udpTx = true
                        runCatching { sendCtrl(byteArrayOf(MmLink.M_UDP_OK.toByte())) }
                        log(if (again) "UDP 恢复，音频切回 UDP" else "UDP 双向已通（${nowMs() - startMs} ms），音频走 UDP")
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ 收

    /** 修订 2：本端声明了 CAP_STEREO_RX（收双声道时按双声道解、交给 [MmSessionListener.onPcmCh]） */
    val stereoRxOn get() = (cfg.extraCaps or runCatching { cfg.dynCaps() }.getOrDefault(0)) and MmLink.CAP_STEREO_RX != 0

    /** 这一帧按几声道处理：只有非监听流、带 AF_STEREO、且本端声明了 CAP_STEREO_RX 时是 2；其余 1（旧行为：Opus 双声道包用单声道解码器解成混音） */
    private fun rxChOf(a: MmAudio) = if (a.flags and MmLink.AF_STEREO != 0 && a.flags and MmLink.AF_MON == 0 && stereoRxOn) 2 else 1

    private fun onAudio(a: MmAudio) {
        synchronized(rxLock) {
            if (closed) return
            val ch = rxChOf(a)
            if (a.samples != MmLink.FRAME || (a.codec != MmLink.CODEC_PCM16 && a.codec != MmLink.CODEC_OPUS) || (a.codec == MmLink.CODEC_PCM16 && a.data.size != MmLink.FRAME * 2 * ch)) { rxRejected++; return }
            if (a.flags and MmLink.AF_MON != 0) { onMonAudio(a); return }
            rxPackets++; rxBytes += a.data.size
            val t = nowMs(); lastAudioMs = t
            if (rxCodec != a.codec) { rxCodec = a.codec; if (a.codec == MmLink.CODEC_OPUS && opusDec == null) opusDec = MmOpusDecoder(ch) }
            // 修订 2：声道数变了（对方开 / 关立体声）重建解码器（可能 1 帧 PLC）
            if (a.codec == MmLink.CODEC_OPUS && opusDec?.channels != ch) opusDec = MmOpusDecoder(ch)
            if (ch != rxChannels) { rxChannels = ch; log("收到的音频改为${if (ch == 2) "立体声" else "单声道"}") }
            jitter.observe(t, (a.ts.toLong() and 0xffffffffL) / (MmLink.SR / 1000), 10)
            reorder.push(a.seq, a, ::deliver) { lost, next ->
                if (next.codec == MmLink.CODEC_OPUS) opusDec?.let { d -> d.conceal(lost, next.data).forEach { rxPos += MmLink.FRAME; emitPcm(it, d.channels) } }
            }
        }
    }

    /** 12-09：Opus 解码出错（已重建解码器）的累计次数 */
    @Volatile var rxCodecErrors = 0L; private set
    private var decWarnMs = 0L

    private fun emitPcm(pcm: ShortArray, ch: Int) { if (ch == 1) listener.onPcm(this, pcm) else listener.onPcmCh(this, pcm, ch) }

    private fun deliver(a: MmAudio) {
        val ch = rxChOf(a)
        val pcm = if (a.codec == MmLink.CODEC_OPUS) runCatching { opusDec!!.decode(a.data) }.getOrElse { t ->
            if (t is VirtualMachineError) throw t
            // 12-09：解码抛异常（坏包 / Concentus 断言）后解码器状态可能已坏 → 重建；限频记 W，不断开（以前只计 rxRejected、继续用旧解码器）
            rxRejected++; opusDec?.reset(); rxCodecErrors++
            val now = nowMs()
            if (now - decWarnMs >= ENC_WARN_MS) { decWarnMs = now; log("Opus 解码出错（${t.javaClass.simpleName}${t.message?.let { ": $it" } ?: ""}，累计 $rxCodecErrors 次）：已重建解码器，这一帧丢弃，会话继续") }
            return
        } else MmWire.bytesToPcm(a.data)
        rxPos = a.ts + MmLink.FRAME
        if (pcm.isNotEmpty()) emitPcm(pcm, if (a.codec == MmLink.CODEC_OPUS) (opusDec?.channels ?: 1) else ch)
    }

    // ------------------------------------------------------------------ 监听流（第 6 轮，耳返）

    private val monReorder = SeqReorder<MmAudio>()
    @Volatile private var monDec: MmOpusDecoder? = null
    private var monEnc: MmOpusEncoder? = null
    private var monSeq = 0
    private val monLock = Any()
    /** 本端发出的帧：ts → 发出时刻（环形，约 5 s），算监听流往返 */
    private val txTimes = LongArray(512)
    private val txTsAt = IntArray(512) { -1 }

    private fun onMonAudio(a: MmAudio) {
        monReorder.push(a.seq, a, { m ->
            val pcm = if (m.codec == MmLink.CODEC_OPUS) runCatching { (monDec ?: MmOpusDecoder().also { monDec = it }).decode(m.data) }.onFailure { monDec = null }.getOrNull() else MmWire.bytesToPcm(m.data)
            if (pcm != null && pcm.isNotEmpty()) {
                val slot = (m.ts / MmLink.FRAME and 0x7fffffff) % txTimes.size
                if (txTsAt[slot] == m.ts) monLatencyMs = (nowMs() - txTimes[slot]).toInt()
                monFrames++
                listener.onMonitor(this, pcm, m.ts)
            }
        }) { _, _ -> }
    }

    /** 对方请求了监听流（CAP_MON_REQ）：本端愿意且声明了 CAP_MON 时才回传 */
    val peerWantsMonitor get() = peerCaps?.let { it.flags and MmLink.CAP_MON_REQ != 0 } == true && cfg.extraCaps and MmLink.CAP_MON != 0

    /**
     * 回传一帧监听流（10 ms，48 kHz 单声道）：[originTs] = 这段声音在对方发送流里的位置（收到它时的 [rxPos] − 480）。
     * 独立 seq、低码率 Opus（对方不支持 Opus 时 PCM），不受本端意图限制；对方没请求时什么都不做。
     */
    fun sendMonitor(pcm: ShortArray, originTs: Int) {
        if (closed || !peerWantsMonitor || pcm.size != MmLink.FRAME) return
        val a = synchronized(monLock) {
            val opus = peerCaps?.opus == true
            val data = (if (opus) (monEnc ?: MmOpusEncoder(MmLink.MON_BITRATE).also { monEnc = it }).encodeSafe(pcm) else MmWire.pcmToBytes(pcm, 0, MmLink.FRAME)) ?: return
            MmAudio(monSeq, originTs, if (opus) MmLink.CODEC_OPUS else MmLink.CODEC_PCM16, MmLink.AF_MON, MmLink.FRAME, data).also { monSeq = if (monSeq == Int.MAX_VALUE) 0 else monSeq + 1 }
        }
        runCatching { sendAudio(a) }
        monTxFrames++
    }

    /** 发一帧音频（UDP 已通走 UDP，否则 TCP；双方允许不加密时走明文） */
    private fun sendAudio(a: MmAudio) {
        val u = udp; val dst = udpPeer
        val pl = plain
        if (udpTx && u != null && dst != null) {
            val d = synchronized(wLock) { if (pl) MmWire.udpAudioPlain(connId, udpPn++, a) else MmWire.udpAudio(keys.txAudio, connId, udpPn++, a) }
            if (d.size <= MmLink.MAX_UDP_DATAGRAM) { u.send(DatagramPacket(d, d.size, dst)); txBytes += d.size; return }
            if (!oversizeLogged) { oversizeLogged = true; log("音频数据报 ${d.size} 字节超过 ${MmLink.MAX_UDP_DATAGRAM}（隧道 MTU 保护），这类帧改走 TCP") }
        }
        if (pl) sendRaw(MmWire.tcpPlainAudio(a)) else sendCtrl(MmWire.tcpAudio(a), audio = true)
        txBytes += a.data.size + 40
    }

    /** 明文 TCP 音频帧直接入发送队列（与 SEALED 帧同一队列、同一丢旧规则） */
    private fun sendRaw(f: ByteArray) {
        synchronized(qLock) {
            if (closed) return
            if (outAudioN >= TCP_AUDIO_Q) { val it = outQ.iterator(); while (it.hasNext()) { if (it.next().audio) { it.remove(); outAudioN--; tcpAudioDropped++; break } } }
            outQ.addLast(OutFrame(f, true)); outAudioN++
            qLock.notifyAll()
        }
    }

    // ------------------------------------------------------------------ 发

    /** 对端声明了想收（CAP_RECV）才真正发 */
    val peerWantsAudio get() = peerCaps?.wantsRecv == true
    /** 对端声明会发（CAP_SEND）：同一条会话里会收到它的音频 */
    val peerSends get() = peerCaps?.sends == true

    /** 追加 48 kHz 单声道 PCM（任意长度），凑满 10 ms 编码发出（本端意图里没有 CAP_SEND 时不发） */
    fun sendPcm(s: ShortArray, off: Int = 0, len: Int = s.size) {
        if (closed || !peerWantsAudio || intent and MmLink.CAP_SEND == 0) return
        if (pend2N > 0) pend2N = 0   // 从立体声切回单声道：丢掉不满 10 ms 的立体声尾巴
        var i = off; val end = off + len
        while (i < end) {
            val k = minOf(MmLink.FRAME - pendN, end - i)
            System.arraycopy(s, i, pend, pendN, k); pendN += k; i += k
            if (pendN == MmLink.FRAME) { sendFrame(pend); pendN = 0 }
        }
    }

    /** 修订 2（B9b）：对方声明了能收双声道 */
    val peerStereoRx get() = peerCaps?.stereoRx == true
    private val pend2 = ShortArray(MmLink.FRAME * 2)
    private var pend2N = 0
    private var opusEnc2: MmOpusEncoder? = null

    /**
     * 修订 2（B9b）：追加 [ch] 声道交错 PCM（[len] = 交错样本总数）。[ch] = 2 且对方声明 CAP_STEREO_RX → 按双声道帧（[MmLink.AF_STEREO]）发；
     * 否则先混成单声道再走 [sendPcm]（与修订 1 完全相同）。同一会话可随时在两种之间切换，ts / seq 连续
     */
    fun sendPcmCh(s: ShortArray, off: Int = 0, len: Int = s.size - off, ch: Int = 2) {
        if (ch == 1) { sendPcm(s, off, len); return }
        if (closed || !peerWantsAudio || intent and MmLink.CAP_SEND == 0) return
        val frames = len / ch
        if (ch != 2 || !peerStereoRx) { sendPcm(MmDsp.downmix(s, off, frames, ch)); return }
        if (pendN > 0) pendN = 0     // 从单声道切到立体声：丢掉不满 10 ms 的单声道尾巴
        var i = off; val end = off + frames * 2
        while (i < end) {
            val k = minOf(pend2.size - pend2N, end - i)
            System.arraycopy(s, i, pend2, pend2N, k); pend2N += k; i += k
            if (pend2N == pend2.size) { sendFrame(pend2, 2); pend2N = 0 }
        }
    }

    private var sendErrors = 0
    /** 12-09：Opus 编码出错（已重建编码器、这帧按静音 / 跳过）的累计次数与最近时刻（窗口判定「连续出错」） */
    @Volatile var txCodecErrors = 0L; private set
    private val encErrTimes = java.util.ArrayDeque<Long>()
    private var encWarnMs = 0L
    private var encWarnSkipped = 0

    /**
     * 编码一帧；编码器抛异常（Concentus 内部断言 AssertionError 等）时由 [MmOpusEncoder.encodeSafe] 重建编码器，这帧补静音（静音也编不出 → null，跳过）。
     * 记 W 日志（第一次立即，之后每 [ENC_WARN_MS] 最多一行，带期间次数）；[ENC_ERR_WINDOW_MS] 内出错达 [ENC_ERR_MAX] 次才结束会话并写明原因。
     */
    /** 仅测试用：接下来 N 帧编码强制出错（连静音也编不出，模拟持续故障） */
    internal var testEncFail = 0

    private fun encodeOpus(e: MmOpusEncoder, f: ShortArray): ByteArray? {
        if (testEncFail > 0) { testEncFail--; e.testFailNext = 2 }
        val before = e.errors
        val d = e.encodeSafe(f)
        if (e.errors == before) return d
        txCodecErrors++
        val t = nowMs()
        encErrTimes.addLast(t)
        while (encErrTimes.isNotEmpty() && t - encErrTimes.first() > ENC_ERR_WINDOW_MS) encErrTimes.removeFirst()
        val err = e.lastError?.let { it.javaClass.simpleName + (it.message?.let { m -> ": $m" } ?: "") } ?: "?"
        if (encErrTimes.size >= ENC_ERR_MAX) {
            log("Opus 编码出错：${ENC_ERR_WINDOW_MS / 1000} 秒内 ${encErrTimes.size} 次（$err），结束发送")
            close("Opus 编码连续出错（${ENC_ERR_WINDOW_MS / 1000} 秒内 ${encErrTimes.size} 次：$err）")
            return null
        }
        if (t - encWarnMs >= ENC_WARN_MS) {
            log("Opus 编码出错（$err，${if (e.channels == 2) "立体声" else "单声道"}，累计 $txCodecErrors 次${if (encWarnSkipped > 0) "，上次记录后又 $encWarnSkipped 次" else ""}）：已重建编码器，这一帧${if (d != null) "补静音" else "跳过"}，会话继续")
            encWarnMs = t; encWarnSkipped = 0
        } else encWarnSkipped++
        return d
    }

    private fun sendFrame(f: ShortArray, ch: Int = 1) {
        if (closed) return
        val codec = txCodec.takeIf { it >= 0 } ?: MmLink.CODEC_PCM16
        val data = if (codec == MmLink.CODEC_OPUS) {
            if (ch == 2) encodeOpus(opusEnc2 ?: MmOpusEncoder(cfg.stereoBitrate, channels = 2).also { opusEnc2 = it }, f)
            else encodeOpus(opusEnc ?: MmOpusEncoder(cfg.opusBitrate).also { opusEnc = it }, f)
        } else MmWire.pcmToBytes(f, 0, MmLink.FRAME * ch)
        if (data == null) {
            // 这帧没编出来：不发，但 seq / ts 照常前进（接收端按丢包用 PLC / FEC 补，时间轴不乱）
            if (closed) return
            seq = if (seq == Int.MAX_VALUE) 0 else seq + 1
            tsSamples += MmLink.FRAME
            return
        }
        if (ch != txChannels) { txChannels = ch; log(if (ch == 2) "发送改为立体声（${codecName(codec)}${if (codec == MmLink.CODEC_OPUS) " ${cfg.stereoBitrate / 1000} kbps" else "，PCM 立体声超过 UDP 上限走 TCP"}）" else "发送改为单声道") }
        val a = MmAudio(seq, tsSamples, codec, if (ch == 2) MmLink.AF_STEREO else 0, MmLink.FRAME, data)
        seq = if (seq == Int.MAX_VALUE) 0 else seq + 1
        val pos = tsSamples
        tsSamples += MmLink.FRAME
        try {
            val t = nowMs()
            val slot = (pos / MmLink.FRAME and 0x7fffffff) % txTimes.size
            txTimes[slot] = t; txTsAt[slot] = pos
            sendAudio(a)
            txHook?.let { h -> runCatching { h(pos, t) } }
            txPackets++; sendErrors = 0
        } catch (t: Throwable) {
            if (++sendErrors >= 50) close("连续发送失败：${t.message}")
        }
    }

    /**
     * 修订 2（B9a）：握手成功但不接入（服务端满员）：同步写一个 SEALED BYE 后关 socket。不启动读写线程、不回调 listener
     * （上层从没见过这条会话）。对方看到「对方已断开：[reason]」
     */
    internal fun reject(reason: String) {
        if (!closing.compareAndSet(false, true)) return
        runCatching { synchronized(wLock) { out.write(MmWire.seal(keys.txCtrl, ctrlCtr++, BOut().u8(MmLink.M_BYE).str8(reason).toBytes())); out.flush() } }
        closeReason = reason; closed = true
        // 先半关写方向，再把对方已发来的（例如它的 CAPS）读掉直到 EOF / 500 ms：直接 close 有未读数据时会发 RST，对方可能来不及读到 BYE
        runCatching { sock.shutdownOutput(); sock.soTimeout = 500; val t0 = nowMs(); val b = ByteArray(4096); while (nowMs() - t0 < 500 && inp.read(b) >= 0) {} }
        runCatching { sock.close() }
        log("拒绝接入：$reason")
    }

    fun close(reason: String = "已停止", sendBye: Boolean = true) {
        if (!closing.compareAndSet(false, true)) return
        if (sendBye) {
            runCatching { synchronized(qLock) { val it = outQ.iterator(); while (it.hasNext()) if (it.next().audio) it.remove(); outAudioN = 0 } }
            runCatching { sendCtrl(BOut().u8(MmLink.M_BYE).str8(reason).toBytes()) }
        }
        closeReason = reason; closed = true
        synchronized(qLock) { qLock.notifyAll() }
        // 等写线程把 BYE 写出去（最多 300 ms；写线程自己调用 close 时不等）
        val w = writer
        if (sendBye && w != null && w !== Thread.currentThread()) runCatching { w.join(300) }
        runCatching { sock.close() }
        if (isClient) runCatching { udp?.close() }
        log("会话结束：$reason")
        listener.onClosed(this, reason)
    }

    companion object {
        /** 意图 / 能力位的中文说明（日志用）：发、收、为对方变声（节点）、请对方代为变声 */
        fun intentText(f: Int): String = (if (f and MmLink.CAP_SEND != 0) "发" else "") + (if (f and MmLink.CAP_RECV != 0) "收" else "") +
            (if (f and MmLink.CAP_VC_NODE != 0) "+为对方变声" else "") + (if (f and MmLink.CAP_VC_REQ != 0) "+请对方代为变声" else "")
        const val HEARTBEAT_MS = 5000L
        /** 12-09：Opus 编码出错的 W 日志最短间隔；[ENC_ERR_WINDOW_MS] 内出错 [ENC_ERR_MAX] 次才结束会话 */
        const val ENC_WARN_MS = 5000L
        const val ENC_ERR_WINDOW_MS = 5000L
        const val ENC_ERR_MAX = 50
        /** 共享层发出的、应按 W 级记的日志行（各端 log 回调据此选级别；电脑版按「出错」字样本来就记 W） */
        fun isWarn(msg: String) = msg.startsWith("Opus 编码出错") || msg.startsWith("Opus 解码出错")
        fun codecName(c: Int) = if (c == MmLink.CODEC_OPUS) "Opus" else "PCM"
        /** 对端修订号（日志用）：旧版没有这个字节 */
        fun revText(c: MmCaps) = if (c.rev >= 2) " 修订 ${c.rev}" else ""
        /** 单测钩子：强制把所有新会话当成在这个隧道里（null = 按地址判断） */
        @Volatile var testTunnel: String? = null
        /** TCP 发送队列里最多积压的音频帧（10 ms/帧）；更多时丢最旧的 */
        const val TCP_AUDIO_Q = 20
        /** 心跳超时：max(5 s, 8 × 最近 30 s 最大 RTT)；音频走 TCP（隧道 / UDP 不通）时至少 10 s；上限 20 s */
        fun heartbeatFor(maxRttMs: Int, tcpAudio: Boolean): Long =
            maxOf(HEARTBEAT_MS, 8L * maxRttMs, if (tcpAudio) 10_000L else 0L).coerceAtMost(20_000L)
    }
}

/** 握手（双方共用）。成功返回会话；配对码错抛 MmLinkException(E_BAD_CODE) */
internal object MmHandshake {
    private val AAD = "MicMask Link v1".toByteArray()

    private fun send(o: OutputStream, f: ByteArray) { o.write(f); o.flush() }
    private fun expect(inp: DataInputStream, type: Int): ByteArray {
        val (t, b) = MmWire.readFrame(inp)
        if (t == MmLink.T_ERROR) { val i = BIn(b); val c = i.u8(); throw MmLinkException(c, runCatching { i.str8() }.getOrDefault("对方拒绝")) }
        if (t != type) throw MmLinkException(MmLink.E_PROTOCOL, "握手顺序不对：期望 $type 收到 $t")
        return b
    }

    fun client(s: Socket, cfg: MmLinkConfig, code: String, tcpOnly: Boolean, listener: MmSessionListener, log: (String) -> Unit): MmSession {
        val o = s.getOutputStream(); val inp = DataInputStream(s.getInputStream())
        val my = MmHello(MmLink.MIN_VERSION, MmLink.VERSION, cfg.deviceId, cfg.name, cfg.platform, MmCrypto.random(16))
        send(o, MmWire.frame(MmLink.T_HELLO, my.encode()))
        val peer = MmHello.decode(expect(inp, MmLink.T_HELLO))
        val v = MmHello.negotiate(my, peer)
        if (v < 0) { runCatching { send(o, MmWire.error(MmLink.E_VERSION, "版本不兼容")) }; throw MmLinkException(MmLink.E_VERSION, "版本不兼容：本端 ${my.minVer}–${my.maxVer}，对方 ${peer.minVer}–${peer.maxVer}") }
        val sp = Spake2(true, my.deviceId, peer.deviceId, MmCrypto.pairingW(code))
        send(o, MmWire.frame(MmLink.T_PAKE, sp.myMsg))
        val r = sp.finish(expect(inp, MmLink.T_PAKE), AAD)
        send(o, MmWire.frame(MmLink.T_CONFIRM, r.myConfirm))
        val cb = expect(inp, MmLink.T_CONFIRM)
        if (!MmCrypto.ctEquals(cb, r.peerConfirm)) throw MmLinkException(MmLink.E_BAD_CODE, "对方确认值不对（配对码不一致或中间人）")
        val keys = MmKeys.derive(r.ke, my.nonce, peer.nonce, isClient = true)
        log("握手成功 ${s.inetAddress.hostAddress}（本机 ${s.localAddress.hostAddress}）对方=${peer.name}（${peer.platform}，ID ${MmNet.hex(peer.deviceId).take(8)}）v$v")
        return MmSession(s, inp, true, keys, peer, peer.connId, v, cfg, tcpOnly, listener, log)
    }

    fun server(s: Socket, cfg: MmLinkConfig, code: String, connId: Int, listener: MmSessionListener, log: (String) -> Unit): MmSession {
        val o = s.getOutputStream(); val inp = DataInputStream(s.getInputStream())
        val peer = MmHello.decode(expect(inp, MmLink.T_HELLO))
        val my = MmHello(MmLink.MIN_VERSION, MmLink.VERSION, cfg.deviceId, cfg.name, cfg.platform, MmCrypto.random(16), connId, true)
        val v = MmHello.negotiate(peer, my)
        if (v < 0) { runCatching { send(o, MmWire.error(MmLink.E_VERSION, "版本不兼容")) }; throw MmLinkException(MmLink.E_VERSION, "版本不兼容：对方 ${peer.minVer}–${peer.maxVer}") }
        send(o, MmWire.frame(MmLink.T_HELLO, my.encode()))
        val sp = Spake2(false, peer.deviceId, my.deviceId, MmCrypto.pairingW(code))
        val pa = expect(inp, MmLink.T_PAKE)
        send(o, MmWire.frame(MmLink.T_PAKE, sp.myMsg))
        val r = sp.finish(pa, AAD)
        val ca = expect(inp, MmLink.T_CONFIRM)
        if (!MmCrypto.ctEquals(ca, r.peerConfirm)) { runCatching { send(o, MmWire.error(MmLink.E_BAD_CODE, "配对码不对")) }; throw MmLinkException(MmLink.E_BAD_CODE, "配对码不对") }
        send(o, MmWire.frame(MmLink.T_CONFIRM, r.myConfirm))
        val keys = MmKeys.derive(r.ke, peer.nonce, my.nonce, isClient = false)
        log("握手成功 ${s.inetAddress.hostAddress} → 本机 ${s.localAddress.hostAddress} 对方=${peer.name}（${peer.platform}，ID ${MmNet.hex(peer.deviceId).take(8)}）v$v")
        return MmSession(s, inp, false, keys, peer, connId, v, cfg, false, listener, log)
    }
}

/** 客户端：连接监听方 */
object MmLinkClient {
    /**
     * 连接 + 握手。[tcpOnly] = USB（adb reverse 只转 TCP）时音频也走 TCP。
     * 失败抛异常：协议层错误是 MmLinkException（code 区分版本/配对码/忙/协议），网络层错误是 MmConnectFail（kind 见 MmNet.F_*，message 是人话）。
     * [timeoutMs] TCP 连接超时；[handshakeTimeoutMs] 连上后等对方握手回应的超时（隧道 / 中继首包可能要几秒）。
     */
    fun connect(host: String, port: Int, cfg: MmLinkConfig, code: String, tcpOnly: Boolean, listener: MmSessionListener, log: (String) -> Unit = {}, timeoutMs: Int = 3000,
                handshakeTimeoutMs: Int = 8000): MmSession {
        val s = Socket()
        var stage = 0
        try {
            s.tcpNoDelay = true
            val route = runCatching { TsBridge.current.takeIf { it.enabled }?.route(host, port) }.getOrNull()
            if (route != null) log("经 Tailscale 插件代理：TCP ${route.tcpHost}:${route.tcpPort}" + (route.udpHost?.let { "，UDP $it:${route.udpPort}" } ?: "，UDP 不转（音频走 TCP）"))
            val addr = if (route != null) InetSocketAddress(route.tcpHost, route.tcpPort) else InetSocketAddress(host, port)
            if (addr.isUnresolved) throw java.net.UnknownHostException(host)
            s.connect(addr, timeoutMs)
            stage = 1
            log("TCP 已连上 ${addr.address.hostAddress}:$port（本机 ${s.localAddress.hostAddress}），开始握手")
            s.soTimeout = handshakeTimeoutMs
            val noUdp = tcpOnly || (route != null && route.udpHost == null)
            val ses = MmHandshake.client(s, cfg, code, noUdp, listener, log)
            val u = if (noUdp) null else DatagramSocket().also { runCatching { it.sendBufferSize = 256 * 1024; it.receiveBufferSize = 256 * 1024 } }
            ses.start(u, if (route?.udpHost != null) InetSocketAddress(route.udpHost, route.udpPort) else InetSocketAddress(s.inetAddress, port))
            return ses
        } catch (t: Throwable) {
            runCatching { s.close() }
            if (t is MmLinkException) { log("连接 $host:$port 失败（协议，错误码 ${t.code}）：${t.message}"); throw t }
            val kind = classify(t, stage)
            val msg = MmNet.failText(kind, host, port).let { if (kind == MmNet.F_OTHER) "$it：${t.message ?: t.javaClass.simpleName}" else it }
            log("连接 $host:$port 失败（${if (stage == 0) "TCP 连接" else "握手"}阶段，${t.javaClass.simpleName}: ${t.message}）→ $msg")
            throw MmConnectFail(kind, stage, msg, t)
        }
    }

    /** 把 java.net 异常归类成 MmNet.F_*（[stage] 0 = TCP 连接，1 = 握手） */
    fun classify(t: Throwable, stage: Int): Int {
        val m = (t.message ?: "").lowercase()
        return when {
            t is MmConnectFail -> t.kind
            stage == 1 && t is SocketTimeoutException -> MmNet.F_HS_TIMEOUT
            stage == 1 && (t is java.io.EOFException || t is java.net.SocketException) -> MmNet.F_CLOSED
            t is SocketTimeoutException || "timed out" in m || "etimedout" in m -> MmNet.F_TIMEOUT
            t is java.net.ConnectException && ("refused" in m || "econnrefused" in m) -> MmNet.F_REFUSED
            t is java.net.NoRouteToHostException || t is java.net.UnknownHostException || "unreachable" in m || "no route" in m || "enetunreach" in m || "ehostunreach" in m -> MmNet.F_UNREACHABLE
            t is java.net.ConnectException -> MmNet.F_REFUSED
            stage == 1 -> MmNet.F_CLOSED
            else -> MmNet.F_OTHER
        }
    }
}

/**
 * 服务端：监听 TCP/UDP 同一端口号。配对码连续错 5 次锁 60 秒（限制在线猜码）。
 * 会话数（修订 2，B9a）：[maxSessions] 返回 1（默认）时与以前逐行相同——同一时间一条会话，新连接接管旧连接（原因「被新连接接管」）；
 * 返回 N > 1 时：同一设备 ID 的旧会话先关（「同一设备重新连接」）再接入；不同设备在 N 台以内并存；满员时新连接握手成功后立即发 BYE
 * 「接收端已满（最多 N 台）」并断开，**不踢已在用的**（旧手机看到「对方已断开」→ 提示对方已停止接收、不自动重连）。
 * [maxSessions] 是 lambda：上层改设置不必重开端口，下一条新连接起按新值。
 */
class MmLinkServer(
    private val port: Int,
    private val cfg: MmLinkConfig,
    private val code: () -> String,
    private val listenerFor: () -> MmSessionListener,
    private val onSession: (MmSession) -> Unit,
    private val log: (String) -> Unit = {},
    private val maxSessions: () -> Int = { 1 },
) {
    @Volatile var running = false; private set
    /** 最近接入的那条会话（单会话时就是唯一一条） */
    @Volatile var current: MmSession? = null; private set
    /** 修订 2（B9a）：所有活着的会话（按接入先后） */
    fun sessions(): List<MmSession> = synchronized(live) { live.filter { !it.closed } }
    private val live = ArrayList<MmSession>()
    private var ss: ServerSocket? = null
    private var us: DatagramSocket? = null
    private val byConn = ConcurrentHashMap<Int, MmSession>()
    private val rnd = java.security.SecureRandom()
    private var badCount = 0
    private var lockUntil = 0L
    /** 单测钩子：丢弃所有收到的 UDP（模拟隧道 / 防火墙不放行 UDP） */
    @Volatile internal var testDropUdp = false
    val boundPort get() = ss?.localPort ?: port

    /** 监听 0.0.0.0（IPv4 + IPv6 双栈，所有网卡：Wi-Fi、热点、USB、VPN / EasyTier / Tailscale / ZeroTier 虚拟网卡） */
    fun start() {
        val s = ServerSocket(); s.reuseAddress = true; s.bind(InetSocketAddress(port)); ss = s
        val u = try { DatagramSocket(null as SocketAddress?).also { it.reuseAddress = true; it.bind(InetSocketAddress(s.localPort)); runCatching { it.receiveBufferSize = 256 * 1024; it.sendBufferSize = 256 * 1024 } } }
            catch (t: Throwable) { runCatching { s.close() }; throw t }
        us = u; running = true
        runCatching { TsBridge.current.takeIf { it.enabled }?.let { if (it.expose(s.localPort)) log("Tailscale 插件：端口 ${s.localPort} 已暴露到 tailnet") } }
        Thread({ acceptLoop(s) }, "mml-accept").apply { isDaemon = true }.start()
        Thread({ udpLoop(u) }, "mml-sudp").apply { isDaemon = true }.start()
        log("监听 TCP/UDP ${s.localPort}（所有网卡）本机地址：${MmNet.localAddrs().joinToString { "${it.ip}（${it.iface}${if (it.vpn.isNotEmpty()) " " + it.vpn else ""}）" }.ifEmpty { "无" }}")
    }

    fun stop() {
        running = false
        runCatching { TsBridge.current.takeIf { it.enabled }?.unexpose(boundPort) }
        current?.close("接收端已关闭"); current = null
        synchronized(live) { live.toList().also { live.clear() } }.forEach { it.close("接收端已关闭") }
        runCatching { ss?.close() }; runCatching { us?.close() }
        byConn.clear()
    }

    private fun acceptLoop(s: ServerSocket) {
        while (running) {
            val c = try { s.accept() } catch (t: Throwable) { if (running) log("accept 失败：${t.message}"); break }
            Thread({ handle(c) }, "mml-hs").apply { isDaemon = true }.start()
        }
    }

    private fun handle(c: Socket) {
        try {
            c.tcpNoDelay = true; c.soTimeout = 10_000
            if (nowMs() < lockUntil) { runCatching { c.getOutputStream().write(MmWire.error(MmLink.E_BUSY, "配对码错误次数过多，请 1 分钟后再试")) }; c.close(); return }
            var cid: Int; do { cid = rnd.nextInt() } while (cid == 0 || byConn.containsKey(cid))
            val ses = try { MmHandshake.server(c, cfg, code(), cid, listenerFor(), log) } catch (e: MmLinkException) {
                if (e.code == MmLink.E_BAD_CODE) synchronized(this) { if (++badCount >= 5) { lockUntil = nowMs() + 60_000; badCount = 0; log("配对码连续错误 5 次，锁定 60 秒") } }
                throw e
            }
            synchronized(this) { badCount = 0 }
            val max = runCatching { maxSessions() }.getOrDefault(1).coerceAtLeast(1)
            if (max == 1) {
                current?.let { log("新连接接管旧连接 ${it.peerName}"); it.close("被新连接接管") }
            } else {
                val (same, full) = synchronized(live) {
                    live.removeAll { it.closed }
                    val same = live.filter { it.peerId == ses.peerId }
                    same to (live.size - same.size >= max)
                }
                if (full) {
                    log("接收端已满（最多 $max 台），拒绝 ${ses.peerName}（ID ${ses.peerId.take(8)}）")
                    ses.reject("接收端已满（最多 $max 台）")
                    return
                }
                same.forEach { log("同一设备重新连接，替换旧会话 ${it.peerName}"); it.close("同一设备重新连接") }
            }
            synchronized(live) { live.removeAll { it.closed }; live.add(ses) }
            byConn[cid] = ses; current = ses
            ses.udp = us
            ses.start(null, null)
            onSession(ses)
            // 会话结束后清理
            Thread({ while (!ses.closed) try { Thread.sleep(500) } catch (_: InterruptedException) { break }; byConn.remove(cid); synchronized(live) { live.remove(ses) }
                if (current === ses) current = synchronized(live) { live.lastOrNull { !it.closed } } }, "mml-reap").apply { isDaemon = true }.start()
        } catch (t: Throwable) {
            // 12-09：对方只连 TCP 不发握手就断开（电脑端扫描时探测已保存设备、检查连接的 TCP 探测）→ 单独一句，别当成握手失败
            log(if (t is java.io.EOFException) "连接 ${c.inetAddress.hostAddress} 未发握手就断开（对方探测端口，正常）" else "连接 ${c.inetAddress.hostAddress} 握手失败：${t.message ?: t.javaClass.simpleName}")
            runCatching { c.close() }
        }
    }

    private fun udpLoop(u: DatagramSocket) {
        val buf = ByteArray(2048); val dp = DatagramPacket(buf, buf.size)
        while (running) {
            try {
                dp.setData(buf); u.receive(dp)
                if (testDropUdp) continue
                val h = MmWire.udpPeek(buf, dp.length) ?: continue
                val ses = byConn[h.second] ?: continue
                // 2.1.1-alpha.13：不再要求来源 IP = TCP 对端。EasyTier / Tailscale userspace 等会代理 TCP（服务端看到的 TCP 来源变成本机或网关地址），
                // UDP 却是原始来源，旧规则把它们全丢了，表现为「UDP 始终不通、全程走 TCP」。数据报本身有 connId + AES-GCM 认证 + 重放窗口，
                // 认证不过的照样丢（rxRejected），回包发往最近一个认证通过的来源地址。
                ses.onDatagram(buf, dp.length, dp.socketAddress)
            } catch (t: Throwable) { if (running) log("UDP 接收出错：${t.message}") }
        }
    }
}
