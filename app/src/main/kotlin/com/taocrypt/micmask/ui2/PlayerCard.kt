package com.taocrypt.micmask.ui2

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.taocrypt.micmask.AccMeta
import com.taocrypt.micmask.Lyrics
import com.taocrypt.micmask.MainViewModel
import com.taocrypt.micmask.PlayCap
import com.taocrypt.micmask.PlayMode
import com.taocrypt.micmask.PlayerHub
import com.taocrypt.micmask.UiState
import com.taocrypt.micmask.inject.MediaCmd
import com.taocrypt.micmask.inject.MediaNow
import com.taocrypt.micmask.inject.MixMeter
import com.taocrypt.micmask.tr
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowBottomSheet
import top.yukonga.miuix.kmp.window.WindowDialog

/**
 * 伴奏播放器卡片：调音台卡里「伴奏」区下方的一块（[PlayerSection]，左右边距与调音台卡其它分区相同），
 * 伴奏来源为「抓取播放」（变声中）或「导入文件」时显示，抓取与导入共用同一个 [PlayerCard] 组件（数据源见 [CapturePlayer] / [ImportPlayer]）；伴奏关闭、或抓取但没在变声时不显示。
 * 版式紧凑：视图区高 140dp，字号与之前相同。
 * 上部视图区：默认封面，点一下切到歌词、再点切回封面。歌词左对齐，当前句高亮加粗并按进度从左到右「划过」，自动滚动让当前句保持在视图区上部约三分之一处；
 * 手指拖动歌词时暂停自动跟随，松手 3 秒后恢复。
 * 下部：歌名 / 歌手，可拖进度条与时间，上一首 / 播放暂停 / 下一首，「播放模式」「播放列表」两个按钮；播放列表点开是底部弹窗
 * （当前曲目高亮并滚到它，点一项跳过去并关闭；导入文件时弹窗里还有添加 / 清空 / 每项删除，伴奏区不再另列文件列表）。
 */
class QItem(val id: Long, val title: String, val sub: String, val dur: String = "")

/** 导入文件的列表管理（只在导入文件时有） */
class QueueManage(val count: Int, val onAdd: () -> Unit, val onClear: () -> Unit, val onRemove: (Long) -> Unit)

class PlayerModel(
    val title: String, val artist: String, val source: String, val art: Bitmap?,
    val durMs: Long, val playing: Boolean, val canPrev: Boolean, val canNext: Boolean, val canSeek: Boolean, val enabled: Boolean,
    val note: String?, val queue: List<QItem>?, val queueCur: Long,
    /** 播放模式（[PlayMode]）；[modeOk] = false 时按钮置灰；[acc] = 导入文件（顺序播放一档叫「播完停止」） */
    val mode: Int = PlayMode.UNKNOWN, val modeOk: Boolean = false, val acc: Boolean = false,
    val manage: QueueManage? = null,
    /** 只知道位置不知道时长时（dumpsys 兜底）显示已播放时间 */
    val posKnown: Boolean = false,
    /** 当前曲目的歌词键（[PlayerHub.TrackRef.stateKey]）：只显示键相同的歌词，切换来源 / 换歌后不残留上一首的；空 = 不显示歌词 */
    val lyricKey: String = "",
)

class PlayerActions(
    val pos: () -> Long, val onPrev: () -> Unit, val onToggle: () -> Unit, val onNext: () -> Unit, val onSeek: (Long) -> Unit,
    val onQueue: (Long) -> Unit = {}, val onMode: () -> Unit = {},
)

/** 播放模式按钮的文字（导入文件的「顺序播放」一档就是伴奏原来的「播完停止」） */
internal fun playModeLabel(m: Int, acc: Boolean): String = when (m) {
    PlayMode.LIST -> tr("列表循环"); PlayMode.ONE -> tr("单曲循环"); PlayMode.SHUFFLE -> tr("随机播放")
    PlayMode.SEQ -> if (acc) tr("播完停止") else tr("顺序播放")
    else -> tr("播放模式")
}

/** 调音台卡「伴奏」区下方的播放器（抓取播放要在变声中；导入文件没有文件时显示空态与「添加」） */
@Composable
internal fun PlayerSection(vm: MainViewModel, st: UiState) {
    // 告诉数据源当前伴奏来源：切换来源时立即清空上一来源的歌词 / 快照，之后只有当前来源的曲目能写歌词状态
    PlayerHub.source(st.accSrc)
    val show = (st.accSrc == 1 && st.liveOn) || st.accSrc == 2
    if (!show) return
    Box(Modifier.fillMaxWidth().padding(horizontal = ConsoleSecPadH)) {
        if (st.accSrc == 1) CapturePlayer(vm) { pkg -> appLabelOf(vm, pkg) } else ImportPlayer(vm, st)
    }
}

private fun appLabelOf(vm: MainViewModel, pkg: String): String = runCatching {
    val pm = vm.getApplication<android.app.Application>().packageManager
    pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
}.getOrDefault(pkg)

@Composable
internal fun PlayerCard(m: PlayerModel, a: PlayerActions, carLines: List<String>?) {
    val cs = MiuixTheme.colorScheme
    val summary = cs.onSurfaceVariantSummary
    var lyricView by remember { mutableStateOf(false) }
    var showList by remember { mutableStateOf(false) }
    val hasQ = !m.queue.isNullOrEmpty() || m.manage != null
    // 进度：歌词视图里每 80 ms 重算（歌词划过要顺），否则每 200 ms（抓取按快照位置 + 播放速率外推，导入按自己的播放位置）
    var pos by remember { mutableLongStateOf(0L) }
    val posFn by androidx.compose.runtime.rememberUpdatedState(a.pos)
    val fast by androidx.compose.runtime.rememberUpdatedState(lyricView && m.playing)
    val playingNow by androidx.compose.runtime.rememberUpdatedState(m.playing)
    // 播放中新读数只比上一次小一点（< 1.5 s，导入文件的位置来自电平应答，有延迟抖动）就保持上一次，不让歌词在两句交界处来回跳；大幅回退（拖动 / 换歌）照常
    LaunchedEffect(Unit) { while (true) { val p = posFn(); if (!(playingNow && p < pos && pos - p < 1500)) pos = p; delay(if (fast) 80 else 200) } }
    var drag by remember { mutableFloatStateOf(-1f) }
    val len = m.durMs.coerceAtLeast(1)
    val shownPos = if (drag >= 0f) (drag * len).toLong() else pos
    val lyr0 by PlayerHub.lyrics.collectAsState()
    val lyr = if (lyr0.key == m.lyricKey && m.lyricKey.isNotEmpty()) lyr0 else PlayerHub.LyricState(m.lyricKey, null, PlayerHub.L_NONE, false, "")

    // 版式：卡片内左右边界 = ConsoleSecPadH（与调音台卡各分区相同），行距 ConsoleSecGap；视图区、歌名歌手、进度条、三键行、按钮行共用同一左右边界
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(ConsoleSecGap)) {
        // ---- 视图区：封面 / 歌词，点一下切换 ----
        Box(Modifier.fillMaxWidth().height(PlayerViewH).clip(RoundedCornerShape(ConsoleGroupCorner))) {
            if (!lyricView) Box(Modifier.fillMaxSize().clickable(onClickLabel = tr("显示歌词")) { lyricView = true }, contentAlignment = Alignment.Center) {
                if (m.art != null) Image(m.art.asImageBitmap(), tr("封面"), Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                else Box(Modifier.fillMaxSize().background(cs.secondaryContainer), contentAlignment = Alignment.Center) {
                    Text("♪", fontSize = 56.sp, color = summary)
                }
            } else Box(Modifier.fillMaxSize().clickable(onClickLabel = tr("显示封面")) { lyricView = false }) { LyricPane(lyr, carLines, shownPos) }
        }
        // ---- 歌名 / 歌手（两行紧贴；歌名一行省略，车载歌词时这里始终是真实歌名，歌词只进视图区）----
        Column {
            Text(m.title.ifBlank { tr("未知曲目") }, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val sub = listOf(m.artist, m.source).filter { it.isNotBlank() }.joinToString(" · ")
            if (sub.isNotEmpty()) Text(sub, fontSize = 13.sp, color = summary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (m.durMs > 0) AccProgress((shownPos.toFloat() / len).coerceIn(0f, 1f), fmt(shownPos), fmt(m.durMs), m.enabled && m.canSeek,
            onDrag = { drag = it }, onSeek = { if (drag >= 0f) a.onSeek((drag * len).toLong()); drag = -1f })
        else if (m.posKnown) Text(fmt(pos), fontSize = 12.sp, color = summary)
        // 三键：三等分栅格（每格等宽、按钮在格内居中）；下面「播放模式」「播放列表」两等分，左右边界与三键行相同、同一格间距
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(PillGap)) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { AccIconBtn(AccIcons.PREV, tr("上一首"), enabled = m.enabled && m.canPrev) { a.onPrev() } }
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                AccIconBtn(if (m.playing) AccIcons.PAUSE else AccIcons.PLAY, if (m.playing) tr("暂停") else tr("播放"), primary = true, btn = 44.dp, enabled = m.enabled) { a.onToggle() }
            }
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { AccIconBtn(AccIcons.NEXT, tr("下一首"), enabled = m.enabled && m.canNext) { a.onNext() } }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(PillGap), verticalAlignment = Alignment.CenterVertically) {
            val label = playModeLabel(m.mode, m.acc)
            PillBtn(label, Modifier.weight(1f), enabled = m.enabled && m.modeOk, icon = AccIcons.modeKind(m.mode), desc = tr("播放模式：{0}", label)) { a.onMode() }
            PillBtn(tr("播放列表"), Modifier.weight(1f), enabled = m.enabled && hasQ) { showList = true }
        }
        if (!m.note.isNullOrBlank()) Text(m.note, fontSize = 12.sp, color = cs.primary)
    }
    if (showList && hasQ) QueueSheet(m, { showList = false }) { id -> a.onQueue(id); showList = false }
}

/** 三键行与按钮行共用的格间距 */
private val PillGap = 8.dp
/** 封面 / 歌词视图区高度（紧凑版，原 220dp） */
private val PlayerViewH = 140.dp

private fun fmt(ms: Long): String { val s = (ms.coerceAtLeast(0) / 1000); return "%d:%02d".format(s / 60, s % 60) }

/** 小按钮（等宽，可置灰；[icon] = 左侧图标（AccIcons），[desc] = 无障碍描述） */
@Composable
private fun PillBtn(t: String, mod: Modifier, enabled: Boolean, icon: Int = -1, desc: String? = null, onClick: () -> Unit) {
    val cs = MiuixTheme.colorScheme
    val shape = RoundedCornerShape(14.dp)
    val fg = if (!enabled) cs.onSurfaceVariantSummary.copy(alpha = 0.5f) else cs.onSecondaryContainer
    Row(mod.clip(shape).background(cs.secondaryContainer).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .then(if (desc != null) Modifier.semantics { contentDescription = desc } else Modifier)
        .padding(horizontal = 6.dp, vertical = 6.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        if (icon >= 0) {
            val argb = fg.toArgb()
            Canvas(Modifier.size(18.dp)) { drawIntoCanvas { AccIcons.draw(it.nativeCanvas, icon, size.width / 2, size.height / 2, size.minDimension, argb) } }
            Spacer(Modifier.size(4.dp))
        }
        Text(t, fontSize = 13.sp, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** 播放列表底部弹窗：当前曲目高亮并自动滚到它，点一项跳过去并关闭；导入文件时顶部有添加 / 清空，每项右侧可删除 */
@Composable
private fun QueueSheet(m: PlayerModel, onDismiss: () -> Unit, onPick: (Long) -> Unit) {
    val cs = MiuixTheme.colorScheme
    val q = m.queue.orEmpty()
    val st = rememberLazyListState()
    val cur = q.indexOfFirst { it.id == m.queueCur }
    var askClear by remember { mutableStateOf(false) }
    LaunchedEffect(cur, q.size) { if (cur >= 0) st.scrollToItem((cur - 2).coerceAtLeast(0)) }
    WindowBottomSheet(show = true, title = tr("播放列表"), onDismissRequest = onDismiss) {
        val mg = m.manage
        if (mg != null) Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (mg.count == 0) tr("未选择") else tr("{0} 首", mg.count), Modifier.weight(1f), fontSize = 13.sp, color = cs.onSurfaceVariantSummary)
            SmallBtn(tr("添加"), outline = true, onClick = mg.onAdd)
            if (mg.count > 0) SmallBtn(tr("清空")) { askClear = true }
        }
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp), state = st) {
            itemsIndexed(q) { i, it ->
                val on = it.id == m.queueCur
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (on) cs.primary.copy(alpha = 0.14f) else cs.surface.copy(alpha = 0f))
                    .clickable { if (on) onDismiss() else onPick(it.id) }.padding(start = 12.dp, end = if (mg != null) 2.dp else 12.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (mg != null) Text("${i + 1}", Modifier.padding(end = 8.dp), fontSize = 12.sp, color = if (on) cs.primary else cs.onSurfaceVariantSummary)
                    Column(Modifier.weight(1f)) {
                        Text(it.title.ifBlank { tr("未知曲目") }, fontSize = 15.sp, color = if (on) cs.primary else cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
                        if (it.sub.isNotBlank()) Text(it.sub, fontSize = 12.sp, color = cs.onSurfaceVariantSummary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (it.dur.isNotEmpty()) Text(it.dur, Modifier.padding(horizontal = 6.dp), fontSize = 12.sp, color = cs.onSurfaceVariantSummary)
                    if (mg != null) Box(Modifier.size(32.dp).clip(RoundedCornerShape(16.dp)).clickable { mg.onRemove(it.id) }.semantics { contentDescription = tr("删除") },
                        contentAlignment = Alignment.Center) { Text("×", fontSize = 16.sp, color = cs.onSurfaceVariantSummary) }
                }
            }
        }
        if (mg != null && q.isEmpty()) Text(tr("还没有导入伴奏，点「添加」选择音频文件（可一次选多个）。"), Modifier.padding(vertical = 8.dp), fontSize = 13.sp, color = cs.onSurfaceVariantSummary)
        Spacer(Modifier.height(12.dp))
    }
    val mg = m.manage
    if (askClear && mg != null) WindowDialog(show = true, title = tr("清空伴奏列表？"), summary = tr("会删除已导入的 {0} 首伴奏（原文件不受影响）。", mg.count), onDismissRequest = { askClear = false }) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(tr("取消"), onClick = { askClear = false }, modifier = Modifier.weight(1f))
            TextButton(tr("清空"), onClick = { askClear = false; mg.onClear() }, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
        }
    }
}

/** 歌词视图：同步歌词跟随进度；不同步歌词整篇可滚动；车载歌词显示最近几句（最后一句高亮）；都没有时显示「暂无歌词」与来源说明 */
@Composable
private fun LyricPane(st: PlayerHub.LyricState, carLines: List<String>?, posMs: Long) {
    val cs = MiuixTheme.colorScheme
    val ctx = LocalContext.current
    val online by PlayerHub.onlineOn.collectAsState()
    var askOnline by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) msg = PlayerHub.pickLrc(ctx, u) }
    // 不加左右内边距：歌词左缘与封面、歌名同一条线
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
            val l: Lyrics? = st.lyrics
            when {
                l != null && !l.isEmpty -> LyricList(l, posMs)
                // 车载歌词：视图区矮，只放最近三句（最后一句 = 当前句，高亮），每句一行省略，当前句始终看得见
                !carLines.isNullOrEmpty() -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
                    val shown = carLines.takeLast(3)
                    shown.forEachIndexed { i, t ->
                        val last = i == shown.lastIndex
                        Text(t, Modifier.fillMaxWidth(), fontSize = if (last) 16.sp else 14.sp, textAlign = TextAlign.Start, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = if (last) cs.primary else cs.onSurfaceVariantSummary, fontWeight = if (last) FontWeight.Bold else FontWeight.Normal)
                    }
                }
                st.loading -> Text(tr("正在在线查找歌词…"), Modifier.align(Alignment.CenterStart), fontSize = 13.sp, color = cs.onSurfaceVariantSummary)
                else -> Column(Modifier.align(Alignment.CenterStart).verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.Start) {
                    Text(tr("暂无歌词"), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    if (st.note.isNotBlank()) Text(st.note, fontSize = 12.sp, color = cs.primary)
                    Text(tr("歌词来源：手动选的 .lrc、音乐 App 的车载 / 蓝牙歌词、内嵌或同名 .lrc、在线查找（默认关）。"),
                        fontSize = 12.sp, color = cs.onSurfaceVariantSummary)
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(tr("在线查找歌词"), fontSize = 12.sp)
            Switch(checked = online, onCheckedChange = { if (it) askOnline = true else PlayerHub.setOnline(false) }, modifier = Modifier.scale(0.7f))
            Spacer(Modifier.weight(1f))
            if (st.source == PlayerHub.L_MANUAL) SmallBtn(tr("取消所选歌词")) { PlayerHub.clearManual(ctx) }
            else SmallBtn(tr("选择 .lrc")) { pick.launch(arrayOf("*/*")) }
        }
        msg?.let { Text(it, fontSize = 12.sp, color = cs.primary) }
    }
    if (askOnline) WindowDialog(show = true, title = tr("在线查找歌词"),
        summary = tr("打开后，没有歌词的歌曲会把歌名、歌手、专辑和时长发送给 lrclib.net（开放歌词库）查找歌词，结果保存在本机。随时可以关掉。"),
        onDismissRequest = { askOnline = false }) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(tr("取消"), onClick = { askOnline = false }, modifier = Modifier.weight(1f))
            TextButton(tr("打开"), onClick = { PlayerHub.setOnline(true); askOnline = false }, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
        }
    }
}

/**
 * 歌词列表：左对齐；同步歌词当前句加粗，按进度从左到右「划过」（已唱部分主色，未唱部分主色半透明；有逐字时间按字，没有按本句到下一句线性），
 * 自动滚到视图区上部约三分之一处（上下留白 = 视图高的 1/3 与 2/3，滚到当前句即落在 1/3 处）。手指拖动时暂停自动跟随，松手（含惯性滑动开始）3 秒后恢复。
 */
@Composable
private fun LyricList(l: Lyrics, posMs: Long) {
    val cs = MiuixTheme.colorScheme
    val st = rememberLazyListState()
    // 当前句落在空行（间奏）时保持上一句
    val cur = l.shownAt(posMs)
    var dragging by remember { mutableStateOf(false) }
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(st) {
        st.interactionSource.interactions.collect { when (it) { is DragInteraction.Start -> dragging = true; is DragInteraction.Stop, is DragInteraction.Cancel -> dragging = false } }
    }
    LaunchedEffect(dragging) { if (dragging) follow = false else { delay(3000); follow = true } }
    LaunchedEffect(cur, follow) { if (follow && cur >= 0) st.animateScrollToItem(cur) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val top = if (l.synced) maxHeight / 3 else 0.dp
        val bottom = if (l.synced) maxHeight - maxHeight / 3 else 0.dp
        LazyColumn(Modifier.fillMaxSize(), state = st, contentPadding = PaddingValues(top = top, bottom = bottom)) {
            itemsIndexed(l.lines) { i, line ->
                val on = l.synced && i == cur
                if (on) SweepLine(line.text.ifBlank { " " }, l.sweepChars(i, posMs), Modifier.fillMaxWidth().padding(vertical = 3.dp))
                else Text(line.text.ifBlank { " " }, Modifier.fillMaxWidth().padding(vertical = 3.dp), textAlign = TextAlign.Start,
                    fontSize = 14.sp, color = if (l.synced) cs.onSurfaceVariantSummary else cs.onSurface)
            }
        }
    }
}

/** 当前句：同一段文字画两遍，底层主色半透明，上层主色按 [chars]（划过到第几个字符，可带小数）裁到已唱部分；换行的长句逐行裁 */
@Composable
private fun SweepLine(text: String, chars: Float, mod: Modifier) {
    val cs = MiuixTheme.colorScheme
    var lay by remember { mutableStateOf<TextLayoutResult?>(null) }
    Box(mod) {
        Text(text, Modifier.fillMaxWidth(), textAlign = TextAlign.Start, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = cs.primary.copy(alpha = 0.5f), onTextLayout = { lay = it })
        if (chars > 0f) Text(text, Modifier.fillMaxWidth().drawWithContent {
            val r = lay ?: return@drawWithContent
            clipPath(sweepPath(r, chars, text.length)) { this@drawWithContent.drawContent() }
        }, textAlign = TextAlign.Start, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = cs.primary)
    }
}

private fun sweepPath(r: TextLayoutResult, chars: Float, n: Int): Path {
    val p = Path()
    if (n <= 0) return p
    val c = chars.coerceIn(0f, n.toFloat())
    val k = c.toInt().coerceAtMost(n)
    val line = r.getLineForOffset(if (k >= n) n - 1 else k)
    for (li in 0 until line) p.addRect(Rect(r.getLineLeft(li), r.getLineTop(li), r.getLineRight(li), r.getLineBottom(li)))
    val x0 = if (k >= n) r.getLineRight(line) else r.getHorizontalPosition(k, true)
    val x1 = if (k + 1 >= n || r.getLineForOffset(k + 1) != line) r.getLineRight(line) else r.getHorizontalPosition(k + 1, true)
    val x = x0 + (x1 - x0) * (c - k)
    p.addRect(Rect(r.getLineLeft(line), r.getLineTop(line), maxOf(x, r.getLineLeft(line)), r.getLineBottom(line)))
    return p
}

/** 抓取播放：数据来自注入进程（[PlayerHub.cap]，界面在时每秒一次） */
@Composable
internal fun CapturePlayer(vm: MainViewModel, appLabel: (String) -> String) {
    val ctx = LocalContext.current
    DisposableEffect(Unit) { PlayerHub.acquire(ctx); onDispose { PlayerHub.release() } }
    val c by PlayerHub.cap.collectAsState()
    val cap = c
    val n = cap?.now
    if (cap != null && cap.old) {
        PlayerCard(PlayerModel(tr("播放器卡片"), "", "", null, 0, false, false, false, false, false,
            tr("当前的变声服务版本过旧，不支持播放器控制：需重启变声服务（停止变声后再开始）。"), null, -1),
            PlayerActions({ 0L }, {}, {}, {}, {}), null)
        return
    }
    // 拿不到真歌名（车载歌词规则定出的歌名为空）时歌名行只显示歌手，不回退到可能是歌词的原始标题
    val title0 = when { n == null -> tr("没有检测到正在播放的媒体"); cap.titleFixed -> cap.realTitle; else -> cap.realTitle.ifBlank { n.title.ifBlank { n.displayTitle } } }
    val artist0 = (if (n != null && (cap.carLyric || cap.extLyrics != null || cap.realArtist.isNotBlank())) cap.realArtist else n?.artist).orEmpty().ifBlank { n?.albumArtist.orEmpty() }
    val title = title0.ifBlank { artist0 }
    val artist = if (title0.isBlank()) "" else artist0
    val dump = n?.via == MediaNow.VIA_DUMP
    val note = when {
        cap == null || !cap.connected -> null
        n == null -> tr("在音乐 App 里开始播放后这里会显示歌曲信息；读不到媒体会话时，播放键改发系统媒体键，拖动进度、播放模式和播放列表不可用。")
        dump -> tr("没能接入这个播放器的媒体会话，只读到歌曲信息：播放键发系统媒体键，拖动进度、播放模式和播放列表不可用。")
        else -> capNote(cap, n)
    }
    val ref = n?.let { PlayerHub.TrackRef(1, it.pkg, title0, artist0, it.album, it.durMs) }
    androidx.compose.runtime.SideEffect { PlayerHub.track(ref, carLines = cap?.carLyric == true, ext = cap?.extLyrics) }
    val q = cap?.queue
    PlayerCard(
        PlayerModel(title, artist, n?.pkg?.let(appLabel).orEmpty(), cap?.art, n?.durMs ?: 0L, n?.playing == true,
            canPrev = n == null || n.can(MediaNow.A_PREV) || n.actions == 0L, canNext = n == null || n.can(MediaNow.A_NEXT) || n.actions == 0L,
            canSeek = n != null && !dump && n.can(MediaNow.A_SEEK), enabled = cap?.connected == true, note = note,
            queue = if (dump) null else q?.items?.map { QItem(it.id, it.title, it.sub) }, queueCur = q?.activeId ?: -1,
            mode = cap?.mode ?: PlayMode.UNKNOWN, modeOk = n != null && !dump && cap.modeKind != PlayCap.NONE, posKnown = n != null && n.posMs >= 0, lyricKey = ref?.stateKey.orEmpty()),
        PlayerActions(
            pos = { PlayerHub.cap.value?.now?.posNow(android.os.SystemClock.elapsedRealtime()) ?: 0L },
            onPrev = { PlayerHub.ctl(MediaCmd.PREV) }, onToggle = { PlayerHub.ctl(MediaCmd.TOGGLE) }, onNext = { PlayerHub.ctl(MediaCmd.NEXT) },
            onSeek = { PlayerHub.ctl(MediaCmd.SEEK, it) }, onQueue = { PlayerHub.ctl(MediaCmd.QUEUE, it) },
            onMode = { PlayerHub.cycleMode() }),
        if (cap?.carLyric == true) cap.carLines else null)
}

/**
 * 抓取播放的提示行：播放器没有向系统提供播放列表 / 播放模式控制时说明按钮为什么灰（系统层拿不到，只能在播放器里操作）；
 * 播放模式发了没响应的单独说；能切但读不到当前模式的沿用原提示。
 */
internal fun capNote(cap: PlayerHub.Cap, n: com.taocrypt.micmask.inject.MediaNow): String? {
    val noQ = cap.queue?.items.isNullOrEmpty()
    val noMode = cap.modeKind == PlayCap.NONE
    return when {
        noMode && cap.modeDeaf && noQ -> tr("这个播放器没有响应播放模式切换，也没有提供播放列表，请在播放器里操作。")
        noMode && cap.modeDeaf -> tr("这个播放器没有响应播放模式切换，请在播放器里切换。")
        noMode && noQ -> tr("这个播放器没有向系统提供播放列表和播放模式控制，这两个按钮用不了，请在播放器里操作。")
        noMode -> tr("这个播放器没有向系统提供播放模式控制，请在播放器里切换。")
        noQ -> tr("这个播放器没有向系统提供播放列表。")
        cap.modeKind == PlayCap.CUSTOM && cap.mode == PlayMode.UNKNOWN -> tr("播放模式按这个播放器自己的档位切换，每点一次切到下一档。")
        cap.mode != PlayMode.UNKNOWN && !cap.modeReal && cap.modeKind == PlayCap.STD && n.repeat < 0 -> tr("这个播放器不公开当前播放模式，按钮显示的是上次切换的模式。")
        else -> null
    }
}

/**
 * 导入文件：元数据来自导入时读出的文件信息（[AccMeta]），播放控制直接控制本 App 的伴奏播放（注入进程或本地预览）；
 * 播放列表即伴奏列表（弹窗里添加 / 清空 / 删除，伴奏区不再另列），播放模式 = 伴奏循环方式（没有随机）。没有文件时显示空态与「添加」。
 */
@Composable
internal fun ImportPlayer(vm: MainViewModel, st: UiState) {
    val ctx = LocalContext.current
    PlayerHub.init(ctx)
    val miss = rememberImportMiss()
    ImportMissDialog(miss)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { us -> if (us.isNotEmpty()) vm.importAccs(us) else miss.value = tr("伴奏") }
    val add = { picker.launch(arrayOf("audio/*")) }
    if (st.accItems.isEmpty()) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(ConsoleSecGap)) {
            Text(tr("还没有导入伴奏，点「添加」选择音频文件（可一次选多个）。"), fontSize = 13.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            Row { SmallBtn(tr("添加"), outline = true, onClick = add) }
        }
        return
    }
    val item = st.accItems.firstOrNull { it.id == st.accCur }
    // 导入的伴奏在变声中由注入进程播放（进度看调音台电平表里的伴奏位置），没在变声时是本地预览
    var mt by remember { mutableStateOf<MixMeter?>(null) }
    var pv by remember { mutableStateOf<com.taocrypt.micmask.AccPlay?>(null) }
    LaunchedEffect(st.liveOn, st.accCur) {
        mt = null; pv = null
        var miss0 = 0
        while (true) {
            // 电平应答偶尔一次没拿到时沿用上一次（不让位置归零、歌词一闪一闪），连续 1 s 没拿到才清空
            if (st.liveOn) {
                val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { vm.mixMeter() }.getOrNull() }
                if (r != null) { mt = r; miss0 = 0 } else if (++miss0 >= 4) mt = null
            } else pv = vm.accPlay(null)
            delay(if (st.liveOn) 250 else 200)
        }
    }
    val m0 = mt
    val ps = if (st.liveOn) m0?.let { com.taocrypt.micmask.AccPlay(it.playing, it.posMs, it.lenMs) } else pv
    val meta = remember(item?.id) { item?.let { AccMeta.get(ctx, it.id) } }
    val art = remember(item?.id) { item?.let { AccMeta.art(ctx, it.id) } }
    val title = if (item == null) tr("未选择") else meta?.title?.ifBlank { null } ?: item.name.substringBeforeLast('.', item.name)
    val artist = meta?.artist.orEmpty()
    val ref = item?.let { PlayerHub.TrackRef(2, it.id, title, artist, meta?.album.orEmpty(), it.lenMs.toLong(), accId = it.id) }
    androidx.compose.runtime.SideEffect { PlayerHub.track(ref) }
    val len = (ps?.lenMs?.takeIf { it > 0 } ?: st.accLenMs).toLong()
    val multi = st.accItems.size > 1
    val playing = ps?.playing == true
    val psNow by androidx.compose.runtime.rememberUpdatedState(ps)
    val items = st.accItems
    PlayerCard(
        PlayerModel(title, artist, listOf(meta?.album.orEmpty(), tr("导入文件")).filter { it.isNotBlank() }.joinToString(" · "), art, if (item == null) 0 else len, playing,
            canPrev = multi, canNext = multi, canSeek = item != null, enabled = true, note = null,
            queue = items.mapIndexed { i, it -> QItem(i.toLong(), AccMeta.get(ctx, it.id)?.title?.ifBlank { null } ?: it.name, AccMeta.get(ctx, it.id)?.artist.orEmpty(), fmt(it.lenMs.toLong())) },
            queueCur = items.indexOfFirst { it.id == st.accCur }.toLong(),
            mode = PlayMode.fromAcc(st.accLoopMode), modeOk = true, acc = true,
            manage = QueueManage(items.size, onAdd = add, onClear = { vm.clearAcc() }, onRemove = { i -> items.getOrNull(i.toInt())?.let { vm.removeAcc(it.id) } }),
            lyricKey = ref?.stateKey.orEmpty()),
        PlayerActions(
            pos = { (psNow?.posMs ?: 0).toLong() },
            onPrev = { vm.stepAcc(-1) }, onToggle = { vm.accCtl(if (psNow?.playing == true) 2 else 1) }, onNext = { vm.stepAcc(1) },
            onSeek = { vm.accCtl(3, it.toFloat()) }, onQueue = { i -> items.getOrNull(i.toInt())?.let { vm.selectAcc(it.id) } },
            onMode = { vm.setAccLoopMode(PlayMode.nextAcc(st.accLoopMode)) }),
        null)
}
