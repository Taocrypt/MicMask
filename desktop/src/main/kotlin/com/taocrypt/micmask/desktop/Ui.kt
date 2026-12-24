package com.taocrypt.micmask.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.taocrypt.micmask.link.MmLink
import kotlinx.coroutines.Dispatchers
import androidx.compose.runtime.produceState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Info
import top.yukonga.miuix.kmp.icon.extended.Link
import top.yukonga.miuix.kmp.icon.extended.Notes
import top.yukonga.miuix.kmp.icon.extended.Settings
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.preference.WindowDropdownPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/*
 * 电脑版界面（桌面布局）：左侧导航（传音 / 设置 / 关于 / 日志）+ 主区；传音页宽屏两栏（左发送、右接收），窄时自动上下排。
 * 所有界面文字走 tr()（中文即 key，英文表 resources/i18n/en-desktop.json）；日志不翻译。
 */

/** 弹框状态 */
/** 导出日志对话框（托盘菜单也会打开它：先显示窗口） */
object ExportUi {
    var open by mutableStateOf(false)
    var lastMsg by mutableStateOf("")
    /** 长按直接导出进行中（防连按） */
    var quick by mutableStateOf(false)
    fun request() { Ui.show(); open = true }
}

private object Dlg {
    var codePeer by mutableStateOf<PeerDevice?>(null)
    var codeSaved by mutableStateOf<SavedDev?>(null)
    var rename by mutableStateOf<SavedDev?>(null)
    var linkCode by mutableStateOf<LinkUri.Link?>(null)
    /** 删除已保存设备前确认（C9） */
    var delete by mutableStateOf<SavedDev?>(null)
    /** 本次启动待弹的公告（拉到配置后快照一次） */
    var noticeQueue by mutableStateOf<List<DeskBeacon.Notice>>(emptyList())
    var noticesQueued = false
}

@Composable internal fun sub() = MiuixTheme.colorScheme.onSurfaceVariantSummary
@Composable internal fun pri() = MiuixTheme.colorScheme.primary
@Composable internal fun errC() = MiuixTheme.colorScheme.error

internal val S12 = 12.sp
internal val S13 = 13.sp
internal val S14 = 14.sp

@Composable
fun Root() {
    Box(Modifier.fillMaxSize().background(MiuixTheme.colorScheme.surface)) {
        Row(Modifier.fillMaxSize()) {
            NavRail()
            Box(Modifier.weight(1f).fillMaxHeight()) {
                when (Ui.page) { 1 -> SettingsPage(); 2 -> AboutPage(); 3 -> LogPage(); else -> LinkPage() }
            }
        }
        if (Dlg.codePeer != null || Dlg.codeSaved != null) CodeDialog()
        Dlg.rename?.let { RenameDialog(it) }
        Dlg.linkCode?.let { LinkCodeDialog(it) }
        Dlg.delete?.let { DeleteDialog(it) }
        if (Ui.closePrompt) ClosePrompt()
        if (ConnCheck.open) CheckDialog()
        if (ExportUi.open) ExportDialog()
        HkUi.capture?.let { HotkeyCaptureDialog(it) }
        if (RebootUi.confirm) RebootDialog()
        if (AdbDownload.open) AdbDlDialog()
        if (FeedbackUi.open) FeedbackDialog()
        // 弹窗排队：同意框 / 公告 / 其它对话框优先，更新弹窗等它们关掉；正在下载安装时更新弹窗在最上，公告先不弹
        val otherDlg = Dlg.codePeer != null || Dlg.codeSaved != null || Dlg.rename != null || Dlg.linkCode != null || Dlg.delete != null || Ui.closePrompt || ExportUi.open ||
            ConnCheck.open || HkUi.capture != null || RebootUi.confirm || AdbDownload.open || FeedbackUi.open
        val beacon = BeaconOverlays(hold = (AutoUpdate.installing && AutoUpdate.prompt != null) || AutoUpdate.forced != null)
        UpdateOverlay(blocked = beacon || otherDlg)
        // 12-17 强制更新：不可关闭，盖在所有弹框之上；传音中也弹（不自动断开）
        AutoUpdate.forced?.let { ForceUpdateDialog(it) }
    }
}

// ---------------------------------------------------------------- 导航

@Composable
private fun NavRail() {
    Column(Modifier.width(188.dp).fillMaxHeight().background(MiuixTheme.colorScheme.surfaceContainer).padding(horizontal = 10.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.padding(start = 8.dp, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            appIcon?.let { Icon(it, null, Modifier.size(28.dp), tint = Color.Unspecified) }
            Column(Modifier.padding(start = 10.dp)) {
                Text("MicMask", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                Text(tr("电脑版 {0}", BuildInfo.VERSION), fontSize = 11.sp, color = sub())
            }
        }
        NavItem(0, MiuixIcons.Link, tr("传音"))
        NavItem(1, MiuixIcons.Settings, tr("设置"))
        NavItem(2, MiuixIcons.Info, tr("关于"))
        NavItem(3, MiuixIcons.Notes, tr("日志"))
        Spacer(Modifier.weight(1f))
        // 底部：当前收发状态
        val st = listOfNotNull(
            if (DeskLink.rxOn) (if (DeskLink.rxPeer != null) tr("● 接收中") else tr("○ 等待手机连接")) else null,
            when (DeskLink.txPhase) { DeskLink.TxPhase.ON -> tr("● 发送中 → {0}", DeskLink.txTarget); DeskLink.TxPhase.CONNECTING -> tr("… 正在连接"); else -> null },
        )
        Text(if (st.isEmpty()) tr("空闲") else st.joinToString("\n"), fontSize = S12, color = sub(), modifier = Modifier.padding(start = 8.dp))
        if (DeskLink.rxMuted || DeskLink.txMuted) Text(listOfNotNull(if (DeskLink.rxMuted) tr("接收已静音") else null, if (DeskLink.txMuted) tr("发送已静音") else null).joinToString("\n"),
            fontSize = S12, color = errC(), modifier = Modifier.padding(start = 8.dp))
    }
}

@Composable
private fun NavItem(idx: Int, icon: ImageVector, label: String) {
    val sel = Ui.page == idx
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (sel) pri().copy(alpha = 0.12f) else Color.Transparent)
        .clickable { Ui.page = idx }.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, label, Modifier.size(20.dp), tint = if (sel) pri() else MiuixTheme.colorScheme.onSurface)
        Text(label, Modifier.padding(start = 12.dp), fontSize = S14, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal, color = if (sel) pri() else MiuixTheme.colorScheme.onSurface)
        // 「关于」红点：发现了新版本（被跳过的除外）
        if (idx == 2 && AutoUpdate.badge) Box(Modifier.padding(start = 6.dp).size(8.dp).clip(RoundedCornerShape(4.dp)).background(errC()))
    }
}

@Composable
private fun Page(title: String, subtitle: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column {
            Text(title, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            if (subtitle != null) Text(subtitle, fontSize = S13, color = sub())
        }
        content()
    }
}

@Composable
internal fun Section(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, fontSize = S13, fontWeight = FontWeight.SemiBold, color = sub(), modifier = Modifier.padding(start = 4.dp))
        Card(Modifier.fillMaxWidth()) { content() }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Link(text: String, enabled: Boolean = true, onLongClick: (() -> Unit)? = null, onClick: () -> Unit) {
    val m = Modifier.clip(RoundedCornerShape(6.dp)).let { if (onLongClick == null) it.clickable(enabled = enabled, onClick = onClick) else it.combinedClickable(enabled = enabled, onLongClick = onLongClick, onClick = onClick) }
    Text(text, fontSize = S13, color = if (enabled) pri() else MiuixTheme.colorScheme.disabledOnSurface,
        modifier = m.padding(horizontal = 6.dp, vertical = 4.dp))
}

@Composable
internal fun Hint(text: String, color: Color = sub()) { Text(text, fontSize = S12, color = color) }

@Composable
internal fun Notice(text: String, onClose: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(errC().copy(alpha = 0.10f)).padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), fontSize = S13, color = errC())
        Link(tr("知道了"), onClick = onClose)
    }
}

/** 电平条：每 100 ms 读一次音源电平（不在音频线程里写 Compose 状态） */
@Composable
internal fun LevelBar(src: () -> AudioIO.Level?, silentHint: String, label: String = tr("输入电平")) {
    var lv by remember { mutableFloatStateOf(0f) }
    var db by remember { mutableFloatStateOf(-120f) }
    var silent by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        var since = System.currentTimeMillis()
        while (true) {
            delay(100)
            if (!Ui.windowShown) { awaitWindowShown(); since = System.currentTimeMillis() }
            val l = src()
            if (l == null) { lv = 0f; db = -120f; silent = false; since = System.currentTimeMillis(); continue }
            lv = lv * 0.6f + l.peak * 0.4f; db = l.peakDb
            val last = maxOf(l.lastSignalMs, since)
            silent = System.currentTimeMillis() - last > 3000
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, fontSize = S12, color = sub())
            Box(Modifier.padding(horizontal = 10.dp).weight(1f).height(8.dp).clip(RoundedCornerShape(4.dp)).background(MiuixTheme.colorScheme.secondaryContainer)) {
                Box(Modifier.fillMaxWidth(lv.coerceIn(0f, 1f)).height(8.dp).background(if (db > -1f) errC() else pri()))
            }
            Text(if (db <= -119f) "−∞ dBFS" else "%.0f dBFS".format(db), fontSize = S12, color = sub(), fontFamily = FontFamily.Monospace)
        }
        if (silent && src() != null) Hint(silentHint, errC())
    }
}

// ================================================================ 传音页

@Composable
fun LinkPage() {
    // 声卡枚举（javax.sound + 注册表）不在界面线程做：用户机器上它和其它启动工作叠在一起时首帧被拖到 20 s
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { AudioIO.refresh() } }
    Page(tr("传音"), tr("电脑和手机 MicMask 互传声音：左边把电脑的声音发到手机，右边把手机的声音收进电脑")) {
        NoticeBanners()
        // C3（12-09 第二批）：整条链路一眼看清；点一段滚到对应卡片
        LinkStrip()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Link(tr("检查连接")) { ConnCheck.show(DeskLink.txErrHost); ConnCheck.start() }
            if (!Guide.open) Link(tr("使用引导")) { Guide.reopen() }
        }
        GuideCard()
        if (DeskLink.devNotice.isNotEmpty()) Notice(DeskLink.devNotice) { DeskLink.devNotice = "" }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // 12-17 第二轮（用户截图：全屏时左栏比右栏短，参考图上方左侧空一大块）：宽屏双栏改为瀑布式 —— 两栏各自往下排、不按行对齐，
            // 「耳返」「虚拟麦克风（VB-CABLE）」两张卡放到哪一栏按实测高度选，使两栏高度差最小；参考图仍整宽，放在两栏下面
            if (maxWidth >= 760.dp) MasonryCards(listOf(
                MasonryCard(0) { Jump("tx") { SendCard() } }, MasonryCard(0) { Jump("targets") { TargetsCard() } },
                MasonryCard(1) { Jump("rx") { ReceiveCard() } }, MasonryCard(-1) { MonitorCard() }, MasonryCard(-1) { Jump("cable") { CableCard() } },
                // 12-19（用户定）：参考图也进瀑布式，按高度补到短的那栏（原来整宽放在两栏下面，短栏下方留空）
                MasonryCard(-1) { Jump("graph") { DeviceGraphCard() } },
            ))
            else Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { Jump("tx") { SendCard() }; Jump("targets") { TargetsCard() }; Jump("rx") { ReceiveCard() }; MonitorCard(); Jump("cable") { CableCard() }; Jump("graph") { DeviceGraphCard() } }
        }
        SlotCard("home_bottom")
    }
}

/** 瀑布式双栏里的一张卡：col = 0 固定左栏、1 固定右栏、-1 按高度选（见 [Masonry.assign]） */
internal class MasonryCard(val col: Int, val content: @Composable () -> Unit)

/** 瀑布式双栏的分栏算法（纯函数，自测覆盖）与最近一次排版结果（自测 / 截图核对用） */
internal object Masonry {
    /** 最近一次排版：左栏高、右栏高（px）、每张卡在哪一栏 */
    @Volatile var last: Triple<Int, Int, List<Int>>? = null

    /**
     * 给每张卡选栏：固定的照放，可选的（col = -1）枚举放左 / 右，取两栏高度差最小的；差一样时取「可选卡尽量放右栏」（原来的排法）。
     * 每栏内卡片保持原顺序。[heights] 已含卡间距。返回每张卡的栏号。
     */
    fun assign(cols: List<Int>, heights: List<Int>, prev: List<Int>? = null, keepPx: Int = 0): List<Int> {
        val flex = cols.indices.filter { cols[it] < 0 }
        var best: List<Int>? = null; var bestDiff = Int.MAX_VALUE; var bestLeft = Int.MAX_VALUE
        for (mask in 0 until (1 shl flex.size)) {
            val c = cols.toMutableList()
            flex.forEachIndexed { k, i -> c[i] = if (mask and (1 shl k) != 0) 0 else 1 }
            val l = heights.indices.filter { c[it] == 0 }.sumOf { heights[it] }
            val r = heights.indices.filter { c[it] == 1 }.sumOf { heights[it] }
            val d = kotlin.math.abs(l - r); val nl = Integer.bitCount(mask)
            if (d < bestDiff || (d == bestDiff && nl < bestLeft)) { best = c; bestDiff = d; bestLeft = nl }
        }
        val b = best ?: cols.map { if (it < 0) 1 else it }
        // 防抖：卡片内容变化（展开 / 收起、状态文字换行）时，新排法只比现排法好不到 [keepPx] 就不换栏，免得卡片来回跳
        if (prev != null && prev.size == cols.size && prev.indices.all { cols[it] < 0 || prev[it] == cols[it] } && prev != b) {
            val l = heights.indices.filter { prev[it] == 0 }.sumOf { heights[it] }; val r = heights.indices.filter { prev[it] == 1 }.sumOf { heights[it] }
            if (kotlin.math.abs(l - r) - bestDiff < keepPx) return prev
        }
        return b
    }
}

/** 宽屏双栏（瀑布式）：每张卡按栏宽量一次，选栏后两栏各自从上往下排（栏间 16dp、卡间 12dp），总高 = 较高那栏 */
@Composable
private fun MasonryCards(cards: List<MasonryCard>) {
    val prev = remember { arrayOfNulls<List<Int>>(1) }
    androidx.compose.ui.layout.Layout(content = { cards.forEach { c -> Box { c.content() } } }, modifier = Modifier.fillMaxWidth()) { ms, cons ->
        val gapX = 16.dp.roundToPx(); val gapY = 12.dp.roundToPx()
        val colW = ((cons.maxWidth - gapX) / 2).coerceAtLeast(0)
        val ps = ms.map { it.measure(androidx.compose.ui.unit.Constraints(minWidth = colW, maxWidth = colW)) }
        // 高度为 0 的卡（不显示）不占间距
        val hs = ps.map { if (it.height > 0) it.height + gapY else 0 }
        val col = Masonry.assign(cards.map { it.col }, hs, prev[0], 48.dp.roundToPx()).also { prev[0] = it }
        var yl = 0; var yr = 0
        val pos = ps.indices.map { i -> if (col[i] == 0) (0 to yl).also { yl += hs[i] } else (colW + gapX to yr).also { yr += hs[i] } }
        val h = (maxOf(yl, yr) - gapY).coerceAtLeast(0)
        Masonry.last = Triple((yl - gapY).coerceAtLeast(0), (yr - gapY).coerceAtLeast(0), col)
        layout(cons.maxWidth, h) { ps.forEachIndexed { i, p -> p.place(pos[i].first, pos[i].second) } }
    }
}

/** C3：状态条点到这一段时把卡片滚进视野（12-19 起同时闪烁高亮，见 [JumpTarget]） */
@Composable
private fun Jump(id: String, content: @Composable () -> Unit) = JumpTarget(id, content = content)

/** 输入通道列表：手机麦克风、系统默认、电脑麦克风、耳机麦克风 + 所有录音设备（全名 + 类型 + 默认标记） */
private fun inputChoices(ins: List<AudioIO.Dev>, apps: List<NativeAudio.AppSession>): List<Pair<String, String>> {
    val r = ArrayList<Pair<String, String>>()
    r += "phone" to tr("手机麦克风（来自配对手机，= 接收到的声音）")
    r += "default" to AudioIO.label(null, ins, true)
    r += "pcmic" to (DeskLink.resolveInput("pcmic", ins)?.let { tr("电脑麦克风 · {0}", it.name) } ?: tr("电脑麦克风（未检测到）"))
    r += "headset" to (DeskLink.resolveInput("headset", ins)?.let { tr("耳机麦克风 · {0}", it.name) } ?: tr("耳机麦克风（未检测到）"))
    for (d in ins.filter { it.mixer != null }) r += ("dev:" + d.name) to AudioIO.label(d, ins, true)
    if (NativeAudio.ready && NativeAudio.processLoopbackSupported) {
        r += "sysmix" to tr("电脑播放的所有声音（除 MicMask，不用 VB-CABLE）")
        for (a in apps.distinctBy { it.exe.lowercase() }) r += ("app:" + a.exe) to tr("应用：{0}", a.title) + (if (a.active) tr("（正在出声）") else "")
    }
    val k = DeskLink.inputKey
    if (k.startsWith("dev:") && r.none { it.first == k }) r += k to tr("{0}（已拔出）", k.removePrefix("dev:"))
    if (k.startsWith("app:") && r.none { it.first == k }) r += k to tr("应用：{0}（现在没在出声）", NativeAudio.friendly(k.removePrefix("app:")))
    return r
}

/** 发送卡折叠状态（只在本次运行里记住，不写设置） */
private object SendUi {
    var adv by mutableStateOf(false)
    /** 12-19：接收卡「高级」折叠 */
    var rxAdv by mutableStateOf(false)
    var help by mutableStateOf(false)
}

/**
 * 发送卡（12-09 C1 + C2，回应 11-28「改成更适合电脑的布局」）：常用的在上面（输入通道 → 电平 → 状态 / 停止 → 请手机代为变声），
 * 不常改的收进「高级」（输入增益 / 自动增益、发送编码、隧道内不加密），折叠时标题行写出改过的项；长说明收进「说明」。
 * 「接收编码」移到右边接收卡（它管的是手机 → 电脑）。配置键都不变。
 */
@Composable
private fun SendCard() {
    val ins = AudioIO.inList
    var apps by remember { mutableStateOf(emptyList<NativeAudio.AppSession>()) }
    // 正在用声音的程序：3 秒刷新一次（只在页面开着时）
    LaunchedEffect(Unit) { while (true) { awaitWindowShown(); apps = withContext(Dispatchers.IO) { runCatching { NativeAudio.sessions() }.getOrDefault(emptyList()) }; delay(3000) } }
    val choices = inputChoices(ins, apps)
    val key = DeskLink.inputKey
    val busy = DeskLink.txOn
    // 没在发送时也开着所选设备看电平（窗口关掉 / 切页时停）
    DisposableEffect(key, busy) {
        if (!busy) DeskLink.startPreview(key)
        onDispose { DeskLink.stopPreview() }
    }
    Section(tr("发送：电脑 → 手机")) {
        JumpTarget("tx.input") {  // 12-19：状态条点这一项 → 滚到这里并闪烁高亮
            WindowDropdownPreference(items = choices.map { it.second }, selectedIndex = choices.indexOfFirst { it.first == key }.coerceAtLeast(0), title = tr("输入通道"),
                summary = if (busy) tr("发送中不能更换，先停止发送") else tr("决定发给手机的声音和下面的电平表；设备插拔会自动刷新"),
                enabled = !busy, onSelectedIndexChange = { DeskLink.setInput(choices[it].first) })
        }
        Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (key == "phone") {
                if (busy && DeskLink.relaySame) Hint(tr("正在把手机原声回传给同一台手机（手机接收注入时发送用真麦，不会回环）。回传的是原声，没经过电脑上的变声软件。"))
                if (busy && DeskLink.vcReq && DeskLink.txSelfLoop) Hint(tr("发送目标就是「手机麦克风」的来源手机：这次没请它代为变声（否则它会把自己的原声变声后传回，电脑播放的就成了变声结果）。「请手机代为变声」开关保留，发给另一台手机时照旧生效。"), pri())
                // 正在出声的其它程序（多半就是变声软件）：一键改成按应用抓它的输出
                if (!busy && NativeAudio.ready && NativeAudio.processLoopbackSupported) {
                    val me = ProcessHandle.current().pid()
                    val act = apps.filter { it.active && it.pid.toLong() != me && !it.exe.equals("MicMask.exe", ignoreCase = true) }.distinctBy { it.exe.lowercase() }.take(3)
                    for (a in act) TextButton(tr("改为抓「{0}」的输出", a.title), onClick = { DeskLink.setInput("app:" + a.exe) }, modifier = Modifier.fillMaxWidth())
                }
                if (!DeskLink.rxOn) TextButton(tr("开启接收（手机 → 电脑）"), onClick = { DeskLink.startReceive() }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
            }
            DeskLink.cableClash()?.let { cap ->
                Hint(tr("「输入通道」{0} 正是右边「播放到」那根虚拟线的录音端：收到的手机原声会被直接录回来发出去；若变声软件也输出到这根线，原声和变声会混在一起（变声软件还会录到自己的输出）。只有一根 VB-CABLE 时：变声软件输出改到扬声器 / 耳机，输入通道选「应用：变声软件」。", cap), errC())
            }
            if (key.startsWith("app:")) WindowDropdownPreference(items = listOf(tr("只抓这个程序（含它启动的子进程）"), tr("抓除这个程序以外的所有声音")), selectedIndex = if (DeskLink.appExclude) 1 else 0,
                title = tr("抓取范围"), enabled = !busy, onSelectedIndexChange = { DeskLink.changeAppExclude(it == 1) })
            if (NativeAudio.ready && !NativeAudio.available) Hint(tr("音频引擎：DirectSound（兼容模式）。{0}", NativeAudio.loadError.ifEmpty { tr("设置里关掉了 WASAPI") }))
            // 长说明收起来（只在和当前输入通道有关时出现入口）
            val helpOn = key == "phone" || key.startsWith("app:") || key == "sysmix"
            if (helpOn) {
                Link(if (SendUi.help) tr("收起说明 ▴") else if (key == "phone") tr("「手机麦克风」是什么？怎么接变声软件 ▾") else tr("按应用抓声音说明 ▾")) { SendUi.help = !SendUi.help }
                if (SendUi.help) {
                    if (key == "phone") {
                        Hint(tr("「手机麦克风」= 用右边「接收」收到的手机原声（解码后直接转发，不经过电脑上的任何软件）：它同时播放到右边所选输出（默认 CABLE Input，系统里多出麦克风「CABLE Output」），这就是「手机当电脑麦克风」。可以发给另一台手机，也可以回传给同一台手机。"))
                        Hint(tr("要用电脑上的第三方变声软件处理后再发回手机：变声软件输入选 CABLE Output、输出选扬声器 / 耳机（不要选 CABLE Input），这里的输入通道改选「应用：变声软件」（按进程只抓它的输出，不会混进原声）。"), pri())
                    } else Hint(tr("按应用抓声音（Windows 10 2004 及以上）：直接把这个程序播放的声音发给手机，不占用 VB-CABLE。RVC / w-okada 里把输出设备选成任意扬声器即可；这个程序要先开始出声才会出现在列表里。"))
                }
            }
            LevelBar({ DeskLink.meter() }, if (key == "phone") tr("没有收到手机的声音：确认手机已连上右边的「接收」并在说话") else tr("所选音源几乎没有信号：可能选到了静音/没在用的设备，或没有程序往这条虚拟线播放。换一个输入通道试试"))
            DeskLink.previewError()?.let { if (!busy) Hint(tr("打不开这个录音设备：{0}", it), errC()) }
            if (DeskLink.srcError.isNotEmpty()) Hint(DeskLink.srcError, errC())
            // 状态 + 停止按钮紧跟电平（窄窗口单栏时不用滚很久才看到）
            when (DeskLink.txPhase) {
                DeskLink.TxPhase.CONNECTING -> Text(DeskLink.txStatus, fontSize = S13, color = pri())
                DeskLink.TxPhase.ON -> {
                    Text(DeskLink.txStatus, fontSize = S13, fontWeight = FontWeight.SemiBold)
                    if (DeskLink.txStats.isNotEmpty()) Hint(DeskLink.txStats)
                }
                else -> Hint(if (DeskLink.txStatus.isNotEmpty() && DeskLink.txError.isEmpty()) DeskLink.txStatus else tr("在下面「设备」里点一台手机即可连接发送；手机要在「传音」页打开「接收」（需要 Shizuku / ROOT / 系统权限模式才能注入 QQ / 微信 / 游戏）"))
            }
            if (DeskLink.duplex) Hint(tr("双向：和这台手机用同一条连接同时收发"), pri())
            // B5（12-09 第二批）：请手机代为变声时显示手机节点状态（推理耗时 / 温度 / 温控），偏慢偏热黄字、出错红字
            if (DeskLink.vcLine.isNotEmpty()) Text(DeskLink.vcLine, fontSize = S12, color = when (DeskLink.vcLevel) { 2 -> errC(); 1 -> Color(0xFFE08A00); else -> sub() })
            // B7：静音 / 按住说话
            if (busy && DeskLink.txSilent()) Hint(if (DeskLink.txMuted) tr("发送已静音：发的是静音帧，连接不断") else tr("按住说话：按住「{0}」时才发出声音", Hotkeys.get(Hotkeys.Action.PTT)?.let { Hotkeys.format(it) } ?: ""), errC())
            else if (busy && Hotkeys.pttActive) Hint(tr("按住说话：正在发送"), pri())
            if (DeskLink.txError.isNotEmpty()) {
                Text(DeskLink.txError, fontSize = S13, color = errC())
                // C11：错误带下一步
                val act = DeskLink.txErrAction
                if (act == "check") Link(tr("检查连接")) { ConnCheck.show(DeskLink.txErrHost); ConnCheck.start() }
                else if (act.startsWith("code:")) SavedDevices.byId(act.removePrefix("code:"))?.let { d -> Link(tr("重新输入配对码")) { Dlg.codeSaved = d } }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Link(if (DeskLink.txMuted) tr("取消发送静音") else tr("静音发送")) { DeskLink.toggleTxMute("发送卡") }
                Hotkeys.get(Hotkeys.Action.TX_MUTE)?.let { Hint(tr("快捷键 {0}", Hotkeys.format(it))) }
            }
            if (busy) TextButton(if (DeskLink.txPhase == DeskLink.TxPhase.CONNECTING) tr("取消连接") else tr("停止发送"), onClick = { DeskLink.stopSend() }, modifier = Modifier.fillMaxWidth())
        }
        // 协议修订 2（E8）：发送目标是手机时，它的音色（手机允许时可在这里切换）
        if (busy) DeskLink.txPeerKey?.let { PhoneVoiceBlock(listOf(it)) }
        // 0.1.0-alpha.6：请手机代为变声（电脑发原声，手机用它的音色变声后传回，播放到右边所选设备）
        SwitchPreference(checked = DeskLink.vcReq, onCheckedChange = { DeskLink.changeVcReq(it) }, title = tr("请手机代为变声"),
            summary = tr("电脑把「输入通道」的原声发给手机，手机（要在传音「高级」打开「为对方变声」）用它的音色变声后传回，电脑按右边「接收」播放到所选设备（默认 CABLE Input）。会自动打开接收") +
                (if (DeskLink.vcReq && !DeskLink.rxOn) "\n" + tr("⚠ 接收已关：传回的变声声音没地方放，请打开右边「接收」") else "") +
                (if (DeskLink.vcReq && key == "phone") "\n" + tr("输入通道是「手机麦克风」：发给声音来源那台手机时不会请它代为变声（按设备 ID 判断，WLAN / USB 都算），只在发给另一台手机时生效") else ""))
        // 高级：折叠；标题行列出改过默认值的项，收起时也看得到
        val changed = listOfNotNull(
            if (key != "phone" && DeskLink.gainDb != 0f) tr("增益 {0} dB", "%+.1f".format(DeskLink.gainDb)) else null,
            if (key != "phone" && DeskLink.agcOn) tr("自动增益") else null,
            when (DeskLink.codecMode) { 1 -> tr("发送编码 {0}", "Opus"); 2 -> tr("发送编码 {0}", "PCM"); else -> null },
            if (DeskLink.opusKbps != 48) tr("Opus {0} kbps", DeskLink.opusKbps) else null,
            if (DeskLink.stereoTx) tr("立体声发送") else null,
            if (DeskLink.plainInTunnel) tr("隧道内不加密") else null,
        )
        Row(Modifier.fillMaxWidth().clickable { SendUi.adv = !SendUi.adv }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(tr("高级"), fontSize = S14)
                Hint(if (changed.isEmpty()) tr("输入增益、自动增益、发送编码、Opus 码率、立体声发送、隧道内不加密") else tr("已改：{0}", changed.joinToString(" · ")))
            }
            Text(if (SendUi.adv) tr("收起 ▴") else tr("展开 ▾"), fontSize = S13, color = pri())
        }
        if (SendUi.adv) {
            if (key != "phone") Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp)) { GainRow() }
            WindowDropdownPreference(items = listOf(tr("跟随手机（默认，手机选什么就用什么）"), tr("Opus（省流量、抗丢包）"), tr("PCM（无压缩，USB / 热点直连）")),
                selectedIndex = DeskLink.codecMode, title = tr("发送编码（电脑 → 手机）"),
                summary = tr("电脑 → 手机用的编码。固定 Opus / PCM 只影响这一方向，手机 → 电脑看右边「接收编码」。发送中改也立即生效"),
                onSelectedIndexChange = { DeskLink.setCodec(it) })
            // B3（12-09 第二批）：电脑发出的 Opus 码率（共享配置已有的 opusBitrate，只影响电脑发出的 Opus，下次连接生效）
            WindowDropdownPreference(items = DeskLink.OPUS_KBPS.map { if (it == 48) tr("{0} kbps（默认）", it) else tr("{0} kbps", it) },
                selectedIndex = DeskLink.OPUS_KBPS.indexOf(DeskLink.opusKbps).coerceAtLeast(0), title = tr("Opus 码率（电脑发出）"), enabled = !busy,
                summary = tr("唱歌 / 音乐可选 64–96 kbps；只影响电脑发给手机的 Opus（手机发给电脑的码率由手机决定），PCM 不受影响。下次连接生效"),
                onSelectedIndexChange = { DeskLink.changeOpusKbps(DeskLink.OPUS_KBPS[it]) })
            // 协议修订 2（B9b）：立体声发送
            StereoTxRows(busy)
            // 第 6 轮：隧道内不加密（与手机同一协议，双方都开才生效；局域网 / 公网直连始终加密）
            SwitchPreference(checked = DeskLink.plainInTunnel, onCheckedChange = { DeskLink.setPlain(it) }, title = tr("隧道内不加密"),
                summary = tr("只对经 Tailscale / WireGuard / ZeroTier / EasyTier 等 VPN 隧道的连接生效（隧道本身已加密），省去音频加解密；局域网 / 公网直连始终加密。双方都打开才生效，下次连接起作用") +
                    if (DeskLink.plainInTunnel) "\n" + tr("⚠ 已打开：隧道里的音频只靠隧道保护（配对码认证与控制消息仍加密）") else "")
            Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) { Hint(tr("「接收编码（手机 → 电脑）」在右边接收卡的「高级」里")) }
        }
    }
}

/** 输入增益 −12 ~ +24 dB + 自动增益（AGC）。电平表显示的是增益后的电平 */
@Composable
private fun GainRow() {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("输入增益"), fontSize = S12, color = sub())
            Slider(value = DeskLink.gainDb, onValueChange = { DeskLink.changeGainDb(it) }, valueRange = Gain.MIN_DB..Gain.MAX_DB, modifier = Modifier.weight(1f).padding(horizontal = 10.dp))
            Text("%+.1f dB".format(DeskLink.gainDb), fontSize = S12, color = sub(), fontFamily = FontFamily.Monospace)
            Link(tr("归零"), enabled = DeskLink.gainDb != 0f) { DeskLink.changeGainDb(0f) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            var agcDb by remember { mutableFloatStateOf(0f) }
            LaunchedEffect(DeskLink.agcOn) { while (DeskLink.agcOn) { awaitWindowShown(); agcDb = DeskLink.gain.agcDb; delay(300) } }
            Text(if (DeskLink.agcOn) tr("自动增益：开（目标约 −18 dBFS，当前 {0} dB，带限幅防爆音）", "%+.1f".format(agcDb)) else tr("自动增益：关（声音忽大忽小 / 太小时可以打开）"), Modifier.weight(1f), fontSize = S12, color = sub())
            Link(if (DeskLink.agcOn) tr("停用") else tr("启用")) { DeskLink.setAgc(!DeskLink.agcOn) }
        }
        DeskLink.srcBackend().takeIf { it.isNotEmpty() && it != "sine" }?.let { Hint(tr("音频引擎：{0}", it)) }
    }
}

private val qrLogo: androidx.compose.ui.graphics.ImageBitmap? by lazy {
    runCatching { javax.imageio.ImageIO.read(Thread.currentThread().contextClassLoader.getResourceAsStream("micmask.png")).toComposeImageBitmap() }.getOrNull()
}

/**
 * 二维码：圆点模块 + 圆角定位框，四周留 3 格静区，圆角白底卡片，中间 MicMask 图标（纠错 H 级）。
 * 深色主题下码本身仍是「深色码 + 浅色底」（很多扫码器不认反色码），只把底色压暗一点、外加细描边，避免在深色界面上刺眼。
 */
@Composable
internal fun QrImage(text: String, size: androidx.compose.ui.unit.Dp) {
    val m = remember(text) { runCatching { LinkUri.qr(text) }.getOrNull() } ?: return
    val dark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
    val bg = if (dark) Color(0xFFEDEFF2) else Color.White
    val fg = Color(0xFF17191C)
    val logo = qrLogo
    Box(Modifier.size(size).clip(RoundedCornerShape(14.dp)).background(bg)
        .then(if (dark) Modifier.border(1.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(14.dp)) else Modifier.border(1.dp, Color.Black.copy(alpha = 0.06f), RoundedCornerShape(14.dp)))) {
        Canvas(Modifier.fillMaxSize()) {
            val q = 3
            val n = m.size
            val c = this.size.width / (n + 2 * q)
            val o = q * c
            val k = LinkUri.logoModules(n); val l0 = (n - k) / 2
            fun finder(x: Int, y: Int) = (x < 7 && y < 7) || (x >= n - 7 && y < 7) || (x < 7 && y >= n - 7)
            for (y in 0 until n) for (x in 0 until n) {
                if (!m[y][x] || finder(x, y)) continue
                if (logo != null && x in l0 until l0 + k && y in l0 until l0 + k) continue
                drawRoundRect(fg, Offset(o + x * c + c * 0.06f, o + y * c + c * 0.06f), Size(c * 0.88f, c * 0.88f), CornerRadius(c * 0.38f))
            }
            for ((fx, fy) in listOf(0 to 0, n - 7 to 0, 0 to n - 7)) {
                val p = Offset(o + fx * c, o + fy * c)
                drawRoundRect(fg, p, Size(7 * c, 7 * c), CornerRadius(2.2f * c))
                drawRoundRect(bg, p + Offset(c, c), Size(5 * c, 5 * c), CornerRadius(1.5f * c))
                drawRoundRect(fg, p + Offset(2 * c, 2 * c), Size(3 * c, 3 * c), CornerRadius(1.0f * c))
            }
            if (logo != null) {
                val lp = Offset(o + l0 * c, o + l0 * c); val ls = k * c
                drawRoundRect(bg, lp, Size(ls, ls), CornerRadius(ls * 0.26f))
                val pad = ls * 0.12f
                drawImage(logo, srcSize = androidx.compose.ui.unit.IntSize(logo.width, logo.height),
                    dstOffset = androidx.compose.ui.unit.IntOffset((lp.x + pad).toInt(), (lp.y + pad).toInt()),
                    dstSize = androidx.compose.ui.unit.IntSize((ls - 2 * pad).toInt(), (ls - 2 * pad).toInt()))
            }
        }
    }
}

@Composable
private fun TargetsCard() {
    var host by remember { mutableStateOf(Settings.get("tx_host")) }
    var code by remember { mutableStateOf("") }
    val busy = DeskLink.txOn
    // E1（12-09 第二批）：卡片按「设备」措辞（列表里也会有另一台电脑）
    Section(tr("设备")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(tr("局域网里开着「接收」的设备（手机或另一台电脑）"), fontSize = S14, fontWeight = FontWeight.SemiBold)
            val found = DeskLink.devices
            // C11：扫描 30 秒还没发现时给下一步和「重新扫描」
            var scanAt by remember { mutableStateOf(System.currentTimeMillis()) }
            var tick by remember { mutableStateOf(0) }
            LaunchedEffect(found.isEmpty()) { while (found.isEmpty()) { delay(5000); tick++ } }
            val waited = tick >= 0 && System.currentTimeMillis() - scanAt > 30_000
            if (found.isEmpty() && !waited) Hint(tr("正在扫描…还没发现。请在手机「传音」页打开「接收」并保持在同一 Wi-Fi；异地组网（EasyTier / Tailscale 等）扫不到，请用下面的手动连接。"))
            if (found.isEmpty() && waited) {
                Hint(tr("扫了 30 秒还没发现：① 手机「传音」页打开了「接收」吗？② 手机和电脑连的是同一个 Wi-Fi 吗（访客网络 / 路由器「AP 隔离」会挡住发现）？③ 扫不到也能连：手机「接收」页的二维码 / 链接，或下面手动填 IP。"), errC())
                Row {
                    Link(tr("重新扫描")) { scanAt = System.currentTimeMillis(); Thread({ Discovery.rescan(DeskLink::addLog) }, "mdns-rescan").apply { isDaemon = true; start() }; DeskLink.probeSaved("重新扫描") }
                    Link(tr("检查连接")) { ConnCheck.show(); ConnCheck.start() }
                }
            }
            found.forEach { p ->
                val sv = SavedDevices.match(p)
                val cur = busy && (DeskLink.txTarget == (sv?.title ?: p.name))
                DevRow(sv?.title ?: p.name, "${p.host}:${p.port} · " + (if (p.platform == "windows") tr("另一台电脑") else tr("手机")) + (if (p.direct) tr(" · 已保存 · 直连") else if (sv != null) tr(" · 已保存") else ""),
                    action = if (cur) tr("发送中") else if (sv?.code?.length == 6) tr("连接") else tr("添加"), enabled = !busy,
                    disabledWhy = tr("正在发送，先停止")) {
                    if (!DeskLink.connectPeer(p)) Dlg.codePeer = p
                }
            }
            // 12-17 fb405：经 USB 的手机（adb forward 电脑 127.0.0.1:47320… → 手机「接收」47310），WLAN 断了也能从电脑连手机
            UsbFwd.targets.forEach { t ->
                val sv = UsbFwd.idOf(t.serial)?.let { SavedDevices.byId(it) } ?: SavedDevices.list.firstOrNull { UsbFwd.targetFor(it) == t }
                val title = (sv?.title ?: t.model.ifEmpty { t.serial }) + tr("（USB）")
                val cur = busy && DeskLink.txTarget == title
                DevRow(title, "127.0.0.1:${t.port} · " + tr("USB（adb forward → 手机「接收」{0}）", MmLink.DEFAULT_PORT) + (if (sv != null) tr(" · 已保存") else ""),
                    action = if (cur) tr("发送中") else if (sv?.code?.length == 6) tr("连接") else tr("添加"), enabled = !busy, disabledWhy = tr("正在发送，先停止")) {
                    val pd = PeerDevice(title, "127.0.0.1", t.port, "android", sv?.id?.take(8) ?: "")
                    if (!DeskLink.connectPeer(pd)) Dlg.codePeer = pd
                }
            }
            if (found.any { it.platform == "windows" }) Hint(tr("电脑 ↔ 电脑（两台都装 MicMask 电脑版）协议上可用，但还没有真机验证过"))
            TailnetPeers(busy)
            Spacer(Modifier.height(4.dp))
            Text(tr("已保存的设备"), fontSize = S14, fontWeight = FontWeight.SemiBold)
            val saved = SavedDevices.list
            if (saved.isEmpty()) Hint(tr("还没有。连接成功一次后会按设备 ID 记住，下次点一下或自动连接。"))
            saved.forEach { d ->
                val online = DeskLink.devices.any { d.matches(it) }
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(MiuixTheme.colorScheme.secondaryContainer).padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(d.title, fontSize = S14)
                        Hint((if (online) tr("在线") else tr("未发现")) + " · ${d.host}:${d.port}" + (if (d.code.length != 6) tr(" · 需要重新输入配对码") else "") + (if (!d.auto) tr(" · 不自动连接") else "") +
                            (if (d.id in DeskLink.takenOver) tr(" · 已被其他设备或程序接管，自动连接已暂停（点「连接」接回）") else ""))
                    }
                    Link(if (d.code.length == 6) tr("连接") else tr("输入配对码"), enabled = !busy) { if (!DeskLink.connectSaved(d)) Dlg.codeSaved = d }
                    Link(if (d.auto) tr("自动连接：开") else tr("自动连接：关")) { SavedDevices.update(d.id) { it.copy(auto = !it.auto) } }
                    Link(tr("重命名")) { Dlg.rename = d }
                    Link(tr("删除")) { Dlg.delete = d }
                }
            }
        }
        SwitchPreference(checked = DeskLink.autoConnect, onCheckedChange = { DeskLink.setAuto(it) }, title = tr("自动连接"),
            summary = tr("已保存的手机被发现或上次地址可达时自动连接发送，断线后自动重连（间隔 2 秒起逐步加长到 1 分钟）；手动点「停止发送」后不再自动连，直到你再手动连一次"))
        Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(tr("粘贴手机分享的链接"), fontSize = S14, fontWeight = FontWeight.SemiBold)
            var linkText by remember { mutableStateOf("") }
            var clipLink by remember { mutableStateOf<LinkUri.Link?>(null) }
            // C9（12-09 第二批）：只在窗口获得焦点时读一次剪贴板（以前每 1.5 秒轮询）
            LaunchedEffect(Ui.focusTick) { clipLink = withContext(Dispatchers.IO) { clipboardLink() } }
            TextField(value = linkText, onValueChange = { linkText = it.take(600) }, label = tr("micmask://link?…（手机「接收」页的链接 / 二维码内容）"), singleLine = true, modifier = Modifier.fillMaxWidth())
            val parsed = LinkUri.parse(linkText)
            if (linkText.isNotBlank() && parsed == null) Hint(tr("不是 MicMask 链接：应以 micmask://link? 开头，带 h=地址"), errC())
            if (parsed != null) Hint(tr("「{0}」· {1} · 端口 {2}{3}", parsed.name.ifEmpty { tr("手机") }, parsed.hosts.joinToString(), parsed.port, if (parsed.code.length == 6) tr(" · 含配对码") else tr(" · 不含配对码，连接时再输入")))
            TextButton(tr("导入并连接"), enabled = parsed != null && !busy, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary(), onClick = {
                val l = parsed ?: return@TextButton
                if (!DeskLink.connectLink(l)) Dlg.linkCode = l
                linkText = ""
            })
            val cl = clipLink
            if (cl != null && linkText.isBlank() && !busy) Link(tr("剪贴板里有「{0}」的链接，点这里导入", cl.name.ifEmpty { cl.hosts.first() })) { if (!DeskLink.connectLink(cl)) Dlg.linkCode = cl }
            Spacer(Modifier.height(4.dp))
            Text(tr("手动连接（IP）"), fontSize = S14, fontWeight = FontWeight.SemiBold)
            TextField(value = host, onValueChange = { host = it.trim().take(64) }, label = tr("对方 IP（如 192.168.1.5:47310；USB 填 127.0.0.1）"), singleLine = true, modifier = Modifier.fillMaxWidth())
            var usb by remember { mutableStateOf(DeskAdb.status) }
            var usbBusy by remember { mutableStateOf(false) }
            val usbScope = rememberCoroutineScope()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Link(if (usbBusy) tr("正在映射…") else tr("USB 一键连接（用电脑上已装的 adb）"), enabled = !usbBusy) {
                    usbBusy = true
                    usbScope.launch {
                        usb = withContext(Dispatchers.IO) { DeskAdb.connectAll(startRx = true) }
                        // 电脑 → 手机：USB 下复用手机连进来的会话（同一条连接），地址填 127.0.0.1 即可认出它
                        if (DeskAdb.lastOk) host = "127.0.0.1"
                        usbBusy = false
                    }
                }
            }
            if (usb.isNotEmpty()) Hint(usb)
            // 12-17 fb405：USB 两路状态（手机→电脑 reverse；电脑→手机 forward）
            val usbTs = UsbFwd.targets
            DeskAdb.lastDevs.filter { d -> d.state == "device" && (usbTs.any { it.serial == d.serial } || DeskAdb.isMapped(d.serial)) }
                .forEach { d -> Hint("USB " + DeskAdb.label(d) + "：" + UsbFwd.twoWay(d.serial)) }
            // 12-09：adb 太旧 / 没装时给官方下载页（只开官方页，不随包分发 adb）
            // 12-17：旁边加「一键下载」（用户点了、在确认框同意后才从 Google 官方地址下载）
            if (usb.isNotEmpty() && (DeskAdb.tooOld != null || usb == DeskAdb.missingText())) Row { AdbDlLink(); Link(tr("打开 Platform-Tools 官方下载页")) { openUrl(DeskAdb.PLATFORM_TOOLS_URL) } }
            CodeField(code) { code = it }
            val why = when { busy -> tr("正在发送，先停止"); host.isBlank() -> tr("先填手机 IP"); code.length != 6 -> tr("先填 6 位配对码"); else -> null }
            TextButton(tr("连接并发送"), enabled = why == null, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary(), onClick = {
                Settings.set("tx_host", host)
                val hh = host.substringBefore(':'); val pp = host.substringAfter(':', "").toIntOrNull() ?: MmLink.DEFAULT_PORT
                DeskLink.startSend(hh, pp, "", code)
            })
            if (why != null) Hint(why)
        }
    }
}

@Composable
private fun DevRow(title: String, summary: String, action: String, enabled: Boolean, disabledWhy: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(MiuixTheme.colorScheme.secondaryContainer)
        .clickable(enabled = enabled, onClick = onClick).padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Text(title, fontSize = S14); Hint(summary) }
        Text(if (enabled) action else disabledWhy, fontSize = S13, color = if (enabled) pri() else sub())
    }
}

/** 配对码输入：只收数字（粘贴「123 456」也行）；剪贴板里有 6 位码时给一个一键粘贴 */
@Composable
private fun CodeField(code: String, onChange: (String) -> Unit) {
    var clip by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Ui.focusTick) { clip = withContext(Dispatchers.IO) { clipboardCode() } }
    TextField(value = code, onValueChange = { v -> onChange(v.filter(Char::isDigit).take(6)) }, label = tr("配对码（手机「接收」显示的 6 位数字）"), singleLine = true, modifier = Modifier.fillMaxWidth())
    val c = clip
    if (c != null && c != code) Link(tr("粘贴剪贴板里的配对码 {0}", c.chunked(3).joinToString(" "))) { onChange(c) }
}

private fun clipboardCode(): String? = runCatching {
    val s = java.awt.Toolkit.getDefaultToolkit().systemClipboard.getData(java.awt.datatransfer.DataFlavor.stringFlavor) as? String ?: return null
    Regex("(?<!\\d)(\\d{3})\\s?(\\d{3})(?!\\d)").find(s.take(200))?.let { it.groupValues[1] + it.groupValues[2] }
}.getOrNull()

private fun clipboardLink(): LinkUri.Link? = runCatching {
    val s = java.awt.Toolkit.getDefaultToolkit().systemClipboard.getData(java.awt.datatransfer.DataFlavor.stringFlavor) as? String ?: return null
    LinkUri.parse(s.take(2000))
}.getOrNull()

fun copyText(s: String) { runCatching { java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(s), null) } }

@Composable
private fun ReceiveCard() {
    val outs = AudioIO.outList
    val sel = DeskLink.resolveOutput(outs.ifEmpty { listOf(AudioIO.Dev("", null, isDefault = true)) })
    val labels = outs.map { AudioIO.label(it, outs, false) }
    Section(tr("接收：手机 → 电脑（当电脑麦克风）")) {
        JumpTarget("rx.switch") {  // 12-19：状态条点这一项 → 滚到这里并闪烁高亮
            SwitchPreference(checked = DeskLink.rxOn, onCheckedChange = { if (it) DeskLink.startReceive() else DeskLink.stopReceive() }, title = tr("接收手机的声音"),
                summary = if (DeskLink.rxOn) DeskLink.rxStatus else tr("手机「传音」页 → 发送 → 选这台电脑 → 输入下面的配对码"))
        }
        JumpTarget("rx.out") {  // 12-19：状态条点这一项 → 滚到这里并闪烁高亮
            WindowDropdownPreference(items = labels.ifEmpty { listOf(tr("系统默认播放设备")) }, selectedIndex = outs.indexOf(sel).coerceAtLeast(0), title = tr("播放到"),
                summary = if (DeskLink.rxOn) tr("接收中不能更换，先关闭接收") else if (sel?.let { AudioIO.isCableInput(it.name) } == true) tr("VB-CABLE：系统里多出麦克风「CABLE Output」，聊天/游戏里选它") else tr("选「CABLE Input」才能当麦克风用；选扬声器/耳机 = 直接听"),
                enabled = !DeskLink.rxOn, onSelectedIndexChange = { DeskLink.setOutput(outs[it].name) })
        }
        // 协议修订 2（E8）：连着的手机的音色（多台时每台一行）
        // 同一台手机正被发送卡显示（发送中，如「请手机代为变声」）时，这里不再重复列出
        if (DeskLink.rxOn) { val txK = DeskLink.txPeerKey; PhoneVoiceBlock(DeskLink.rxPeerKeys().filter { it != txK }) }
        // 12-19：接收编码、立体声播放、多台同时接收、延迟模式收进「高级」（同发送卡）；标题行列出改过默认值的项
        val rxChanged = listOfNotNull(
            if (DeskLink.rxCodecPref == 1) tr("接收编码 {0}", "PCM") else null,
            if (!DeskLink.stereoRx) tr("单声道播放") else null,
            if (DeskLink.rxMulti) tr("多台同时接收（最多 {0} 台）", DeskLink.rxMax) else null,
            when (DeskLink.latMode) { 0 -> tr("延迟优先"); 2 -> tr("稳定优先"); else -> null },
        )
        Row(Modifier.fillMaxWidth().clickable { SendUi.rxAdv = !SendUi.rxAdv }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(tr("高级"), fontSize = S14)
                Hint(if (rxChanged.isEmpty()) tr("接收编码、立体声播放、多台手机同时接收、延迟模式") else tr("已改：{0}", rxChanged.joinToString(" · ")))
            }
            Text(if (SendUi.rxAdv) tr("收起 ▴") else tr("展开 ▾"), fontSize = S13, color = pri())
        }
        if (SendUi.rxAdv) {
            // 12-08：接收编码偏好（手机 → 电脑）。协议「接收方偏好优先」，新版手机发给电脑时按这里；接收开着时不能改（会话里的偏好改不了）
            // 12-09（C1）：从发送卡移到这里（它管的是手机 → 电脑这一路）
            // 协议修订 2（A11）：接收中也能改，立即通知已连接的手机
            WindowDropdownPreference(items = listOf(tr("Opus（省流量、抗丢包）"), tr("PCM（无压缩，USB / 热点直连）")),
                selectedIndex = DeskLink.rxCodecPref, title = tr("接收编码（手机 → 电脑）"),
                summary = tr("手机发给电脑时用的编码，改了立即通知已连接的手机（手机 2.1.1-alpha.13 及以后版本立即生效，更旧的手机按它自己的设置）。与左边「发送编码」互不影响") +
                    (if (DeskLink.rxCodecNote.isNotEmpty()) "\n" + DeskLink.rxCodecNote else ""),
                onSelectedIndexChange = { DeskLink.setRxCodec(it) })
            // 协议修订 2（B9b / B9a）：立体声播放、多台手机同时接收
            StereoRxRow()
            MultiRxBlock()
            // B4（12-09 第二批）：延迟模式（接收缓冲），马上生效
            LatencyModeRow()
        }
        Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!DeskLink.rxOn && DeskLink.rxError.isNotEmpty()) {
                Text(DeskLink.rxError, fontSize = S13, color = errC())
                Link(tr("检查连接")) { ConnCheck.show(); ConnCheck.start() }
            }
            // A6：开着接收 60 秒没人连进来时的防火墙 / 网络类别提示
            FwNotice()
            // B2：接收音量 / 静音
            RxVolumeRow()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("配对码"), fontSize = S13, color = sub())
                SelectionContainer { Text(DeskLink.code.chunked(3).joinToString(" "), Modifier.padding(horizontal = 12.dp), fontSize = 28.sp, fontWeight = FontWeight.Bold, color = pri(), fontFamily = FontFamily.Monospace) }
                Spacer(Modifier.weight(1f))
                var copied by remember { mutableStateOf(false) }
                LaunchedEffect(copied) { if (copied) { delay(1500); copied = false } }
                Link(if (copied) tr("已复制") else tr("复制")) { copyText(DeskLink.code); copied = true }
                Link(tr("换一个"), enabled = DeskLink.rxPeer == null) { DeskLink.regenCode() }
            }
            if (DeskLink.rxPeer != null) Hint(tr("手机连着时不能换配对码"))
            if (DeskLink.rxOn) {
                // A4（12-09）：换网后（Discovery.netRev 变化）二维码 / 链接里的地址跟着刷新
                val net = Discovery.netRev
                val link = remember(DeskLink.code, DeskLink.deviceName, DeskLink.rxOn, net) { LinkUri.build(LinkUri.forReceiver()) }
                val qrText = remember(DeskLink.code, DeskLink.rxOn, net) { LinkUri.buildQr(LinkUri.forReceiver()) }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    QrImage(qrText, 164.dp)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(tr("手机扫码连接"), fontSize = S14, fontWeight = FontWeight.SemiBold)
                        Hint(tr("手机 MicMask「传音 › 发送」点扫码，扫这个二维码即可连上（含本机所有地址和配对码，不用手输）。二维码含配对码，别发给不认识的人。"))
                        var copiedL by remember { mutableStateOf(false) }
                        LaunchedEffect(copiedL) { if (copiedL) { delay(1500); copiedL = false } }
                        Link(if (copiedL) tr("已复制") else tr("复制链接")) { copyText(link); copiedL = true }
                    }
                }
            }
            Text(tr("本机「{0}」· 监听 0.0.0.0:{1}（所有网卡，TCP/UDP）· 加密传输", DeskLink.deviceName, MmLink.DEFAULT_PORT), fontSize = S12, color = sub())
            // 网卡枚举在虚拟网卡多的机器上可能慢：后台取
            val addrs0 by produceState<List<LocalAddr>?>(null, DeskLink.rxOn, Discovery.netRev) { value = withContext(Dispatchers.IO) { Discovery.addrs() } }
            val addrs = addrs0 ?: emptyList()
            if (addrs0 != null && addrs.isEmpty()) Hint(tr("没有可用的网络：请连上 Wi-Fi / 网线"), errC())
            SelectionContainer {
                Column {
                    addrs.forEach { a -> Text("${a.ip.hostAddress}  ·  ${a.ifName}" + (if (a.vpn) tr("（虚拟网卡 / 组网）") else ""), fontSize = S12, color = sub(), fontFamily = FontFamily.Monospace) }
                    if (DeskTailscale.phase == DeskTailscale.Phase.RUNNING) DeskTailscale.ips.forEach { Text("$it  ·  " + tr("Tailscale（插件）"), fontSize = S12, color = sub(), fontFamily = FontFamily.Monospace) }
                }
            }
            Row { Link(tr("刷新本机地址")) { Discovery.bump() }; Hint(tr("换了网络后地址和二维码会在 10 秒内自动更新")) }
            if (DeskLink.rxOn) LevelBar({ if (DeskLink.rxPeer != null) DeskLink.rxLevel else null }, tr("连上了但没有声音：手机那边可能静音或没在说话"), tr("接收电平"))
            if (DeskLink.rxPeer != null) Hint(tr("来自 {0}", DeskLink.rxPeer ?: "") + (if (DeskLink.duplex) tr("（双向：同一条连接）") else "") + "\n" + DeskLink.rxStats)
            Hint(tr("首次接收时 Windows 防火墙会询问是否允许 MicMask 访问网络，请勾选「专用网络」并允许。手机扫得到却连不上时点上面的「检查连接」。"))
        }
    }
}

/** 耳返（0.1.0-alpha.6）：放最终送出 / 送进目标应用的那一路 */
@Composable
private fun MonitorCard() {
    val outs = AudioIO.outList
    val names = listOf("") + outs.filter { it.mixer != null }.map { it.name }
    val labels = listOf(tr("系统默认播放设备")) + outs.filter { it.mixer != null }.map { AudioIO.label(it, outs, false) }
    Section(tr("耳返")) {
        SwitchPreference(checked = DeskLink.monOn, onCheckedChange = { DeskLink.changeMon(it) }, title = tr("耳返"),
            summary = tr("放最终送出去 / 送进目标应用的那一路：请手机代为变声或只接收时放收到的声音；只发送时放发出去的声音（例如变声软件的输出）。请戴耳机"))
        if (DeskLink.monOn) {
            WindowDropdownPreference(items = labels, selectedIndex = names.indexOf(DeskLink.monOut).coerceAtLeast(0), title = tr("耳返设备"),
                summary = tr("选耳机；不要选「播放到」的那台设备（否则耳返会混进目标应用的麦克风）"), onSelectedIndexChange = { DeskLink.changeMonOut(names[it]) })
            WindowDropdownPreference(items = listOf(tr("自动"), tr("收到的声音（播放到那路）"), tr("发出的声音（输入通道那路）")), selectedIndex = DeskLink.monSrcMode, title = tr("耳返来源"),
                summary = tr("自动：收发都开时，输入通道是变声软件的输出（按应用抓、系统混音、虚拟声卡）就放发出的，否则放收到的"), onSelectedIndexChange = { DeskLink.changeMonSrc(it) })
            Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp)) {
                if (DeskLink.monClash()) Hint(tr("耳返设备和「播放到」是同一台，已暂停耳返：请换一个耳返设备"), errC())
                else Hint(tr("当前：{0}", when (DeskLink.monNow) { "rx" -> tr("收到的声音（播放到那路）"); "tx" -> tr("发出的声音（输入通道那路）"); else -> tr("无（没有在收发）") }))
            }
        }
    }
}

/** 声音设备参考图（0.1.0-alpha.6）：列出全部设备 + 用户手动添加的中间节点，标出建议的输入 / 输出。只作参考，不改任何设置 */
@Composable
private fun DeviceGraphCard() {
    var open by remember { mutableStateOf(false) }
    Section(tr("声音设备参考图")) {
        Row(Modifier.fillMaxWidth().clickable { open = !open }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(tr("电脑上用 RVC、机架等软件处理声音时，对照这张图接线"), Modifier.weight(1f), fontSize = S13, color = sub())
            Text(if (open) tr("收起 ▴") else tr("展开 ▾"), fontSize = S13, color = pri())
        }
        if (open) DeviceGraph()
    }
}

@Composable
private fun GraphBox(title: String, body: String, accent: Boolean = false) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (accent) pri().copy(alpha = 0.10f) else MiuixTheme.colorScheme.secondaryContainer)
        .padding(horizontal = 12.dp, vertical = 8.dp)) {
        Text(title, fontSize = S13, fontWeight = FontWeight.SemiBold, color = if (accent) pri() else MiuixTheme.colorScheme.onSurface)
        if (body.isNotEmpty()) Text(body, fontSize = S12, color = sub())
    }
}

@Composable
private fun GraphArrow(text: String = "") {
    Row(Modifier.padding(start = 18.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("↓", fontSize = 16.sp, color = sub())
        if (text.isNotEmpty()) Text("  $text", fontSize = S12, color = sub())
    }
}

@Composable
private fun DeviceGraph() {
    val ins = AudioIO.inList.filter { it.mixer != null }
    val outs = AudioIO.outList.filter { it.mixer != null }
    val play = DeskLink.resolveOutput(AudioIO.outList.ifEmpty { listOf(AudioIO.Dev("", null, isDefault = true)) })
    val playName = play?.name ?: ""
    val playLabel = if (playName.isEmpty()) tr("系统默认播放设备") else playName
    val m = DeskGraph.model(playName, ins.map { it.name }, DeskLink.inputKey, DeskLink.inputLabel(DeskLink.inputKey))
    var newName by remember { mutableStateOf("") }
    Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Hint(tr("只作参考：MicMask 不会修改系统声音设置，也不会改任何第三方软件的设置，请在那些软件里自己选设备。"))
        GraphBox(tr("对方设备（手机 / 另一台电脑）"), tr("原声或变声后的声音经传音发过来"))
        GraphArrow(tr("MicMask「接收」"))
        GraphBox(tr("播放到：{0}", playLabel), if (m.playToCapture.isNotEmpty()) tr("录音侧对应端：{0}", m.playToCapture) else "", accent = true)
        if (m.nodes.isEmpty()) {
            GraphArrow(tr("（没有中间节点：电脑上的聊天 / 游戏软件直接把麦克风选成上面的录音侧对应端）"))
        } else m.nodes.forEachIndexed { i, n ->
            GraphArrow(if (i == 0) tr("建议输入：{0}", m.playToCapture.ifEmpty { playLabel }) else tr("接上一个节点的输出"))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    GraphBox(n, when {
                        m.nodes.size == 1 -> tr("输入 = {0}；输出 = {1}", m.playToCapture.ifEmpty { playLabel }, m.inputLabel)
                        i == 0 -> tr("输入 = {0}；输出 → 下一个节点", m.playToCapture.ifEmpty { playLabel })
                        i == m.nodes.lastIndex -> tr("输入 ← 上一个节点；输出 = {0}", m.inputLabel)
                        else -> tr("输入 ← 上一个节点；输出 → 下一个节点")
                    })
                }
                Link("↑", enabled = i > 0) { DeskGraph.move(n, true) }
                Link("↓", enabled = i < m.nodes.lastIndex) { DeskGraph.move(n, false) }
                Link(tr("删除")) { DeskGraph.remove(n) }
            }
            if (i == m.nodes.lastIndex) GraphArrow(tr("建议输出：{0}", m.inputLabel))
        }
        GraphBox(tr("输入通道：{0}", m.inputLabel), tr("MicMask「发送」把这里的声音发回对方"), accent = true)
        GraphArrow(tr("MicMask「发送」"))
        GraphBox(tr("对方设备"), tr("手机注入目标应用 / 另一台电脑播放到它的虚拟麦克风"))
        m.warnings.forEach { Hint(it, errC()) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextField(value = newName, onValueChange = { newName = it.take(24) }, label = tr("添加中间节点（如 RVC、机架）"), singleLine = true, modifier = Modifier.weight(1f))
            Link(tr("添加"), enabled = newName.isNotBlank() && DeskGraph.nodes.size < 8) { if (DeskGraph.add(newName)) newName = "" }
        }
        Spacer(Modifier.height(4.dp))
        Text(tr("本机录音设备（{0}）", ins.size), fontSize = S13, fontWeight = FontWeight.SemiBold)
        ins.forEach { d ->
            val mark = when {
                DeskLink.inputKey == "dev:" + d.name -> tr(" ← 输入通道")
                d.name == m.playToCapture -> tr(" ← 「播放到」的录音侧对应端")
                else -> ""
            }
            Text(AudioIO.label(d, AudioIO.inList, true) + mark, fontSize = S12, color = if (mark.isNotEmpty()) pri() else sub(), fontFamily = FontFamily.Monospace)
        }
        Text(tr("本机播放设备（{0}）", outs.size), fontSize = S13, fontWeight = FontWeight.SemiBold)
        outs.forEach { d ->
            val mark = when {
                d.name == playName -> tr(" ← 播放到")
                DeskLink.monOn && d.name == DeskLink.monOut -> tr(" ← 耳返")
                else -> ""
            }
            Text(AudioIO.label(d, AudioIO.outList, false) + mark, fontSize = S12, color = if (mark.isNotEmpty()) pri() else sub(), fontFamily = FontFamily.Monospace)
        }
    }
}

@Composable
private fun CableCard() {
    // 是否装了 VB-CABLE：看后台刷新的播放设备列表（以前在界面线程里同步枚举声卡）；列表还没出来时先不显示安装按钮
    val outs = AudioIO.outList
    var hasOverride by remember { mutableStateOf<Boolean?>(null) }
    val has = hasOverride ?: (outs.isEmpty() || outs.any { AudioIO.isCableInput(it.name) })
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    Section(tr("虚拟麦克风（VB-CABLE）")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(if (has) tr("已安装：接收手机声音时播放到「CABLE Input」，聊天/游戏里把麦克风选成「CABLE Output」。")
                else tr("未检测到 VB-CABLE。要把手机的声音当成电脑麦克风，需要先装它（只需一次，装完重启电脑）。"), fontSize = S13, color = sub())
            if (!has) TextButton(if (busy) tr("正在安装…（请在弹出的 Windows 权限确认里点「是」）") else tr("一键安装 VB-CABLE（需要管理员权限）"), modifier = Modifier.fillMaxWidth(),
                enabled = !busy, colors = ButtonDefaults.textButtonColorsPrimary(), onClick = {
                    busy = true
                    scope.launch {
                        msg = withContext(Dispatchers.IO) { runCatching { VbCable.install(DeskLink::addLog) }.getOrElse { tr("安装出错：{0}", it.message ?: it.javaClass.simpleName) } }
                        DeskLink.addLog("VB-CABLE：$msg"); hasOverride = withContext(Dispatchers.IO) { VbCable.installed() }; busy = false
                    }
                })
            if (msg.isNotEmpty()) Text(msg, fontSize = S12, color = pri())
            // D6（12-09 第二批）：装完设备没出现 → 给「立即重启 / 稍后」（重启前二次确认）
            if (!has && VbCable.needReboot) Row(verticalAlignment = Alignment.CenterVertically) {
                Link(tr("立即重启电脑")) { RebootUi.confirm = true }
                Link(tr("稍后")) { msg = tr("重启电脑后 VB-CABLE 才会出现") }
            }
            // C12：CABLE 被设成系统默认设备
            if (has) CableDefaultWarn()
            Hint(tr("VB-CABLE 由 VB-Audio Software 提供，是捐赠软件（donationware），欢迎到 vb-cable.com 支持作者。MicMask 只原样附带其官方安装包，不修改。"))
            Link(tr("访问 vb-cable.com 支持作者")) { openUrl(VbCable.SITE) }
        }
    }
}

// ================================================================ 弹框

/**
 * 弹框键盘（C9，12-09）：Esc = 点遮罩（onDismiss），Enter = 弹框的主按钮（onEnter，可用时）。
 * 在窗口的 onPreviewKeyEvent 里处理（不依赖焦点在哪个控件上），多个弹框叠着时只对最上面那个生效。
 */
internal object DlgKeys {
    class Entry(var esc: () -> Unit, var enter: (() -> Unit)?)
    private val stack = ArrayList<Entry>()
    fun push(e: Entry) { stack.add(e) }
    fun remove(e: Entry) { stack.remove(e) }
    /** 快捷键录入（B7）时接管所有按键 */
    var capture: ((androidx.compose.ui.input.key.KeyEvent) -> Boolean)? = null
    fun handle(ev: androidx.compose.ui.input.key.KeyEvent): Boolean {
        capture?.let { return it(ev) }
        if (ev.type != androidx.compose.ui.input.key.KeyEventType.KeyDown) return false
        val top = stack.lastOrNull() ?: return false
        return when (ev.key) {
            androidx.compose.ui.input.key.Key.Escape -> { top.esc(); true }
            androidx.compose.ui.input.key.Key.Enter, androidx.compose.ui.input.key.Key.NumPadEnter -> top.enter?.let { it(); true } ?: false
            else -> false
        }
    }
}

@Composable
internal fun Overlay(onDismiss: () -> Unit, onEnter: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val keys = remember { DlgKeys.Entry(onDismiss, onEnter) }
    SideEffect { keys.esc = onDismiss; keys.enter = onEnter }
    DisposableEffect(Unit) { DlgKeys.push(keys); onDispose { DlgKeys.remove(keys) } }
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)).clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
        contentAlignment = Alignment.Center) {
        Card(Modifier.widthIn(max = 460.dp).fillMaxWidth(0.9f).clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
        }
    }
}

@Composable
private fun CodeDialog() {
    val p = Dlg.codePeer; val d = Dlg.codeSaved
    val name = d?.title ?: p?.name ?: ""
    var code by remember { mutableStateOf("") }
    fun close() { Dlg.codePeer = null; Dlg.codeSaved = null }
    fun go() { if (code.length != 6 || DeskLink.txOn) return; if (p != null) DeskLink.connectPeer(p, code) else if (d != null) DeskLink.connectSaved(d, code); close() }
    Overlay(::close, onEnter = ::go) {
        Text(tr("连接「{0}」", name), fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Hint(tr("输入手机「传音 › 接收」上显示的 6 位配对码。连接成功后会记住这台手机，下次点一下就连。"))
        CodeField(code) { code = it }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(tr("取消"), onClick = ::close, modifier = Modifier.weight(1f))
            TextButton(tr("连接"), enabled = code.length == 6 && !DeskLink.txOn, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary(), onClick = ::go)
        }
        if (DeskLink.txOn) Hint(tr("正在发送，先停止"))
    }
}

@Composable
private fun LinkCodeDialog(l: LinkUri.Link) {
    var code by remember { mutableStateOf("") }
    fun go() { if (code.length != 6 || DeskLink.txOn) return; DeskLink.connectLink(l, code); Dlg.linkCode = null }
    Overlay({ Dlg.linkCode = null }, onEnter = ::go) {
        Text(tr("连接「{0}」", l.name.ifEmpty { l.hosts.first() }), fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Hint(tr("链接里没有配对码：输入手机「传音 › 接收」上显示的 6 位配对码。"))
        CodeField(code) { code = it }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(tr("取消"), onClick = { Dlg.linkCode = null }, modifier = Modifier.weight(1f))
            TextButton(tr("连接"), enabled = code.length == 6 && !DeskLink.txOn, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary(), onClick = ::go)
        }
    }
}

// ---------------------------------------------------------------- 公告 / 同意（Beacon 未启用时全部不显示）

/** 自测探针：同意框当前是否在显示（--smoke 的 consent-offline 用） */
internal object OverlayProbe { @Volatile var consent = false }

/** 公告 / 同意框；返回这一帧是否显示了弹框（更新弹窗据此排队）。hold = 更新正在下载安装，先不弹（阻断公告除外） */
@Composable
internal fun BeaconOverlays(hold: Boolean = false): Boolean {
    if (!DeskBeacon.enabled) return false
    val rev = DeskBeacon.configRev
    LaunchedEffect(rev) {
        if (rev > 0 && !Dlg.noticesQueued) { Dlg.noticesQueued = true; Dlg.noticeQueue = DeskBeacon.pending().filter { it.force != "block" && (it.style == "dialog" || it.force == "ack") } }
    }
    // 阻断公告的结束时间要随时间生效（不等下一次拉配置）：每分钟重算一次
    var minute by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(60_000); minute++ } }
    val block = remember(rev, minute) { DeskBeacon.blocking() }
    // consentNeeded 读 DeskBeacon.consentVer（Compose 状态）：点「确定」立即关框，不依赖 config 拉取 / 网络
    val showConsent = block == null && DeskBeacon.consentNeeded
    SideEffect { OverlayProbe.consent = showConsent }
    return when {
        block != null -> { NoticeDialog(block, blocking = true); true }
        hold -> false
        DeskBeacon.consentNeeded -> { ConsentDialog(); true }
        Dlg.noticeQueue.isNotEmpty() -> { NoticeDialog(Dlg.noticeQueue.first(), blocking = false); true }
        else -> false
    }
}

// ---------------------------------------------------------------- 新版本弹窗（状态见 AutoUpdate.kt）

/** 自测探针：更新弹窗当前是否在显示 */
internal object UpdateProbe {
    @Volatile var shown = false
    /** 强制更新框是否在显示 */
    @Volatile var forcedShown = false
    /** 按钮排法：1 = 一行三个，2 = 「下载并安装」一行 + 另两个一行，3 = 竖排三行 */
    @Volatile var buttonRows = 0
    /** 量出的各按钮单行宽度（px），自测结果里打印 */
    @Volatile var buttonInfo = ""
}

/**
 * blocked = 已有别的弹框（同意框 / 公告 / 配对码等），等它们关掉再弹。
 * 自动检查发现的版本在传音中（手机连着接收端或正在发送）不弹，只在「关于」显示红点；传音停了（Compose 状态变化）自动弹出。
 * 手动检查 / 关于页「查看」/ 正在下载安装时不受传音影响。
 */
@Composable
internal fun UpdateOverlay(blocked: Boolean) {
    val r = AutoUpdate.prompt
    val show = r != null && AutoUpdate.forced == null && (AutoUpdate.installing || (!blocked && (AutoUpdate.promptManual || !AutoUpdate.busy())))
    SideEffect { UpdateProbe.shown = show }
    if (show) UpdateDialog(r)
}

/**
 * 12-17 强制更新框：当前版本低于通道清单里的最低可用版本。不可关闭（点遮罩 / Esc 无效），没有「稍后 / 跳过」，
 * 只有「立即更新」（失败后变「重试」）和「退出」，另留「打开下载页」。传音中照弹，提示更新时 MicMask 会退出，但不自动断开传音。
 */
@Composable
internal fun ForceUpdateDialog(f: AutoUpdate.Forced) {
    SideEffect { UpdateProbe.forcedShown = true }
    DisposableEffect(Unit) { onDispose { UpdateProbe.forcedShown = false } }
    val inst = AutoUpdate.installing
    val rel = f.rel
    Overlay({ /* 不可关闭 */ }) {
        Text(tr("需要更新"), fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Text(tr("当前版本已停用，需要更新才能继续使用"), fontSize = S14, fontWeight = FontWeight.SemiBold, color = errC())
        Hint(tr("当前版本 {0}，最低可用版本 {1}", BuildInfo.VERSION, f.min))
        if (rel != null) {
            Hint(tr("可更新到 {0}", rel.version) + (if (rel.pre) tr("（测试版）") else ""))
            val notes = remember(rel.tag) { Updater.notesForDialog(rel.notes, 1500) }
            Box(Modifier.fillMaxWidth().heightIn(max = 180.dp).clip(RoundedCornerShape(8.dp)).background(sub().copy(alpha = 0.08f))) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(10.dp)) { SelectionContainer { Text(notes, fontSize = S12, color = MiuixTheme.colorScheme.onSurface) } }
            }
        } else Hint(tr("没找到可自动安装的新版本，请打开下载页手动下载安装"), errC())
        if (AutoUpdate.busy()) Hint(tr("正在传音：不会自动断开；点「立即更新」后安装时 MicMask 会退出"))
        if (AutoUpdate.progress.isNotEmpty()) {
            Hint(AutoUpdate.progress, if (AutoUpdate.installError) errC() else sub())
            val fr = AutoUpdate.fraction
            if (inst && fr >= 0f) Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(pri().copy(alpha = 0.15f))) {
                Box(Modifier.fillMaxWidth(fr).fillMaxHeight().background(pri()))
            }
        }
        val canInstall = rel?.installer() != null
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(tr("退出"), enabled = !inst, modifier = Modifier.weight(1f), onClick = { DeskLog.i("更新", "强制更新框：用户点了「退出」"); AppExit.quit() })
            TextButton(when { inst -> tr("下载中…"); AutoUpdate.installError -> tr("重试"); canInstall -> tr("立即更新"); else -> tr("打开下载页") },
                enabled = !inst, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary(),
                onClick = { if (canInstall) AutoUpdate.install(rel!!) else openUrl(rel?.page ?: Updater.RELEASES) })
        }
        if (canInstall) Link(tr("打开下载页")) { openUrl(rel!!.page) }
    }
}

@Composable
private fun UpdateDialog(rel: Updater.Release) {
    val inst = AutoUpdate.installing
    Overlay({ if (!inst) AutoUpdate.later() }) {
        Text(tr("发现新版本"), fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("MicMask ${rel.version}", fontSize = S14, fontWeight = FontWeight.SemiBold)
            val tagC = if (rel.pre) errC() else pri()
            Text(if (rel.pre) tr("测试版") else tr("正式版"), Modifier.padding(start = 8.dp).clip(RoundedCornerShape(6.dp)).background(tagC.copy(alpha = 0.12f)).padding(horizontal = 6.dp, vertical = 2.dp),
                fontSize = S12, color = tagC)
        }
        Hint(tr("当前版本 {0}", BuildInfo.VERSION))
        val notes = remember(rel.tag) { Updater.notesForDialog(rel.notes) }
        // 说明框：卡片（浅色主题）是白底，surfaceContainer 几乎同白 → 用前景色的淡叠加 + 细描边，浅色 / 深色都能和卡片区分开
        val dark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
        val notesShape = RoundedCornerShape(8.dp)
        Box(Modifier.fillMaxWidth().heightIn(max = 260.dp).clip(notesShape)
            .background(if (dark) Color.White.copy(alpha = 0.06f) else Color.Black.copy(alpha = 0.045f))
            .border(1.dp, if (dark) Color.White.copy(alpha = 0.14f) else Color.Black.copy(alpha = 0.10f), notesShape)) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp)) { SelectionContainer { Text(notes, fontSize = S13, color = MiuixTheme.colorScheme.onSurface) } }
        }
        if (AutoUpdate.progress.isNotEmpty()) {
            Hint(AutoUpdate.progress, if (AutoUpdate.installError) errC() else sub())
            val f = AutoUpdate.fraction
            if (inst && f >= 0f) Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(pri().copy(alpha = 0.15f))) {
                Box(Modifier.fillMaxWidth(f).fillMaxHeight().background(pri()))
            }
        }
        if (rel.installer() == null) Hint(tr("这个版本没有 Windows 安装包，请到发布页下载"), errC())
        UpdateButtons(rel, inst)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Link(tr("发布页")) { openUrl(rel.page) }
            Hint(tr("安装时 MicMask 会退出，设置和已保存设备保留"))
        }
    }
}

/**
 * 更新弹窗的三个按钮。先用真实按钮量出各自单行所需宽度（固有宽度，字体与实际绘制一致）：三个都放得进等宽三格就排一行（中文一般如此，与原来一样）；
 * 放不下（英文「Skip version」「Download & install」，或窗口很窄）就把「下载并安装」放第一行占满，「跳过此版本」「稍后」放第二行；还放不下再全部竖排。
 * 「下载并安装」与「下载中…」取较宽的，下载开始时布局不跳。
 */
@Composable
private fun UpdateButtons(rel: Updater.Release, inst: Boolean) {
    val skip = tr("跳过此版本"); val later = tr("稍后"); val primary = if (inst) tr("下载中…") else tr("下载并安装")
    val priColors = ButtonDefaults.textButtonColorsPrimary()
    // 左右内边距 12dp（miuix 默认 16dp）：中文在 460dp 卡片里一行三个时留出余量，Windows 雅黑下也不贴边
    val pad = PaddingValues(horizontal = 12.dp, vertical = 13.dp)
    androidx.compose.ui.layout.SubcomposeLayout(Modifier.fillMaxWidth()) { c ->
        val gap = 10.dp.roundToPx()
        val w = c.maxWidth
        fun natural(key: String, text: String, colors: top.yukonga.miuix.kmp.basic.TextButtonColors? = null) =
            subcompose(key) { if (colors != null) TextButton(text, onClick = {}, colors = colors, insideMargin = pad) else TextButton(text, onClick = {}, insideMargin = pad) }
                .maxOf { it.maxIntrinsicWidth(androidx.compose.ui.unit.Constraints.Infinity) }
        val wS = natural("m-skip", skip); val wL = natural("m-later", later)
        val wP = maxOf(natural("m-pri", tr("下载并安装"), priColors), natural("m-pri2", tr("下载中…"), priColors))
        val mode = when {
            maxOf(wS, wL, wP) <= (w - gap * 2) / 3 -> 1
            maxOf(wS, wL) <= (w - gap) / 2 && wP <= w -> 2
            else -> 3
        }
        UpdateProbe.buttonRows = mode
        UpdateProbe.buttonInfo = "skip=$wS later=$wL main=$wP / 宽 $w"
        val real = subcompose("real-$mode") {
            val gapDp = 10.dp
            @Composable fun bSkip(m: Modifier) = TextButton(skip, enabled = !inst, modifier = m, insideMargin = pad, onClick = { AutoUpdate.skip() })
            @Composable fun bLater(m: Modifier) = TextButton(later, enabled = !inst, modifier = m, insideMargin = pad, onClick = { AutoUpdate.later() })
            @Composable fun bPri(m: Modifier) = TextButton(primary, enabled = !inst && rel.installer() != null, modifier = m, colors = priColors, insideMargin = pad, onClick = { AutoUpdate.install(rel) })
            when (mode) {
                1 -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gapDp)) { bSkip(Modifier.weight(1f)); bLater(Modifier.weight(1f)); bPri(Modifier.weight(1f)) }
                2 -> Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(gapDp)) {
                    bPri(Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gapDp)) { bSkip(Modifier.weight(1f)); bLater(Modifier.weight(1f)) }
                }
                else -> Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(gapDp)) { bPri(Modifier.fillMaxWidth()); bSkip(Modifier.fillMaxWidth()); bLater(Modifier.fillMaxWidth()) }
            }
        }.map { it.measure(c.copy(minHeight = 0)) }
        val h = real.maxOfOrNull { it.height } ?: 0
        layout(w, h) { real.forEach { it.place(0, 0) } }
    }
}

@Composable
private fun ConsentDialog() {
    var stats by remember { mutableStateOf(true) }
    Overlay({}) {
        Text(tr("帮助改进 MicMask"), fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Hint(tr("电脑版和手机版用同一个后台：读取公告、赞赏墙。点「确定」后会上报基础统计：启动次数、公告和推荐位的曝光与点击，以及版本号、系统语言和随机安装 ID（不含 Windows 版本）。"))
        Hint(tr("勾选后还会上报匿名使用统计：Windows 版本、功能使用次数（开始接收/发送、用的输入类型）和崩溃类名。不含声音、设备名、IP、配对码或任何个人信息。随时可在「设置」里关闭。"))
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { stats = !stats }.padding(vertical = 4.dp)) {
            top.yukonga.miuix.kmp.basic.Checkbox(state = androidx.compose.ui.state.ToggleableState(stats), onClick = { stats = !stats })
            Text(tr("同意匿名使用统计"), Modifier.padding(start = 8.dp), fontSize = S14)
        }
        TextButton(tr("确定"), modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary(), onClick = { DeskBeacon.acceptConsent(stats) })
    }
}

@Composable
private fun NoticeDialog(n: DeskBeacon.Notice, blocking: Boolean) {
    LaunchedEffect(n.id) { if (!blocking) DeskBeacon.markShown(n) }
    var left by remember(n.id) { mutableStateOf(if (n.force == "ack") n.ackSeconds.coerceIn(0, 60) else 0) }
    LaunchedEffect(n.id) { while (left > 0) { delay(1000); left-- } }
    fun done() { Dlg.noticeQueue = Dlg.noticeQueue.filter { it.id != n.id } }
    Overlay({ if (!blocking && n.force != "ack") done() }) {
        Text(n.title, fontSize = 17.sp, fontWeight = FontWeight.Bold, color = if (n.kind == "risk" || blocking) errC() else MiuixTheme.colorScheme.onSurface)
        SelectionContainer { Text(noticeMd(n.body), fontSize = S13, color = sub()) }
        n.buttons.filter { it.url != null }.forEach { b -> Link(b.text.ifEmpty { tr("打开") }) { DeskBeacon.clicked(n, b.text); openUrl(b.url!!) } }
        if (blocking) Hint(tr("维护期间暂停使用，结束后会自动恢复。"), errC())
        else Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (n.force == "none" && n.frequency != "once") TextButton(tr("不再提示"), modifier = Modifier.weight(1f), onClick = { DeskBeacon.markMuted(n); done() })
            TextButton(if (n.force == "ack") (if (left > 0) tr("我已阅读（{0}）", left) else tr("我已阅读")) else tr("知道了"), enabled = left == 0, modifier = Modifier.weight(1f),
                colors = ButtonDefaults.textButtonColorsPrimary(), onClick = { if (n.force == "ack") DeskBeacon.markAcked(n); done() })
        }
    }
}

/** 传音页顶部的横幅公告（style=banner，可关闭，本次启动内不再显示） */
@Composable
private fun NoticeBanners() {
    if (!DeskBeacon.enabled) return
    val rev = DeskBeacon.configRev
    var closed by remember { mutableStateOf(setOf<Long>()) }
    val list = remember(rev) { DeskBeacon.pending().filter { it.style == "banner" && it.force == "none" } }
    list.filter { it.id !in closed }.take(2).forEach { n ->
        LaunchedEffect(n.id) { DeskBeacon.markShown(n) }
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(pri().copy(alpha = 0.10f)).padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Text(n.title, fontSize = S13, fontWeight = FontWeight.SemiBold); if (n.body.isNotBlank()) Text(noticeMd(n.body), fontSize = S12, color = sub()) }
            n.buttons.firstOrNull { it.url != null }?.let { b -> Link(b.text.ifEmpty { tr("打开") }) { DeskBeacon.clicked(n, b.text); openUrl(b.url!!) } }
            Link(tr("关闭")) { closed = closed + n.id }
        }
    }
}

@Composable
private fun RenameDialog(d: SavedDev) {
    var name by remember(d.id) { mutableStateOf(d.title) }
    fun save() { SavedDevices.update(d.id) { it.copy(alias = if (name.trim() == it.name) "" else name.trim()) }; Dlg.rename = null }
    Overlay({ Dlg.rename = null }, onEnter = ::save) {
        Text(tr("重命名"), fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Hint(tr("设备 ID {0}…（按 ID 识别，改名不影响连接）", d.id.take(8)))
        TextField(value = name, onValueChange = { name = it.take(40) }, label = tr("名字"), singleLine = true, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(tr("取消"), onClick = { Dlg.rename = null }, modifier = Modifier.weight(1f))
            TextButton(tr("保存"), modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary(), onClick = ::save)
        }
    }
}

/** 删除已保存设备前确认（C9，12-09）：删了要重新输入配对码才能连 */
@Composable
private fun DeleteDialog(d: SavedDev) {
    fun del() { SavedDevices.remove(d.id); DeskLink.addLog("已删除保存的设备 ${d.title}（${d.id.take(8)}…）"); Dlg.delete = null }
    Overlay({ Dlg.delete = null }, onEnter = ::del) {
        Text(tr("删除「{0}」？", d.title), fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Hint(tr("删除后不再自动连接它；下次要连接需要重新输入手机上的 6 位配对码。"))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(tr("取消"), onClick = { Dlg.delete = null }, modifier = Modifier.weight(1f))
            TextButton(tr("删除"), modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary(), onClick = ::del)
        }
    }
}

@Composable
private fun ClosePrompt() {
    Overlay({ Ui.closePrompt = false }, onEnter = { Settings.set("close_action", "tray"); Ui.closePrompt = false; Ui.hideToTray() }) {
        Text(tr("关闭窗口后…"), fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Hint(tr("最小化到托盘：窗口收起，接收 / 发送 / 自动连接继续在后台工作；单击托盘图标再打开。直接退出：停止所有收发。以后可在「设置」里改。"))
        TextButton(tr("最小化到托盘（推荐）"), modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary(), onClick = {
            Settings.set("close_action", "tray"); Ui.closePrompt = false; Ui.hideToTray()
        })
        TextButton(tr("直接退出"), modifier = Modifier.fillMaxWidth(), onClick = { Settings.set("close_action", "exit"); Ui.closePrompt = false; AppExit.quit() })
    }
}

// ================================================================ 设置

/** 下载镜像（与手机端同一套）：自动测速 / 始终直连 + 自定义镜像 + 测速 */
@Composable
private fun UpdateMirrorSettings() {
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf(Updater.mode) }
    WindowDropdownPreference(items = listOf(tr("自动（直连与镜像测速，选快的）"), tr("始终直连 GitHub")), selectedIndex = mode, title = tr("更新下载源"),
        summary = tr("国内下载慢时用镜像加速；安装包都会按 Release 的 SHA-256 校验"), onSelectedIndexChange = { mode = it; Updater.mode = it })
    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        var text by remember { mutableStateOf(Updater.userMirrors.joinToString("\n")) }
        var bad by remember { mutableStateOf("") }
        TextField(value = text, onValueChange = { v -> text = v.take(1000)
            val ls = v.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val ok = ls.mapNotNull { Updater.normalizeMirror(it) }
            bad = if (ok.size < ls.size) tr("有 {0} 行不是有效地址，已忽略", ls.size - ok.size) else ""
            Updater.userMirrors = ok
        }, label = tr("自定义镜像（每行一个，如 https://gh-proxy.com；填了就优先用，最后直连）"), singleLine = false, minLines = 2, maxLines = 5, modifier = Modifier.fillMaxWidth())
        if (bad.isNotEmpty()) Hint(bad, errC())
        var res by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Link(if (busy) tr("测速中…") else tr("测速"), enabled = !busy) {
                busy = true; res = ""
                scope.launch {
                    val r = withContext(Dispatchers.IO) { runCatching { Updater.speedTestAll() } }
                    res = r.getOrNull()?.sortedByDescending { it.bps }?.joinToString("  ") { "${Updater.nameOf(it.base)} ${if (it.ok) "%.0f KB/s".format(it.bps / 1024) else "×"}" } ?: tr("测速失败")
                    busy = false
                }
            }
        }
        if (res.isNotEmpty()) SelectionContainer { Hint(res) }
    }
}

@Composable
private fun SettingsPage() {
    Page(tr("设置")) {
        // 12-19：设置按用途分组（只挪位置，开关、文案、字号不变）
        Section(tr("外观与语言")) {
            WindowDropdownPreference(items = listOf(tr("跟随系统"), "简体中文", "English"), selectedIndex = I18n.lang, title = tr("语言"), onSelectedIndexChange = { I18n.set(it) })
            AppearanceRow()
            var render by remember { mutableStateOf(if (Settings.get("render_api") == "SOFTWARE") 1 else 0) }
            WindowDropdownPreference(items = listOf(tr("自动（显卡加速，默认）"), tr("软件渲染（更省内存）")), selectedIndex = render, title = tr("界面渲染"),
                summary = tr("软件渲染约少占 30 MB 内存，界面动画时 CPU 略高；重启 MicMask 后生效。当前：{0}", Ui.renderApi),
                onSelectedIndexChange = { render = it; Settings.set("render_api", if (it == 1) "SOFTWARE" else "") })
        }
        Section(tr("启动与托盘")) {
            // 12-19（用户定）：「点关闭按钮时」放在「开机时在托盘启动」上面
            val ca = Settings.get("close_action")
            var close by remember { mutableStateOf(when (ca) { "exit" -> 1; "tray" -> 0; else -> 2 }) }
            WindowDropdownPreference(items = listOf(tr("最小化到托盘"), tr("直接退出"), tr("每次询问")), selectedIndex = close, title = tr("点关闭按钮时"),
                summary = if (!Ui.trayOk) tr("这台电脑不支持托盘图标，关闭即退出") else tr("托盘里收发继续工作；托盘菜单可开始/停止接收和发送、退出"),
                onSelectedIndexChange = { close = it; Settings.set("close_action", when (it) { 0 -> "tray"; 1 -> "exit"; else -> "" }) })
            AutoStartRow()
            SwitchPreference(checked = Ui.releaseOnTray, onCheckedChange = { Ui.releaseOnTray = it; Settings.setBool("tray_release", it) }, title = tr("缩到托盘时释放窗口"),
                summary = tr("开：关到托盘时销毁窗口，更省内存，从托盘恢复稍慢；关（默认）：只隐藏窗口，恢复即时，隐藏期间暂停界面刷新"))
            TrayNotifyRow()
            var restore by remember { mutableStateOf(Settings.getBool("rx_restore", true)) }
            SwitchPreference(checked = restore, onCheckedChange = { restore = it; Settings.setBool("rx_restore", it) }, title = tr("启动时恢复接收"),
                summary = tr("上次退出时开着「接收」，下次启动自动打开"))
        }
        Section(tr("网络与连接")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                var name by remember { mutableStateOf(DeskLink.deviceName) }
                Hint(tr("手机扫描列表和握手里显示的名字（mDNS 广播用它）。默认「{0}」。", DeskLink.defaultName()))
                TextField(value = name, onValueChange = { name = it.take(40) }, label = tr("设备名"), singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TextButton(tr("恢复默认"), onClick = { name = DeskLink.defaultName(); DeskLink.setName(name) }, modifier = Modifier.weight(1f))
                    TextButton(tr("保存"), enabled = name.trim() != DeskLink.deviceName, onClick = { DeskLink.setName(name) }, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
                }
            }
            var usbAuto by remember { mutableStateOf(DeskAdb.auto) }
            SwitchPreference(checked = usbAuto, onCheckedChange = { usbAuto = it; DeskAdb.auto = it }, title = tr("USB 自动连接"),
                summary = tr("电脑上装了 adb 时：电脑「接收」开着，USB 连着并允许调试的手机自动做端口映射（adb reverse {0}），手机发送填 127.0.0.1 即可；关闭接收、关掉这个开关或退出 MicMask 时撤销映射（不再一直占着手机的 {0} 端口）。MicMask 安装包不附带 adb（可在下方一键从 Google 官方下载）", MmLink.DEFAULT_PORT))
            // 12-17 fb405：自动连接走哪路
            var usbRoute by remember { mutableStateOf(UsbFwd.routePref) }
            WindowDropdownPreference(items = listOf(tr("WLAN 优先，断了走 USB"), tr("USB 优先"), tr("只用 WLAN")), selectedIndex = usbRoute, title = tr("自动连接走 USB"),
                summary = tr("USB 连着并允许调试的手机，电脑还会做 adb forward（电脑 127.0.0.1:{0} 起 → 手机「接收」{1}），列表里显示「（USB）」，电脑发送 / 请手机代为变声可直接走 USB。自动连接：默认 WLAN 连不上时改走 USB，WLAN 恢复后不打断正在进行的连接", UsbFwd.BASE, MmLink.DEFAULT_PORT),
                onSelectedIndexChange = { usbRoute = it; UsbFwd.routePref = it; DeskLink.addLog("自动连接走 USB：${listOf("WLAN 优先，断了走 USB", "USB 优先", "只用 WLAN")[it]}") })
            // 12-09：指定 adb 路径（PATH 里只有旧 adb 时用；留空 = 自动找，低于 1.0.32 的跳过）
            Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                var adbPath by remember { mutableStateOf(Settings.get("adb_path")) }
                TextField(value = adbPath, onValueChange = { adbPath = it.take(260) }, label = tr("adb 路径（留空 = 自动找：一键下载的 → PATH → SDK；需要 1.0.32 以上）"), singleLine = true, modifier = Modifier.fillMaxWidth())
                Row {
                    Link(tr("保存 adb 路径")) { Settings.set("adb_path", adbPath.trim().trim('"')); DeskAdb.pathChanged(); Thread({ DeskAdb.startWatch() }, "mm-adb-start").apply { isDaemon = true; start() } }
                    if (AdbDownload.installedText == null) AdbDlLink()
                    Link(tr("打开 Platform-Tools 官方下载页")) { openUrl(DeskAdb.PLATFORM_TOOLS_URL) }
                }
                // 12-19（用户定）：已下载时「重新下载 / 删除」单独一行，在上面一行下面
                if (AdbDownload.installedText != null) Row { AdbDlActions() }
                AdbDlSettingsRow()
                if (DeskAdb.tooOld != null) Hint(DeskAdb.missingText(), errC())
            }
        }
        TailscaleSection()
        Section(tr("音频")) {
            // C9（12-09）：「自动连接」开关只留传音页「手机」卡里那一个（两处是同一个设置）
            var nat by remember { mutableStateOf(NativeAudio.enabledSetting) }
            SwitchPreference(checked = nat, onCheckedChange = { nat = it; NativeAudio.enabledSetting = it }, title = tr("低延迟音频引擎（WASAPI）"),
                summary = if (!NativeAudio.ready) tr("正在检测…") else if (NativeAudio.load() == null) tr("不可用：{0}。正在用 DirectSound（兼容模式）", NativeAudio.loadError)
                    else tr("开：WASAPI 共享模式，延迟更低，并支持按应用抓声音；关：DirectSound（兼容模式）。打不开的设备会自动回退。下次开始收发时生效"))
        }
        HotkeySection()
        Section(tr("更新")) {
            var upd by remember { mutableStateOf(Settings.getBool("upd_auto", true)) }
            SwitchPreference(checked = upd, onCheckedChange = { upd = it; Settings.setBool("upd_auto", it) }, title = tr("自动检查更新"),
                summary = tr("启动几秒后在后台检查一次，之后每 12 小时检查一次；发现新版本弹窗提示（正在传音时等空闲再弹），不会自动下载。关掉后只在「关于」页手动检查"))
            var chan by remember { mutableStateOf(if (Updater.beta) 1 else 0) }
            WindowDropdownPreference(items = listOf(tr("正式版"), tr("测试版")), selectedIndex = chan, title = tr("更新通道"),
                summary = if (chan == 1) tr("测试版：提示所有电脑版新版本（含 alpha / beta 测试版）") else tr("正式版：只提示正式发布的版本，不提示测试版"),
                onSelectedIndexChange = { chan = it; Updater.beta = it == 1 })
            UpdateMirrorSettings()
        }
        // 12-19（用户定）：隐私与数据、帮助重新设计：两条纯说明并进备份 / 恢复的副标题（单独成条和可点条目长得一样，容易混淆），备份 / 恢复、使用说明 / 引导改成整行可点的条目（同手机「关于」页样式）
        Section(tr("隐私与数据")) {
            if (DeskBeacon.enabled) {
                SwitchPreference(checked = DeskBeacon.analytics, onCheckedChange = { DeskBeacon.enableAnalytics(it) }, title = tr("匿名使用统计"),
                    summary = if (DeskBeacon.analytics) tr("只上报随机安装 ID、版本、Windows 版本、功能使用次数和崩溃类名，不含声音、设备名、IP、配对码和个人信息")
                        else tr("已关：只上报基础统计（启动次数、公告和推荐的曝光点击）"))
            } else BasicComponent(title = tr("匿名使用统计"), summary = tr("统计 / 公告 / 赞赏墙：本版本未启用（构建时没有配置后台密钥），不会发出任何统计请求。"))
            BackupRow()
        }
        Section(tr("帮助")) {
            ArrowPreference(title = tr("使用说明"), summary = tr("每个功能怎么用、常见问题怎么排查"), onClick = { Ui.openManual() })
            ArrowPreference(title = tr("重新显示使用引导"), summary = tr("回到传音页，重新显示三个使用场景"), onClick = { Guide.reopen(); Ui.page = 0 })
        }
    }
}

/** C7（12-09）：开机时在托盘启动（写当前用户的 Run 启动项，带 --tray；默认关）。状态以注册表为准，后台读 */
@Composable
private fun AutoStartRow() {
    var on by remember { mutableStateOf<Boolean?>(null) }
    var busy by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { on = withContext(Dispatchers.IO) { AutoStart.enabled() } }
    SwitchPreference(checked = on == true, enabled = AutoStart.supported && on != null && !busy, title = tr("开机时在托盘启动"),
        summary = (if (!AutoStart.supported) tr("只有安装版可用") else tr("登录 Windows 后自动在托盘里启动 MicMask（不弹窗口）；配合「启动时恢复接收」可常驻当电脑麦克风。写在当前用户的启动项里，卸载时清除")) +
            if (err.isNotEmpty()) "\n" + err else "",
        onCheckedChange = { v ->
            busy = true; err = ""
            scope.launch {
                val ok = withContext(Dispatchers.IO) { AutoStart.set(v) }
                on = withContext(Dispatchers.IO) { AutoStart.enabled() }
                if (!ok) err = tr("写入启动项失败，详见日志")
                busy = false
            }
        })
}

// ================================================================ 关于 / 更新 / 公告 / 赞赏

// ================================================================ 推荐位

private val slotImgCache = java.util.concurrent.ConcurrentHashMap<String, androidx.compose.ui.graphics.ImageBitmap>()
private val slotImgFailed = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

/** 推荐位图标：最多 1 MB，缩到 160px 内；失败的地址本次启动不再试 */
private fun loadSlotImage(u: String): androidx.compose.ui.graphics.ImageBitmap? {
    slotImgCache[u]?.let { return it }
    if (u in slotImgFailed || !u.startsWith("https://")) return null
    return runCatching {
        val c = java.net.URL(u).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 10000; c.setRequestProperty("User-Agent", "MicMask-Desktop/${BuildInfo.VERSION}")
        val bytes = c.inputStream.use { it.readNBytes(1 shl 20) }
        val src = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(bytes))!!
        val k = minOf(1.0, 160.0 / minOf(src.width, src.height))
        val w = maxOf(1, (src.width * k).toInt()); val h = maxOf(1, (src.height * k).toInt())
        val dst = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        dst.createGraphics().apply { setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR); drawImage(src, 0, 0, w, h, null); dispose() }
        dst.toComposeImageBitmap().also { slotImgCache[u] = it }
    }.onFailure { slotImgFailed += u }.getOrNull()
}

/** 自营推荐位卡片（位置 about / home_bottom），外形照手机 BeaconSlotCard：图标 + 标题 + 副标题，右上「推广」标签和关闭 */
@Composable
private fun SlotCard(position: String) {
    val s = DeskBeacon.slot(position) ?: return
    LaunchedEffect(s.id, position) { DeskBeacon.slotViewed(s, position) }
    var img by remember(s.image) { mutableStateOf(s.image?.let { slotImgCache[it] }) }
    LaunchedEffect(s.image) { val u = s.image; if (u != null && img == null) img = withContext(Dispatchers.IO) { loadSlotImage(u) } }
    Card(Modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().clickable(enabled = s.url != null) { DeskBeacon.openSlot(s, position) }) {
            Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                img?.let {
                    androidx.compose.foundation.Image(it, null, Modifier.size(52.dp).clip(RoundedCornerShape(12.dp)), contentScale = androidx.compose.ui.layout.ContentScale.Crop)
                    Spacer(Modifier.width(12.dp))
                }
                Column(Modifier.weight(1f).padding(end = 72.dp)) {
                    Text(s.title, fontSize = S14, fontWeight = FontWeight.Medium, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    if (s.subtitle.isNotBlank()) Text(s.subtitle, fontSize = S12, color = sub(), maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
            }
            Row(Modifier.align(Alignment.TopEnd).padding(top = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(tr("推广"), fontSize = 10.sp, color = sub(), modifier = Modifier.clip(RoundedCornerShape(4.dp)).background(MiuixTheme.colorScheme.secondaryContainer).padding(horizontal = 5.dp, vertical = 1.dp))
                Text("✕", fontSize = S12, color = sub(), modifier = Modifier.clip(RoundedCornerShape(12.dp)).clickable { DeskBeacon.dismissSlot(s, position) }.padding(horizontal = 8.dp, vertical = 4.dp))
            }
        }
    }
}

@Composable
private fun AboutPage() {
    var wall by remember { mutableStateOf<DeskBeacon.Wall?>(null) }
    var wallState by remember { mutableStateOf(0) }   // 0 加载中 1 成功 2 失败
    var wallAsOf by remember { mutableStateOf(0L) }  // 12-24：名单来自 GitHub 快照 / 本地缓存时对应的时间（秒），0 = 实时
    LaunchedEffect(Unit) {
        // 打开关于页：开着自动检查且 10 分钟内没查过时补查一次（按自动检查处理：失败不提示、跳过的版本不弹窗）
        if (Settings.getBool("upd_auto", true) && !AutoUpdate.checking && System.currentTimeMillis() - AutoUpdate.lastCheckAt > 10 * 60_000L)
            launch(Dispatchers.IO) { AutoUpdate.check(manual = false) }
        if (DeskBeacon.enabled) {
            // 打开关于页时配置超过 10 分钟就重拉：网页付款后不用重启就能看到赞助生效、推广隐藏
            launch(Dispatchers.IO) { DeskBeacon.refreshIfStale(10 * 60_000L) }
        }
        // 12-19：名单不依赖后台密钥（GitHub 名单 / 本地缓存兜底，同手机）
        val r = withContext(Dispatchers.IO) { runCatching { DeskBeacon.sponsors() } }
        wall = r.getOrNull(); wallState = if (r.isSuccess && wall != null) 1 else 2
        wallAsOf = if (r.isSuccess && DeskBeacon.wallSrc != WallSrc.LIVE) DeskBeacon.wallAsOf else 0L
    }
    val rev = DeskBeacon.configRev
    val notices = remember(rev) { DeskBeacon.notices() }
    Page(tr("关于")) {
        // 12-19（用户定）：「版本」卡重新排版：顶部版本信息三行，检查更新 / 使用说明 / 问题反馈 / 交流群 / 频道改成整行可点的条目（同手机「关于」页）；
        // SmartScreen 与杀软说明只留在使用说明里（能打开关于页说明已经装好了）
        Section(tr("版本")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                // 12-19（用户定，第二版）：整行条目在宽窗口右边太空 → 左边版本信息、右边「检查更新」按钮；下面四个入口做成等宽方块，宽窗口一行四个，窄窗口两行两个
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(tr("MicMask 电脑版"), fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                        Text(BuildInfo.VERSION + " · " + (if (Updater.beta) tr("测试版通道") else tr("正式版通道")) + " · GPL-3.0", fontSize = S13, color = sub())
                        Text(tr("音频引擎：{0}", if (!NativeAudio.ready) tr("正在检测…") else if (NativeAudio.available) tr("WASAPI（mmaudio v{0}，Windows build {1}）", NativeAudio.version, NativeAudio.winBuild) else tr("DirectSound（{0}）", NativeAudio.loadError.ifEmpty { tr("设置里关掉了 WASAPI") })), fontSize = S12, color = sub())
                    }
                    Spacer(Modifier.width(16.dp))
                    val rel = AutoUpdate.found
                    val busy = AutoUpdate.installing || AutoUpdate.checking
                    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(if (rel != null && !AutoUpdate.installing) tr("发现新版本") else tr("检查更新"), enabled = !busy,
                            colors = if (rel != null) ButtonDefaults.textButtonColorsPrimary() else ButtonDefaults.textButtonColors(),
                            onClick = { if (rel != null) AutoUpdate.reopen() else Thread({ AutoUpdate.check(manual = true) }, "mm-upd-check").apply { isDaemon = true; start() } })
                        if (AutoUpdate.status.isNotEmpty()) Text(AutoUpdate.status, fontSize = S12, color = sub(), maxLines = 2, modifier = Modifier.widthIn(max = 320.dp))
                    }
                }
                val tiles = listOf<Triple<String, String, () -> Unit>>(
                    Triple(tr("使用说明"), tr("每个功能怎么用"), { Ui.openManual() }),
                    Triple(tr("问题反馈"), "GitHub Issues", { openUrl("https://github.com/Taocrypt/MicMask/issues") }),
                    Triple(tr("QQ 交流群"), "780988679", { openUrl("https://qm.qq.com/q/WHDZb3bXws") }),
                    Triple(tr("腾讯频道"), QqChannel.NO, { QqChannel.note = if (QqChannel.open()) "" else tr("没能打开浏览器，已复制频道号 {0}，请在 QQ 里搜索加入", QqChannel.NO) }),
                )
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val perRow = if (maxWidth >= 640.dp) 4 else 2
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        tiles.chunked(perRow).forEach { row ->
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                row.forEach { (t, sub0, go) ->
                                    Column(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(MiuixTheme.colorScheme.secondaryContainer)
                                        .clickable(onClick = go).padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(t, fontSize = S14, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                        Text(sub0, fontSize = S12, color = sub(), maxLines = 1)
                                    }
                                }
                            }
                        }
                    }
                }
                if (QqChannel.note.isNotEmpty()) Hint(QqChannel.note)
            }
        }
        SlotCard("about")
        Section(tr("公告")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                when {
                    !DeskBeacon.enabled -> Hint(tr("本版本未启用（构建时没有配置后台密钥）。"))
                    rev == 0 -> Hint(tr("加载中…"))
                    DeskBeacon.configFailed -> Hint(tr("公告暂时无法加载，稍后再看"))
                    notices.isEmpty() -> Hint(tr("暂无公告"))
                    else -> notices.forEach { n ->
                        Text(n.title, fontSize = S14, fontWeight = FontWeight.SemiBold, color = if (n.kind == "risk") errC() else MiuixTheme.colorScheme.onSurface)
                        SelectionContainer { Text(noticeMd(n.body), fontSize = S12, color = sub()) }
                        n.buttons.filter { it.url != null }.forEach { b -> Link(b.text.ifEmpty { tr("打开") }) { DeskBeacon.clicked(n, b.text); openUrl(b.url!!) } }
                    }
                }
            }
        }
        Section(tr("赞赏")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                // 12-19（用户定）：赞赏墙 / 贡献墙改成和手机一样的弹幕样式（DeskSponsorWall.kt）
                SponsorWallView(if (wallState == 1) wall else null, when {
                    wallState == 0 -> tr("名单加载中…")
                    else -> tr("名单暂时无法加载，稍后再看")
                }, asOf = wallAsOf)
                if (DeskBeacon.enabled) SponsorBox(wall?.plans.orEmpty()) else Link(tr("赞赏作者（爱发电）")) { openUrl(DeskBeacon.donateUrl()) }
            }
        }
        Section(tr("第三方组件")) {
            Column(Modifier.padding(16.dp)) {
                Hint(tr("Compose Multiplatform、miuix（Apache-2.0）、Concentus/Opus（BSD-3-Clause）、JmDNS（Apache-2.0）、JSON-java（Public Domain）、JNA（Apache-2.0）、QR Code generator（Nayuki，MIT）、VB-CABLE（VB-Audio Software，捐赠软件，vb-cable.com）。详见安装目录与仓库 NOTICE.md。"))
            }
        }
    }
}

/**
 * 赞赏 / 赞助（照手机 SponsorDialog 的文案与结果提示）：赞助者显示「感谢支持！推广已隐藏」；设备 ID（= Beacon 安装 ID，
 * 下单 custom_order_id、config、绑定用的都是它）可复制；档位按钮跳爱发电（自动关联本机）；「已赞助？输入订单号」手动绑定。
 */
@Composable
private fun SponsorBox(plans: List<DeskBeacon.Plan>) {
    val scope = rememberCoroutineScope()
    var bindMode by remember { mutableStateOf(false) }
    var orderNo by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    var copied by remember { mutableStateOf(false) }
    val until = DeskBeacon.sponsorUntil
    val fmt = remember { java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US) }
    if (until > System.currentTimeMillis()) {
        Text(tr("感谢支持！推广已隐藏"), fontSize = S14, fontWeight = FontWeight.SemiBold, color = pri())
        Hint(tr("感谢支持！本设备的推广已隐藏至 {0}。", fmt.format(java.util.Date(until))))
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Hint(tr("设备 ID"))
            SelectionContainer { Text(DeskBeacon.installId, fontSize = S13, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, maxLines = 1) }
        }
        Link(if (copied) tr("设备 ID 已复制") else tr("复制")) {
            runCatching { java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(DeskBeacon.installId), null) }
            copied = true
        }
    }
    if (!bindMode) {
        Hint(tr("从这里付款会自动关联本设备：名字上赞赏墙，赞助期内我所有 App 的推广都会关闭（付款后重启 App 生效）。留言随意写，不用填任何编号。"))
        Row(verticalAlignment = Alignment.CenterVertically) {
            plans.forEach { p -> Link(if (p.price.isNotBlank()) "${p.title} · ¥${p.price}" else p.title) { openUrl(DeskBeacon.donateUrl(p.id)) } }
            Link(if (plans.isEmpty()) tr("赞赏作者（爱发电）") else tr("自选金额")) { openUrl(DeskBeacon.donateUrl(null)) }
            Link(tr("已赞助？输入订单号")) { bindMode = true; msg = null }
        }
    } else {
        Hint(tr("在网页上付款、换了手机或重装后，在爱发电「我的订单」里复制订单号填到这里。每位赞助者最多同时关联 3 台设备，新关联的会替换最早那台。"))
        TextField(value = orderNo, onValueChange = { v -> orderNo = v.filter { it.isLetterOrDigit() }.take(40) }, label = tr("爱发电订单号"), singleLine = true, modifier = Modifier.fillMaxWidth())
        msg?.let { Hint(it) }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(tr("返回"), onClick = { bindMode = false; msg = null }, modifier = Modifier.weight(1f))
            TextButton(if (busy) tr("关联中…") else tr("关联本设备"), enabled = !busy && orderNo.length >= 10, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary(), onClick = {
                busy = true; msg = null
                scope.launch {
                    val r = withContext(Dispatchers.IO) { DeskBeacon.bindSponsor(orderNo) }
                    busy = false
                    msg = bindMessage(r, fmt)
                }
            })
        }
    }
}

/** 绑定结果提示（文案同手机 SponsorDialog） */
fun bindMessage(r: DeskBeacon.BindResult, fmt: java.text.SimpleDateFormat = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)): String = when (r.code) {
    "ok" -> tr("已关联，推广已隐藏至 {0}。", fmt.format(java.util.Date(r.until))) +
        (if (r.evicted > 0) tr("（每位赞助者最多 {0} 台设备，已替换最早绑定的设备）", r.maxDevices) else "")
    "not_found" -> tr("没找到这个订单，请检查订单号；刚付款的话等一两分钟再试。")
    "limit" -> if (r.nextAt > 0) tr("这笔赞助用订单号关联的次数已用完（每 30 天最多 3 次），{0} 后可再试，或在交流群联系作者。", fmt.format(java.util.Date(r.nextAt)))
        else tr("这笔赞助用订单号关联的次数已用完（每 30 天最多 3 次），请稍后再试或在交流群联系作者。")
    "expired" -> tr("这笔赞助已经到期了。")
    "rate_limited" -> tr("尝试太频繁，请一小时后再试。")
    "network" -> tr("网络连接失败，请稍后再试。")
    else -> tr("暂时无法关联（{0}），请稍后再试。", r.code)
}

/** 电脑版手册网页版 */
const val MANUAL_URL = Manual.WEB_URL

// ================================================================ 日志

/**
 * 日志页。C9（12-09 第二批）：惰性列表（LazyColumn，只组合看得见的行，不再一次组合 400 行）+ 关键字过滤 + 「跟随最新」（新日志到来时滚到底）。
 * 页面本身不滚动（列表自己滚），所以不用 Page()。
 */
@Composable
private fun LogPage() {
    var lv by remember { mutableStateOf(0) }   // 0 全部 1 W+E 2 只看 E
    var q by remember { mutableStateOf("") }
    var follow by remember { mutableStateOf(true) }
    val all = DeskLog.tail
    val shown = all.filter { when (lv) { 1 -> it.level == 'W' || it.level == 'E'; 2 -> it.level == 'E'; else -> true } }
        .let { l -> if (q.isBlank()) l else l.filter { it.line().contains(q.trim(), ignoreCase = true) } }.takeLast(2000)
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(shown.size, follow) { if (follow && shown.isNotEmpty()) listState.scrollToItem(shown.lastIndex) }
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Column {
            Text(tr("日志"), fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text(tr("反馈问题时请点「导出日志」把 zip 发给作者；日志已脱敏，不含声音和配对码"), fontSize = S13, color = sub())
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(tr("全部"), tr("警告和错误"), tr("只看错误")).forEachIndexed { i, t ->
                Text(t, fontSize = S13, color = if (lv == i) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.clip(RoundedCornerShape(14.dp)).background(if (lv == i) pri() else MiuixTheme.colorScheme.secondaryContainer).clickable { lv = i }.padding(horizontal = 12.dp, vertical = 5.dp))
            }
            Spacer(Modifier.weight(1f))
            Link(if (follow) tr("跟随最新：开") else tr("跟随最新：关")) { follow = !follow }
            var copied by remember { mutableStateOf(false) }
            LaunchedEffect(copied) { if (copied) { delay(1500); copied = false } }
            Link(if (copied) tr("已复制") else tr("复制")) { copyText(shown.joinToString("\n") { it.line() }); copied = true }
            Link(tr("清空")) { DeskLog.clearView() }
            ExportLink()
        }
        TextField(value = q, onValueChange = { q = it.take(80) }, label = tr("搜索日志（关键字）"), singleLine = true, modifier = Modifier.fillMaxWidth())
        // 12-19（用户定）：文件位置、打开文件夹从设置页「隐私与数据」挪到这里
        Hint(tr("设置与已保存设备存在 {0}", Settings.dir.path))
        Hint(tr("日志文件：{0}（按天保存，保留最近 7 个文件、最多 20 MB）", DeskLog.dir.path) + (if (q.isNotBlank()) "  ·  " + tr("匹配 {0} 行", shown.size) else ""))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Link(tr("打开设置文件夹")) { runCatching { java.awt.Desktop.getDesktop().open(Settings.dir) } }
            Link(tr("打开日志文件夹")) { runCatching { java.awt.Desktop.getDesktop().open(DeskLog.dir) } }
        }
        Card(Modifier.fillMaxWidth().weight(1f)) {
            SelectionContainer {
                androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxSize().padding(14.dp), state = listState) {
                    if (shown.isEmpty()) item { Text(tr("（暂无）"), fontSize = 11.sp, color = sub()) }
                    items(shown.size) { i ->
                        val e = shown[i]
                        Text(e.line(), fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                            color = when (e.level) { 'E' -> errC(); 'W' -> Color(0xFFE08A00); else -> sub() })
                    }
                }
            }
        }
    }
}

/** 「导出日志」：先弹对话框填标题与问题描述，再打包到桌面并在资源管理器里选中 */
@Composable
private fun ExportLink() {
    // 12-24（用户定）：长按「导出日志」跳过对话框直接导出（标题、问题描述留空），导出到同一位置并在资源管理器里选中
    val qs = rememberCoroutineScope()
    Link(tr("导出日志"), onLongClick = {
        if (!ExportUi.quick) {
            ExportUi.quick = true
            qs.launch {
                val r = withContext(Dispatchers.IO) { runCatching { DeskLog.exportWithReport("", "") } }
                ExportUi.quick = false
                r.onSuccess { ExportUi.lastMsg = tr("已导出：{0}", it.absolutePath); DeskLog.i("系统", "长按直接导出：${it.name}") }
                    .onFailure { ExportUi.lastMsg = tr("导出失败：{0}", it.message ?: it.javaClass.simpleName); DeskLog.e("系统", "长按直接导出失败：${it.message}") }
            }
        }
    }) { ExportUi.open = true }
    // 12-17：软件内反馈（后台没启用时灰掉，悬停说明见文字）
    Link(if (DeskBeacon.feedbackEnabled()) tr("反馈问题") else tr("反馈问题（未启用）"), enabled = DeskBeacon.feedbackEnabled()) { FeedbackUi.show() }
    if (ExportUi.lastMsg.isNotEmpty()) Text(ExportUi.lastMsg, fontSize = S12, color = sub())
}

@Composable
internal fun ExportDialog() {
    var title by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf("") }
    var contact by remember { mutableStateOf("") }
    var type by remember { mutableStateOf("") }
    var dir by remember { mutableStateOf(DeskLog.exportDir()) }
    var busy by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf("") }
    // 12-19（用户定）：填写规则同手机导出日志：标题必填，具体问题至少 20 个有效字、不能重复凑字数（DeskTextCheck）
    val chk = remember(title, problem) { DeskTextCheck.check(title, problem) }
    var tried by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun close() { if (!busy) ExportUi.open = false }
    // 已经写了问题描述时，点遮罩 / Esc 不关（避免整段描述丢掉），用「取消」关
    Overlay({ if (problem.isBlank()) close() }) {
        Text(tr("导出日志"), fontSize = 17.sp, fontWeight = FontWeight.Bold)
        // 12-19（用户定）：日志页那段 zip 内容说明并进这里
        Hint(tr("打包成 zip：日志 + 系统信息（Windows / Java 版本、CPU 与内存、音频设备、网卡地址、版本号、设置项），配对码和密钥不会写入。保存到桌面并在资源管理器里选中，方便发给开发者。"))
        // E3（12-09 第二批）：问题类型（文件名加【类型】前缀，便于作者分拣）
        Text(tr("问题类型"), fontSize = S13, color = sub())
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            DeskLog.PROBLEM_TYPES.forEach { k ->
                val sel = type == k
                Text(problemTypeText(k), fontSize = S13, color = if (sel) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.clip(RoundedCornerShape(14.dp)).background(if (sel) pri() else MiuixTheme.colorScheme.secondaryContainer).clickable { type = if (sel) "" else k }.padding(horizontal = 10.dp, vertical = 5.dp))
            }
        }
        TextField(value = title, onValueChange = { title = it.replace("\n", " ").take(80) }, label = tr("标题（必填）"), singleLine = true, modifier = Modifier.fillMaxWidth())
        Hint(tr("文件名：{0}", (DeskLog.exportBase(type, title) ?: DeskLog.defaultExportName().removeSuffix(".zip")) + ".zip"))
        // D4：保存位置（默认真实桌面；可改，记住）
        Row(verticalAlignment = Alignment.CenterVertically) {
            Hint(tr("保存到：{0}", dir.path))
            Link(tr("更改…"), enabled = !busy) {
                chooseFile(false, "", dirOnly = true)?.let { d -> dir = d; Settings.set("export_dir", d.path) }
            }
            if (Settings.get("export_dir").isNotEmpty()) Link(tr("恢复为桌面"), enabled = !busy) { Settings.set("export_dir", ""); dir = DeskLog.exportDir() }
        }
        TextField(value = problem, onValueChange = { problem = it.take(4000) }, label = tr("遇到的具体问题（必填，至少 20 字）"), singleLine = false, minLines = 4, maxLines = 10, modifier = Modifier.fillMaxWidth())
        // 12-19（用户定）：同「反馈问题」，选填联系方式
        TextField(value = contact, onValueChange = { contact = it.replace("\n", " ").take(100) }, label = tr("联系方式（选填：QQ / 邮箱，方便回复你）"), singleLine = true, modifier = Modifier.fillMaxWidth())
        reasonHint(chk)?.let { if (tried || problem.isNotBlank()) Hint(it, errC()) }
        if (err.isNotEmpty()) Hint(err, errC())
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(tr("取消"), onClick = ::close, enabled = !busy, modifier = Modifier.weight(1f))
            TextButton(if (busy) tr("正在导出…") else tr("导出"), enabled = !busy, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary(), onClick = {
                tried = true
                if (!chk.ok) return@TextButton
                busy = true; err = ""
                scope.launch {
                    val r = withContext(Dispatchers.IO) { runCatching { DeskLog.exportWithReport(title, problem, type, contact) } }
                    busy = false
                    r.onSuccess { ExportUi.lastMsg = tr("已导出：{0}", it.absolutePath); DeskLog.i("系统", ExportUi.lastMsg); ExportUi.open = false }
                        .onFailure { err = tr("导出失败：{0}", it.message ?: it.javaClass.simpleName); DeskLog.e("系统", err) }
                }
            })
        }
    }
}

/** E3：问题类型（存中文）→ 界面文字 */
fun problemTypeText(k: String) = when (k) { "连不上" -> tr("连不上"); "没声音" -> tr("没声音"); "延迟" -> tr("延迟"); "卡顿" -> tr("卡顿"); else -> tr("其它") }

fun openUrl(u: String) { openUrlOk(u) }

/** 用系统浏览器打开；失败返回 false（并记日志） */
fun openUrlOk(u: String): Boolean = runCatching {
    require(java.awt.Desktop.isDesktopSupported() && java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.BROWSE)) { "Desktop.browse 不可用" }
    java.awt.Desktop.getDesktop().browse(java.net.URI(u))
}.onFailure { DeskLink.addLog("打开链接失败：$u（${it.message}）") }.isSuccess

// ================================================================ 远程连接（Tailscale，实验）

/** 设置页：开关 → 首次说明（条款 / 隐私 / 商标）→ 下载插件（进度）→ 登录 → 显示 tailnet 地址；登出并删除插件 */
@Composable
private fun TailscaleSection() {
    val ts = DeskTailscale
    var asking by remember { mutableStateOf(false) }
    Section(tr("远程连接")) {
        SwitchPreference(checked = ts.enabled || asking, onCheckedChange = { on ->
            if (on) { if (ts.consented) ts.enable() else asking = true } else { asking = false; ts.disable() }
        }, title = tr("通过 Tailscale 远程连接"),
            summary = tr("手机和电脑不在同一网络（4G ↔ 家里 Wi-Fi）时也能传音。需要下载插件（不随安装包附带）并登录 Tailscale 账号或自建 Headscale；同一 Wi-Fi 下仍走直连。"))
        Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (asking) {
                Text(tr("开启前请了解"), fontSize = S14, fontWeight = FontWeight.SemiBold)
                Hint(tr("· 插件从 GitHub 发布页在线下载（大小以清单为准，下载时显示；国内会自动测速选镜像），按清单里的 SHA-256 校验后加载；不开就不下载、不联网。"))
                Hint(tr("· 控制服务器（Tailscale 公司或你的 Headscale）会知道账号、设备名、系统、tailnet 地址、公网地址和在线状态；声音内容端到端加密（WireGuard + MicMask 自身加密），中继也看不到。"))
                Hint(tr("· 遥测默认关闭：不向 log.tailscale.com 上传日志。"))
                Hint(tr("· 使用 Tailscale 托管服务即表示同意其服务条款与隐私政策。Tailscale 是 Tailscale Inc. 的商标，本功能不是 Tailscale 官方产品。"))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { Link(tr("服务条款")) { openUrl(DeskTailscale.TERMS) }; Link(tr("隐私政策")) { openUrl(DeskTailscale.PRIVACY) } }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TextButton(tr("取消"), onClick = { asking = false }, modifier = Modifier.weight(1f))
                    TextButton(tr("同意并开启"), onClick = { asking = false; ts.consented = true; ts.enable() }, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
                }
            }
            if (ts.enabled) {
                val c = when (ts.phase) { DeskTailscale.Phase.ERROR -> errC(); DeskTailscale.Phase.RUNNING -> pri(); else -> sub() }
                Text(when (ts.phase) {
                    DeskTailscale.Phase.RUNNING -> tr("在线 · tailnet {0}", ts.tailnet.ifEmpty { "?" })
                    DeskTailscale.Phase.ERROR -> tr("出错：{0}", ts.message)
                    else -> ts.message.ifEmpty { tr("准备中…") }
                }, fontSize = S13, color = c)
                if (ts.phase == DeskTailscale.Phase.DOWNLOADING && ts.progress >= 0f) Hint(tr("已下载 {0}%", (ts.progress * 100).toInt()))
                ts.loginUrl?.let { u ->
                    TextButton(tr("在浏览器中登录"), onClick = { openUrl(u) }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
                    Hint(tr("登录完成后这里会自动变成「在线」。也可以复制网址到别的设备上登录：{0}", u))
                }
                if (ts.phase == DeskTailscale.Phase.RUNNING) {
                    SelectionContainer { Column {
                        ts.ips.forEach { Text("$it  ·  Tailscale", fontSize = S12, color = sub(), fontFamily = FontFamily.Monospace) }
                        if (ts.selfName.isNotEmpty()) Text(ts.selfName, fontSize = S12, color = sub(), fontFamily = FontFamily.Monospace)
                    } }
                    Hint(if (DeskLink.rxOn) tr("接收已在 tailnet 地址上监听（端口 {0}，TCP + UDP）。手机在同一 tailnet 里即可用这些地址连电脑。", MmLink.DEFAULT_PORT)
                        else tr("打开「接收」后，tailnet 里的手机也能连到本机。"))
                    if (ts.health.isNotEmpty()) Hint(tr("提示：{0}", ts.health.joinToString("；")))
                }
                if (ts.phase == DeskTailscale.Phase.ERROR || ts.phase == DeskTailscale.Phase.NOT_PUBLISHED) Link(tr("重试")) { ts.enable() }
            }
            var ctl by remember { mutableStateOf(ts.controlUrl) }
            TextField(value = ctl, onValueChange = { ctl = it.trim().take(200) }, label = tr("控制服务器（留空 = Tailscale；自建 Headscale 填 https://…，改后重新打开开关生效）"), singleLine = true, modifier = Modifier.fillMaxWidth())
            if (ctl != ts.controlUrl) Link(tr("保存")) { ts.controlUrl = ctl }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (ts.pluginVersion.isNotEmpty()) Hint(tr("插件 {0} · 遥测上传：关", ts.pluginVersion))
                Spacer(Modifier.weight(1f))
                Link(tr("登出并删除插件")) { ts.logoutAndRemove(); asking = false }
            }
        }
    }
}

/** 发送卡「手机」里：tailnet 里在线的设备（tailnet 没有组播，扫不到 mDNS，从节点的 peers 列表选） */
@Composable
private fun TailnetPeers(busy: Boolean) {
    val ts = DeskTailscale
    if (ts.phase != DeskTailscale.Phase.RUNNING) return
    Spacer(Modifier.height(4.dp))
    Text(tr("Tailscale 里的设备"), fontSize = S14, fontWeight = FontWeight.SemiBold)
    val list = ts.peers.filter { it.ips.isNotEmpty() }
    if (list.isEmpty()) Hint(tr("tailnet 里还没有别的设备：在手机 MicMask 里也打开 Tailscale 远程连接，并登录同一个账号。"))
    list.forEach { p ->
        val ip = p.ips.firstOrNull { !it.contains(':') } ?: p.ips.first()
        val peer = PeerDevice(p.name, ip, MmLink.DEFAULT_PORT, if (p.os.contains("windows", true)) "windows" else p.os.lowercase())
        val sv = SavedDevices.match(peer)
        DevRow(sv?.title ?: p.name, "$ip · ${p.os.ifEmpty { "?" }} · " + (if (p.online) tr("在线") else tr("离线")) + (if (p.name.startsWith("micmask", true)) " · MicMask" else ""),
            action = if (sv?.code?.length == 6) tr("连接") else tr("添加"), enabled = !busy && p.online, disabledWhy = if (busy) tr("正在发送，先停止") else tr("离线")) {
            if (!DeskLink.connectPeer(peer)) Dlg.codePeer = peer
        }
    }
}
