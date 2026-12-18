package com.taocrypt.micmask.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.taocrypt.micmask.link.MmCaps
import com.taocrypt.micmask.link.MmCrypto
import com.taocrypt.micmask.link.MmDsp
import com.taocrypt.micmask.link.MmVoiceInfo
import com.taocrypt.micmask.link.MmVoiceReq
import com.taocrypt.micmask.link.MmLink
import com.taocrypt.micmask.link.MmLinkClient
import com.taocrypt.micmask.link.MmLinkConfig
import com.taocrypt.micmask.link.MmLinkException
import com.taocrypt.micmask.link.MmLinkServer
import com.taocrypt.micmask.link.MmSession
import com.taocrypt.micmask.link.MmSessionListener
import com.taocrypt.micmask.link.MmStats
import com.taocrypt.micmask.link.P256
import java.util.concurrent.ConcurrentHashMap

/**
 * 电脑版传音引擎（MicMask Link v1，与手机共用协议源码）：
 *  - 接收：本机监听 0.0.0.0:47310（所有网卡），显示配对码；手机连上来发的声音 → 自适应抖动缓冲 → 播放到所选设备（默认 VB-CABLE「CABLE Input」，系统里就多出麦克风「CABLE Output」）。
 *  - 发送：连到开着「接收」的手机（配对码），把所选「输入通道」的声音发过去（电脑/耳机麦克风、任一录音设备，或转发收到的手机声音）。
 *  - 已保存设备 + 自动连接：连接成功后按协议设备 ID 记住；被 mDNS 发现或上次地址可达时自动连，断线按 2→60 秒退避重连；
 *    被手机上的新连接接管（另一台电脑 / 另一个实例）时不抢回，暂停该设备自动连接（见 [takenOver]）。
 *  - 双向（第三轮）：同一台手机同时收和发时优先复用一条会话（协议本来就是双向的）：
 *      · 手机已连着电脑的「接收」，且它在 CAPS 里声明想收（CAP_RECV）→ 电脑「发送」直接走这条会话，不再另开连接；
 *      · 电脑先连了手机（发送），手机若在这条会话上发声音回来 → 电脑「接收」开着就播放。
 *    旧版手机不声明 CAP_RECV 时仍按原来的方式另开一条连接（兼容）。界面显示「双向：同一条连接」。
 *  - 协议修订 2（12-09，与手机 fix/after-211 共用协议文件）：
 *      · A11 收发编码分离：发送连接一律 followPeerCodec = true，「发送编码」固定时用会话锁 [MmSession.lockTxCodec]（对方重发 CAPS 不再改回）；
 *        「接收编码」会话中可改（[MmSession.setRxPrefer] 重发 CAPS，手机 2.1.1-alpha.13 起当场换编码）；两个下拉都不再要求先停止。
 *      · E8 在电脑上切换手机音色：本端恒声明 CAP_VOICE；对方声明 CAP_VOICE_CTL 时取列表、可切换（手机「为对方变声」在跑时先确认）。
 *      · B9a 多台手机同时接收（默认关，上限 4）：每台一条 [RxStrip]，[RxMixer] 混音；满员时新来的被拒（共享 MmLinkServer）。
 *      · B9b 立体声：接收端声明 CAP_STEREO_RX（「立体声播放」默认开）；发送端「立体声发送」默认关，只对应用 / 系统声音 / 虚拟声卡这类音源、且对方声明时才发双声道。
 */
object DeskLink {
    private val SR = MmLink.SR

    // ---------------------------------------------------------------- 日志（写到 DeskLog：文件 + 内存，自动脱敏）
    fun addLog(s: String) {
        val lv = if (Regex("失败|出错|错误|异常").containsMatchIn(s)) 'W' else 'I'
        val cat = when {
            s.startsWith("接收") || s.startsWith("发送") || s.startsWith("自动连接") || s.contains("配对码") || s.startsWith("音色") || s.startsWith("混音") -> "传音"
            s.startsWith("mDNS") -> "网络"
            s.contains("设备") || s.startsWith("VB-CABLE") -> "音频"
            else -> "系统"
        }
        DeskLog.log(lv, cat, s)
    }

    // ---------------------------------------------------------------- 身份
    val deviceId: ByteArray by lazy {
        Settings.get("link_dev_id").takeIf { it.length == 32 }?.let { P256.hex(it) }
            ?: MmCrypto.random(16).also { id -> Settings.set("link_dev_id", hex(id)) }
    }
    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun defaultName(): String = "MicMask-PC-" + (System.getenv("COMPUTERNAME") ?: runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrNull() ?: "Windows").take(24)
    var deviceName by mutableStateOf(Settings.get("dev_name").ifBlank { defaultName() }); private set
    fun setName(n: String) {
        val v = n.trim().take(40).ifBlank { defaultName() }
        if (v == deviceName) return
        deviceName = v; Settings.set("dev_name", if (v == defaultName()) "" else v)
        addLog("本机设备名改为「$v」")
        if (rxOn) bg("mdns-rereg") { Discovery.unregister(); Discovery.register(deviceName, MmLink.DEFAULT_PORT, hex(deviceId.copyOf(4)), ::addLog) }
    }

    /** 本机配对码。D5（12-09 第二批）：设置文件里用 DPAPI 加密保存（CodeStore）；旧版明文读到后写回一次即迁移；解不开（拷来的设置）重新生成 */
    var code by mutableStateOf(loadCode()); private set
    private fun loadCode(): String {
        val st = Settings.get("link_code")
        val c = CodeStore.decode(st).takeIf { it.length == 6 && it.all(Char::isDigit) }
        if (c != null) { if (CodeStore.isPlain(st)) { Settings.set("link_code", CodeStore.encode(c)); DeskLog.i("传音", "本机配对码改为加密保存（DPAPI）") }; return c }
        if (st.isNotEmpty()) DeskLog.w("传音", "本机配对码解不开（设置文件可能来自别的电脑 / 别的用户），重新生成")
        return MmCrypto.newPairingCode().also { Settings.set("link_code", CodeStore.encode(it)) }
    }
    fun regenCode() { code = MmCrypto.newPairingCode(); Settings.set("link_code", CodeStore.encode(code)); addLog("已更换配对码") }

    /**
     * 协议修订 2（A11）：[txPref] = 发送偏好（对方是 2.1.1-alpha.12 及以前、没有接收偏好时用），[rxPref] = 接收偏好（填进 CAPS）。
     * 发送一律 followPeerCodec = true；「发送编码」固定时由会话锁 [MmSession.lockTxCodec] 实现。
     * extraCaps：CAP_MON（回传监听流）+ CAP_VOICE（E8，本端会发音色请求）；dynCaps：「立体声播放」开着时 CAP_STEREO_RX（B9b）
     */
    private fun cfg(intent: Int, txPref: Int, rxPref: Int = rxCodecId()) = MmLinkConfig(deviceId, deviceName, "windows", intent, txPref, opusBitrate = opusKbps * 1000,
        followPeerCodec = true, plainInTunnel = plainInTunnel, extraCaps = MmLink.CAP_MON or MmLink.CAP_VOICE, rxPreferCodec = rxPref,
        dynCaps = { if (stereoRx) MmLink.CAP_STEREO_RX else 0 }, stereoBitrate = stereoKbps * 1000)

    /**
     * B3（12-09 第二批）：电脑发出的 Opus 码率（kbps）。MmLinkConfig.opusBitrate 是共享协议已有的发送端本地参数，编码器用本端配置，
     * 不改线格式；只影响电脑发出去的 Opus（手机 → 电脑的码率由手机决定）。下次连接生效。
     */
    val OPUS_KBPS = listOf(32, 48, 64, 96)
    var opusKbps by mutableIntStateOf(Settings.getInt("opus_kbps", 48).takeIf { it in listOf(32, 48, 64, 96) } ?: 48); private set
    fun changeOpusKbps(v: Int) { if (v !in OPUS_KBPS || v == opusKbps) return; opusKbps = v; Settings.setInt("opus_kbps", v); addLog("发送 Opus 码率改为 $v kbps（下次连接生效）") }

    /** B4（12-09 第二批）：接收延迟模式 0 延迟优先 / 1 平衡（默认）/ 2 稳定优先（DeskPlayout.bounds），马上生效 */
    var latMode by mutableIntStateOf(Settings.getInt("lat_mode", 1).coerceIn(0, 2)); private set
    fun changeLatMode(v: Int) { val m = v.coerceIn(0, 2); latMode = m; Settings.setInt("lat_mode", m); playBuf.mode = m; addLog("延迟模式改为 ${listOf("延迟优先", "平衡", "稳定优先")[m]}") }

    /** B2（12-09 第二批）：接收音量 −12 ~ +12 dB（带限幅，复用 Gain），作用在播放到「播放到」的声音上；电平表显示调整后的电平 */
    val rxGain = Gain().apply { gainDb = (Settings.get("rx_vol_db").toFloatOrNull() ?: 0f).coerceIn(-12f, 12f) }
    var rxVolDb by mutableStateOf(rxGain.gainDb); private set
    fun changeRxVol(v: Float) { val r = (Math.round(v * 2) / 2f).coerceIn(-12f, 12f); rxGain.gainDb = r; rxVolDb = r; Settings.set("rx_vol_db", r.toString()) }

    /** 静音（B7 / C6，只在本次运行里，不写设置）：接收静音 = 播放静音帧；发送静音 = 发静音帧（连接不断） */
    var rxMuted by mutableStateOf(false); private set
    var txMuted by mutableStateOf(false); private set
    fun toggleRxMute(from: String) { rxMuted = !rxMuted; addLog("接收${if (rxMuted) "静音" else "取消静音"}（$from）"); TrayNotify.event("mute-rx", if (rxMuted) tr("接收已静音") else tr("接收已取消静音")) }
    fun toggleTxMute(from: String) { txMuted = !txMuted; addLog("发送${if (txMuted) "静音" else "取消静音"}（$from）"); TrayNotify.event("mute-tx", if (txMuted) tr("发送已静音") else tr("发送已取消静音")) }
    /** 发出去的是不是静音帧：发送静音，或绑定了「按住说话」而没按着 */
    fun txSilent() = txMuted || (Hotkeys.pttActive && !Hotkeys.pttHeld)

    /**
     * 隧道内不加密（第 6 轮，与手机共用协议）：只对经 VPN 隧道（Tailscale / WireGuard / ZeroTier / EasyTier …）的连接声明 CAP_PLAIN，
     * 双方都开才走明文；局域网 / 公网直连始终加密。下次连接生效。
     */
    var plainInTunnel by mutableStateOf(Settings.getBool("plain_tunnel", false)); private set
    fun setPlain(v: Boolean) { plainInTunnel = v; Settings.setBool("plain_tunnel", v); addLog("隧道内不加密 ${if (v) "开（只对经 VPN 隧道的连接生效，双方都开才明文）" else "关"}（下次连接生效）") }
    /** 一条会话的加密状态（界面用） */
    fun cryptoText(s: MmSession?): String = when {
        s == null || s.closed -> ""
        s.plain -> tr("未加密（{0} 隧道内）", s.tunnel)
        plainInTunnel && s.tunnel.isEmpty() -> tr("已加密（不经 VPN 隧道，不能关闭加密）")
        s.tunnel.isNotEmpty() && !plainInTunnel -> tr("已加密（经 {0} 隧道，可在设置里打开「隧道内不加密」）", s.tunnel)
        else -> tr("已加密")
    }
    /** 二维码 / 链接里的设备 ID（与 HELLO 里的 16 字节相同） */
    val deviceIdHex get() = hex(deviceId)
    private fun bg(name: String, f: () -> Unit) = Thread({ runCatching(f) }, name).apply { isDaemon = true; start() }

    // ---------------------------------------------------------------- 发现
    var devices by mutableStateOf(listOf<PeerDevice>()); private set
    fun startDiscovery() {
        Discovery.onChange = { l ->
            val old = devices.map { it.name }.toSet()
            devices = l
            // 已保存设备刚出现：清掉它的退避，自动连接马上试；被接管暂停的也恢复（手机重新开了「接收」= 之前那条会话已结束）
            l.filter { it.name !in old }.forEach { p -> SavedDevices.match(p)?.let { backoff.remove(it.id); resumeTakeover(it.id, "手机重新出现在局域网（重新开启了接收）") } }
        }
        // A3（12-09）：网络变化（换 Wi-Fi / 睡眠唤醒 / 开机时网络还没就绪）后重建 mDNS、重新广播；已保存设备的自动连接退避清零马上重试
        Discovery.onNetChange = { _ ->
            val n = backoff.size; backoff.clear()
            if (n > 0) addLog("自动连接：网络变化，清掉 $n 台已保存设备的重连等待，马上重试")
            probeSaved("网络变化")
        }
        bg("mdns-start") { Discovery.start(::addLog); Discovery.startNetWatch(::addLog) }
        // 12-09：扫描兜底——电脑连手机热点时 mDNS 常不稳（真机：手动填 IP 能连、发现为 0）。启动后、每 30 秒、网络变化、「重新扫描」时
        // 并行对已保存设备的上次地址做 TCP 探测，通了就作为「已保存 · 直连」列进发现列表（mDNS 已发现的不重复列）
        Thread({
            try { Thread.sleep(1500) } catch (_: InterruptedException) { return@Thread }
            while (running) {
                runCatching { probeSavedNow("定时") }
                try { Thread.sleep(PROBE_EVERY_MS) } catch (_: InterruptedException) { break }
            }
        }, "mm-saved-probe").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
    }

    private const val PROBE_EVERY_MS = 30_000L
    private const val PROBE_TIMEOUT_MS = 1500
    private val directSeen = HashSet<String>()
    private val probeLock = Any()

    /** 立即探测一轮（后台；「重新扫描」/ 网络变化时调用） */
    fun probeSaved(why: String) = bg("saved-probe") { runCatching { probeSavedNow(why) } }

    /**
     * 一轮单播探测：已保存、有上次地址（不是 127.0.0.1 / USB）、mDNS 没发现的设备，并行 TCP 连上次 IP:端口（1.5 s 超时，连上就断开，不握手）。
     * 正在给它发送的设备不探测（保留上一轮结果）。只在可达 / 不可达发生变化时记日志。
     */
    internal fun probeSavedNow(why: String) = synchronized(probeLock) {
        val md = Discovery.mdnsOnly()
        val live = txSession?.takeIf { !it.closed }?.peerId
        val all = SavedDevices.list.filter { it.host.isNotBlank() && it.host != "127.0.0.1" && it.host != "localhost" && md.none { p -> it.matches(p) } }
        val keep = all.filter { it.id == live }
        val cands = all - keep.toSet()
        val res: List<Pair<SavedDev, Long?>> = if (cands.isEmpty()) emptyList() else {
            val pool = java.util.concurrent.Executors.newFixedThreadPool(cands.size.coerceIn(1, 8)) { r -> Thread(r, "probe").apply { isDaemon = true } }
            try {
                val fs = cands.map { d -> pool.submit<Long?> {
                    val t0 = System.currentTimeMillis()
                    runCatching { java.net.Socket().use { it.connect(java.net.InetSocketAddress(d.host, d.port), PROBE_TIMEOUT_MS) }; System.currentTimeMillis() - t0 }.getOrNull()
                } }
                cands.zip(fs).map { (d, f) -> d to runCatching { f.get(PROBE_TIMEOUT_MS + 1500L, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrNull() }
            } finally { pool.shutdownNow() }
        }
        val prev = Discovery.current().filter { it.direct }
        val ok = LinkedHashMap<String, PeerDevice>()
        keep.forEach { d -> prev.firstOrNull { d.matches(it) }?.let { ok[d.id] = it } }
        res.forEach { (d, ms) -> if (ms != null) ok[d.id] = PeerDevice(d.name, d.host, d.port, "?", d.id.take(8), direct = true) }
        val added = ok.keys - directSeen; val gone = directSeen - ok.keys
        added.forEach { id -> SavedDevices.byId(id)?.let { d -> addLog("扫描（$why）：已保存设备「${d.title}」mDNS 没发现，上次地址 ${d.host}:${d.port} 直连可达（${res.firstOrNull { it.first.id == id }?.second ?: "?"} ms），列为「已保存 · 直连」") } }
        gone.forEach { id -> addLog("扫描（$why）：已保存设备「${SavedDevices.byId(id)?.title ?: id.take(8)}」上次地址直连不通了（或已被 mDNS 发现），从直连项移除") }
        directSeen.clear(); directSeen.addAll(ok.keys)
        Discovery.setDirect(ok)
        ok.size
    }

    // ================================================================ 输入通道 / 编码设置

    /**
     * 输入通道 key：phone（手机麦克风 = 收到的手机声音）、default、pcmic（电脑麦克风）、headset（耳机麦克风）、dev:<设备全名>、
     * app:<程序文件名>（某个应用的声音，按进程抓，见 [appExclude]）、sysmix（电脑播放的所有声音，除 MicMask 自己）；test:sine 只在自测用
     */
    var inputKey by mutableStateOf(Settings.get("in_key").ifBlank { Settings.get("in_dev").takeIf { it.isNotBlank() && it != "系统默认录音设备" }?.let { "dev:$it" } ?: "default" }); private set
    fun setInput(k: String) { inputKey = k; if (!k.startsWith("test:")) Settings.set("in_key", k) }

    /** 按应用抓声音时：false = 只抓这个程序（及其子进程），true = 抓除它以外的所有声音 */
    var appExclude by mutableStateOf(Settings.getBool("app_exclude", false)); private set
    fun changeAppExclude(v: Boolean) { appExclude = v; Settings.setBool("app_exclude", v) }

    /** 发送端输入增益 / AGC（设置持久化） */
    val gain = Gain().apply { gainDb = Settings.get("gain_db").toFloatOrNull() ?: 0f; agc = Settings.getBool("agc", false) }
    var gainDb by mutableStateOf(gain.gainDb); private set
    var agcOn by mutableStateOf(gain.agc); private set
    fun changeGainDb(v: Float) { val r = (Math.round(v * 2) / 2f).coerceIn(Gain.MIN_DB, Gain.MAX_DB); gain.gainDb = r; gainDb = r; Settings.set("gain_db", r.toString()) }
    fun setAgc(v: Boolean) { gain.agc = v; agcOn = v; Settings.setBool("agc", v); if (!v) gain.reset() }

    /** 0 跟随手机偏好（默认）、1 Opus、2 PCM */
    var codecMode by mutableIntStateOf(Settings.getInt("tx_codec", 0)); private set
    /** 修订 2（A11）：发送中改也立即生效（会话锁 / 解锁），不必等下次连接 */
    fun setCodec(m: Int) {
        if (m == codecMode) return
        codecMode = m; Settings.setInt("tx_codec", m)
        val t = txSession?.takeIf { !it.closed } ?: return
        val c = fixedCodec(m)
        if (m == 0) { t.setTxPrefer(rxCodecId()); t.lockTxCodec(-1) } else t.lockTxCodec(c)
        addLog("发送：发送编码改为 ${when (m) { 1 -> "固定 Opus"; 2 -> "固定 PCM"; else -> "跟随手机" }}，当前连接立即生效 → ${MmSession.codecName(t.txCodec)}")
    }
    /** 固定编码模式对应的编码（mode 1 Opus / 2 PCM；0 返回 −1 = 不锁） */
    fun fixedCodec(m: Int) = when (m) { 1 -> MmLink.CODEC_OPUS; 2 -> MmLink.CODEC_PCM16; else -> -1 }

    /**
     * 接收编码偏好（Settings "rx_codec"）：0 Opus（默认）、1 PCM。12-08 用户反馈「手机选 PCM 发给电脑被切回 Opus」：
     * 协议是「接收方偏好优先」（MmCaps.pickCodec，新版手机发送 followPeerCodec=true 跟随接收方），而电脑接收端以前写死 CODEC_OPUS，
     * 手机 → 电脑永远 Opus。现在接收监听的 preferCodec 用这里；「发送编码」= 跟随手机时，电脑主动连出去的连接也用它当接收偏好
     * （手机在那条连接上回传时按它发；对方是旧版手机时电脑发送也按它）。
     * 协议修订 2（A11）：会话中可改——对所有活着的接收会话和当前发送会话调 setRxPrefer（重发 CAPS），手机 2.1.1-alpha.13 起当场改用它发；
     * 更旧的手机按它自己的编码偏好，界面写明。
     */
    var rxCodecPref by mutableIntStateOf(Settings.getInt("rx_codec", 0).coerceIn(0, 1)); private set
    /** 改接收编码后的提示（界面，几秒后被下一次修改覆盖） */
    var rxCodecNote by mutableStateOf(""); private set
    fun setRxCodec(v: Int) {
        val n = v.coerceIn(0, 1)
        if (n == rxCodecPref) return
        rxCodecPref = n; Settings.setInt("rx_codec", n)
        val id = rxCodecId()
        val live = liveSessions()
        var told = 0
        val older = ArrayList<String>()
        for (s in live) {
            if (s.setRxPrefer(id)) told++
            if (s.peerCaps?.prefRx == false) older += s.peerName
        }
        if (codecMode == 0) txSession?.takeIf { !it.closed }?.setTxPrefer(id)
        rxCodecNote = if (live.isEmpty()) "" else tr("已通知 {0} 台手机改用 {1} 发送", live.size - older.size, rxCodecName()) +
            (if (older.isNotEmpty()) "；" + tr("{0} 版本较旧，仍按它自己的编码偏好发送", older.joinToString("、")) else "")
        addLog("接收编码偏好改为 ${rxCodecName()}，已通知 $told 条连接（对方 2.1.1-alpha.13 起立即改用）${if (older.isNotEmpty()) "；较旧的 ${older.joinToString("、")} 仍按它自己的偏好" else ""}")
    }
    /** E8 界面：当前发送会话 / 接收会话对端的设备 ID */
    val txPeerKey: String? get() = txSession?.takeIf { !it.closed }?.peerId
    fun rxPeerKeys(): List<String> = server?.sessions()?.map { it.peerId } ?: emptyList()
    /** 所有活着的会话（接收端的全部 + 发送会话），去重 */
    fun liveSessions(): List<MmSession> = ((server?.sessions() ?: emptyList()) + listOfNotNull(txSession)).filter { !it.closed }.distinct()
    fun rxCodecId() = if (rxCodecPref == 1) MmLink.CODEC_PCM16 else MmLink.CODEC_OPUS
    fun rxCodecName() = if (rxCodecPref == 1) "PCM" else "Opus"

    var autoConnect by mutableStateOf(Settings.getBool("auto_connect", true)); private set
    fun setAuto(v: Boolean) { autoConnect = v; Settings.setBool("auto_connect", v); if (v) { backoff.clear(); takenOver = emptySet() } }

    /**
     * 被其他设备或程序接管而暂停自动连接的已保存设备 ID（Compose 可观察，界面提示）。
     * 用户日志 2026-11-29 00:40：两个电脑端实例都自动连同一台手机，手机每接一条新连接就踢掉旧的（「被新连接接管」），
     * 被踢的一方 2 秒内又自动连回去，互相抢了 2 分钟 54 次。现在发送会话因「被新连接接管」结束时不再自动重连该设备，
     * 直到：用户手动连接它 / 它在局域网里重新出现（手机重开接收）/ 重新打开「自动连接」开关。不做定时重试（重试本身就会再踢掉对方）。
     */
    var takenOver by mutableStateOf(setOf<String>()); private set
    /** 修订 2（B9a）：对方接收端已满（另一台电脑开了多台接收且满了）也按被接管处理：不抢、暂停自动重连 */
    fun isTakeover(reason: String) = reason.contains("被新连接接管") || reason.contains("接收端已满")
    private fun resumeTakeover(id: String, why: String) {
        if (id !in takenOver) return
        takenOver = takenOver - id
        addLog("自动连接：恢复对 ${SavedDevices.byId(id)?.title ?: id.take(8)} 的自动连接（$why）")
    }

    /** 把输入通道解析成具体设备；找不到返回 null（调用方回退系统默认并提示） */
    fun resolveInput(key: String, list: List<AudioIO.Dev> = AudioIO.inList): AudioIO.Dev? = when {
        key == "default" -> list.firstOrNull { it.mixer == null } ?: AudioIO.Dev("", null, isDefault = true)
        key == "pcmic" -> list.firstOrNull { it.mixer != null && it.kind == AudioIO.Kind.BUILTIN }
        key == "headset" -> list.firstOrNull { it.mixer != null && it.kind in HEADSET_KINDS }
        key.startsWith("dev:") -> list.firstOrNull { it.name == key.removePrefix("dev:") }
        else -> null
    }
    val HEADSET_KINDS = setOf(AudioIO.Kind.HEADSET_JACK, AudioIO.Kind.USB, AudioIO.Kind.BLUETOOTH)

    /** 设备热插拔回调（AudioIO 监视线程） */
    fun onDevicesChanged(added: List<String>, removed: List<String>, input: Boolean) {
        if (added.isNotEmpty()) addLog("${if (input) "录音" else "播放"}设备接入：${added.joinToString()}")
        if (removed.isNotEmpty()) addLog("${if (input) "录音" else "播放"}设备移除：${removed.joinToString()}")
        // 12-09 A1：设备出错后的重试 / 回退 / 切回由 rxMonitor、txLoop 处理（见 [DevRetry]）；这里只在所选设备重新出现时让它们马上再试
        if (!input && rxWantName.isNotEmpty() && rxWantName in added) rxRetryAt = 0L
        if (input && txWantName.isNotEmpty() && txWantName in added) txRetryAt = 0L
    }
    /** 设备拔出 / 回退等提示（界面显示，可关闭） */
    var devNotice by mutableStateOf(""); internal set

    /** 按程序文件名找当前正在用声音的进程（优先正在出声的）；找不到返回 null */
    fun resolveApp(key: String): NativeAudio.AppSession? {
        val exe = key.removePrefix("app:")
        return NativeAudio.sessions().filter { it.exe.equals(exe, true) }.maxWithOrNull(compareBy<NativeAudio.AppSession> { it.active }.thenBy { it.peak })
    }

    /**
     * 新建一个本地音源（发送 / 预览共用）：设备、按应用、系统混音、自测正弦。
     * [ch] = 2（修订 2 立体声发送）时按应用 / 系统混音 / 虚拟声卡保留双声道（mmaudio v2；打不开退回单声道，见 Source.channels）
     */
    private fun makeSource(key: String, ch: Int = 1, sink: (ShortArray) -> Unit): AudioIO.Source? = when {
        key == "test:sine" -> AudioIO.SineSource(gain, onFrame = sink).start()
        key == "test:sine-stereo" -> AudioIO.SineSource(gain, stereo = true, onFrame = sink).start()
        key == "test:sine-quiet" -> AudioIO.SineSource(gain, amp = 400, onFrame = sink).start()
        key == "sysmix" -> AudioIO.AppCapturer(ProcessHandle.current().pid().toInt(), true, tr("电脑播放的所有声音"), gain, ch, sink).start()
        key.startsWith("app:") -> {
            val a = resolveApp(key)
            if (a == null) { srcError = tr("「{0}」现在没有在用声音：先让它开始出声（例如 RVC 开始变声），再选一次", key.removePrefix("app:")); null }
            else AudioIO.AppCapturer(a.pid, appExclude, a.title, gain, ch, sink).start()
        }
        else -> {
            val dev = resolveInput(key) ?: run {
                devNotice = tr("输入通道「{0}」没有找到对应设备，已改用系统默认录音设备", inputLabel(key))
                AudioIO.Dev("", null, isDefault = true)
            }
            AudioIO.Capturer(dev, gain = gain, wantCh = ch, onFrame = sink).start()
        }
    }

    // ================================================================ 协议修订 2：立体声（B9b）/ 多台同时接收（B9a）设置

    /** 接收端「立体声播放」：声明 CAP_STEREO_RX（对方真发立体声时才有差别）。默认开；改了对已连接的会话重发能力 */
    var stereoRx by mutableStateOf(Settings.getBool("rx_stereo", true)); private set
    fun changeStereoRx(v: Boolean) {
        stereoRx = v; Settings.setBool("rx_stereo", v)
        liveSessions().forEach { it.resendCaps() }
        addLog("接收：立体声播放 ${if (v) "开" else "关"}（已通知 ${liveSessions().size} 条连接）")
    }
    /** 发送端「立体声发送（音乐 / 直播）」：默认关；只对应用 / 系统声音 / 虚拟声卡这类双声道音源、且对方声明 CAP_STEREO_RX 时生效。下次开始发送生效 */
    var stereoTx by mutableStateOf(Settings.getBool("tx_stereo", false)); private set
    fun changeStereoTx(v: Boolean) { stereoTx = v; Settings.setBool("tx_stereo", v); addLog("发送：立体声发送 ${if (v) "开" else "关"}（下次开始发送生效）") }
    val STEREO_KBPS = listOf(96, 128, 192)
    var stereoKbps by mutableIntStateOf(Settings.getInt("stereo_kbps", 128).takeIf { it in listOf(96, 128, 192) } ?: 128); private set
    fun changeStereoKbps(v: Int) { if (v !in STEREO_KBPS) return; stereoKbps = v; Settings.setInt("stereo_kbps", v); addLog("发送：立体声 Opus 码率改为 $v kbps（下次连接生效）") }
    /** 这个输入通道能不能按双声道发（应用的声音、电脑播放的所有声音、虚拟声卡；自测正弦） */
    fun stereoCapable(key: String = inputKey): Boolean = key.startsWith("app:") || key == "sysmix" || key == "test:sine-stereo" ||
        (key.startsWith("dev:") && resolveInput(key)?.let { isVirtualName(it.name, it.kind) } == true)

    /** 多台手机同时接收（混音）：默认关 = 新连接接管旧的（原来的行为）。上限 2–8，默认 4 */
    var rxMulti by mutableStateOf(Settings.getBool("rx_multi", false)); private set
    var rxMax by mutableIntStateOf(Settings.getInt("rx_max", 4).coerceIn(2, 8)); private set
    fun changeRxMax(v: Int) { rxMax = v.coerceIn(2, 8); Settings.setInt("rx_max", rxMax); addLog("接收：多台同时接收上限改为 $rxMax（下一条新连接起生效）") }
    fun changeRxMulti(v: Boolean) {
        if (v == rxMulti) return
        rxMulti = v; Settings.setBool("rx_multi", v)
        addLog("接收：多台手机同时接收（混音）${if (v) "开（最多 $rxMax 台）" else "关（新连接接管旧的）"}")
        if (rxOn) rxSwitchMode(v)
    }
    /** 打不开音源的原因（界面显示） */
    var srcError by mutableStateOf(""); internal set

    // ================================================================ 接收（手机 → 电脑）

    var rxOn by mutableStateOf(false); private set
    var rxStatus by mutableStateOf(""); private set
    var rxPeer by mutableStateOf<String?>(null); private set
    var rxStats by mutableStateOf(""); private set
    val rxLevel = AudioIO.Level()
    var outName by mutableStateOf(Settings.get("out_dev")); private set
    fun setOutput(name: String) { outName = name; Settings.set("out_dev", name) }

    private var server: MmLinkServer? = null
    val playBuf = DeskPlayout()
    /** 修订 2（B9a）：多台同时接收时的混音器（播放器读它）；单台时播放器直接读 [playBuf]（旧路径） */
    val mixer = RxMixer()
    /** 本次接收实际用的模式（开启接收时取 [rxMulti]；接收中切换由 [rxSwitchMode] 处理） */
    @Volatile var rxMultiActive = false; private set
    /** 播放器的音源 */
    private fun rxSrc(): PcmSource = if (rxMultiActive) mixer else playBuf
    /** 多台接收时每台一行（界面，rxMonitor 每秒刷新） */
    var rxRows by mutableStateOf(listOf<RxRow>()); private set
    data class RxRow(val key: String, val name: String, val line: String, val gainDb: Float, val muted: Boolean, val primary: Boolean, val level: AudioIO.Level)
    /** 满员拒绝的提示（界面） */
    var rxFullNote by mutableStateOf(""); private set
    /** 输入通道 = 手机麦克风且多台接收时转发哪一台（设备 ID；"" = 列表第一台） */
    var rxPrimaryId by mutableStateOf(""); private set
    fun setPrimary(key: String) { rxPrimaryId = key; addLog("接收：转发给发送目标的「主手机」改为 ${mixer.list().firstOrNull { it.key == key }?.ses?.peerName ?: key.take(8)}") }
    private fun primaryOf(): MmSession? = mixer.list().let { l -> l.firstOrNull { it.key == rxPrimaryId } ?: l.firstOrNull() }?.ses
    fun stripGain(key: String, db: Float) { mixer.list().filter { it.key == key }.forEach { it.gainDb = (Math.round(db * 2) / 2f).coerceIn(-12f, 12f) } }
    fun stripMute(key: String) { mixer.list().filter { it.key == key }.forEach { it.muted = !it.muted; addLog("接收：${it.ses.peerName} ${if (it.muted) "静音" else "取消静音"}（混音）") } }
    fun stripKick(key: String) { mixer.list().filter { it.key == key }.forEach { addLog("接收：手动断开 ${it.ses.peerName}"); it.ses.close("电脑断开了这台手机") } }
    @Volatile private var player: AudioIO.Player? = null
    @Volatile private var rxGen = 0
    /** 接收开启时打不开端口等错误（接收卡在「接收」关着时显示）；A5 */
    var rxError by mutableStateOf(""); private set

    // ---- A1（12-09）：播放设备出错后的恢复。rxWantName = 用户要的播放设备（"" = 系统默认）；见 [DevRetry]
    @Volatile private var rxWantName = ""
    @Volatile private var rxFails = 0
    @Volatile private var rxRetryAt = 0L
    /** 正在临时用系统默认播放设备（所选设备恢复后自动切回） */
    @Volatile private var rxTemp = false
    @Volatile private var rxPlayerSince = 0L

    /** 默认输出：上次选的；没选过用 VB-CABLE「CABLE Input」；都没有用系统默认 */
    fun resolveOutput(list: List<AudioIO.Dev> = AudioIO.outList.ifEmpty { AudioIO.outputs() }): AudioIO.Dev? =
        (if (outName.isNotEmpty()) list.firstOrNull { it.name == outName } else null)
            ?: (if (outName.isEmpty()) list.firstOrNull { AudioIO.isCableInput(it.name) } else null)
            ?: list.firstOrNull { it.mixer == null }

    fun startReceive() {
        if (rxOn) return
        val out = resolveOutput()
        // 同一台手机既发又收时，电脑「发送」直接复用这条会话：updateIntent 改成收+发（重发 CAPS，见 duplexCandidate）
        rxMultiActive = rxMulti; mixer.clear(); rxRows = emptyList(); rxFullNote = ""
        val srv = MmLinkServer(MmLink.DEFAULT_PORT, cfg(MmLink.CAP_RECV, rxCodecId(), rxCodecId()), { code },
            listenerFor = { object : MmSessionListener {
                override fun onPcm(s: MmSession, pcm: ShortArray) = onRxPcm(s, pcm, 1)
                override fun onPcmCh(s: MmSession, pcm: ShortArray, ch: Int) = onRxPcm(s, pcm, ch)
                override fun onCaps(s: MmSession, peer: MmCaps) = onPeerCaps(s, peer)
                override fun onVoiceInfo(s: MmSession, info: MmVoiceInfo) = onPhoneVoice(s, info)
                override fun onClosed(s: MmSession, reason: String) {
                    voiceGone(s)
                    if (rxMultiActive && mixer.of(s) != null) {
                        mixer.leave(s)
                        val left = server?.sessions()?.filter { it !== s && !it.closed } ?: emptyList()
                        addLog("接收：${s.peerName} 离开混音（${reason}），还剩 ${left.size} 台")
                        if (left.isNotEmpty()) { left.last().let { rxPeer = "${it.peerName}（${it.peerIp.hostAddress}）" }; rxStatus = tr("已连接 {0} 台手机（多台同时接收）", left.size); return }
                    }
                    if (server?.current === s || server?.current == null) {
                        rxPeer = null; rxStatus = tr("手机已断开：{0}", reasonText(reason))
                        // A10：窗口在托盘时提示（接收还开着才算「断开」；关接收引起的不提示）
                        if (rxOn) TrayNotify.event("rx-drop", tr("{0} 断开了与电脑「接收」的连接：{1}", s.peerName, reasonText(reason)))
                    }
                }
            } },
            onSession = { ses ->
                rxConnAt = System.currentTimeMillis()
                rxPeer = "${ses.peerName}（${ses.peerIp.hostAddress}）"
                // A11：接收中改过「接收编码」时新连接的 CAPS 也要跟上（服务端配置是开启接收时定的）
                ses.setRxPrefer(rxCodecId())
                if (rxMultiActive) {
                    val st = mixer.add(ses)
                    ses.localBufMs = { st.buf.lowWaterMs() }
                    val n = server?.sessions()?.size ?: mixer.list().size
                    rxStatus = tr("已连接 {0} 台手机（多台同时接收）", n)
                    addLog("接收：${ses.peerName} 加入混音（第 ${mixer.list().size} 台，共 ${n} 台）")
                } else {
                    ses.localBufMs = { playBuf.lowWaterMs() }
                    rxStatus = tr("已连接 {0}", ses.peerName)
                    playBuf.clear()
                }
            },
            log = { m ->
                addLog("接收：$m")
                // B9a：满员拒绝（共享层日志「接收端已满（最多 N 台），拒绝 名字（ID …）」）→ 界面提示
                Regex("接收端已满（最多 (\\d+) 台），拒绝 (.+)（ID").find(m)?.let { rxFullNote = tr("已有 {0} 台手机在接收，{1} 被拒绝（可在上面调大上限）", it.groupValues[1], it.groupValues[2]) }
            },
            maxSessions = { if (rxMultiActive) rxMax else 1 })
        try { srv.start() } catch (t: Throwable) {
            // A5（12-09）：单实例锁已保证不会有第二个 MicMask，旧提示「可能另一个 MicMask 已在运行」会误导。后台查出真正原因：
            // 被哪个进程（PID）占用，或落在 Windows 保留端口范围（Hyper-V / WSL / Docker）里
            val port = MmLink.DEFAULT_PORT
            rxError = tr("端口 {0} 无法监听，正在查找原因…", port); rxStatus = rxError
            addLog("接收开启失败：监听 0.0.0.0:$port 出错：${t.javaClass.simpleName}: ${t.message}")
            bg("port-diag") { val m = PortDiag.explain(port, t.message ?: t.javaClass.simpleName); addLog("接收：端口诊断：$m"); if (!rxOn) { rxError = m; rxStatus = m } }
            return
        }
        rxError = ""
        server = srv
        playBuf.mode = latMode
        rxStartAt = System.currentTimeMillis(); rxConnAt = 0L; fwChecked = false; fwIssues = emptyList()
        // A1：记住用户要的播放设备；它现在找不到（拔出 / 驱动还没起来）时不改用系统默认（避免手机声音从扬声器外放），先暂停播放、出现后自动开始
        val wantName = if (outName.isNotEmpty()) outName else out?.takeIf { it.mixer != null && AudioIO.isCableInput(it.name) }?.name ?: ""
        rxWantName = wantName; rxFails = 0; rxRetryAt = 0L; rxTemp = false
        if (wantName.isNotEmpty() && (out == null || out.name != wantName)) {
            player = null; rxFails = DevRetry.QUICK + 1; rxRetryAt = System.currentTimeMillis() + DevRetry.delayMs(rxFails)
            devNotice = tr("播放设备「{0}」现在找不到：已暂停播放，设备出现后自动开始（关闭接收后可换一个「播放到」）", wantName)
            addLog("接收：所选播放设备「$wantName」现在找不到，暂停播放、不改用系统默认（避免外放），每 ${DevRetry.delayMs(rxFails) / 1000} 秒或设备接入时重试")
        } else { player = AudioIO.Player(out, rxSrc()).start(); rxPlayerSince = System.currentTimeMillis() }
        rxOn = true; Settings.setBool("rx_on", true)
        DeskAdb.onRxChanged(true)
        // 发送会话开着：同一条会话也收（双向），手机新版会在这条会话上直接回传
        txSession?.takeIf { !it.closed && !txReused }?.let { it.updateIntent(txIntent()) }
        rxStatus = tr("等待手机连接…（手机「传音」页 → 发送 → 选本机 → 输入配对码）")
        val gen = ++rxGen
        bg("mdns-reg") { Discovery.register(deviceName, MmLink.DEFAULT_PORT, hex(deviceId.copyOf(4)), ::addLog) }
        DeskBeacon.track("link_rx_start", mapOf("native" to NativeAudio.available))
        addLog("接收开启：播放到 ${out?.name?.ifEmpty { null } ?: "系统默认播放设备"}，监听 0.0.0.0:${MmLink.DEFAULT_PORT}（本机 ${Discovery.localIps().joinToString { it.hostAddress }}），接收编码偏好 ${rxCodecName()}（新版手机按它发）" +
            "，${if (rxMultiActive) "多台同时接收（最多 $rxMax 台，混音）" else "单台（新连接接管旧的）"}，立体声播放 ${if (stereoRx) "开" else "关"}")
        Thread({ rxMonitor(gen) }, "mm-rxmon").apply { isDaemon = true; start() }
    }

    /** 立刻返回（界面不卡）：状态先改，关端口/取消 mDNS 广播在后台做 */
    fun stopReceive(remember: Boolean = true) {
        if (!rxOn) return
        rxOn = false; rxGen++
        if (remember) Settings.setBool("rx_on", false)
        val srv = server; server = null
        txSession?.takeIf { !it.closed && !txReused }?.let { it.updateIntent(txIntent()) }
        val pl = player; player = null
        pl?.stop()
        rxPeer = null; rxStatus = tr("已关闭"); rxStats = ""; rxRows = emptyList(); rxFullNote = ""
        rxLevel.reset()
        rxTemp = false; rxFails = 0
        rxDedup.clear()
        addLog("接收关闭")
        DeskAdb.onRxChanged(false)
        bg("rx-stop") { srv?.stop(); Discovery.unregister(); playBuf.clear(); mixer.clear() }
    }
    private fun stopReceiveSync() {
        rxOn = false; rxGen++
        player?.stop(); player = null
        server?.stop(); server = null
    }

    fun toggleReceive() { if (rxOn) stopReceive() else startReceive() }

    /** 收到的手机声音（来自接收会话，或双向时来自发送会话） */
    @Volatile private var rxVia: MmSession? = null
    /**
     * [ch] = 2（修订 2）：对方发来的立体声（L/R 交错）。播放 / 混音按双声道走；耳返、回传监听流按单声道（L+R）/2；
     * 转发给发送目标时原样交给 sendPcmCh（对方不支持立体声时共享层再混单声道）。多台接收时按会话写各自的 strip。
     */
    private fun onRxPcm(s: MmSession, pcm: ShortArray, ch: Int = 1) {
        if (!rxOn || s.closed) return
        // 12-17：同一台手机两路音频去重（见 RxDedup）。发送会话（电脑是客户端）上的回传优先；同一台手机普通接收会话的音频丢弃，
        // 只保留「输入通道 = 手机麦克风」的转发（它正是代为变声的输入，丢了回传就断了）
        val now = System.currentTimeMillis()
        val back = s === txSession && s.isClient
        val key = devKey(s)
        // 12-18 selfloop：回传优先只在输入是电脑本机声源、或回传是（另一台手机的）代为变声结果时成立（SelfLoop.preferBack）；
        // 输入是手机麦克风且没有有效的代为变声（例如目标就是来源手机）时，普通接收优先 = 继续播放手机自己的发送
        val vcEff = txVc()
        val preferBack = SelfLoop.preferBack(txRelay, vcEff)
        if (back && preferBack) {
            if (rxDedup.onBack(key, now)) {
                rxPeer = "${s.peerName}（${s.peerIp.hostAddress}）"
                rxStatus = if (vcEff) tr("代为变声中：播放手机在发送连接上回传的变声声音") else tr("已连接 {0}（双向：同一条连接）", s.peerName)
                addLog("接收：${s.peerName} 开始在发送会话上回传声音（${if (vcEff) "代为变声" else "双向"}）；同一台手机另一条普通接收连接的声音此期间忽略")
            }
        } else if (back) {
            val d = rxDedup.onBackNormalFirst(key, now)
            if (d != 0) {
                if (d == 2) addLog("接收：${s.peerName} 自己的发送连接在送声音，输入通道是手机麦克风${if (vcReq && !vcEff) "（目标就是声音来源，没请代为变声）" else ""}：播放它自己的发送，发送会话上的回传这一路丢弃（连接不断；它自己的发送停止约 ${rxDedup.holdMs} ms 后改播回传）")
                return
            }
        } else if (!preferBack) {
            rxDedup.noteRx(key, now)
        } else {
            val d = rxDedup.onRx(key, now)
            if (d != 0) {
                if (d == 2) {
                    rxStatus = if (vcEff) tr("代为变声中：只播放变声回传，手机自己的发送已忽略") else tr("双向：只播放发送连接上的回传，手机自己的发送已忽略")
                    addLog("接收：${s.peerName} 自己的发送连接也在送声音，与发送会话上的回传是同一台手机：只播放回传，这一路丢弃（连接不断、统计照常；回传停止约 ${rxDedup.holdMs} ms 后恢复）")
                }
                if (txRelay && (!rxMultiActive || primaryOf()?.let { it === s } != false)) relay(s, pcm, ch)
                return
            }
        }
        if (rxVia !== s) rxVia = s
        // B2 / B7：接收音量与静音只作用在本机播放（和耳返）上；回传给手机的耳返流、转发给发送目标的仍是原声
        val out = if (rxMuted) ShortArray(pcm.size) else if (rxGain.gainDb != 0f) pcm.copyOf().also { rxGain.process(it) } else pcm
        if (rxMultiActive) mixer.add(s).buf.writeCh(out, ch) else if (ch == 1) playBuf.write(out) else playBuf.writeCh(out, ch)
        rxLevel.observe(out)
        val mono = if (ch == 1) out else MmDsp.downmix(out, 0, out.size / ch, ch)
        monFeed(mono, rx = true)
        // 第 6 轮：手机请求了监听流（它本机没有变声结果可听）→ 把收到的声音低码率回传给它当耳返
        if (s.peerWantsMonitor) { val m = if (ch == 1) pcm else MmDsp.downmix(pcm, 0, pcm.size / ch, ch); if (m.size == MmLink.FRAME) s.sendMonitor(m, s.rxPos - MmLink.FRAME) }
        // B9a：多台接收时只转发「主手机」（不转发混音，避免把别的手机的声音回送）
        // 12-17：代为变声的回传（变声结果）不再当「手机麦克风」输入转发回同一条发送会话（会把变声结果再送去变声）
        if (txRelay && !(back && vcEff) && (!rxMultiActive || primaryOf()?.let { it === s } != false)) relay(s, pcm, ch)
    }

    /**
     * 输入通道 = 手机麦克风：把收到的声音（解码后的接收流，原声，不经过电脑上的任何软件）原样转发给发送目标。
     * alpha.6 之后：发送目标就是声音来源那台手机时**也转发**，只在发送卡上提示（[relaySame]）。
     *   alpha.3（5d023a2，用户日志 2026-11-29 23:16）起这里硬阻断「回传给同一台手机」（防回环）。但手机端在「接收注入」时发送取的是
     *   注入服务录到的真麦（tapmic，LinkHub.kt / InjectorService.kt），注入给目标应用的声音不会进它的发送，所以并不构成回环；
     *   用户的主要场景「手机麦 → 电脑 → 回同一台手机注入」被这条阻断挡住了。要让电脑上的第三方变声软件处理，输入通道应选
     *   「应用：变声软件」（按进程抓它的输出），见界面提示与手册「一根 VB-CABLE 用电脑变声软件」。
     */
    private fun relay(src: MmSession, pcm: ShortArray, ch: Int = 1) {
        val t = txSession ?: return
        val same = isSameDevice(t, src)
        if (same != relaySame) setRelaySame(same, src.peerName)
        val f = if (txSilent()) ShortArray(pcm.size) else pcm
        if (ch == 1) t.sendPcm(f) else t.sendPcmCh(f, 0, f.size, ch)
        relayLevel.observe(f)
    }
    private fun isSameDevice(a: MmSession, b: MmSession) = a === b || a.peerHello.deviceId.contentEquals(b.peerHello.deviceId)
    private fun setRelaySame(v: Boolean, name: String) {
        relaySame = v
        addLog(if (v) "发送：输入通道是手机麦克风，发送目标就是声音来源 $name（同一台手机），照常回传原声（手机接收注入时发送取真麦，不构成回环）" else "发送：声音来源换成 $name，与发送目标不同")
        txSession?.let { updSelfLoop(it) }
    }

    // ---- 12-18 selfloop：输入通道 = 手机麦克风且发送目标就是来源手机时不请代为变声（见 SelfLoop）
    /** 本次发送是自回环（按设备 ID，WLAN / USB 都算）；界面提示用 */
    var txSelfLoop by mutableStateOf(false); private set
    /** 实际是否在请手机代为变声（开关开着且不是自回环） */
    fun txVc(): Boolean = SelfLoop.vcEffective(vcReq, txSelfLoop)
    /** 连上前：按 [host] / [savedId] 猜的目标会不会被请代为变声（自回环时不会，见 SelfLoop） */
    private fun selfLoopVcGuess(host: String, savedId: String?): Boolean =
        SelfLoop.vcEffective(vcReq, SelfLoop.isLoop(inputKey, relaySrc()?.peerId, savedId ?: (if (UsbRule.isLoop(host) || host == "localhost") null else sameDevice(host, null)?.peerId)))
    /** 转发的声音来源：多台接收时是主手机，否则当前接收会话 */
    private fun relaySrc(): MmSession? = (if (rxMultiActive) primaryOf() else server?.current)?.takeIf { !it.closed }
    /** 重新判断自回环；变了就更新发送意图（复用接收会话的不改）并记日志。[targetId] 连上前的猜测（已保存设备 ID / USB 序列号对应的 ID） */
    private fun updSelfLoop(s: MmSession?, targetId: String? = null) {
        val loop = SelfLoop.isLoop(inputKey, relaySrc()?.peerId, s?.peerId ?: targetId)
        if (loop == txSelfLoop) return
        txSelfLoop = loop
        if (vcReq) addLog(if (loop) "发送：输入通道是手机麦克风，发送目标${s?.peerName?.let { " $it" } ?: ""}就是声音来源（同一台手机，按设备 ID）：不请它代为变声（否则手机会把它自己的原声变声后传回、电脑播放的变成变声结果），回传原声；「请手机代为变声」开关不改，换目标 / 换输入通道后照旧生效"
            else "发送：发送目标与「手机麦克风」的来源不再是同一台手机，恢复请手机代为变声")
        if (s != null && !s.closed && !txReused) s.updateIntent(txIntent())
    }
    /** 发送目标就是「手机麦克风」的来源手机：照常转发（回传的是原声），界面提示 */
    var relaySame by mutableStateOf(false); private set
    /** 实际转发出去的音频电平（日志「已发」行用） */
    val relayLevel = AudioIO.Level()
    /** 12-17：同一台手机两路音频去重 */
    val rxDedup = RxDedup()
    /** 去重用的设备键：设备 ID（hex），取不到时 名字@IP */
    private fun devKey(s: MmSession): String = s.peerHello.deviceId.takeIf { it.isNotEmpty() }?.let { hex(it) } ?: "${s.peerName}@${s.peerIp.hostAddress}"
    /** rxMonitor 每秒调：回传停止超过 1 秒的手机记一次日志、恢复普通接收的状态文字 */
    private fun dedupTick() {
        for ((k, hadDrop) in rxDedup.expired(System.currentTimeMillis())) {
            val ses = server?.sessions()?.firstOrNull { !it.closed && devKey(it) == k }
            addLog("接收：发送会话上的回传停止（${ses?.peerName ?: k.take(8)}）${if (hadDrop) "，恢复播放它自己的发送连接" else ""}")
            if (ses != null) { rxPeer = "${ses.peerName}（${ses.peerIp.hostAddress}）"; rxStatus = if (rxMultiActive) tr("已连接 {0} 台手机（多台同时接收）", server?.sessions()?.size ?: 1) else tr("已连接 {0}", ses.peerName) }
        }
    }
    /** 当前收声会话：接收服务端的；没有时用双向的发送会话 */
    private fun rxSession(): MmSession? = server?.current?.takeIf { !it.closed } ?: rxVia?.takeIf { !it.closed && it.rxPackets > 0 }
    /** 发送和接收是不是同一条会话（双向）；多台接收时看所有接收会话 */
    val duplex: Boolean get() { val t = txSession ?: return false; return !t.closed && (server?.sessions()?.any { it === t } == true || (t === rxVia && t.rxPackets > 0)) }

    /**
     * B9a：接收中打开 / 关闭「多台同时接收」。换播放器音源（停掉当前播放器，rxMonitor 下一秒按新音源重开，断音约 1 秒）；
     * 关闭时只留最近接入的那台，其余断开（原因「电脑关闭了多台同时接收」）。
     */
    private fun rxSwitchMode(multi: Boolean) {
        val srv = server ?: return
        val live = srv.sessions()
        rxMultiActive = multi
        if (multi) { mixer.clear(); live.forEach { st -> mixer.add(st).also { x -> st.localBufMs = { x.buf.lowWaterMs() } } } }
        else {
            live.dropLast(1).forEach { it.close("电脑关闭了多台同时接收") }
            live.lastOrNull()?.let { it.localBufMs = { playBuf.lowWaterMs() } }
            mixer.clear(); playBuf.clear(); rxRows = emptyList()
        }
        val pl = player; player = null; pl?.stop()
        rxTemp = false; rxRetryAt = 0L
        if (rxFails > DevRetry.QUICK) rxFails = 0
        addLog("接收：${if (multi) "改为多台同时接收（混音）" else "改回单台"}，播放器换音源后重开（约 1 秒）；现有 ${live.size} 台")
    }

    // ---- A6（12-09 第二批）：接收开着 60 秒没人连进来时自动查一次防火墙 / 网络类别
    @Volatile private var rxStartAt = 0L
    @Volatile private var rxConnAt = 0L
    @Volatile private var fwChecked = false
    /** 自动检测发现的防火墙问题（接收卡上显示，带一键处理） */
    var fwIssues by mutableStateOf(listOf<FwCheck.Issue>()); internal set
    @Volatile private var fwProfiles: List<String> = emptyList()
    fun fwFixProfiles(): List<String> = fwProfiles.ifEmpty { ConnCheck.lastFw?.let { r -> r.nets.map { FwCheck.profileOf(it.category) } } ?: emptyList() }
    fun fwRecheck() { fwChecked = true; bg("fw-check") { fwApply(FwCheck.run()) } }
    /** 一键处理后轮询拿到的结果直接套用（不再另查一次） */
    fun fwApplyResult(r: FwCheck.Result) { fwChecked = true; fwApply(r) }
    private fun fwApply(r: FwCheck.Result) {
        val iss = FwCheck.assess(r)
        fwProfiles = r.nets.map { FwCheck.profileOf(it.category) }
        fwIssues = iss
        if (iss.isNotEmpty()) addLog("接收：防火墙 / 网络类别检测发现问题：${iss.joinToString { it.code + it.nets }}")
    }

    // ---- B1（12-09 第二批）：「系统默认」跟随 Windows 默认设备切换（WASAPI 打开时只取一次默认设备，之后不会自己跟）
    @Volatile private var rxDefName: String? = null
    @Volatile private var monDefName: String? = null
    @Volatile private var defTick = 0

    private fun rxMonitor(gen: Int) {
        var n = 0
        while (rxOn && rxGen == gen) {
            try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
            runCatching { rxDeviceTick(gen) }.onFailure { addLog("接收：播放设备恢复出错：$it") }
            if (++defTick % 2 == 0) runCatching { rxDefaultTick(gen) }.onFailure { addLog("接收：跟随系统默认设备出错：$it") }
            if (!fwChecked && rxConnAt == 0L && rxPeer == null && System.currentTimeMillis() - rxStartAt > 60_000) {
                fwChecked = true
                addLog("接收：开启 60 秒还没有设备连进来，自动检查防火墙 / 网络类别")
                bg("fw-check") { fwApply(FwCheck.run()) }
            }
            if (rxMultiActive) runCatching { multiTick(n) }.onFailure { addLog("接收：混音统计出错：$it") }
            runCatching { dedupTick() }
            val s = rxSession() ?: continue
            if (fwIssues.isNotEmpty()) fwIssues = emptyList()   // 有人连进来了：不再提示
            // B9a：多台接收时主统计看最近接入那台自己的缓冲
            val playBuf = if (rxMultiActive) mixer.of(s)?.buf ?: DeskLink.playBuf else DeskLink.playBuf
            playBuf.jitterMs = s.jitterMs
            playBuf.tcp = !s.rxViaUdp
            val bufMs = playBuf.sizeMs()
            val total = s.rxPackets + s.rxLost
            rxStats = tr("包 {0} · 丢包 {1}（{2}%）· 抖动 {3} ms · 缓冲 {4}/{5} ms · RTT {6} · {7} · 断流 {8} · 漂移裁剪 {9} ms",
                s.rxPackets, s.rxLost, if (total > 0) "%.1f".format(s.rxLost * 100.0 / total) else "0.0", "%.1f".format(s.jitterMs), bufMs, playBuf.targetMs(),
                if (s.rttMs >= 0) "${s.rttMs} ms" else "—",
                when (s.rxCodec) { MmLink.CODEC_OPUS -> "Opus（FEC ${s.fecFrames} / PLC ${s.plcFrames}）"; MmLink.CODEC_PCM16 -> "PCM"; else -> tr("还没收到音频") } + (if (s.rxChannels == 2) tr(" 立体声") else ""),
                playBuf.underruns, playBuf.trimmedMs) + cryptoText(s).let { if (it.isEmpty()) "" else " · $it" } +
                (if (s.peerWantsMonitor) tr(" · 回传耳返给手机") else "") +
                // B4：本机这一段的估算（缓冲 + 设备缓冲 + 网络单程），不含手机采集 / 编码
                "\n" + tr("本机估算：缓冲 {0} + 设备约 {1} + 网络单程约 {2} ≈ {3} ms（不含手机采集与编码）", bufMs, rxDevMs(),
                    if (s.rttMs >= 0) "${s.rttMs / 2}" else "?", LatencyAdvice.rxEstimate(bufMs, rxDevMs(), s.rttMs.takeIf { it >= 0 }))
            if (++n % 10 == 0) {
                val (avg, pk) = rxLevel.drain()
                addLog("接收 ← ${s.peerName}：包 ${s.rxPackets} · 丢包 ${s.rxLost} · 抖动 ${"%.1f".format(s.jitterMs)} ms · 缓冲 $bufMs/${playBuf.targetMs()} ms · ${if (s.rxViaUdp) "UDP" else "TCP"} · 最大到达间隔 ${playBuf.peakGapMs()} ms · RTT ${s.rttMs} ms · 心跳超时 ${s.heartbeatMs / 1000} s · ${if (duplex) "双向 · " else ""}" +
                    "${when (s.rxCodec) { MmLink.CODEC_OPUS -> "Opus FEC ${s.fecFrames} PLC ${s.plcFrames}"; MmLink.CODEC_PCM16 -> "PCM"; else -> "无音频" }} · ${if (s.rxChannels == 2) "立体声" else "单声道"}（播放 ${player?.channels ?: 1} 声道）· 断流 ${playBuf.underruns} · 漂移裁剪 ${playBuf.trimmedMs} ms / 补 ${playBuf.insertedMs} ms（有声段平滑 ${playBuf.smoothOps} 次，共享 MmPlayout）· 电平 平均 ${"%.1f".format(avg)} / 峰值 ${"%.1f".format(pk)} dBFS")
            }
        }
    }


    /** B9a：多台接收时每秒刷新每台一行，10 秒写一次每台统计和混音限幅 */
    @Volatile private var mixLimLast = 0L
    private fun multiTick(n: Int) {
        val strips = mixer.list()
        val total = strips.size
        rxRows = strips.mapIndexed { i, st ->
            val x = st.ses; st.buf.jitterMs = x.jitterMs; st.buf.tcp = !x.rxViaUdp
            val tot = x.rxPackets + x.rxLost
            RxRow(st.key, x.peerName, tr("丢包 {0}% · 抖动 {1} ms · 缓冲 {2}/{3} ms · {4}", if (tot > 0) "%.1f".format(x.rxLost * 100.0 / tot) else "0.0", "%.1f".format(x.jitterMs),
                st.buf.sizeMs(), st.buf.targetMs(), when (x.rxCodec) { MmLink.CODEC_OPUS -> "Opus"; MmLink.CODEC_PCM16 -> "PCM"; else -> tr("还没收到音频") } + (if (x.rxChannels == 2) tr(" 立体声") else "")),
                st.gainDb, st.muted, primaryOf() === x, st.level)
        }
        if ((n + 1) % 10 == 0) {
            strips.forEachIndexed { i, st ->
                val x = st.ses; val (avg, pk) = st.level.drain()
                addLog("接收 ← ${x.peerName} [${i + 1}/$total]：包 ${x.rxPackets} · 丢包 ${x.rxLost} · 抖动 ${"%.1f".format(x.jitterMs)} ms · 缓冲 ${st.buf.sizeMs()}/${st.buf.targetMs()} ms · ${if (x.rxViaUdp) "UDP" else "TCP"} · RTT ${x.rttMs} ms · " +
                    "${MmSession.codecName(x.rxCodec)}${if (x.rxChannels == 2) " 立体声" else ""} · 断流 ${st.buf.underruns} · 漂移裁剪 ${st.buf.trimmedMs} ms · 音量 ${st.gainDb} dB${if (st.muted) " 静音" else ""} · 电平 平均 ${"%.1f".format(avg)} / 峰值 ${"%.1f".format(pk)} dBFS")
            }
            val lim = mixer.limited
            if (total > 0) addLog("混音：$total 台 · 限幅 ${lim - mixLimLast} 个样本 / 10 s（超过 −1 dBFS 才压）")
            mixLimLast = lim
        }
    }

    /** 播放设备缓冲估算（毫秒）：WASAPI 环形缓冲 20 ms + 设备周期约 10 ms；DirectSound 设备缓冲 50 ms */
    fun rxDevMs(): Int = if (player?.backend == "DirectSound") 50 else 30

    /** B1：播放到「系统默认」（或耳返用系统默认）时，Windows 默认播放设备变了就重开到新的默认设备（断音约几十毫秒） */
    private fun rxDefaultTick(gen: Int) {
        val def = AudioIO.defaultName(false, fresh = true) ?: return
        val pl = player
        if (rxWantName.isEmpty() && pl != null && !pl.lost && !rxTemp) {
            val was = rxDefName
            if (was == null) rxDefName = def
            else if (!DevName.same(was, def)) {
                rxDefName = def
                addLog("接收：Windows 默认播放设备变为「$def」（原「$was」），跟着切换")
                pl.stop(); player = null
                rxSetPlayer(AudioIO.Player(AudioIO.Dev("", null, isDefault = true), rxSrc()).start(), gen); rxPlayerSince = System.currentTimeMillis()
                devNotice = tr("系统默认播放设备变为「{0}」，已跟着切换", def)
            }
        } else rxDefName = null
        val mp = monPlayer
        if (monOn && monOut.isEmpty() && mp != null) {
            val was = monDefName
            if (was == null) monDefName = def
            else if (!DevName.same(was, def)) { monDefName = def; mp.stop(); monPlayer = null; addLog("耳返：Windows 默认播放设备变为「$def」，跟着切换") }
        } else if (mp == null) monDefName = null
    }

    // ---------------------------------------------------------------- A1（12-09）：播放设备出错后的恢复
    /**
     * 每秒一次（rxMonitor）。睡眠唤醒、音频服务重启、驱动重载时 WASAPI 报 device lost：以前直接改用系统默认播放设备并一直用下去，
     * 播放到 CABLE Input 的手机声音会变成扬声器外放、聊天软件里没声音。现在：
     *  - 先对所选设备快速重试 3 次（1 / 2 / 4 秒），之后每 10 秒一次；所选设备重新接入（onDevicesChanged）时马上再试；
     *  - 3 次都失败：所选是 CABLE 等虚拟线、或系统默认本身是虚拟线 → 不回退（避免外放 / 把声音送进别的麦克风），暂停播放等它恢复；
     *    所选是普通耳机 / 扬声器 → 临时改用系统默认播放设备，所选设备能打开后自动切回（先用静音缓冲试开，成功再切，不打断当前播放）。
     */
    private fun rxDeviceTick(gen: Int) {
        val now = System.currentTimeMillis()
        val pl = player
        val wantLabel = rxWantName.ifEmpty { tr("系统默认播放设备") }
        if (pl != null && pl.lost) {
            player = null; pl.stop()
            if (rxTemp) {
                rxTemp = false
                addLog("接收：临时改用的系统默认播放设备也出错（${pl.error}），暂停播放，继续等「$wantLabel」恢复")
            } else {
                rxFails++
                rxRetryAt = now + DevRetry.delayMs(rxFails)
                addLog("接收：播放设备「$wantLabel」出错（${pl.error}），第 $rxFails 次，${DevRetry.delayMs(rxFails) / 1000} 秒后重试")
                if (rxFails <= DevRetry.QUICK) devNotice = tr("播放设备「{0}」出错（{1}），正在重试（第 {2} 次）…", wantLabel, pl.error ?: "", rxFails)
                else if (rxFails == DevRetry.QUICK + 1) rxGiveUpQuick(wantLabel, gen)
            }
            return
        }
        if (pl != null && !rxTemp) {
            // 正常播放 5 秒以上：清掉失败计数（下次出错重新从 1 秒开始快速重试）
            if (rxFails > 0 && now - rxPlayerSince > 5000) {
                addLog("接收：已恢复播放到「$wantLabel」")
                devNotice = tr("已恢复播放到「{0}」", wantLabel); rxFails = 0
            }
            return
        }
        if (now < rxRetryAt || !rxOn || gen != rxGen) return
        val dev = rxWantDev() ?: run { rxRetryAt = now + DevRetry.delayMs(maxOf(rxFails, DevRetry.QUICK + 1)); return }   // 设备还不在列表里：等它接入
        if (rxTemp) {
            // 临时用着系统默认：先用静音缓冲试开所选设备，能开再切过去，不打断当前声音
            val trial = AudioIO.Player(dev, DeskPlayout()).start()
            Thread.sleep(700); val ok = !trial.lost; trial.stop()
            if (!ok || !rxOn || gen != rxGen) { rxRetryAt = System.currentTimeMillis() + DevRetry.delayMs(maxOf(rxFails, DevRetry.QUICK + 1)); return }
            val old = player
            rxSetPlayer(AudioIO.Player(dev, rxSrc()).start(), gen); old?.stop()
            rxTemp = false; rxPlayerSince = System.currentTimeMillis()
            addLog("接收：所选播放设备「$wantLabel」已能打开，从系统默认切回")
            return
        }
        addLog("接收：重试打开播放设备「$wantLabel」")
        rxSetPlayer(AudioIO.Player(dev, rxSrc()).start(), gen); rxPlayerSince = System.currentTimeMillis()
        // 是否成功下一轮看 lost；还在快速重试阶段时把下次重试时间先排上
        rxRetryAt = rxPlayerSince + DevRetry.delayMs(rxFails + 1)
    }

    /** 监视线程换播放器：期间接收被关了（stopReceive 在界面线程）就马上停掉，不留一个没人管的播放线程 */
    private fun rxSetPlayer(p: AudioIO.Player, gen: Int) {
        player = p
        if (!rxOn || gen != rxGen) { p.stop(); if (player === p) player = null }
    }

    /** 快速重试用完：能临时改用系统默认就改，否则暂停播放 */
    private fun rxGiveUpQuick(wantLabel: String, gen: Int) {
        val defVirtual = AudioIO.outList.firstOrNull { it.mixer != null && it.isDefault }?.let { isVirtualName(it.name, it.kind) } ?: false
        val wantDev = AudioIO.outList.firstOrNull { it.name == rxWantName }
        val wantVirtual = rxWantName.isNotEmpty() && (AudioIO.isCableInput(rxWantName) || isVirtualName(rxWantName, wantDev?.kind ?: AudioIO.guessKind(rxWantName)))
        if (DevRetry.fallbackAllowed(rxFails, rxWantName.isEmpty(), wantVirtual, defVirtual)) {
            rxTemp = true
            rxSetPlayer(AudioIO.Player(AudioIO.Dev("", null, isDefault = true), rxSrc()).start(), gen)
            devNotice = tr("播放设备「{0}」一直打不开，已临时改用系统默认播放设备；「{0}」恢复后自动切回", wantLabel)
            TrayNotify.event("dev", devNotice)
            addLog("接收：「$wantLabel」快速重试 ${DevRetry.QUICK} 次都失败，临时改用系统默认播放设备，之后每 10 秒试一次切回")
        } else if (rxWantName.isEmpty()) {
            devNotice = tr("没有可用的播放设备（{0}），每 10 秒重试一次", wantLabel)
            addLog("接收：系统默认播放设备快速重试 ${DevRetry.QUICK} 次都失败，之后每 10 秒重试")
        } else {
            devNotice = tr("播放设备「{0}」一直打不开：为避免手机声音从扬声器外放，已暂停播放，每 10 秒重试一次（关闭接收后可换一个「播放到」）", wantLabel)
            TrayNotify.event("dev", devNotice)
            addLog("接收：「$wantLabel」快速重试 ${DevRetry.QUICK} 次都失败，${if (wantVirtual) "它是虚拟线" else "系统默认播放设备是虚拟线"}，不回退（避免外放 / 串进别的麦克风），暂停播放，每 10 秒重试")
        }
    }

    /** 要打开的播放设备：系统默认，或列表里同名的设备；不在列表里返回 null（不用 mixer=null 去开，那会落到系统默认） */
    private fun rxWantDev(): AudioIO.Dev? = if (rxWantName.isEmpty()) AudioIO.Dev("", null, isDefault = true)
        else AudioIO.outList.ifEmpty { AudioIO.outputs() }.firstOrNull { it.name == rxWantName && it.mixer != null }

    /** 虚拟声卡（VB-CABLE / Voicemeeter 等）：按名字或注册表类型认 */
    fun isVirtualName(name: String, kind: AudioIO.Kind): Boolean = kind == AudioIO.Kind.VIRTUAL || AudioIO.isCableInput(name) || AudioIO.isCableOutput(name) ||
        Regex("cable|voicemeeter|vb-audio|virtual|虚拟", RegexOption.IGNORE_CASE).containsMatchIn(name)

    /**
     * 协议断开原因（共享协议里是中文字面量，协议文件不改）→ 当前界面语言。认不出的原样返回。C8（12-09）
     */
    fun reasonText(r: String): String {
        val hb1 = Regex("^心跳超时（([\\d.]+) 秒没收到对方消息，最近 RTT (-?\\d+) ms）$").find(r)
        val hb2 = Regex("^心跳超时（(\\d+) s 没收到对方消息）$").find(r)
        return when {
            r == "被新连接接管" -> tr("被新连接接管")
            r == "同一设备重新连接" -> tr("同一设备重新连接")
            r == "电脑关闭了多台同时接收" -> tr("电脑关闭了多台同时接收")
            r == "电脑断开了这台手机" -> tr("电脑断开了这台手机")
            Regex("^接收端已满（最多 (\\d+) 台）$").matches(r) -> tr("接收端已满（最多 {0} 台）", Regex("\\d+").find(r)!!.value)
            r == "接收端已关闭" -> tr("接收端已关闭")
            r == "已停止" -> tr("已停止")
            r == "电脑端已停止" -> tr("电脑端已停止")
            r == "对方拒绝" -> tr("对方拒绝")
            hb1 != null -> tr("心跳超时（{0} 秒没收到对方消息，最近 RTT {1} ms）", hb1.groupValues[1], hb1.groupValues[2])
            hb2 != null -> tr("心跳超时（{0} 秒没收到对方消息）", hb2.groupValues[1])
            r.startsWith("对方已断开：") -> tr("对方已断开：{0}", reasonText(r.removePrefix("对方已断开：")))
            r.startsWith("连接断开：") -> tr("连接断开：{0}", r.removePrefix("连接断开："))
            r.startsWith("连续发送失败：") -> tr("连续发送失败：{0}", r.removePrefix("连续发送失败："))
            r.startsWith("发送失败：") -> tr("发送失败：{0}", r.removePrefix("发送失败："))
            r.startsWith("发送 ping 失败：") -> tr("发送 ping 失败：{0}", r.removePrefix("发送 ping 失败："))
            r.startsWith("发送控制消息失败：") -> tr("发送控制消息失败：{0}", r.removePrefix("发送控制消息失败："))
            else -> r
        }
    }

    // ================================================================ 发送（电脑 → 手机）

    enum class TxPhase { IDLE, CONNECTING, ON }
    var txPhase by mutableStateOf(TxPhase.IDLE); private set
    val txOn get() = txPhase != TxPhase.IDLE
    var txStatus by mutableStateOf(""); private set
    var txStats by mutableStateOf(""); private set
    var txTarget by mutableStateOf(""); private set
    /** 发送卡里显示的错误（人话），与状态分开，便于高亮 */
    var txError by mutableStateOf(""); private set
    /** C11（12-09 第二批）：错误旁边的下一步按钮：""、"check"（检查连接）、"code:<设备 ID>"（重新输入配对码） */
    var txErrAction by mutableStateOf(""); private set
    /** 出错的那次连接的地址（「检查连接」预填） */
    var txErrHost by mutableStateOf(""); private set
    /** B5（12-09 第二批）：请手机代为变声时手机节点状态（MmVcStat）一行与等级 0/1/2；没有时为空 */
    var vcLine by mutableStateOf(""); private set
    var vcLevel by mutableIntStateOf(0); private set

    @Volatile private var txSession: MmSession? = null
    /** 发送复用了接收会话（双向）：停止发送时不能关掉它 */
    @Volatile private var txReused = false
    @Volatile private var txRelay = false
    @Volatile private var txSource: AudioIO.Source? = null
    @Volatile private var txGen = 0
    // ---- A1（12-09）：发送音源出错后的恢复（见 [txDeviceTick]）
    /** 发送用的输入通道（开始发送时的 inputKey） */
    @Volatile private var txKey = ""
    /** 输入通道对应的设备名（onDevicesChanged 用它判断「所选设备重新接入」）；按应用 / 系统混音 / 系统默认时为空 */
    @Volatile private var txWantName = ""
    @Volatile private var txFails = 0
    @Volatile private var txRetryAt = 0L
    @Volatile private var txTemp = false
    @Volatile private var txSrcSince = 0L
    @Volatile private var txSink: ((ShortArray) -> Unit)? = null
    /** 修订 2（B9b）：本次发送要的音源声道数（立体声发送开着且输入通道是双声道类音源时 2） */
    @Volatile private var txCh = 1
    /** 用户手动停止发送后不再自动连接，直到用户再次手动开始 */
    @Volatile var userStopped = false; private set
    private val backoff = ConcurrentHashMap<String, Pair<Long, Long>>()   // id → (下次尝试时间, 当前间隔)

    /** 当前电平来源：发送中 = 发送音源；输入通道是手机 = 收到的手机声音；否则 = 预览 */
    fun meter(): AudioIO.Level? = txSource?.level ?: if (inputKey == "phone") rxLevel else preview?.level
    /** 当前音源用的音频引擎（WASAPI / DirectSound / 进程回环） */
    fun srcBackend(): String = (txSource ?: preview)?.backend ?: ""

    /** 连接并开始发送。[code] 6 位；[saved] 非空 = 已保存设备（自动连接/一键连接）；[auto] = 自动连接发起 */
    fun startSend(host: String, port: Int, label: String, code: String, auto: Boolean = false, savedId: String? = null) {
        if (txOn) return
        val code6 = code.filter(Char::isDigit)
        if (code6.length != 6) { txError = tr("请输入手机「接收」页显示的 6 位配对码"); return }
        if (host.isBlank()) { txError = tr("请先在上面选择一台手机，或手动输入手机 IP"); return }
        if (!auto) { userStopped = false; savedId?.let { resumeTakeover(it, "手动连接") } }
        txError = ""; txErrAction = ""; txErrHost = ""
        // 12-17 fb405：127.0.0.1 / 127.0.0.1:端口 → 有 USB 手机时改连它的 adb forward 端口（电脑 → 手机）；
        // 手机已经经 reverse 连进来（且不是请代为变声）时照旧复用那条会话（txLoop 里 duplexCandidate）
        var host = host; var port = port; var label = label; var savedId = savedId
        var usbNote = ""
        if ((UsbRule.isLoop(host) || host == "localhost") && !(UsbFwd.isOurPort(port) && UsbFwd.serialForPort(port) != null) && (selfLoopVcGuess(host, savedId) || sameDevice(host, savedId) == null)) {
            when (val m = UsbFwd.manual(host, port, UsbFwd.targets)) {
                is UsbFwd.Manual.ToUsb -> {
                    val sid = savedId ?: UsbFwd.idOf(m.t.serial)
                    val name = sid?.let { SavedDevices.byId(it)?.title } ?: m.t.model.ifEmpty { m.t.serial }
                    addLog("发送：$host:$port 是电脑本机；USB 上有手机 ${m.t.model.ifEmpty { m.t.serial }}（${m.t.serial}），改连 adb forward 127.0.0.1:${m.t.port} → 手机「接收」${MmLink.DEFAULT_PORT}")
                    host = "127.0.0.1"; port = m.t.port; savedId = sid; label = label.ifEmpty { tr("{0}（USB）", name) }
                    usbNote = tr("127.0.0.1 是电脑本机，已经由 USB 连接手机")
                }
                UsbFwd.Manual.Multi -> {
                    txError = tr("现在有 {0} 台 USB 手机，127.0.0.1 分不出是哪一台：请在设备列表里选要连的那台「（USB）」", UsbFwd.targets.size); return
                }
                UsbFwd.Manual.NoUsb -> {
                    txError = tr("127.0.0.1 是本机，USB 连接请插上手机并开 USB 调试，或直接在列表里选「（USB）」")
                    UsbFwd.logOnce("self:$port") { addLog("发送：$host:$port 是本机（端口 $port 不是手机），也没有经 USB 映射的手机，不连接自己（同一原因 30 秒内只记一次）") }
                    return
                }
                UsbFwd.Manual.Keep -> Unit
            }
        }
        txPhase = TxPhase.CONNECTING; txTarget = label.ifEmpty { host }
        txStatus = (if (usbNote.isNotEmpty()) "$usbNote · " else "") + tr("正在连接 {0}（{1}:{2}）…", txTarget, host, port)
        val gen = ++txGen
        val mode = codecMode
        Thread({ txLoop(gen, host, port, label, code6, auto, savedId, mode) }, "mm-tx").apply { isDaemon = true }.start()
    }


    private fun txLoop(gen: Int, host: String, port: Int, label: String, code6: String, auto: Boolean, savedId: String?, mode: Int) {
        var ses: MmSession? = null
        var reused = false
        var peerId: String? = null
        try {
            // 修订 2（A11）：发送偏好 txPref（对方是更旧版时用；固定编码另外加会话锁）与接收偏好 rxCodecId() 分开
            val prefer = when (mode) { 2 -> MmLink.CODEC_PCM16; 1 -> MmLink.CODEC_OPUS; else -> rxCodecId() }
            // 12-18 selfloop：连上前先猜目标是不是「手机麦克风」的来源手机（已保存设备 ID / USB 序列号记住的 ID / 同地址的接收会话；
            // 127.0.0.1 不按地址猜，USB 下所有手机都是这个地址），
            // 是就一开始就不带 CAP_VC_REQ（免得手机先开「为对方变声」再关）；握手后按真实设备 ID 再核对一次
            txSelfLoop = false
            updSelfLoop(null, savedId ?: (if (UsbRule.isLoop(host) && UsbFwd.isOurPort(port)) UsbFwd.serialForPort(port)?.let { UsbFwd.idOf(it) } else null) ?: (if (UsbRule.isLoop(host)) null else sameDevice(host, null)?.peerId))
            // 请手机代为变声：手机只在它自己的监听端（电脑当客户端连过去）上为对方变声，所以不复用手机连进来的会话
            val dup = if (txVc()) null else duplexCandidate(host, savedId)
            // USB：127.0.0.1:47310 是电脑自己的接收端口（adb reverse 的电脑端），连过去只会连到自己。
            // 电脑 → 手机要等手机「发送」先连 127.0.0.1，这里复用那条会话（上面 duplexCandidate）
            if (dup == null && rxOn && port == MmLink.DEFAULT_PORT && runCatching { java.net.InetAddress.getByName(host).isLoopbackAddress }.getOrDefault(false)) {
                txError = if (DeskAdb.mappedCount > 1 && server?.current?.closed == false)
                    tr("现在有 {0} 台手机经 USB 映射，连进来的都是 127.0.0.1，分不出是哪一台：请在「已保存的设备」里点那台手机连接（按设备 ID 认），或只插一台", DeskAdb.mappedCount)
                    else tr("127.0.0.1:{0} 是电脑自己的接收端口。USB 连接时请先在手机「发送」里连 127.0.0.1（手机「接收」开着），再在这里点发送，会走同一条连接传回手机", MmLink.DEFAULT_PORT)
                txStatus = ""
                UsbFwd.logOnce("self-rx:$port") { addLog("发送：$host:$port 是本机接收端口，且没有手机从这里连进来（USB 下请先让手机发送连 127.0.0.1，或插着 USB 时在列表里选「（USB）」），不连接自己（同一原因 30 秒内只记一次）") }
                return
            }
            val s = if (dup != null) {
                reused = true
                addLog("发送：${dup.peerName} 已连着「接收」且声明想收音频，复用这条会话双向收发（不另开连接）")
                dup.updateIntent(MmLink.CAP_RECV or MmLink.CAP_SEND)
                if (mode != 0) forceCodec(dup, mode)
                dup
            } else MmLinkClient.connect(host, port, cfg(txIntent(), prefer), code6, host == "127.0.0.1",
                object : MmSessionListener {
                    override fun onPcm(s: MmSession, pcm: ShortArray) = onRxPcm(s, pcm, 1)
                    override fun onPcmCh(s: MmSession, pcm: ShortArray, ch: Int) = onRxPcm(s, pcm, ch)
                    override fun onCaps(s: MmSession, peer: MmCaps) {
                        // A11：跟随手机 = 共享协议「接收方偏好优先」；固定编码 = 会话锁（对方之后重发 CAPS 也不改回，修 12-08 遗留 / 探针 T4）
                        val fixed = fixedCodec(codecMode)
                        if (fixed >= 0 && s.txLock != fixed) s.lockTxCodec(fixed)
                        addLog("发送：编码 ${if (fixed < 0) (if (peer.prefRx) "跟随手机偏好" else "手机是旧版（未声明接收偏好），按电脑接收编码偏好") else "固定（会话锁定）"} → ${MmSession.codecName(s.txCodec)}")
                        if (stereoTx && stereoCapable(txKey.ifEmpty { inputKey })) addLog(if (peer.stereoRx) "发送：立体声 → ${s.peerName}（${MmSession.codecName(s.txCodec)}${if (s.txCodec == MmLink.CODEC_OPUS) " $stereoKbps kbps" else "，PCM 立体声走 TCP"}）" else "发送：立体声发送开着，但 ${s.peerName} 不支持立体声（旧版 / 手机），按单声道发")
                        onPeerCaps(s, peer)
                    }
                    override fun onVoiceInfo(s: MmSession, info: MmVoiceInfo) = onPhoneVoice(s, info)
                    override fun onClosed(s: MmSession, reason: String) { voiceGone(s); mixer.leave(s); if (txSession === s) { txStatus = tr("连接已断开：{0}", reasonText(reason)) } }
                },
                { addLog("发送：$it") }, timeoutMs = if (auto) 1500 else 3000)
            ses = s
            if (!reused) fixedCodec(mode).takeIf { it >= 0 }?.let { s.lockTxCodec(it) }
            txReused = reused
            if (gen != txGen) { if (!reused) s.close(tr("电脑端已停止")); return }
            val id = hex(s.peerHello.deviceId)
            peerId = id
            // 12-17 fb405：经 USB forward 连的：核对是不是要连的那台；记住「序列号 → 设备 ID」；不改它在 WLAN 的已保存地址
            val usbSn = if (!reused && UsbRule.isLoop(host) && UsbFwd.isOurPort(port)) UsbFwd.serialForPort(port) else null
            if (usbSn != null && savedId != null && savedId.length >= 8 && !id.startsWith(savedId.take(8))) {
                txError = tr("USB 上的手机不是「{0}」（对方是 {1}）：请在列表里直接选「（USB）」那一项", label.ifEmpty { savedId.take(8) }, s.peerName)
                txStatus = ""
                addLog("发送：经 USB（127.0.0.1:$port，$usbSn）握手成功，但对方是 ${s.peerName}（ID ${id.take(8)}），不是要连的 ${savedId.take(8)}，断开（按型号推断关联错了，不记住）")
                return
            }
            if (usbSn != null) UsbFwd.learn(usbSn, id)
            if (!auto) resumeTakeover(id, "手动连接")
            if (!reused) {
                val old = SavedDevices.byId(id)
                if (usbSn != null && old != null && old.host.isNotBlank() && !UsbRule.isLoop(old.host))
                    SavedDevices.update(id) { it.copy(name = s.peerName, code = code6, lastOk = System.currentTimeMillis()) }
                else SavedDevices.remember(id, s.peerName, host, port, code6)
            }
            if (usbSn == null && !reused) { UsbFwd.noteWlanOk(id); savedId?.let { UsbFwd.noteWlanOk(it) } }
            backoff.remove(id); savedId?.let { backoff.remove(it) }
            txSession = s
            updSelfLoop(s)
            txPhase = TxPhase.ON; txTarget = (SavedDevices.byId(id)?.title ?: s.peerName) + (if (usbSn != null) tr("（USB）") else "")
            txStatus = tr("已连接 {0}{1}", txTarget, if (auto) tr("（自动连接）") else "") + (if (reused) tr("（双向：同一条连接）") else "")
            val drift = TxDrift()
            openSource(s, drift)
            DeskBeacon.track("link_tx_start", mapOf("input" to inputKey.substringBefore(':'), "duplex" to reused, "auto" to auto, "agc" to gain.agc))
            addLog("发送开始 → ${s.peerName}（$host:$port），输入通道 $inputKey · 引擎 ${txSource?.backend ?: "-"} · 增益 ${gain.gainDb} dB${if (gain.agc) " + AGC" else ""}${if (auto) "，自动连接" else ""}${if (reused) "，双向复用接收会话" else ""}${if (usbSn != null) "，经 USB（adb forward 127.0.0.1:$port → 手机 ${MmLink.DEFAULT_PORT}，序列号 $usbSn）" else ""}")
            var n = 0
            var lastLevelLog = System.currentTimeMillis()
            while (gen == txGen && !s.closed) {
                Thread.sleep(500)
                if (!txRelay) runCatching { txDeviceTick(gen) }.onFailure { addLog("发送：音源恢复出错：$it") }
                if (!txRelay && n % 4 == 3) runCatching { txDefaultTick(gen) }.onFailure { addLog("发送：跟随系统默认设备出错：$it") }
                if (txRelay) {
                    // 来源手机断开后不再算「同一台」（等新的来源出现时 relay() 重新判断）
                    val src = rxSession()
                    if (relaySame && (src == null || !isSameDevice(s, src))) relaySame = false
                    updSelfLoop(s)
                }
                if (++n % 2 == 0) {
                    // B5：手机节点状态（约 2 秒一次 MmVcStat）
                    val vs = s.peerVc
                    if (txVc() && vs != null) {
                        val stale = System.currentTimeMillis() - s.peerVcMs > 6000
                        vcLevel = if (stale) 1 else VcInfo.level(vs)
                        vcLine = tr("手机节点：{0}", vcStateText(VcInfo.stateCode(vs.state))) + (if (vs.voice.isNotEmpty()) tr(" · 音色 {0}", voiceName(s.peerId, vs.voice)) else "") +
                            tr(" · 推理 {0} ms · 回传缓冲 {1} ms · CPU {2}%", vs.inferMs, vs.bufMs, vs.cpuPct) +
                            (vs.tempC?.let { tr(" · {0} °C", "%.1f".format(it)) } ?: "") + (if (vs.thermal >= 0) tr(" · 温控 {0}", thermalText(vs.thermal)) else "") +
                            (if (stale) tr(" · 状态 {0} 秒没更新", (System.currentTimeMillis() - s.peerVcMs) / 1000) else "")
                    } else if (vcLine.isNotEmpty()) { vcLine = ""; vcLevel = 0 }
                    if (n % 20 == 0 && txVc() && vs != null) addLog("发送：手机节点 状态 ${vs.state} · 音色 ${voiceName(s.peerId, vs.voice).let { if (it == vs.voice) it else "$it（${vs.voice}）" }} · 推理 ${vs.inferMs} ms · 回传缓冲 ${vs.bufMs} ms · CPU ${vs.cpuPct}% · 温度 ${vs.tempC ?: "?"} · 温控 ${vs.thermal}")
                    val ps = s.peerStats
                    txStats = tr("已发 {0} 包 · {1} · {2} · RTT {3}", s.txPackets, if (s.udpTx) "UDP" else "TCP",
                        when (s.txCodec) { MmLink.CODEC_OPUS -> "Opus"; MmLink.CODEC_PCM16 -> "PCM"; else -> tr("等待对方能力") } +
                            (if (s.txChannels == 2) tr(" 立体声") else if (txCh == 2 && s.peerCaps != null && !s.peerStereoRx) tr(" 单声道（对方不支持立体声）") else ""),
                        if (s.rttMs >= 0) "${s.rttMs} ms" else "—") +
                        // B4（12-09 第二批）：如实写「手机报告的」缓冲与延迟（手机端算法），不再加一个拍脑袋的 +15 ms 冒充端到端
                        (ps?.let { tr(" · 对端丢包 {0}% · 手机报告：缓冲 {1} ms、延迟 {2} ms（手机端估计，不含电脑采集）", "%.1f".format(it.loss * 100), it.bufMs, it.latencyMs) } ?: "") +
                        (if (drift.dropped > 0) tr(" · 追帧 {0}", drift.dropped) else "") +
                        (if (duplex) tr(" · 双向") else "") + (if (!s.peerWantsAudio) tr(" · 手机没在收（对方没打开接收）") else "") +
                        (if (txRelay && relaySame) tr(" · 回传原声给来源手机") else "") +
                        (if (vcReq && txSelfLoop) tr(" · 目标就是声音来源：没请它代为变声") else "") +
                        (if (txVc()) (if (s.peerCaps?.vcNode == true) tr(" · 手机正在代为变声") else if (s.peerCaps != null) tr(" · 手机没开「为对方变声」：发过去的原声不会被变声") else "") else "") +
                        cryptoText(s).let { if (it.isEmpty()) "" else " · $it" }
                }
                if (System.currentTimeMillis() - lastLevelLog >= 10_000) {
                    lastLevelLog = System.currentTimeMillis()
                    // 转发手机声音时没有本地音源：电平取实际转发出去的音频（转发不加增益，前后相同）
                    val lv = if (txRelay) relayLevel.drain() else txSource?.level?.drain() ?: (-120f to -120f)
                    val li = if (txRelay) lv else txSource?.levelIn?.drain() ?: (-120f to -120f)
                    val ps = s.peerStats
                    addLog("发送 → ${s.peerName}：已发 ${s.txPackets} 包 · ${if (s.udpTx) "UDP" else "TCP"} · ${if (s.txCodec == MmLink.CODEC_OPUS) "Opus" else "PCM"} · RTT ${s.rttMs} ms" +
                        (ps?.let { " · 对端丢包 ${"%.1f".format(it.loss * 100)}% · 手机缓冲 ${it.bufMs} ms · 对端估计延迟 ${it.latencyMs} ms" } ?: "") +
                        " · 电平 增益前 平均 ${"%.1f".format(li.first)} / 峰值 ${"%.1f".format(li.second)} → 增益后 平均 ${"%.1f".format(lv.first)} / 峰值 ${"%.1f".format(lv.second)} dBFS" +
                        " · 增益 ${gain.gainDb} dB${if (gain.agc) " AGC ${"%+.1f".format(gain.agcDb)} dB" else ""} · 限幅 ${gain.limited} · 引擎 ${if (txRelay) "转发" + (if (relaySame) "（回传给来源手机，原声）" else "") else txSource?.backend ?: "-"} · 采集积压丢弃 ${(txSource?.dropped ?: 0) * 1000 / SR} ms · 追帧 ${drift.dropped}")
                    if (li.second < -60f && !txRelay) addLog("提示：所选音源 10 秒内几乎没有信号（峰值 < -60 dBFS），可能选到了静音设备或没有程序往这条虚拟线播放")
                }
            }
            if (s.closed && gen == txGen) {
                if (!reused && isTakeover(s.closeReason)) {
                    // 手机接了别的连接（另一台电脑 / 另一个 MicMask 实例 / 别的程序）：不抢回，暂停对它的自动连接
                    takenOver = takenOver + setOfNotNull(peerId, savedId)
                    txError = if (s.closeReason.contains("接收端已满")) tr("对方接收端已满：{0} 已有足够多的设备在发送。自动连接已暂停，点「连接」可手动重试", txTarget)
                        else tr("已被其他设备或程序接管：{0} 接受了另一条连接。自动连接已暂停，点「连接」可手动接回", txTarget)
                    TrayNotify.event("tx-takeover", txError)
                    addLog("发送：${s.peerName} 已被其他设备或程序接管（${s.closeReason}），暂停对它的自动连接，直到手动连接、手机重新开启接收或重新打开自动连接")
                } else {
                    txError = tr("连接已断开：{0}", reasonText(s.closeReason))
                    if (autoConnect && !userStopped) txError += tr("。稍后自动重连")
                    // A10：不会自动重连时（自动连接关着 / 不是已保存设备）托盘提示
                    else TrayNotify.event("tx-drop", tr("发送到 {0} 的连接已断开：{1}", txTarget, reasonText(s.closeReason)))
                    txErrHost = if (port == MmLink.DEFAULT_PORT) host else "$host:$port"; txErrAction = "check"
                }
            }
        } catch (t: Throwable) {
            if (gen != txGen) return
            val msg = connectError(t, host, port)
            txError = msg; txStatus = ""
            txErrHost = if (port == MmLink.DEFAULT_PORT) host else "$host:$port"
            txErrAction = if (t is MmLinkException) "" else "check"
            addLog("发送连接失败（$host:$port）：${t.javaClass.simpleName}: ${t.message}")
            val viaUsb = UsbRule.isLoop(host) && UsbFwd.isOurPort(port)
            if (viaUsb && t !is MmLinkException) txError = tr("经 USB（127.0.0.1:{0}）连不上手机「接收」：请在手机「传音」页打开「接收」（协议选 MicMask 自有）；手机接收没开时也可以让手机「发送」连 127.0.0.1", port)
            val sid = savedId
            if (sid != null) {
                if (t is MmLinkException && t.code == MmLink.E_BAD_CODE) {
                    SavedDevices.update(sid) { it.copy(code = "") }   // 配对码已变：不再用旧码自动连，避免把手机锁住
                    txError = tr("「{0}」的配对码已变，请点它重新输入配对码", label)
                    txErrAction = "code:$sid"
                }
                val (_, iv) = backoff[sid] ?: (0L to 1000L)
                val next = (iv * 2).coerceAtMost(60_000)
                backoff[sid] = (System.currentTimeMillis() + next) to next
                // 12-17 fb405：WLAN 到不了（无路由 / 超时 / 拒绝）而同一台手机 USB 在线 → 记下，下一轮自动连接改走 USB（马上试）
                if (!viaUsb && UsbFwd.isNetFail(t)) {
                    UsbFwd.noteWlanFail(sid, t.message ?: t.javaClass.simpleName)
                    val d = SavedDevices.byId(sid); val ut = d?.let { UsbFwd.targetFor(it) }
                    if (ut != null && UsbFwd.routePref != 2 && autoConnect && !userStopped) {
                        backoff[sid] = (System.currentTimeMillis() + 300) to iv
                        addLog("自动连接：${d.title} 的 WLAN 地址 $host 连不上，同一台手机 USB 在线（${ut.serial}），下一轮改走 USB（127.0.0.1:${ut.port}）")
                    }
                }
            }
        } finally {
            if (gen == txGen) stopSendInternal()
            if (ses != null && !ses.closed && !reused) ses.close(tr("电脑端已停止"))
        }
    }

    private fun openSource(s: MmSession, drift: TxDrift): AudioIO.Source? {
        stopPreview()
        val key = inputKey
        txRelay = key == "phone"
        relaySame = false; relayLevel.drain()
        if (txRelay) {
            if (!rxOn) startReceive()
            // 发送前就能判断：接收端当前连着的正是发送目标 → 一开始就提示（照常转发）
            server?.sessions()?.firstOrNull { !it.closed && isSameDevice(it, s) }?.let { setRelaySame(true, it.peerName) }
            txSource = null
            return null
        }
        // 修订 2（B9b）：双声道帧（960 个 L/R 交错样本）走 sendPcmCh（对方不支持立体声时共享层先混单声道）；耳返用 (L+R)/2
        val sink: (ShortArray) -> Unit = { f -> if (!drift.drop(f, s.peerStats)) { if (txSilent()) f.fill(0)
            if (f.size == MmLink.FRAME * 2) { s.sendPcmCh(f, 0, f.size, 2); monFeed(MmDsp.downmix(f, 0, MmLink.FRAME, 2), rx = false) } else { s.sendPcm(f); monFeed(f, rx = false) } } }
        srcError = ""
        txSink = sink; txKey = key; txFails = 0; txTemp = false; txRetryAt = 0L
        txCh = if (stereoTx && stereoCapable(key)) 2 else 1
        txWantName = if (key.startsWith("app:") || key == "sysmix" || key.startsWith("test:") || key == "default") "" else resolveInput(key)?.name ?: key.removePrefix("dev:").takeIf { key.startsWith("dev:") } ?: ""
        val src = if (key.startsWith("app:") || key == "sysmix" || key.startsWith("test:")) makeSource(key, txCh, sink) else {
            // A1：所选设备现在找不到时不再直接改用系统默认（以前一直用下去）：按快速重试用完的规则决定临时用默认还是暂停
            val dev = resolveInput(key)
            if (dev != null) AudioIO.Capturer(dev, gain = gain, wantCh = txCh, onFrame = sink).start()
            else { txFails = DevRetry.QUICK; txGiveUpQuick(); txSource }
        }
        if (src != null && src !== txSource) txSource = src
        if (key.startsWith("app:") && src == null) { txFails = 1; txRetryAt = System.currentTimeMillis() + DevRetry.delayMs(1) }
        txSrcSince = System.currentTimeMillis()
        return txSource
    }

    // ---------------------------------------------------------------- A1（12-09）：发送音源出错后的恢复
    /**
     * 发送循环里每 0.5 秒一次。以前录音设备出错（睡眠唤醒等）就改用系统默认录音设备并一直用下去 → 可能把电脑真麦发给手机。现在：
     *  - 对所选音源快速重试 3 次（1 / 2 / 4 秒），之后每 10 秒一次；所选设备重新接入时马上再试；按应用抓的程序重启后也会接上；
     *  - 3 次都失败：所选是虚拟线 / 变声软件输出（按应用、系统混音、CABLE 等）、选的就是系统默认、或系统默认录音设备本身是虚拟线
     *    → 暂停发送声音（不改用别的麦克风）；所选是普通麦克风（耳机麦等）→ 临时改用系统默认录音设备，所选恢复后自动切回。
     */
    private fun txDeviceTick(gen: Int) {
        val now = System.currentTimeMillis()
        val cur = txSource
        val label = inputLabel(txKey)
        if (cur != null && cur.lost) {
            txSource = null; cur.stop()
            if (txTemp) {
                txTemp = false
                addLog("发送：临时改用的系统默认录音设备也出错（${cur.error}），暂停发送声音，继续等「$label」恢复")
            } else {
                txFails++
                txRetryAt = now + DevRetry.delayMs(txFails)
                addLog("发送：音源「$label」出错（${cur.error}），第 $txFails 次，${DevRetry.delayMs(txFails) / 1000} 秒后重试")
                if (txFails <= DevRetry.QUICK) devNotice = tr("录音设备「{0}」出错（{1}），正在重试（第 {2} 次）…", label, cur.error ?: "", txFails)
                else if (txFails == DevRetry.QUICK + 1) txGiveUpQuick(gen)
            }
            return
        }
        if (cur != null && !txTemp) {
            if (txFails > 0 && now - txSrcSince > 5000) { addLog("发送：已恢复用「$label」发送"); devNotice = tr("已恢复用「{0}」发送", label); txFails = 0; srcError = "" }
            return
        }
        if (txFails == 0 || now < txRetryAt || gen != txGen) return
        val sink = txSink ?: return
        val key = txKey
        if (key.startsWith("app:") || key == "sysmix") {
            val src = makeSource(key, txCh, sink)
            if (src != null) { txSetSource(src, gen); txSrcSince = System.currentTimeMillis(); addLog("发送：重新抓「$label」的声音") }
            txRetryAt = System.currentTimeMillis() + DevRetry.delayMs(txFails + 1)
            if (src == null) txFails++
            return
        }
        val dev = resolveInput(key)?.takeIf { key == "default" || it.mixer != null } ?: run { txRetryAt = now + DevRetry.delayMs(maxOf(txFails, DevRetry.QUICK + 1)); return }
        if (txTemp) {
            val trial = AudioIO.Capturer(dev) { }.start()
            Thread.sleep(700); val ok = !trial.lost; trial.stop()
            if (!ok || gen != txGen) { txRetryAt = System.currentTimeMillis() + DevRetry.delayMs(maxOf(txFails, DevRetry.QUICK + 1)); return }
            val old = txSource
            txSetSource(AudioIO.Capturer(dev, gain = gain, wantCh = txCh, onFrame = sink).start(), gen); old?.stop()
            txTemp = false; txSrcSince = System.currentTimeMillis()
            addLog("发送：所选音源「$label」已能打开，从系统默认录音设备切回")
            return
        }
        addLog("发送：重试打开音源「$label」")
        txSetSource(AudioIO.Capturer(dev, gain = gain, wantCh = txCh, onFrame = sink).start(), gen); txSrcSince = System.currentTimeMillis()
        txRetryAt = txSrcSince + DevRetry.delayMs(txFails + 1)
    }

    @Volatile private var txDefName: String? = null
    /** B1：输入通道是「系统默认录音设备」时，Windows 默认录音设备变了就重开到新的默认设备 */
    private fun txDefaultTick(gen: Int) {
        val cur = txSource
        if (txKey != "default" || cur == null || cur.lost || txTemp) { txDefName = null; return }
        val def = AudioIO.defaultName(true, fresh = true) ?: return
        val was = txDefName
        if (was == null) { txDefName = def; return }
        if (DevName.same(was, def)) return
        txDefName = def
        val sink = txSink ?: return
        addLog("发送：Windows 默认录音设备变为「$def」（原「$was」），跟着切换")
        cur.stop()
        txSetSource(AudioIO.Capturer(AudioIO.Dev("", null, isDefault = true), gain = gain, onFrame = sink).start(), gen); txSrcSince = System.currentTimeMillis()
        devNotice = tr("系统默认录音设备变为「{0}」，已跟着切换", def)
    }

    /** 发送循环里换音源：期间发送被停了（stopSend 在界面线程）就马上停掉，不留一个开着的麦克风 */
    private fun txSetSource(src: AudioIO.Source, gen: Int) {
        txSource = src
        if (gen != txGen || txSink == null) { src.stop(); if (txSource === src) txSource = null }
    }

    /** 快速重试用完（或开始发送时所选设备就找不到）：能临时改用系统默认录音设备就改，否则暂停发送声音 */
    private fun txGiveUpQuick(gen: Int = txGen) {
        val key = txKey; val label = inputLabel(key)
        val dev = resolveInput(key)
        val wantVirtual = key.startsWith("app:") || key == "sysmix" || inputIsProcessed(key) || (dev != null && isVirtualName(dev.name, dev.kind))
        val defVirtual = AudioIO.inList.firstOrNull { it.mixer != null && it.isDefault }?.let { isVirtualName(it.name, it.kind) } ?: false
        txRetryAt = System.currentTimeMillis() + DevRetry.delayMs(DevRetry.QUICK + 1)
        if (txFails < DevRetry.QUICK + 1) txFails = DevRetry.QUICK + 1
        if (DevRetry.fallbackAllowed(txFails, key == "default", wantVirtual, defVirtual)) {
            val sink = txSink ?: return
            txTemp = true
            txSetSource(AudioIO.Capturer(AudioIO.Dev("", null, isDefault = true), gain = gain, onFrame = sink).start(), gen); txSrcSince = System.currentTimeMillis()
            devNotice = tr("录音设备「{0}」一直打不开，已临时改用系统默认录音设备；「{0}」恢复后自动切回", label)
            TrayNotify.event("dev", devNotice)
            addLog("发送：「$label」打不开，临时改用系统默认录音设备，之后每 10 秒试一次切回")
        } else {
            devNotice = tr("音源「{0}」一直打不开：为避免把别的麦克风发出去，已暂停发送声音，每 10 秒重试一次", label)
            TrayNotify.event("dev", devNotice)
            addLog("发送：「$label」打不开，${if (key == "default") "选的就是系统默认" else if (wantVirtual) "它是虚拟线 / 处理链输出" else "系统默认录音设备是虚拟线"}，不改用别的麦克风，暂停发送声音，每 10 秒重试")
        }
    }

    fun vcStateText(c: String) = when (c) { "loading" -> tr("加载中"); "running" -> tr("变声中"); "failed" -> tr("出错"); "busy" -> tr("忙（正在为别的设备变声）"); else -> tr("没开") }
    /** Android 温控等级（PowerManager.THERMAL_STATUS_*，推断）：0 正常 1 轻度 2 中度 3+ 严重 */
    fun thermalText(t: Int) = when { t <= 0 -> tr("正常"); t == 1 -> tr("轻度"); t == 2 -> tr("中度降频"); else -> tr("严重降频") }

    /** E2：「延迟太高？」用的当前读数 */
    fun latencyInput(): LatencyAdvice.In {
        val rs = rxSession(); val t = txSession?.takeIf { !it.closed }; val ps = t?.peerStats; val vs = t?.peerVc?.takeIf { txVc() }
        val tot = rs?.let { it.rxPackets + it.rxLost } ?: 0
        return LatencyAdvice.In(rxBufMs = rs?.let { playBuf.sizeMs() }, jitterMs = rs?.jitterMs, lossPct = rs?.let { if (tot > 0) it.rxLost * 100f / tot else 0f },
            rttMs = (rs ?: t)?.rttMs?.takeIf { it >= 0 }, tcp = rs?.let { !it.rxViaUdp }, underruns = rs?.let { playBuf.underruns }, mode = latMode,
            phoneBufMs = ps?.bufMs, phoneLossPct = ps?.let { it.loss * 100 }, vcInferMs = vs?.inferMs, vcThermal = vs?.thermal ?: -1, devMs = rxDevMs())
    }
    /** E2：一句话的当前延迟估算（没有会话时为空） */
    fun latencyNow(): String {
        val i = latencyInput()
        val parts = ArrayList<String>()
        if (i.rxBufMs != null) parts += tr("手机 → 电脑：本机估算约 {0} ms（缓冲 {1} ms）", LatencyAdvice.rxEstimate(i.rxBufMs, i.devMs, i.rttMs), i.rxBufMs)
        if (i.phoneBufMs != null) parts += tr("电脑 → 手机：手机报告缓冲 {0} ms", i.phoneBufMs)
        if (i.vcInferMs != null) parts += tr("手机变声推理 {0} ms", i.vcInferMs)
        return parts.joinToString("；")
    }

    fun inputLabel(key: String): String = when {
        key == "phone" -> tr("手机麦克风")
        key == "default" -> tr("系统默认录音设备")
        key == "pcmic" -> tr("电脑麦克风")
        key == "headset" -> tr("耳机麦克风")
        key.startsWith("dev:") -> key.removePrefix("dev:")
        key.startsWith("app:") -> tr("应用：{0}", NativeAudio.friendly(key.removePrefix("app:")))
        key == "sysmix" -> tr("电脑播放的所有声音（除 MicMask）")
        else -> key
    }

    /** 用户点「停止发送」 */
    fun stopSend() { userStopped = true; txGen++; stopSendInternal(); txStatus = tr("已停止"); txError = ""; txErrAction = "" }

    private fun stopSendInternal() {
        txSource?.stop(); txSource = null
        txSink = null; txFails = 0; txTemp = false; txWantName = ""
        txRelay = false; relaySame = false; txSelfLoop = false
        val s = txSession; txSession = null
        val reused = txReused; txReused = false
        if (s != null && !s.closed && !reused) bg("tx-close") { s.close(tr("电脑端已停止")) }
        if (s != null && !s.closed && reused) s.updateIntent(MmLink.CAP_RECV)   // 双向复用的会话：只停发，接收照旧
        txPhase = TxPhase.IDLE; txStats = ""; vcLine = ""; vcLevel = 0
    }

    /** 能复用的接收会话：同一台设备（设备 ID 或地址相同）、还活着、对方声明想收音频 */
    private fun duplexCandidate(host: String, savedId: String?): MmSession? {
        val s = sameDevice(host, savedId) ?: return null
        if (s.peerWantsAudio) return s
        // 新版手机（CAPS 带 CAP_PREF_RX）：先告诉它电脑也要发（重发 CAPS），等 3 秒看它是否在这条会话上声明想收
        if (s.peerCaps?.prefRx != true) return null
        s.updateIntent(MmLink.CAP_RECV or MmLink.CAP_SEND)
        val end = System.currentTimeMillis() + 3000
        while (!s.closed && !s.peerWantsAudio && System.currentTimeMillis() < end) Thread.sleep(50)
        if (s.peerWantsAudio && !s.closed) return s
        s.updateIntent(MmLink.CAP_RECV)
        addLog("发送：${s.peerName} 在接收会话上没有声明想收音频（手机可能没开「接收」或是旧版），另开一条连接")
        return null
    }

    private fun sameDevice(host: String, savedId: String?): MmSession? {
        val all = server?.sessions()?.filter { !it.closed } ?: return null
        if (all.isEmpty()) return null
        // A12（12-09 第二批）：USB 下所有手机都是 127.0.0.1，多台 USB 手机时只按设备 ID 认（UsbRule）
        // B9a（修订 2）：多台接收时遍历所有会话，先按设备 ID 找；按地址认只在恰好一台对得上时用（多台都是 127.0.0.1 时不猜）
        if (savedId != null && savedId.length >= 8) all.lastOrNull { it.peerId.startsWith(savedId.take(8)) && (savedId.length < 32 || it.peerId == savedId) }?.let { return it }
        val byAddr = all.filter { UsbRule.sameDevice(null, it.peerId, it.peerIp.hostAddress ?: "", host, DeskAdb.mappedCount) }
        return byAddr.singleOrNull()
    }

    /** 复用接收会话发送且选了固定编码（Opus / PCM）：用共享接口改本会话发送编码 */
    private fun forceCodec(s: MmSession, mode: Int) { s.setTxCodec(if (mode == 2) MmLink.CODEC_PCM16 else MmLink.CODEC_OPUS) }

    /** 一键连接扫描到的设备：已保存且有配对码直接连，否则返回 false（界面弹框要配对码） */
    fun connectPeer(p: PeerDevice, code: String? = null): Boolean {
        val sv = SavedDevices.match(p)
        val c = code ?: sv?.code?.takeIf { it.length == 6 } ?: return false
        startSend(p.host, p.port, sv?.title ?: p.name, c, savedId = sv?.id)
        return true
    }

    fun connectSaved(d: SavedDev, code: String? = null): Boolean {
        val c = code ?: d.code.takeIf { it.length == 6 } ?: return false
        val p = devices.firstOrNull { d.matches(it) }
        startSend(p?.host ?: d.host, p?.port ?: d.port, d.title, c, savedId = d.id)
        return true
    }

    /**
     * 导入 micmask:// 链接并连接：并行探测链接里的每个地址（TCP 连端口，800 ms），用最先连上的那个开始发送；
     * 链接带配对码就直接连，没有返回 false（界面再要配对码）。
     */
    fun connectLink(l: LinkUri.Link, code: String? = null): Boolean {
        val c = (code ?: l.code).filter(Char::isDigit)
        if (c.length != 6) return false
        txError = ""; txStatus = tr("正在探测链接里的 {0} 个地址…", l.hosts.size)
        bg("link-probe") {
            val pool = java.util.concurrent.Executors.newFixedThreadPool(l.hosts.size.coerceIn(1, 8)) { r -> Thread(r, "probe").apply { isDaemon = true } }
            val cs = java.util.concurrent.ExecutorCompletionService<String?>(pool)
            l.hosts.forEach { h -> cs.submit { runCatching { java.net.Socket().use { it.connect(java.net.InetSocketAddress(h, l.port), 800) }; h }.getOrNull() } }
            var ok: String? = null
            repeat(l.hosts.size) { if (ok == null) ok = runCatching { cs.poll(1500, java.util.concurrent.TimeUnit.MILLISECONDS)?.get() }.getOrNull() }
            pool.shutdownNow()
            val host = ok
            addLog("导入链接：${l.name.ifEmpty { "?" }}，地址 ${l.hosts.joinToString()} → ${host ?: "都连不上"}")
            if (host == null) { txStatus = ""; txError = tr("链接里的地址都连不上（{0}，端口 {1}）：确认手机开着「接收」，并且和电脑在同一网络或同一个组网", l.hosts.joinToString(), l.port); return@bg }
            startSend(host, l.port, l.name, c, savedId = l.id.takeIf { it.length == 32 })
        }
        return true
    }

    /** 托盘「开始发送」：最近成功连过的已保存设备 */
    fun quickTarget(): SavedDev? = SavedDevices.list.filter { it.code.length == 6 }.maxByOrNull { it.lastOk }

    fun connectError(t: Throwable, host: String, port: Int): String = when {
        t is MmLinkException && t.code == MmLink.E_BAD_CODE -> tr("配对码不对：请核对手机「传音 › 接收」上显示的 6 位数字")
        t is MmLinkException && t.code == MmLink.E_BUSY -> tr("配对码错得太多，手机暂时锁定 1 分钟，请稍后再试")
        t is MmLinkException && t.code == MmLink.E_VERSION -> tr("两边版本不兼容：把手机和电脑上的 MicMask 都更新到最新版再试")
        t is MmLinkException -> tr("对方不是 MicMask 自有协议：手机「传音」页的协议请选「MicMask 自有」")
        t is java.net.SocketTimeoutException && (t.message ?: "").contains("connect", true) ->
            tr("连接超时：{0}:{1} 没有回应。请确认手机开着「接收」、和电脑在同一网络（或同一个组网），IP 没填错", host, port)
        t is java.net.SocketTimeoutException -> tr("连上了，但对方没有完成握手：手机可能不在「接收」状态，或该端口是别的程序")
        t is java.net.ConnectException -> tr("连接被拒绝：{0}:{1} 上没有程序在监听。请在手机「传音」页打开「接收」（默认端口 47310）", host, port)
        t is java.net.NoRouteToHostException -> tr("到 {0} 的网络不通：不在同一网段、路由器开了 AP 隔离，或被防火墙拦截", host)
        t is java.net.UnknownHostException -> tr("地址无效：{0}", host)
        t is java.io.EOFException || t is java.net.SocketException -> tr("连接被对方中断：{0}", t.message ?: t.javaClass.simpleName)
        else -> tr("连接失败：{0}", t.message ?: t.javaClass.simpleName)
    }

    // ================================================================ 协议修订 2（E8）：在电脑上切换手机音色

    /**
     * 每台手机（按设备 ID）的音色状态。只对 platform = android 的会话显示；对方声明 CAP_VOICE_CTL（手机打开「允许已配对设备切换本机音色」）
     * 才取列表 / 切换；只有 CAP_VOICE = 手机没允许；都没有 = 手机版本较旧（不发任何音色消息）。音色消息只走加密控制通道（共享层 SEALED）。
     */
    var phoneVoices by mutableStateOf(mapOf<String, PhoneVoice>()); private set
    /** 12-18：手机节点状态里的音色 ID（声纹音色是 vp2026… 这类）→ 这台手机音色列表里的显示名；列表里没有（手机没允许切换 / 还没取到列表）时原样返回 ID */
    fun voiceName(peerKey: String, id: String): String = VoiceLabel.of(phoneVoices[peerKey]?.items?.map { it.id to it.label } ?: emptyList(), id)
    private val voiceSes = ConcurrentHashMap<String, MmSession>()
    private val voiceReqId = java.util.concurrent.atomic.AtomicInteger(1)
    private val voiceLock = Any()
    @Volatile private var voicePendingAt = 0L
    private fun updVoice(key: String, f: (PhoneVoice?) -> PhoneVoice?) = synchronized(voiceLock) {
        val m = phoneVoices.toMutableMap(); val n = f(m[key]); if (n == null) m.remove(key) else m[key] = n; phoneVoices = m
    }
    /** 自测（离屏渲染协议修订 2 的界面）用：直接放入音色状态与多台接收列表；传 null 恢复为空 */
    internal fun setTestUi(voices: Map<String, PhoneVoice>?, rows: List<RxRow>?) { phoneVoices = voices ?: emptyMap(); rxRows = rows ?: emptyList() }
    /** 自测 / 界面：这台手机当前用哪条会话收发音色消息 */
    fun voiceSession(key: String): MmSession? = voiceSes[key]?.takeIf { !it.closed }

    /** 对方能力（接收会话 / 发送会话的 CAPS，会话中重发也会来）：判断三种状态，变成「可切换」时取一次列表 */
    fun onPeerCaps(s: MmSession, peer: MmCaps) {
        if (s.peerPlatform != "android") return
        val key = s.peerId
        val lvl = if (!peer.voice) 0 else if (!peer.voiceCtl) 1 else 2
        val old = phoneVoices[key]
        val oldSes = voiceSes[key]
        voiceSes[key] = s
        updVoice(key) { p -> PhoneVoice(key, s.peerName, lvl, items = if (lvl == 2) p?.items ?: emptyList() else emptyList(), cur = if (lvl == 2) p?.cur ?: "" else "",
            curLabel = if (lvl == 2) p?.curLabel ?: "" else "", state = if (lvl == 2) p?.state ?: 0 else 0, msg = if (lvl == 2) p?.msg ?: "" else "", msgErr = p?.msgErr ?: false) }
        if (old?.level != lvl) when (lvl) {
            0 -> addLog("音色：${s.peerName} 版本较旧（没有远程切换音色），不发请求")
            1 -> addLog("音色：${s.peerName} 未允许电脑切换音色（手机「允许已配对设备切换本机音色」= 关），不发请求")
            else -> {}
        }
        if (lvl == 2 && (old?.level != 2 || oldSes !== s)) s.sendVoiceReq(MmVoiceReq(MmVoiceReq.OP_LIST, voiceReqId.getAndIncrement()))
    }

    /** 手机的回应 / 推送 */
    fun onPhoneVoice(s: MmSession, info: MmVoiceInfo) {
        val key = s.peerId
        val p = phoneVoices[key] ?: return
        val ms = System.currentTimeMillis() - voicePendingAt
        fun label(id: String, l: List<com.taocrypt.micmask.link.MmVoiceItem>) = l.firstOrNull { it.id == id }?.label?.ifEmpty { null } ?: id
        when (info.result) {
            MmVoiceInfo.R_OK, MmVoiceInfo.R_STARTED -> {
                val items = if (info.items.isNotEmpty()) info.items else p.items
                if (info.items.isNotEmpty()) addLog("音色：${s.peerName} 支持远程切换（${info.items.size} 个音色，当前 ${info.curLabel.ifEmpty { info.cur }}${if (info.state and MmVoiceInfo.ST_TRUNCATED != 0) "，列表被截断" else ""}）")
                val cur = if (info.cur.isNotEmpty()) info.cur else p.cur
                val curLabel = info.curLabel.ifEmpty { label(cur, items) }
                when {
                    p.pending.isNotEmpty() && info.result == MmVoiceInfo.R_STARTED ->
                        updVoice(key) { it?.copy(items = items, state = info.state, msg = tr("正在切换到 {0}…", label(p.pending, items)), msgErr = false) }
                    p.pending.isNotEmpty() && cur == p.pending -> {
                        addLog("音色：${s.peerName} 结果 已切换到 ${curLabel}（$ms ms）")
                        updVoice(key) { it?.copy(items = items, cur = cur, curLabel = curLabel, state = info.state, pending = "", msg = tr("已切换到 {0}", curLabel), msgErr = false) }
                    }
                    else -> updVoice(key) { it?.copy(items = items, cur = cur, curLabel = curLabel, state = info.state, level = 2) }
                }
            }
            MmVoiceInfo.R_DENIED -> {
                addLog("音色：${s.peerName} 拒绝（手机未允许）")
                updVoice(key) { it?.copy(level = 1, items = emptyList(), pending = "", confirm = "", msg = "") }
            }
            else -> {
                addLog("音色：${s.peerName} 结果 ${voiceResultLog(info.result)}${if (p.pending.isNotEmpty()) "（$ms ms）" else ""}")
                updVoice(key) { it?.copy(pending = "", msg = voiceResultText(info.result), msgErr = true, state = info.state.takeIf { st -> st != 0 } ?: p.state) }
            }
        }
    }

    /** 选了一个音色：「为对方变声」在跑（state 位 2）时先要确认（[confirmed] = true 才发） */
    fun pickVoice(key: String, id: String, confirmed: Boolean = false): Boolean {
        val p = phoneVoices[key] ?: return false
        val s = voiceSession(key) ?: return false
        if (p.level != 2 || id == p.cur && p.pending.isEmpty()) return false
        if (p.state and MmVoiceInfo.ST_NODE != 0 && !confirmed) { updVoice(key) { it?.copy(confirm = id) }; return false }
        val label = p.items.firstOrNull { it.id == id }?.label?.ifEmpty { null } ?: id
        // 先记下「正在切换」再发：回应可能比这里的下一行更早到（网络线程）
        voicePendingAt = System.currentTimeMillis()
        addLog("音色：请求切换 ${s.peerName} → $label${if (confirmed) "（已确认：手机正在为对方变声，会重新加载模型）" else ""}")
        updVoice(key) { it?.copy(pending = id, confirm = "", msg = tr("正在切换到 {0}…", label), msgErr = false) }
        if (!s.sendVoiceReq(MmVoiceReq(MmVoiceReq.OP_SWITCH, voiceReqId.getAndIncrement(), id))) {
            updVoice(key) { it?.copy(pending = "", confirm = "", msg = tr("这台手机的 MicMask 版本较旧，不支持在电脑上切换音色"), msgErr = true) }
            return false
        }
        return true
    }
    fun cancelVoiceConfirm(key: String) = updVoice(key) { it?.copy(confirm = "") }

    /** 会话结束：这台手机还有别的活会话就改用它（重新判断），否则去掉 */
    private fun voiceGone(s: MmSession) {
        val key = s.peerId
        if (voiceSes[key] !== s) return
        voiceSes.remove(key)
        val other = liveSessions().firstOrNull { it !== s && it.peerId == key && it.peerCaps != null }
        if (other != null) onPeerCaps(other, other.peerCaps!!) else updVoice(key) { null }
    }

    fun voiceResultText(r: Int): String = when (r) {
        MmVoiceInfo.R_NO_SUCH -> tr("手机上没有这个音色")
        MmVoiceInfo.R_BUSY -> tr("手机正忙（正在切换或测速），稍后再试")
        MmVoiceInfo.R_FAILED -> tr("切换失败，手机保留了原来的音色")
        MmVoiceInfo.R_TOO_FAST -> tr("切换太频繁，稍后再试")
        MmVoiceInfo.R_UNAVAILABLE -> tr("手机暂时不能切换（请在手机上打开一次 MicMask）")
        MmVoiceInfo.R_DENIED -> tr("手机没有允许电脑切换音色：在手机「传音」→ 高级 打开「允许已配对设备切换本机音色」")
        else -> tr("手机返回未知结果 {0}", r)
    }
    private fun voiceResultLog(r: Int) = when (r) { 3 -> "没有这个音色"; 4 -> "忙"; 5 -> "失败（保留原音色）"; 6 -> "太频繁"; 7 -> "暂不可用"; else -> "未知 $r" }

    // ================================================================ 请手机代为变声（0.1.0-alpha.6）

    /**
     * 请手机代为变声：电脑发原声（「输入通道」，如电脑麦克风），发送意图带 CAP_VC_REQ；手机开着「为对方变声」时用它的音色变声，
     * 在同一条连接上传回，电脑按「接收」播放到所选设备（默认 CABLE Input → 电脑上的软件选 CABLE Output 当麦克风）。
     * 打开时自动开「接收」（回传要播放）；手机没开「为对方变声」时发过去的原声不会被注入（手机新版直接丢弃），发送卡上会提示。
     */
    var vcReq by mutableStateOf(Settings.getBool("vc_req", false)); private set
    fun changeVcReq(v: Boolean) {
        vcReq = v; Settings.setBool("vc_req", v)
        addLog("请手机代为变声 ${if (v) "开" else "关"}")
        if (v && inputKey == "phone") { setInput("default"); devNotice = tr("请手机代为变声时输入通道不能是「手机麦克风」，已改为系统默认录音设备") }
        if (v && !rxOn) startReceive()
        txSession?.takeIf { !it.closed && !txReused }?.updateIntent(txIntent())
    }
    /** 发送会话的意图：发；接收开着或请手机代为变声时同时收（同一条会话回传）；请代为变声时带 CAP_VC_REQ（12-18：自回环时不带，见 SelfLoop） */
    fun txIntent() = SelfLoop.intent(rxOn, vcReq, txSelfLoop)
    fun txIntentOf(rx: Boolean, vc: Boolean) = MmLink.CAP_SEND or (if (rx || vc) MmLink.CAP_RECV else 0) or (if (vc) MmLink.CAP_VC_REQ else 0)

    // ================================================================ 耳返（0.1.0-alpha.6）

    /**
     * 耳返规则（与手机 2.1.1-alpha.25 一致）：耳返放「最终送出 / 送进目标应用的那一路」。
     *  - 请手机代为变声：收到的（手机变声后传回、播放到「播放到」的那路）；
     *  - 只接收：收到的（播放到 CABLE Input、给电脑上的软件当麦克风的那路）；
     *  - 只发送：发出的（「输入通道」那路，例如变声软件的输出）；
     *  - 收发都开：输入通道是变声软件的输出（按应用抓 / 系统混音 / 虚拟声卡）时 = 发出的（电脑在中间处理，最终送回对方）；否则 = 收到的（电脑麦克风发出去、处理结果传回来）。
     * 也可在「耳返来源」里手动指定。耳返设备默认系统默认播放设备；和「播放到」是同一台设备时不放（否则耳返会混进目标应用的麦克风）。
     */
    var monOn by mutableStateOf(Settings.getBool("mon_on", false)); private set
    /** 0 自动、1 收到的（播放到那路）、2 发出的（输入通道那路） */
    var monSrcMode by mutableIntStateOf(Settings.getInt("mon_src", 0)); private set
    var monOut by mutableStateOf(Settings.get("mon_dev")); private set
    /** 当前耳返在放哪一路（界面）：""、"rx"、"tx" */
    var monNow by mutableStateOf(""); private set
    val monBuf = DeskPlayout()
    @Volatile private var monPlayer: AudioIO.Player? = null
    @Volatile private var monPicked = ""
    fun changeMon(v: Boolean) { monOn = v; Settings.setBool("mon_on", v); if (!v) { monPlayer?.stop(); monPlayer = null; monNow = ""; monBuf.clear() }; addLog("耳返 ${if (v) "开" else "关"}") }
    fun changeMonSrc(m: Int) { monSrcMode = m.coerceIn(0, 2); Settings.setInt("mon_src", monSrcMode); monBuf.clear() }
    fun changeMonOut(name: String) { monOut = name; Settings.set("mon_dev", name); monPlayer?.stop(); monPlayer = null }
    /** 耳返设备与「播放到」是同一台（耳返会混进目标应用的麦克风）：不放 */
    fun monClash(): Boolean = DevName.monClash(rxOn, monOut, resolveOutput()?.name ?: "", AudioIO.defaultName(false))

    /** 输入通道是不是变声软件 / 处理链的输出（按应用抓、系统混音、虚拟声卡），而不是麦克风 */
    fun inputIsProcessed(key: String = inputKey): Boolean = key.startsWith("app:") || key == "sysmix" ||
        (key.startsWith("dev:") && (resolveInput(key)?.kind == AudioIO.Kind.VIRTUAL || Regex("cable|voicemeeter|vb-audio|virtual|虚拟", RegexOption.IGNORE_CASE).containsMatchIn(key)))

    /**
     * alpha.6 之后：「播放到」和「输入通道」是同一根虚拟线的两端（如 CABLE Input ↔ CABLE Output）时返回该录音端名字，否则 null。
     * 这时收到的手机原声会被直接录回来发出去；若电脑上的变声软件也输出到这根线，原声和变声会混在一起（变声软件还会录到自己的输出）。
     * 一根 CABLE 的正确接法：接收播放到 CABLE Input → 变声软件输入 CABLE Output、输出到扬声器 / 耳机 → 输入通道选「应用：变声软件」。
     */
    fun cableClash(key: String = inputKey, playTo: String = if (rxOn) resolveOutput()?.name ?: "" else "", ins: List<String> = AudioIO.inList.map { it.name }): String? {
        if (!key.startsWith("dev:") || playTo.isEmpty()) return null
        val cap = DeskGraph.captureSideOf(playTo, ins) ?: return null
        return cap.takeIf { it.equals(key.removePrefix("dev:"), ignoreCase = true) }
    }

    /** 按规则选耳返放哪一路：返回 "rx" / "tx" / ""（自测可传入状态） */
    fun monPick(rx: Boolean = rxOn && rxPeer != null, tx: Boolean = txPhase == TxPhase.ON && !txRelay, vc: Boolean = txVc(), mode: Int = monSrcMode, processed: Boolean = inputIsProcessed()): String = when {
        mode == 1 -> if (rx) "rx" else ""
        mode == 2 -> if (tx) "tx" else ""
        vc -> if (rx) "rx" else ""
        rx && tx -> if (processed) "tx" else "rx"
        rx -> "rx"
        tx -> "tx"
        else -> ""
    }

    @Volatile private var monPickAt = 0L
    private fun monFeed(pcm: ShortArray, rx: Boolean) {
        if (!monOn) return
        val now = System.currentTimeMillis()
        if (now - monPickAt > 500) {
            monPickAt = now
            val p = if (monClash()) "" else monPick()
            if (p != monPicked) { monPicked = p; monBuf.clear(); monNow = p; addLog("耳返来源 → ${when (p) { "rx" -> "收到的（播放到那路）"; "tx" -> "发出的（输入通道那路）"; else -> "无" }}") }
        }
        if (monPicked != (if (rx) "rx" else "tx")) return
        if (monPlayer == null) {
            val dev = if (monOut.isEmpty()) AudioIO.Dev("", null, isDefault = true) else AudioIO.outList.firstOrNull { it.name == monOut } ?: AudioIO.Dev("", null, isDefault = true)
            monBuf.clear()
            monPlayer = AudioIO.Player(dev, monBuf).start()
            addLog("耳返开始：${dev.name.ifEmpty { "系统默认播放设备" }}")
        }
        monBuf.write(pcm)
    }

    // ---------------------------------------------------------------- 自动连接 / 重连

    @Volatile private var autoThread: Thread? = null
    /** 12-18 autoskip：已记过「跳过来源手机」日志的设备 ID（不跳过时移除，下次再跳过重新记） */
    private val autoLoopLogged = java.util.Collections.synchronizedSet(HashSet<String>())
    @Volatile private var running = true

    @Synchronized fun startAuto() {
        if (autoThread != null) return
        autoThread = Thread({
            while (running) {
                try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
                runCatching { autoTick() }
            }
        }, "mm-auto").apply { isDaemon = true; start() }
    }

    /**
     * 自动连接的一轮（每 2 秒）。返回做了什么（自测用）：off / busy（已有发送或正在连，含双向复用会话）/ start:<id> / none[+被接管或自回环跳过的 id，自回环记作 selfloop:<id>]。
     * 已有活动发送会话时绝不再发起新连接（txPhase 之外再看 txSession 是否还活着，防止状态复位前的空档）。
     */
    @Synchronized fun autoTick(now: Long = System.currentTimeMillis()): String {
        if (!autoConnect || userStopped) return "off"
        if (txOn || txSession?.closed == false) return "busy"
        val cand = SavedDevices.list.filter { it.auto && it.code.length == 6 }.sortedByDescending { it.lastOk }
        val skipped = ArrayList<String>()
        for (d in cand) {
            if (d.id in takenOver) { skipped += d.id; continue }
            // 12-18 autoskip：输入通道是手机麦克风时，自动连接不连回声音来源那台手机（手动连接照旧，见 SelfLoop.autoSkip）
            if (SelfLoop.autoSkip(inputKey, relaySrc()?.peerId, d.id)) {
                skipped += "selfloop:${d.id}"
                if (autoLoopLogged.add(d.id)) addLog("自动连接：跳过 ${d.title}——它就是「手机麦克风」的声音来源，自动连回去只会把它自己的声音发回给它；要这样用请手动连接（同一台只记一次，换输入通道或来源后重新判断）")
                continue
            }
            autoLoopLogged.remove(d.id)
            val (next, _) = backoff[d.id] ?: (0L to 1000L)
            if (now < next) continue
            val p = devices.firstOrNull { d.matches(it) }
            val host = p?.host ?: d.host
            // 12-17 fb405：WLAN 优先，断了走 USB（设置里可改 USB 优先 / 只用 WLAN）
            val wlan = host.takeIf { it.isNotBlank() && !UsbRule.isLoop(it) && it != "localhost" }
            val ut = UsbFwd.targetFor(d)
            val wf = UsbFwd.wlanFail(d.id)
            when (UsbFwd.route(UsbFwd.routePref, wlan != null, p != null, wf?.let { now - it.first }, ut?.port)) {
                "usb" -> {
                    val t = ut ?: continue
                    val why = when { UsbFwd.routePref == 1 -> "设置为 USB 优先"; wlan == null -> "没有 WLAN 地址"; else -> "WLAN 刚连不上（${wf?.second?.take(80) ?: "?"}）" }
                    addLog("自动连接 → ${d.title}（走 USB：127.0.0.1:${t.port} → 手机 ${MmLink.DEFAULT_PORT}，序列号 ${t.serial}；$why）")
                    startSend("127.0.0.1", t.port, d.title, d.code, auto = true, savedId = d.id)
                    return "start:${d.id}:usb"
                }
                "wlan" -> {
                    val h = wlan ?: continue
                    // 没被 mDNS 看到的设备：上次地址最少 5 秒试一次
                    if (p == null && backoff[d.id] == null) backoff[d.id] = (now + 5000) to 4000L
                    addLog("自动连接 → ${d.title}（$h${if (ut != null) "，走 WLAN；同一台手机 USB 也在线，WLAN 不通时改走 USB" else ""}）")
                    startSend(h, p?.port ?: d.port, d.title, d.code, auto = true, savedId = d.id)
                    return "start:${d.id}"
                }
                else -> continue
            }
        }
        return if (skipped.isEmpty()) "none" else "none+takeover:" + skipped.joinToString(",")
    }

    // ---------------------------------------------------------------- 电平预览（没在发送时也能看所选音源有没有信号）

    @Volatile private var preview: AudioIO.Source? = null
    @Volatile private var previewKey = ""
    @Synchronized fun startPreview(key: String) {
        if (txOn || key == "phone" || key.startsWith("test:")) { stopPreview(); return }
        if (preview != null && previewKey == key) return
        stopPreview()
        previewKey = key
        srcError = ""
        preview = makeSource(key) { }
    }
    @Synchronized fun stopPreview() { preview?.stop(); preview = null; previewKey = "" }
    fun previewError(): String? = preview?.error

    // ---------------------------------------------------------------- 退出

    /**
     * 退出清理：发送、接收、mDNS、统计上报并行进行，总共最多等 [timeoutMs]；返回各部分耗时（毫秒，-1 = 超时没做完）。
     * 调用方随后直接结束进程（Runtime.halt），不再跑 JmDNS 的关闭钩子。
     */
    fun shutdown(timeoutMs: Long = 1500): Map<String, Long> {
        running = false
        val t0 = System.currentTimeMillis()
        val res = ConcurrentHashMap<String, Long>()
        val parts = listOf<Pair<String, () -> Unit>>(
            "send" to { txGen++; stopSendInternal(); txSession?.close() },
            "recv" to { stopReceiveSync() },
            // JmDNS 关闭要发告别包、等内部任务，CI 实测单个实例 >1.5 秒；只给 300 ms，没关完就随进程结束（对方记录按 TTL 过期）
            "mdns" to { Discovery.stop(300) },
            "preview" to { stopPreview() },
            // A2（12-09）：退出时撤销本次做的 adb reverse 映射（只撤销自己映射过的设备，最多等总超时）
            "adb" to { DeskAdb.removeAll("退出 MicMask"); DeskAdb.removeForwards("退出 MicMask") },
            "monitor" to { monPlayer?.stop(); monPlayer = null },
            "beacon" to { DeskBeacon.flush() },
        )
        val ts = parts.map { (n, f) -> Thread({ val a = System.currentTimeMillis(); runCatching(f); res[n] = System.currentTimeMillis() - a }, "exit-$n").apply { isDaemon = true; start() } }
        for (t in ts) { val w = t0 + timeoutMs - System.currentTimeMillis(); if (w > 0) t.join(w) }
        // mdns 自己只等 300 ms；它的线程返回即算完成（JmDNS 的关闭线程留给进程结束）
        return parts.associate { (n, _) -> n to (res[n] ?: -1L) }
    }
}

/**
 * 发送端追帧（推断的时钟漂移补偿）：手机回报的缓冲（STATS.bufMs）比本次会话里见过的最低值高出 60 ms 以上，
 * 说明电脑这边送得比手机消耗得快（声卡时钟漂移，或手机注入端偶尔卡），就在之后的静音帧里少发几帧（每秒最多 5 帧 = 50 ms），
 * 找不到静音帧时 50 帧后强制丢一帧。手机端的缓冲语义以手机实现为准；这里只看「相对涨幅」，不看绝对值。
 */
class TxDrift {
    private var lastStats: MmStats? = null
    private var baseline = Int.MAX_VALUE
    private var budget = 0
    private var waited = 0
    var dropped = 0L; private set

    fun drop(f: ShortArray, st: MmStats?): Boolean {
        if (st != null && st !== lastStats) {
            lastStats = st
            if (st.bufMs < baseline) baseline = st.bufMs
            val over = st.bufMs - baseline - 60
            budget = if (over > 0 && st.bufMs > 80) minOf(5, over / 20 + 1) else 0
        }
        if (budget <= 0) return false
        var pk = 0; for (v in f) { val a = kotlin.math.abs(v.toInt()); if (a > pk) pk = a }
        if (pk < 330 || ++waited > 50) { budget--; waited = 0; dropped++; return true }   // 330 ≈ -40 dBFS
        return false
    }
}
