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
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.foundation.relocation.bringIntoViewRequester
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
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.preference.WindowDropdownPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/*
 * 12-09 电脑端优化第二批（未真机）的界面部分：顶部链路状态条（C3）、首次使用引导（C10）、检查连接（A8 / E2）、防火墙提示（A6）、
 * 接收音量与延迟模式（B2 / B4）、快捷键（B7）、外观（C5）、设置备份与恢复（E4）、VB-CABLE 默认设备提示与重启（C12 / D6）。
 */

private val YELLOW = Color(0xFFE08A00)
private val GREEN = Color(0xFF2EB84F)

// ================================================================ C3：顶部「当前链路」状态条

/** 卡片跳转（点状态条某一段 → 滚到对应卡片） */
object CardJump {
    var target by mutableStateOf("")
}

/**
 * 12-19（用户定）：状态条跳转目标。[CardJump.target] == [id] 时滚进视野，并在这一项上闪烁高亮 3 次（约 1.2 秒）。
 * 可以包整张卡（tx / rx / targets / graph / cable），也可以只包卡里的一项（tx.input / rx.switch / rx.out）。
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun JumpTarget(id: String, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val req = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
    val flash = remember { androidx.compose.animation.core.Animatable(0f) }
    val scope = rememberCoroutineScope()
    val c = pri()
    androidx.compose.runtime.LaunchedEffect(CardJump.target) {
        if (CardJump.target == id) {
            kotlinx.coroutines.delay(50); req.bringIntoView()
            // 闪烁放到独立协程：下面清空 target 会让这个 LaunchedEffect 重启，不能把动画打断
            scope.launch {
                repeat(3) {
                    flash.animateTo(0.28f, androidx.compose.animation.core.tween(160))
                    flash.animateTo(0f, androidx.compose.animation.core.tween(240))
                }
            }
            CardJump.target = ""
        }
    }
    Box(modifier.fillMaxWidth().bringIntoViewRequester(req).drawWithContent {
        drawContent()
        val a = flash.value
        if (a > 0f) drawRoundRect(c.copy(alpha = a), cornerRadius = androidx.compose.ui.geometry.CornerRadius(12.dp.toPx()))
    }) { content() }
}

@Composable
private fun Seg(text: String, color: Color, onClick: () -> Unit) {
    Row(Modifier.clip(RoundedCornerShape(8.dp)).background(color.copy(alpha = 0.12f)).clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(RoundedCornerShape(4.dp)).background(color))
        Text(text, Modifier.padding(start = 6.dp), fontSize = S12, maxLines = 1)
    }
}

@Composable
private fun Arrow(text: String) { Text(" ─$text▶ ", fontSize = S12, color = sub(), maxLines = 1) }

/**
 * 只读的整条链路：对方 ─接收▶ 播放到 ─(变声软件)▶ 输入通道 ─发送▶ 对方。每段绿 / 黄 / 灰 / 红，点一段滚到对应项并闪烁高亮（12-19）。
 * 不是可编辑的拓扑图（用户否掉过）；详细接线看「声音设备参考图」。
 */
@Composable
fun LinkStrip() {
    val grey = sub()
    val rxC = when { DeskLink.rxOn && DeskLink.rxMuted -> errC(); DeskLink.rxOn && DeskLink.rxPeer != null -> GREEN; DeskLink.rxOn -> YELLOW; DeskLink.rxError.isNotEmpty() -> errC(); else -> grey }
    val txC = when { DeskLink.txOn && DeskLink.txSilent() -> errC(); DeskLink.txPhase == DeskLink.TxPhase.ON -> GREEN; DeskLink.txPhase == DeskLink.TxPhase.CONNECTING -> YELLOW; DeskLink.txError.isNotEmpty() -> errC(); else -> grey }
    val outs = AudioIO.outList
    val play = DeskLink.resolveOutput(outs.ifEmpty { listOf(AudioIO.Dev("", null, isDefault = true)) })?.name.orEmpty().ifEmpty { tr("系统默认播放设备") }
    val peerRx = DeskLink.rxPeer?.substringBefore('（') ?: if (DeskLink.rxOn) tr("等待连接") else tr("接收关")
    val peerTx = when (DeskLink.txPhase) { DeskLink.TxPhase.IDLE -> tr("发送关"); else -> DeskLink.txTarget }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).clip(RoundedCornerShape(10.dp)).background(MiuixTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f))
        .padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Seg(peerRx, rxC) { CardJump.target = "rx.switch" }
        Arrow(if (DeskLink.rxMuted) tr("接收（静音）") else tr("接收"))
        Seg(tr("播放到 {0}", play.take(28)), rxC) { CardJump.target = "rx.out" }
        if (DeskLink.inputIsProcessed()) { Arrow(""); Seg(tr("变声软件"), if (DeskLink.txOn) txC else grey) { CardJump.target = "graph" } }
        Arrow("")
        Seg(tr("输入 {0}", DeskLink.inputLabel(DeskLink.inputKey).take(28)), if (DeskLink.txOn) txC else grey) { CardJump.target = "tx.input" }
        Arrow(if (DeskLink.txSilent() && DeskLink.txOn) (if (Hotkeys.pttActive) tr("发送（按住说话）") else tr("发送（静音）")) else tr("发送"))
        Seg(peerTx, txC) { CardJump.target = if (DeskLink.txPhase == DeskLink.TxPhase.IDLE) "targets" else "tx" }
    }
}

// ================================================================ C10：首次使用引导

object Guide {
    var open by mutableStateOf(!Settings.getBool("guide_done", false))
    var step by mutableStateOf("")
    /** 撤销用的原值：输入通道 / 播放到 / 接收开关 / 请手机代为变声。12-18：连续点几个场景时保留**第一次**点之前的原值（以前每点一次就覆盖，撤销只退回上一个场景） */
    private data class Snap(val input: String, val out: String, val rx: Boolean, val vcReq: Boolean)
    private var undo: Snap? = null
    var canUndo by mutableStateOf(false); private set

    fun close() { open = false; step = ""; canUndo = false; undo = null; Settings.setBool("guide_done", true) }
    fun reopen() { open = true; step = ""; canUndo = false; undo = null }

    /** 只在用户点了某个场景后才改设置；改之前记下原值，可撤销 */
    fun apply(n: Int) {
        if (undo == null) undo = Snap(DeskLink.inputKey, DeskLink.outName, DeskLink.rxOn, DeskLink.vcReq)
        val cable = AudioIO.outList.firstOrNull { it.mixer != null && AudioIO.isCableInput(it.name) }
        val noCable = if (cable == null) "\n" + tr("还没装 VB-CABLE：先在右边「虚拟麦克风（VB-CABLE）」里一键安装（装完重启电脑）。") else ""
        var vcOff = ""
        when (n) {
            0 -> {
                if (!DeskLink.rxOn && cable != null) DeskLink.setOutput(cable.name)
                if (!DeskLink.rxOn) DeskLink.startReceive()
                // 12-18 selfloop：这个场景只用「接收」；「请手机代为变声」开着会让手机把发回去的声音变声后再传回电脑（播放的就不是原声），关掉（可撤销）
                if (DeskLink.vcReq) {
                    DeskLink.changeVcReq(false)
                    vcOff = "\n" + tr("已关闭「请手机代为变声」：这个场景用不到它；开着时手机会把电脑发回去的声音变声后再传回，电脑播放的就成了变声结果。需要时可在左边「发送」里重新打开，或点「撤销」。")
                }
                step = tr("已打开「接收」，播放到 CABLE Input。下一步：手机 MicMask「传音 › 发送」选这台电脑（或扫右边的二维码）输入配对码；聊天 / 游戏里把麦克风选成「CABLE Output」。") + vcOff + noCable
            }
            1 -> {
                if (!DeskLink.txOn) DeskLink.setInput(if (NativeAudio.ready && NativeAudio.processLoopbackSupported) "sysmix" else "default")
                step = tr("输入通道已设为电脑播放的声音。下一步：手机打开「传音 › 接收」，在下面「设备」里点那台手机连接；只发某个程序（变声软件）的声音就把输入通道改成「应用：…」。")
            }
            else -> {
                if (!DeskLink.rxOn && cable != null) DeskLink.setOutput(cable.name)
                if (!DeskLink.rxOn) DeskLink.startReceive()
                step = tr("已打开「接收」，播放到 CABLE Input。下一步：变声软件输入选「CABLE Output」、输出选扬声器 / 耳机；让它开始出声后，左边输入通道选「应用：变声软件」；再在「设备」里点同一台手机发送。") + noCable
            }
        }
        canUndo = true
        DeskLink.addLog("使用引导：选了场景 ${n + 1}${if (vcOff.isNotEmpty()) "（关闭了「请手机代为变声」）" else ""}")
    }

    fun undoLast() {
        val u = undo ?: return
        // 先恢复代为变声开关（打开它会自动开接收、并在输入是手机麦克风时改输入通道），再恢复接收 / 输入通道 / 播放到
        if (u.vcReq != DeskLink.vcReq) DeskLink.changeVcReq(u.vcReq)
        if (!u.rx && DeskLink.rxOn) DeskLink.stopReceive()
        if (!DeskLink.txOn) DeskLink.setInput(u.input)
        if (!DeskLink.rxOn) DeskLink.setOutput(u.out)
        undo = null; canUndo = false; step = ""
        DeskLink.addLog("使用引导：已撤销")
    }
}

@Composable
fun GuideCard() {
    if (!Guide.open) return
    Section(tr("开始使用：选一个场景")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Hint(tr("点一个最接近你用法的场景，MicMask 帮你设好输入通道 / 播放到 / 接收，并告诉你下一步；可以撤销。"))
            val items = listOf(
                tr("手机当电脑麦克风") to tr("手机说话 → 电脑「接收」→ CABLE Input → 聊天 / 游戏里选麦克风 CABLE Output"),
                tr("电脑声音 / 变声软件发到手机") to tr("电脑播放的声音或某个程序的声音 → 「发送」→ 手机注入目标应用"),
                tr("手机麦 → 电脑变声软件 → 回手机") to tr("手机原声到电脑，经电脑上的 RVC 等处理后再发回同一台手机"),
            )
            // 宽窗口三张并排（不把收发卡片挤到下面太远），窄窗口竖排
            androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
                val wide = maxWidth >= 700.dp
                @Composable fun card(i: Int, t: String, d: String, m: Modifier) =
                    Column(m.clip(RoundedCornerShape(10.dp)).background(pri().copy(alpha = 0.08f)).clickable { Guide.apply(i) }.padding(horizontal = 12.dp, vertical = 9.dp)) {
                        Text(t, fontSize = S14, fontWeight = FontWeight.SemiBold, color = pri())
                        Hint(d)
                    }
                if (wide) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { items.forEachIndexed { i, (t, d) -> card(i, t, d, Modifier.weight(1f)) } }
                else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { items.forEachIndexed { i, (t, d) -> card(i, t, d, Modifier.fillMaxWidth()) } }
            }
            if (Guide.step.isNotEmpty()) Text(Guide.step, fontSize = S13, color = MiuixTheme.colorScheme.onSurface)
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (Guide.canUndo) Link(tr("撤销")) { Guide.undoLast() }
                Link(tr("使用说明")) { Ui.openManual() }
                androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
                Link(tr("不再显示（设置里可重新打开）")) { Guide.close() }
            }
        }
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
                            "cable" -> Link(tr("去安装 VB-CABLE")) { ConnCheck.open = false; Ui.page = 0; CardJump.target = "cable" }
                            "latency" -> Link(tr("改延迟模式")) { ConnCheck.open = false; Ui.page = 0; CardJump.target = "rx" }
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
    // 12-19（用户定）：备份、恢复改成整行可点的条目（同手机样式）；说明写在各自的副标题里
    ArrowPreference(title = tr("备份设置"), summary = tr("导出到一个文件，可以存到网盘；不含安装 ID、本机设备 ID 和配对码（配对码用 Windows DPAPI 加密只存在本机）"), onClick = {
        val f = chooseFile(true, "micmask-desktop-settings.properties")
        if (f != null) scope.launch {
            msg = withContext(Dispatchers.IO) { runCatching { SettingsBackup.write(f, Settings.snapshot()); tr("已备份到 {0}", f.absolutePath) }.getOrElse { tr("备份失败：{0}", it.message ?: "") } }
            DeskLink.addLog("设置备份：$msg")
        }
    })
    ArrowPreference(title = tr("从备份恢复"), summary = tr("换电脑或重装后用；恢复后重启 MicMask 生效，配对码再输入一次即可。卸载时默认保留设置，原地重装不用恢复"), onClick = {
        val f = chooseFile(false, "")
        if (f != null) scope.launch {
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
    })
    if (msg.isNotEmpty()) Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) { Hint(msg) }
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

/** 设置页「adb 路径」下：已下载时显示版本（「重新下载 / 删除」在上面一行，见 [AdbDlActions]） */
@Composable
fun AdbDlSettingsRow() {
    androidx.compose.runtime.LaunchedEffect(Unit) { withContext(Dispatchers.IO) { AdbDownload.refreshInstalled() } }
    val txt = AdbDownload.installedText
    if (txt != null) Hint(tr("已下载：{0}（{1}）", txt, AdbDownload.dir.path))
}

/** 12-19（用户定）：已下载时「重新下载 adb」「删除已下载的 adb」接在「保存 adb 路径」「打开 Platform-Tools 官方下载页」右边，同一行 */
@Composable
fun AdbDlActions() {
    if (AdbDownload.installedText == null) return
    val scope = rememberCoroutineScope()
    var deleting by remember { mutableStateOf(false) }
    AdbDlLink()
    Link(if (deleting) tr("正在删除…") else tr("删除已下载的 adb"), enabled = !deleting && AdbDownload.phase != AdbDownload.Phase.RUNNING) {
        deleting = true
        scope.launch { withContext(Dispatchers.IO) { AdbDownload.delete() }; deleting = false }
    }
}
