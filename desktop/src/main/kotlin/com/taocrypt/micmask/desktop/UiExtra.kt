package com.taocrypt.micmask.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.preference.WindowDropdownPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/*
 * 12-09 电脑端优化第二批（未真机）的界面部分：首次使用引导（C10，12-19 起扩展为传音页「② 用途」）、检查连接（A8 / E2）、防火墙提示（A6）、
 * 接收音量与延迟模式（B2 / B4）、快捷键（B7）、外观（C5）、设置备份与恢复（E4）、VB-CABLE 默认设备提示与重启（C12 / D6）。
 */

private val YELLOW = Color(0xFFE08A00)
internal val GREEN = Color(0xFF2EB84F)

// ================================================================ 卡片跳转

/** 卡片跳转（「检查连接」里的按钮 → 滚到传音页对应卡片；12-19 起 id：connect / use / status / adv） */
object CardJump {
    var target by mutableStateOf("")
}

// ================================================================ C10 → 12-19：传音页「② 用途」（原首次使用引导的三个场景扩展成三问 + 常用组合）

/**
 * 用途 → 设置（逻辑在 [Purpose]，这里只负责改 DeskLink 的开关、记撤销、写「下一步」）。
 * 沿用原引导的做法：只在用户点了以后才改设置；改之前记下原值，可撤销（连点几次退回第一次之前）。
 * 设置键：guide_done（首次提示，沿用）、use_sel（最近一次选的用途，"src,vc,dst"）、use_free（在「高级 › 手动设置」里改过 = 自由模式）。
 */
object Guide {
    /** 首次提示（原「开始使用：选一个场景」卡；guide_done 沿用） */
    var open by mutableStateOf(!Settings.getBool("guide_done", false))
    var step by mutableStateOf("")
    /** 当前用途（已应用的那一个）；null = 还没选过 */
    var use by mutableStateOf(Purpose.decode(Settings.get("use_sel"))); private set
    /** 自由模式：在「高级 › 手动设置」里手动改过输入通道 / 播放到 / 接收 / 代为变声 */
    var free by mutableStateOf(Settings.getBool("use_free", false)); private set
    /** 撤销用的原值。12-18：连续点几次时保留**第一次**点之前的原值 */
    private data class Snap(val input: String, val out: String, val rx: Boolean, val vcReq: Boolean, val mon: Int, val use: String, val free: Boolean)
    private var undo: Snap? = null
    var canUndo by mutableStateOf(false); private set

    fun close() { open = false; Settings.setBool("guide_done", true) }
    fun reopen() { open = true; step = ""; canUndo = false; undo = null }

    /** 已连着的对方全是电脑（另一台 MicMask 电脑版） */
    fun peerIsPc(): Boolean = DeskLink.liveSessions().let { l -> l.isNotEmpty() && l.all { it.peerHello.platform == "windows" } }

    /** 当前用途的计划（只用来决定提示 / 电平看哪路，不锁定任何开关）；手动改过 / 没选时 null */
    fun plan(): Purpose.Plan? = if (free) null else use?.let { Purpose.plan(it) }

    /**
     * 手动改了接收 / 输入通道 / 播放到 / 请手机代为变声：场景高亮消失（用途只是填充器，不锁定、不再自动改）。
     * 撤销仍可用（退回点场景之前）。
     */
    fun markFree() {
        if (free) return
        free = true; Settings.setBool("use_free", true)
        LinkUi.src = null; LinkUi.vc = null; LinkUi.dst = null
        DeskLink.addLog("传音用途：手动改了设置，取消场景高亮")
    }

    /** 「电脑上的变声软件」一键配好：正在出声的程序（不含 MicMask）优先，没有就用第二根虚拟线（不是「播放到」那根的录音端） */
    fun autoApp(playTo: String): String? {
        val me = ProcessHandle.current().pid()
        LinkUi.apps.firstOrNull { it.active && it.pid.toLong() != me && !it.exe.equals("MicMask.exe", ignoreCase = true) }?.let { return "app:" + it.exe }
        val ins = AudioIO.inList.filter { it.mixer != null }
        val cap = DeskGraph.captureSideOf(playTo, ins.map { it.name })
        return ins.firstOrNull { DeskLink.isVirtualName(it.name, it.kind) && !it.name.equals(cap, ignoreCase = true) }?.let { "dev:" + it.name }
    }

    /** 兼容原引导的场景序号（自测在用）：0 手机当电脑麦克风、1 电脑的声音发到手机、2 手机麦 → 电脑变声软件 → 回手机、3 电脑麦 → 手机变声 → 电脑当麦克风 */
    fun apply(n: Int) { applyUse(Purpose.PRESETS[n.coerceIn(0, Purpose.PRESETS.lastIndex)]) }

    /** 填充一个用途（任何组合都填，只改开关、不锁定；少见组合由界面给一行提示）。[appKey] = 指定的输入通道 */
    fun applyUse(u: Purpose.Use, appKey: String? = null): Boolean {
        val p = Purpose.plan(u)
        if (undo == null) undo = Snap(DeskLink.inputKey, DeskLink.outName, DeskLink.rxOn, DeskLink.vcReq, DeskLink.monSrcMode, Settings.get("use_sel"), free)
        val notes = ArrayList<String>()
        // 播放到：要当电脑麦克风时改成 VB-CABLE（接收开着时改不了，和原引导一样只提示）
        if (p.cable) {
            val cable = AudioIO.outList.firstOrNull { it.mixer != null && AudioIO.isCableInput(it.name) }
            when {
                cable == null -> notes += tr("还没装 VB-CABLE：在「③ 声音」里一键安装（装完重启电脑）。")
                !DeskLink.rxOn -> DeskLink.setOutput(cable.name)
                DeskLink.resolveOutput()?.name != cable.name -> notes += tr("接收开着，「播放到」没改：先关掉「接收」再选一次。")
            }
        }
        // 输入通道（先于代为变声：打开代为变声时输入是手机麦克风会被改成系统默认）
        var needApp = false
        var picked = ""
        val key = DeskLink.inputKey
        val ok = Purpose.inputOk(p.input, key) && !(p.input == "pcmic" && DeskLink.inputIsProcessed(key))
        when {
            appKey != null -> if (!DeskLink.txOn) DeskLink.setInput(appKey) else notes += tr("正在发送，输入通道没改：先点「停止」再选一次。")
            ok -> {}
            DeskLink.txOn -> notes += tr("正在发送，输入通道没改：先点「停止」再选一次。")
            p.input == "app" -> {
                val cand = autoApp(DeskLink.resolveOutput()?.name ?: "")
                if (cand != null) { DeskLink.setInput(cand); picked = DeskLink.inputLabel(cand) } else needApp = true
            }
            p.input == "app-or-sysmix" -> if (NativeAudio.ready && NativeAudio.processLoopbackSupported) DeskLink.setInput("sysmix") else needApp = true
            p.input != null -> DeskLink.setInput(p.input)
        }
        // 请手机代为变声（12-18 selfloop：用不到时关掉并说明，撤销可恢复）
        if (p.vcReq != DeskLink.vcReq) {
            DeskLink.changeVcReq(p.vcReq)
            if (!p.vcReq) notes += tr("已关闭「请手机代为变声」：这个用途用不到它（开着时手机会把发回去的声音变声后再传回）。")
        }
        // 默认一条双向连接：接收（让对方连进来）一律打开
        if (!DeskLink.rxOn) DeskLink.startReceive()
        DeskLink.changeMonSrc(p.mon)
        use = u; Settings.set("use_sel", Purpose.encode(u))
        if (free) { free = false; Settings.setBool("use_free", false) }
        if (picked.isNotEmpty()) notes += tr("输入已选「{0}」，不对就在「输入」里换。", picked)
        step = nextStep(u, p, needApp) + (if (notes.isEmpty()) "" else "\n" + notes.joinToString("\n"))
        canUndo = true
        DeskLink.addLog("传音用途：${u.src} / ${u.vc} / ${u.dst} → 输入 ${DeskLink.inputKey}，代为变声 ${if (DeskLink.vcReq) "开" else "关"}，接收 ${if (DeskLink.rxOn) "开" else "关"}，耳返来源 ${p.mon}${if (notes.isNotEmpty()) "；${notes.size} 条提示" else ""}")
        return true
    }

    private fun nextStep(u: Purpose.Use, p: Purpose.Plan, needApp: Boolean): String {
        val s = ArrayList<String>()
        s += when {
            !p.tx -> tr("对方扫「① 连接」里的二维码连这台电脑")
            u.src == Purpose.Src.PEER_MIC -> tr("对方扫二维码连进来，再在列表里点要发去的设备（可以是同一台）")
            else -> tr("在「① 连接」的列表里点对方（手机要开「接收」）")
        }
        if (u.src == Purpose.Src.PEER_MIC && u.vc == Purpose.Vc.PEER) s += tr("手机里打开变声")
        if (u.src == Purpose.Src.PEER_MIC && u.vc == Purpose.Vc.NONE) s += tr("手机不开变声")
        if (p.vcReq) s += tr("手机在传音「高级」打开「为对方变声」")
        if (u.vc == Purpose.Vc.PC_APP) s += if (u.src == Purpose.Src.PEER_MIC) tr("变声软件输入选「CABLE Output」、输出选扬声器 / 耳机") else tr("变声软件输入选你的麦克风、输出选扬声器 / 耳机")
        if (needApp) s += tr("让变声软件出声后，在「输入」里选它（或第二根虚拟线）")
        if (u.dst == Purpose.Dst.PC) s += tr("聊天 / 游戏的麦克风选「CABLE Output」")
        return tr("下一步：{0}", s.joinToString(tr("；")))
    }

    fun undoLast() {
        val u = undo ?: return
        // 先恢复代为变声开关（打开它会自动开接收、并在输入是手机麦克风时改输入通道），再恢复接收 / 输入通道 / 播放到
        if (u.vcReq != DeskLink.vcReq) DeskLink.changeVcReq(u.vcReq)
        if (!u.rx && DeskLink.rxOn) DeskLink.stopReceive()
        if (!DeskLink.txOn) DeskLink.setInput(u.input)
        if (!DeskLink.rxOn) DeskLink.setOutput(u.out)
        DeskLink.changeMonSrc(u.mon)
        use = Purpose.decode(u.use); Settings.set("use_sel", u.use)
        free = u.free; Settings.setBool("use_free", u.free)
        undo = null; canUndo = false; step = ""
        DeskLink.addLog("传音用途：已撤销")
    }
}

// ================================================================ A8 / E2：检查连接

@Composable
fun CheckDialog() {
    androidx.compose.runtime.LaunchedEffect(Unit) { if (ConnCheck.items.isEmpty() && !ConnCheck.running) ConnCheck.start() }
    val scope = rememberCoroutineScope()
    var fixing by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    Overlay({ ConnCheck.open = false }, onEnter = { if (!ConnCheck.running) ConnCheck.start() }) {
        Text(tr("检查连接"), fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Hint(tr("逐项检查接收监听、网络、防火墙、局域网发现、USB、VB-CABLE 和延迟；结果写进日志，导出日志时会附上。"))
        TextField(value = ConnCheck.probeHost, onValueChange = { ConnCheck.probeHost = it.trim().take(64) }, label = tr("同时探测这个地址（对方 IP，可带端口；可留空）"), singleLine = true, modifier = Modifier.fillMaxWidth())
        if (ConnCheck.running) Hint(tr("正在检查…（防火墙检测可能要十几秒）"))
        // 结果列表最多占 360 dp 高，超出滚动
        Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ConnCheck.items.forEach {
                val c = when (it.lv) { ConnCheck.Lv.OK -> GREEN; ConnCheck.Lv.WARN -> YELLOW; ConnCheck.Lv.FAIL -> errC(); ConnCheck.Lv.INFO -> sub() }
                Row(verticalAlignment = Alignment.Top) {
                    Box(Modifier.padding(top = 5.dp).size(8.dp).clip(RoundedCornerShape(4.dp)).background(c))
                    Column(Modifier.padding(start = 8.dp).weight(1f)) {
                        Text(it.title, fontSize = S13, fontWeight = FontWeight.SemiBold)
                        SelectionContainer { Text(it.detail, fontSize = S12, color = if (it.lv == ConnCheck.Lv.FAIL) errC() else sub()) }
                        when (it.action) {
                            "rx-on" -> if (!DeskLink.rxOn) Link(tr("打开接收")) { DeskLink.startReceive(); ConnCheck.start() }
                            "fw-fix" -> { Row {
                                Link(if (fixing) tr("处理中…（请在 Windows 权限确认里点「是」）") else tr("一键处理（需要管理员）"), enabled = !fixing && AutoStart.supported) {
                                    fixing = true
                                    scope.launch { val ok = withContext(Dispatchers.IO) { ConnCheck.fixFirewall(DeskLink.fwFixProfiles()) }; fixing = false; ConnCheck.start(); if (!ok) DeskLink.fwRecheck() }
                                }
                                Link(tr("打开「允许应用通过防火墙」")) { FwCheck.openAllowedApps() }
                            }; FwFixNote(fixing) }
                            "net-settings" -> Link(tr("打开网络设置（改成专用网络）")) { FwCheck.openNetworkSettings() }
                            "sound-settings" -> Link(tr("打开声音设置")) { openSoundSettings() }
                            "cable" -> Link(tr("去安装 VB-CABLE")) { ConnCheck.open = false; Ui.page = 0; LinkUi.adv = true; CardJump.target = "adv" }
                            "latency" -> Link(tr("改延迟模式")) { ConnCheck.open = false; Ui.page = 0; LinkUi.adv = true; CardJump.target = "adv" }
                            "adb-dl" -> Row { AdbDlLink(); Link(tr("打开 Platform-Tools 官方下载页")) { openUrl(DeskAdb.PLATFORM_TOOLS_URL) } }
                        }
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(tr("关闭"), onClick = { ConnCheck.open = false }, modifier = Modifier.weight(1f))
            TextButton(if (ConnCheck.running) tr("检查中…") else tr("重新检查"), enabled = !ConnCheck.running, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary(), onClick = { ConnCheck.start() })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.runtime.LaunchedEffect(copied) { if (copied) { kotlinx.coroutines.delay(1500); copied = false } }
            Link(if (copied) tr("已复制") else tr("复制结果"), enabled = ConnCheck.lastText.isNotEmpty()) { copyText(ConnCheck.lastText); copied = true }
            Link(tr("导出日志（含检查结果）")) { ConnCheck.open = false; ExportUi.open = true }
        }
    }
}

fun openSoundSettings() { runCatching { ProcessBuilder("explorer.exe", "ms-settings:sound").start() }.onFailure { runCatching { ProcessBuilder("control.exe", "mmsys.cpl").start() } } }

// ================================================================ A6：接收卡上的防火墙提示

@Composable
fun FwNotice() {
    val iss = DeskLink.fwIssues
    if (iss.isEmpty() || !DeskLink.rxOn || DeskLink.rxPeer != null) return
    val scope = rememberCoroutineScope()
    var fixing by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(YELLOW.copy(alpha = 0.12f)).padding(horizontal = 12.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(tr("开着接收 1 分钟了还没有设备连进来，可能被防火墙拦了："), fontSize = S13, fontWeight = FontWeight.SemiBold)
        iss.forEach { Hint("· " + ConnCheck.fwIssueText(it)) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (iss.any { it.code != "public" } && AutoStart.supported) Link(if (fixing) tr("处理中…") else tr("一键处理（需要管理员）"), enabled = !fixing) {
                fixing = true
                scope.launch { withContext(Dispatchers.IO) { ConnCheck.fixFirewall(DeskLink.fwFixProfiles()) }; fixing = false }
            }
            Link(tr("打开「允许应用通过防火墙」")) { FwCheck.openAllowedApps() }
            if (iss.any { it.code == "public" }) Link(tr("改成专用网络")) { FwCheck.openNetworkSettings() }
            Link(tr("忽略")) { DeskLink.fwIssues = emptyList() }
        }
        FwFixNote(fixing)
    }
}

/** 12-17：防火墙一键处理没成功时说明原因（UAC 被取消 / 部分步骤失败，详情在日志） */
@Composable
fun FwFixNote(fixing: Boolean) {
    val r = FwCheck.lastFix ?: return
    if (fixing || r.ok) return
    Hint(if (r.uac) tr("没有获得管理员权限（UAC 被取消），防火墙规则没有改动") else tr("一键处理没有完全成功（每一步的结果已写进日志「网络」），可改用「打开「允许应用通过防火墙」」手动勾选 MicMask"), errC())
}

// ================================================================ B2 / B4：接收音量、延迟模式

@Composable
fun RxVolumeRow() {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("接收音量"), fontSize = S12, color = sub())
            Slider(value = DeskLink.rxVolDb, onValueChange = { DeskLink.changeRxVol(it) }, valueRange = -12f..12f, modifier = Modifier.weight(1f).padding(horizontal = 10.dp))
            Text("%+.1f dB".format(DeskLink.rxVolDb), fontSize = S12, color = sub(), fontFamily = FontFamily.Monospace)
            Link(tr("归零"), enabled = DeskLink.rxVolDb != 0f) { DeskLink.changeRxVol(0f) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Hint(if (DeskLink.rxMuted) tr("接收已静音（播放静音，连接不断）") else tr("调的是播放到「播放到」的声音（带限幅防爆音），电平表显示调整后的电平"), if (DeskLink.rxMuted) errC() else sub())
            androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
            Link(if (DeskLink.rxMuted) tr("取消静音") else tr("静音")) { DeskLink.toggleRxMute("接收卡") }
        }
    }
}

@Composable
fun LatencyModeRow() {
    WindowDropdownPreference(items = listOf(tr("延迟优先（Wi-Fi 下可能断流）"), tr("平衡（默认）"), tr("稳定优先（多 30–40 ms 缓冲）")), selectedIndex = DeskLink.latMode,
        title = tr("延迟模式"), summary = tr("调接收缓冲的下限与断流补偿，马上生效；网络差时选稳定优先"), onSelectedIndexChange = { DeskLink.changeLatMode(it) })
}

// ================================================================ B7：快捷键

object HkUi { var capture by mutableStateOf<Hotkeys.Action?>(null) }

fun hkLabel(a: Hotkeys.Action) = when (a) { Hotkeys.Action.RX_MUTE -> tr("切换接收静音"); Hotkeys.Action.TX_MUTE -> tr("切换发送静音"); Hotkeys.Action.PTT -> tr("按住说话") }

@Composable
fun HotkeySection() {
    Section(tr("快捷键（全局）")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Hint(tr("在任何程序里（含游戏）都能用；默认都不绑定。按住说话：绑定后平时发送静音，按住才发出声音。用的是系统热键（RegisterHotKey），不是键盘钩子。"))
            for (a in Hotkeys.Action.entries) {
                val c = Hotkeys.get(a)
                val f = Hotkeys.failed[a]
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(hkLabel(a), Modifier.width(140.dp), fontSize = S13)
                    Text(c?.let { Hotkeys.format(it) } ?: tr("未设置"), Modifier.weight(1f), fontSize = S13, fontFamily = FontFamily.Monospace,
                        color = if (f != null) errC() else if (c != null) pri() else sub())
                    Link(tr("设置…")) { HkUi.capture = a }
                    if (c != null) Link(tr("清除")) { Hotkeys.set(a, null) }
                }
                if (f != null) Hint(if (f == "dup") tr("和另一个快捷键重复了") else tr("注册失败：可能被其他程序占用，换一个组合"), errC())
            }
            if (!System.getProperty("os.name").startsWith("Windows")) Hint(tr("只在 Windows 上可用"))
        }
    }
}

@Composable
fun HotkeyCaptureDialog(a: Hotkeys.Action) {
    var hint by remember { mutableStateOf("") }
    DisposableEffect(a) {
        DlgKeys.capture = { ev ->
            if (ev.type == androidx.compose.ui.input.key.KeyEventType.KeyDown) {
                when (ev.key) {
                    androidx.compose.ui.input.key.Key.Escape -> HkUi.capture = null
                    androidx.compose.ui.input.key.Key.Backspace, androidx.compose.ui.input.key.Key.Delete -> { Hotkeys.set(a, null); HkUi.capture = null }
                    else -> {
                        val c = Hotkeys.fromAwt(ev.key.nativeKeyCode, ev.isCtrlPressed, ev.isAltPressed, ev.isShiftPressed, ev.isMetaPressed)
                        if (c != null) {
                            val dup = Hotkeys.Action.entries.firstOrNull { it != a && Hotkeys.get(it) == c }
                            if (dup != null) hint = tr("「{0}」已经用了 {1}", hkLabel(dup), Hotkeys.format(c))
                            else { Hotkeys.set(a, c); HkUi.capture = null }
                        }
                    }
                }
            }
            true
        }
        onDispose { DlgKeys.capture = null }
    }
    Overlay({ HkUi.capture = null }) {
        Text(tr("设置快捷键：{0}", hkLabel(a)), fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Text(tr("现在按下组合键…"), fontSize = S14, color = pri())
        Hint(tr("主键可用 A–Z、0–9、F1–F12；字母和数字要带 Ctrl / Alt / Shift / Win 之一，F 键可以单独用。Esc 取消，Backspace 清除。"))
        if (hint.isNotEmpty()) Hint(hint, errC())
        TextButton(tr("取消"), onClick = { HkUi.capture = null }, modifier = Modifier.fillMaxWidth())
    }
}

// ================================================================ C5 / A10 / C10 / E4：设置页的几项

@Composable
fun AppearanceRow() {
    WindowDropdownPreference(items = listOf(tr("跟随系统"), tr("浅色"), tr("深色")), selectedIndex = Ui.theme, title = tr("外观"),
        summary = tr("深色时 Windows 标题栏也跟着变深（Windows 10 1809 起）"), onSelectedIndexChange = { Ui.changeTheme(it) })
}

@Composable
fun TrayNotifyRow() {
    var on by remember { mutableStateOf(TrayNotify.enabled) }
    SwitchPreference(checked = on, onCheckedChange = { on = it; TrayNotify.enabled = it }, title = tr("在托盘时提醒断线"),
        summary = tr("窗口收在托盘时，手机断开接收、发送断开且不会自动重连、被其他设备接管、设备回退或切换时发系统通知（同类 1 分钟内只提醒一次）"))
}

@Composable
fun BackupRow() {
    var msg by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Link(tr("备份设置…")) {
                val f = chooseFile(true, "micmask-desktop-settings.properties") ?: return@Link
                scope.launch {
                    msg = withContext(Dispatchers.IO) { runCatching { SettingsBackup.write(f, Settings.snapshot()); tr("已备份到 {0}", f.absolutePath) }.getOrElse { tr("备份失败：{0}", it.message ?: "") } }
                    DeskLink.addLog("设置备份：$msg")
                }
            }
            Link(tr("从备份恢复…")) {
                val f = chooseFile(false, "") ?: return@Link
                scope.launch {
                    msg = withContext(Dispatchers.IO) {
                        runCatching {
                            val m = SettingsBackup.read(f)
                            for ((k, v) in m) if (k == SettingsBackup.SAVED) Settings.set(k, SettingsBackup.mergeSaved(Settings.get(k, "[]"), v)) else Settings.set(k, v)
                            SavedDevices.reload()
                            tr("已恢复 {0} 项设置；重启 MicMask 后全部生效（已保存设备的配对码不在备份里，同一台设备沿用本机已有的）", m.size)
                        }.getOrElse { tr("恢复失败：{0}", it.message ?: "") }
                    }
                    DeskLink.addLog("设置恢复：$msg")
                }
            }
        }
        Hint(tr("备份文件不含安装 ID、本机设备 ID 和任何配对码，可以放心存到网盘；换电脑后恢复，再重新输入一次配对码即可。"))
        if (msg.isNotEmpty()) Hint(msg)
    }
}

/** 文件选择（Swing，在界面线程上模态弹出）：save = 保存对话框；返回 null = 取消 */
fun chooseFile(save: Boolean, name: String, dirOnly: Boolean = false): java.io.File? = runCatching {
    runCatching { javax.swing.UIManager.setLookAndFeel(javax.swing.UIManager.getSystemLookAndFeelClassName()) }
    val fc = javax.swing.JFileChooser(DeskLog.exportDir())
    if (dirOnly) fc.fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY
    if (name.isNotEmpty()) fc.selectedFile = java.io.File(DeskLog.exportDir(), name)
    val r = if (save) fc.showSaveDialog(null) else if (dirOnly) fc.showDialog(null, tr("选择")) else fc.showOpenDialog(null)
    if (r == javax.swing.JFileChooser.APPROVE_OPTION) fc.selectedFile else null
}.getOrNull()

// ================================================================ C12 / D6：VB-CABLE 卡片补充

@Composable
fun CableDefaultWarn() {
    val defOut = AudioIO.outList.firstOrNull { it.mixer != null && it.isDefault }?.name
    val defIn = AudioIO.inList.firstOrNull { it.mixer != null && it.isDefault }?.name
    val outBad = defOut != null && AudioIO.isCableInput(defOut)
    val inBad = defIn != null && AudioIO.isCableOutput(defIn)
    if (!outBad && !inBad) return
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(YELLOW.copy(alpha = 0.12f)).padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (outBad) Text(tr("「CABLE Input」被设成了系统默认播放设备：电脑上所有声音都会进「麦克风」CABLE Output（扬声器反而没声音）。把默认播放设备改回扬声器 / 耳机。"), fontSize = S12, color = YELLOW)
        if (inBad) Text(tr("「CABLE Output」被设成了系统默认录音设备：没单独选麦克风的软件都会录到它。不需要的话把默认录音设备改回真麦克风。"), fontSize = S12, color = YELLOW)
        Row { Link(tr("打开声音设置")) { openSoundSettings() }; Link(tr("经典声音面板")) { runCatching { ProcessBuilder("control.exe", "mmsys.cpl").start() } } }
    }
}

object RebootUi { var confirm by mutableStateOf(false) }

@Composable
fun RebootDialog() {
    Overlay({ RebootUi.confirm = false }) {
        Text(tr("现在重启电脑？"), fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Hint(tr("VB-CABLE 要重启后才会出现。点「重启」后 10 秒内电脑重启，请先保存其它程序里的工作。"))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(tr("稍后"), onClick = { RebootUi.confirm = false }, modifier = Modifier.weight(1f))
            TextButton(tr("重启"), modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary(), onClick = { RebootUi.confirm = false; VbCable.reboot(DeskLink::addLog) })
        }
    }
}

// ================================================================ 协议修订 2（12-09，电脑端，未真机）：手机音色（E8）、多台同时接收（B9a）、立体声（B9b）

/** E8：已连接手机的音色（每台一行）。[keys] = 设备 ID；只显示 android 会话（DeskLink.onPeerCaps 只为它们建状态） */
@Composable
fun PhoneVoiceBlock(keys: List<String>) {
    val all = DeskLink.phoneVoices
    for (k in keys.distinct()) {
        val p = all[k] ?: continue
        when (p.level) {
            0 -> Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) { Hint(tr("手机音色 · {0}：这台手机的 MicMask 版本较旧，不支持在电脑上切换音色", p.name)) }
            1 -> Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) { Hint(tr("手机音色 · {0}：手机没有允许电脑切换音色：在手机「传音」→ 高级 打开「允许已配对设备切换本机音色」", p.name)) }
            else -> {
                val items = p.items
                val names = items.map { (if (it.flags and com.taocrypt.micmask.link.MmVoiceInfo.VF_BUILTIN != 0) "★ " else "") + it.label.ifEmpty { it.id } }
                val sum = listOfNotNull(
                    p.msg.ifEmpty { null } ?: (if (p.curLabel.isNotEmpty()) tr("当前：{0}", p.curLabel) else null),
                    if (p.state and com.taocrypt.micmask.link.MmVoiceInfo.ST_NODE != 0) tr("手机正在为你变声：换音色会重新加载模型，约几秒没有声音") else null,
                    if (p.state and com.taocrypt.micmask.link.MmVoiceInfo.ST_TRUNCATED != 0) tr("音色太多，列表只显示前一部分") else null,
                ).joinToString("\n")
                WindowDropdownPreference(items = names.ifEmpty { listOf(tr("正在取音色列表…")) }, selectedIndex = items.indexOfFirst { it.id == (p.pending.ifEmpty { p.cur }) }.coerceAtLeast(0),
                    title = tr("手机音色 · {0}", p.name), summary = sum, enabled = items.isNotEmpty() && p.pending.isEmpty() && p.confirm.isEmpty(),
                    onSelectedIndexChange = { i -> items.getOrNull(i)?.let { DeskLink.pickVoice(k, it.id) } })
                if (p.msgErr && p.msg.isNotEmpty()) Column(Modifier.padding(horizontal = 16.dp)) { Hint(p.msg, errC()) }
                if (p.confirm.isNotEmpty()) Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Hint(tr("手机正在为你变声，换音色会重新加载模型，约几秒没有声音。要切换到 {0} 吗？", items.firstOrNull { it.id == p.confirm }?.label ?: p.confirm), errC())
                    Row { Link(tr("继续切换")) { DeskLink.pickVoice(k, p.confirm, confirmed = true) }; Link(tr("取消")) { DeskLink.cancelVoiceConfirm(k) } }
                }
            }
        }
    }
}

/** B9a：「多台手机同时接收（混音）」开关 + 上限 + 已连手机列表（电平 · 静音 · 音量 · 断开 · 主手机） */
@Composable
fun MultiRxBlock() {
    SwitchPreference(checked = DeskLink.rxMulti, onCheckedChange = { DeskLink.changeRxMulti(it) }, title = tr("多台手机同时接收（混音）"),
        summary = tr("关：新连上的手机会接管旧的（原来的行为）。开：最多 {0} 台手机同时接收，声音混在一起送到「播放到」", DeskLink.rxMax))
    if (!DeskLink.rxMulti) return
    val maxes = (2..8).toList()
    WindowDropdownPreference(items = maxes.map { tr("{0} 台", it) }, selectedIndex = maxes.indexOf(DeskLink.rxMax).coerceAtLeast(0), title = tr("最多同时接收"),
        summary = tr("满了以后新来的手机会被拒绝（不踢已在用的），对方提示电脑已连满；下一条新连接起生效"), onSelectedIndexChange = { DeskLink.changeRxMax(maxes[it]) })
    Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (DeskLink.rxFullNote.isNotEmpty()) Hint(DeskLink.rxFullNote, errC())
        val rows = DeskLink.rxRows
        if (DeskLink.rxOn && rows.isEmpty()) Hint(tr("等待手机连接…"))
        for (r in rows) {
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(MiuixTheme.colorScheme.secondaryContainer).padding(horizontal = 10.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(r.name + (if (r.primary && DeskLink.inputKey == "phone") tr("（主手机：转发给发送目标）") else ""), fontSize = S13, modifier = Modifier.weight(1f))
                    Link(if (r.muted) tr("取消静音") else tr("静音")) { DeskLink.stripMute(r.key) }
                    Link(tr("断开")) { DeskLink.stripKick(r.key) }
                }
                LevelBar({ r.level }, tr("这台手机没有声音"), tr("电平"))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("音量"), fontSize = S12, color = sub())
                    Slider(value = r.gainDb, onValueChange = { DeskLink.stripGain(r.key, it) }, valueRange = -12f..12f, modifier = Modifier.weight(1f).padding(horizontal = 10.dp))
                    Text("%+.1f dB".format(r.gainDb), fontSize = S12, color = sub(), fontFamily = FontFamily.Monospace)
                }
                Hint(r.line)
                if (DeskLink.inputKey == "phone" && !r.primary) Link(tr("设为主手机")) { DeskLink.setPrimary(r.key) }
            }
        }
    }
}

/** B9b：接收「立体声播放」 */
@Composable
fun StereoRxRow() {
    SwitchPreference(checked = DeskLink.stereoRx, onCheckedChange = { DeskLink.changeStereoRx(it) }, title = tr("立体声播放"),
        summary = tr("对方真发立体声时（另一台电脑放音乐 / 直播，或手机打开了「立体声发送（实验）」）按左右声道播放；对方是旧版或单声道时没有差别"))
}

/** B9b：发送「立体声发送（音乐 / 直播）」与码率 */
@Composable
fun StereoTxRows(busy: Boolean) {
    SwitchPreference(checked = DeskLink.stereoTx, onCheckedChange = { DeskLink.changeStereoTx(it) }, title = tr("立体声发送（音乐 / 直播）"),
        summary = tr("立体声发送：只在输入是应用 / 系统声音这类双声道音源、且对方支持时生效；对方是旧版或手机时自动按单声道发。下次开始发送生效") +
            (if (DeskLink.stereoTx && !DeskLink.stereoCapable()) "\n" + tr("当前输入通道不是双声道音源（应用的声音 / 电脑播放的所有声音 / 虚拟声卡），会按单声道发") else "") +
            (if (DeskLink.stereoTx && DeskLink.codecMode == 2) "\n" + tr("PCM 立体声走 TCP，建议用 Opus") else ""))
    if (DeskLink.stereoTx) WindowDropdownPreference(items = DeskLink.STEREO_KBPS.map { if (it == 128) tr("{0} kbps（默认）", it) else tr("{0} kbps", it) },
        selectedIndex = DeskLink.STEREO_KBPS.indexOf(DeskLink.stereoKbps).coerceAtLeast(0), title = tr("立体声 Opus 码率"), enabled = !busy,
        summary = tr("下次连接生效"), onSelectedIndexChange = { DeskLink.changeStereoKbps(DeskLink.STEREO_KBPS[it]) })
}

// ================================================================ 12-17：一键下载 adb（Platform-Tools，未真机）

/** 「打开官方下载页」旁边的「一键下载」（已下载时写「重新下载」） */
@Composable
fun AdbDlLink() {
    val running = AdbDownload.phase == AdbDownload.Phase.RUNNING
    Link(if (running) tr("正在下载 adb…") else if (AdbDownload.installedText != null) tr("重新下载 adb") else tr("一键下载 adb")) { AdbDownload.request() }
}

/** 确认 → 进度（可取消）→ 结果（失败保留「打开官方下载页」） */
@Composable
fun AdbDlDialog() {
    val ph = AdbDownload.phase
    Overlay({ AdbDownload.close() }) {
        Text(tr("下载 adb（Android SDK Platform-Tools）"), fontSize = 17.sp, fontWeight = FontWeight.Bold)
        when (ph) {
            AdbDownload.Phase.IDLE -> {
                Hint(tr("将从 Google 官方地址下载 Android SDK Platform-Tools（约 7 MB），只取出 adb.exe、AdbWinApi.dll、AdbWinUsbApi.dll，放到：{0}", AdbDownload.dir.path))
                Hint(tr("下载地址：{0}", AdbDownload.URL))
                Hint(tr("MicMask 安装包不附带 adb。下载并使用即表示你同意 Android SDK Platform-Tools 的许可条款。"))
                Row {
                    Link(tr("查看条款")) { openUrl(AdbDownload.TERMS_URL) }
                    Link(tr("打开 Platform-Tools 官方下载页")) { openUrl(DeskAdb.PLATFORM_TOOLS_URL) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TextButton(tr("取消"), onClick = { AdbDownload.close() }, modifier = Modifier.weight(1f))
                    TextButton(tr("同意并下载"), modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary(), onClick = { AdbDownload.start() })
                }
            }
            AdbDownload.Phase.RUNNING -> {
                Hint(AdbDownload.message)
                val f = if (AdbDownload.total > 0) (AdbDownload.got.toFloat() / AdbDownload.total).coerceIn(0f, 1f) else 0f
                Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(sub().copy(alpha = 0.2f))) {
                    Box(Modifier.fillMaxWidth(f).height(6.dp).clip(RoundedCornerShape(3.dp)).background(pri()))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TextButton(tr("后台下载"), onClick = { AdbDownload.close() }, modifier = Modifier.weight(1f))
                    TextButton(tr("取消下载"), modifier = Modifier.weight(1f), onClick = { AdbDownload.cancel() })
                }
            }
            AdbDownload.Phase.DONE -> {
                Hint(AdbDownload.message)
                Hint(tr("位置：{0}", AdbDownload.dir.path))
                TextButton(tr("关闭"), onClick = { AdbDownload.close() }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
            }
            AdbDownload.Phase.FAILED -> {
                Hint(AdbDownload.message, errC())
                Hint(tr("也可以打开官方页面手动下载，解压后在设置里填 adb 路径。"))
                Link(tr("打开 Platform-Tools 官方下载页")) { openUrl(DeskAdb.PLATFORM_TOOLS_URL) }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TextButton(tr("关闭"), onClick = { AdbDownload.close() }, modifier = Modifier.weight(1f))
                    TextButton(tr("重试"), modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary(), onClick = { AdbDownload.start() })
                }
            }
        }
    }
}

/** 设置页「adb 路径」下：已下载时显示版本与「重新下载 / 删除」 */
@Composable
fun AdbDlSettingsRow() {
    androidx.compose.runtime.LaunchedEffect(Unit) { withContext(Dispatchers.IO) { AdbDownload.refreshInstalled() } }
    val scope = rememberCoroutineScope()
    var deleting by remember { mutableStateOf(false) }
    val txt = AdbDownload.installedText
    if (txt != null) {
        Hint(tr("已下载：{0}（{1}）", txt, AdbDownload.dir.path))
        Row {
            AdbDlLink()
            Link(if (deleting) tr("正在删除…") else tr("删除已下载的 adb"), enabled = !deleting && AdbDownload.phase != AdbDownload.Phase.RUNNING) {
                deleting = true
                scope.launch { withContext(Dispatchers.IO) { AdbDownload.delete() }; deleting = false }
            }
        }
    }
}
