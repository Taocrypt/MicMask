package com.taocrypt.micmask.ui2

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.taocrypt.micmask.AccMeta
import com.taocrypt.micmask.Lyrics
import com.taocrypt.micmask.MainViewModel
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
 * 伴奏播放器卡片：调音台卡里紧接「伴奏」区下面的独立一块，伴奏来源为「抓取播放」（变声中）或「导入文件」时显示同一张卡（数据源见 [CapturePlayer] / [ImportPlayer]）。
 * 上部视图区：默认封面，点一下切到歌词、再点切回封面。歌词左对齐，当前句高亮加粗，自动滚动让当前句保持在视图区上部约三分之一处；
 * 手指拖动歌词时暂停自动跟随，松手 3 秒后恢复。
 * 下部：歌名 / 歌手，可拖进度条与时间，上一首 / 播放暂停 / 下一首，循环、随机、列表三个小按钮；列表点开是底部弹窗（当前曲目高亮并滚到它，点一项跳过去并关闭）。
 */
class PlayerModel(
    val title: String, val artist: String, val source: String, val art: Bitmap?,
    val durMs: Long, val playing: Boolean, val canPrev: Boolean, val canNext: Boolean, val canSeek: Boolean, val enabled: Boolean,
    val note: String?, val queueTitle: String, val queue: List<Triple<Long, String, String>>?, val queueCur: Long,
    /** 循环按钮的文字与是否高亮；null = 不能用（置灰） */
    val loopLabel: String?, val loopOn: Boolean = false,
    /** 随机按钮的文字与是否高亮；null = 不能用（置灰） */
    val shuffleLabel: String?, val shuffleOn: Boolean = false,
)

class PlayerActions(
    val pos: () -> Long, val onPrev: () -> Unit, val onToggle: () -> Unit, val onNext: () -> Unit, val onSeek: (Long) -> Unit,
    val onQueue: (Long) -> Unit = {}, val onLoop: () -> Unit = {}, val onShuffle: () -> Unit = {},
)

/** 调音台卡里「伴奏」区下面的播放器卡片（抓取播放要在变声中；导入文件要选了当前伴奏） */
@Composable
internal fun PlayerSection(vm: MainViewModel, st: UiState, mt: MixMeter?, appLabel: (String) -> String) {
    when {
        st.accSrc == 1 && st.liveOn -> Box(Modifier.padding(horizontal = ConsoleSecPadH)) { CapturePlayer(vm, appLabel) }
        st.accSrc == 2 && st.accCur.isNotEmpty() -> Box(Modifier.padding(horizontal = ConsoleSecPadH)) { ImportPlayer(vm, st, mt) }
    }
}

@Composable
internal fun PlayerCard(m: PlayerModel, a: PlayerActions, carLines: List<String>?) {
    val cs = MiuixTheme.colorScheme
    val summary = cs.onSurfaceVariantSummary
    var lyricView by remember { mutableStateOf(false) }
    var showList by remember { mutableStateOf(false) }
    val hasQ = !m.queue.isNullOrEmpty()
    // 进度：每 200 ms 重算一次（抓取按快照位置 + 播放速率外推，导入按自己的播放位置）
    var pos by remember { mutableLongStateOf(0L) }
    val posFn by androidx.compose.runtime.rememberUpdatedState(a.pos)
    LaunchedEffect(Unit) { while (true) { pos = posFn(); delay(200) } }
    var drag by remember { mutableFloatStateOf(-1f) }
    val len = m.durMs.coerceAtLeast(1)
    val shownPos = if (drag >= 0f) (drag * len).toLong() else pos
    val lyr by PlayerHub.lyrics.collectAsState()

    // 版式与调音台其它分区一致：外层左右边距 / 浅底分组圆角、底色、内边距、行距都用 ConsoleCard.kt 里的 Console* 常量；
    // 视图区、歌名歌手、进度条、三键行、小按钮行共用同一左右边界（分组内边距以内），封面铺满视图区，左缘与歌名对齐
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(ConsoleGroupCorner)).background(cs.secondaryContainer.copy(alpha = ConsoleGroupAlpha)).padding(ConsoleGroupPad),
        verticalArrangement = Arrangement.spacedBy(ConsoleSecGap)) {
        // ---- 视图区：封面 / 歌词，点一下切换 ----
        Box(Modifier.fillMaxWidth().height(220.dp).clip(RoundedCornerShape(ConsoleGroupCorner))) {
            if (!lyricView) Box(Modifier.fillMaxSize().clickable(onClickLabel = tr("显示歌词")) { lyricView = true }, contentAlignment = Alignment.Center) {
                if (m.art != null) Image(m.art.asImageBitmap(), tr("封面"), Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                else Box(Modifier.fillMaxSize().background(cs.secondaryContainer), contentAlignment = Alignment.Center) {
                    Text("♪", fontSize = 56.sp, color = summary)
                }
            } else Box(Modifier.fillMaxSize().clickable(onClickLabel = tr("显示封面")) { lyricView = false }) { LyricPane(lyr, carLines, shownPos) }
        }
        // ---- 歌名 / 歌手 ----
        Text(m.title.ifBlank { tr("未知曲目") }, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        val sub = listOf(m.artist, m.source).filter { it.isNotBlank() }.joinToString(" · ")
        if (sub.isNotEmpty()) Text(sub, fontSize = 13.sp, color = summary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (m.durMs > 0) AccProgress((shownPos.toFloat() / len).coerceIn(0f, 1f), fmt(shownPos), fmt(m.durMs), m.enabled && m.canSeek,
            onDrag = { drag = it }, onSeek = { if (drag >= 0f) a.onSeek((drag * len).toLong()); drag = -1f })
        // 三键与下面「循环 / 随机 / 列表」同一三等分栅格（同间距、每格等宽、按钮在格内居中），两行的三个中心上下对齐
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(PillGap)) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { AccIconBtn(AccIcons.PREV, tr("上一首"), enabled = m.enabled && m.canPrev) { a.onPrev() } }
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                AccIconBtn(if (m.playing) AccIcons.PAUSE else AccIcons.PLAY, if (m.playing) tr("暂停") else tr("播放"), primary = true, btn = 44.dp, enabled = m.enabled) { a.onToggle() }
            }
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { AccIconBtn(AccIcons.NEXT, tr("下一首"), enabled = m.enabled && m.canNext) { a.onNext() } }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(PillGap), verticalAlignment = Alignment.CenterVertically) {
            PillBtn(m.loopLabel ?: tr("循环"), Modifier.weight(1f), enabled = m.enabled && m.loopLabel != null, on = m.loopOn) { a.onLoop() }
            PillBtn(m.shuffleLabel ?: tr("随机"), Modifier.weight(1f), enabled = m.enabled && m.shuffleLabel != null, on = m.shuffleOn) { a.onShuffle() }
            PillBtn(tr("列表"), Modifier.weight(1f), enabled = m.enabled && hasQ) { showList = true }
        }
        if (!m.note.isNullOrBlank()) Text(m.note, fontSize = 12.sp, color = cs.primary)
    }
    if (showList && hasQ) QueueSheet(m, { showList = false }) { id -> a.onQueue(id); showList = false }
}

/** 三键行与小按钮行共用的格间距 */
private val PillGap = 8.dp

private fun fmt(ms: Long): String { val s = (ms.coerceAtLeast(0) / 1000); return "%d:%02d".format(s / 60, s % 60) }

/** 小按钮（等宽，可置灰；[on] = 当前模式已打开，描边高亮） */
@Composable
private fun PillBtn(t: String, mod: Modifier, enabled: Boolean, on: Boolean = false, onClick: () -> Unit) {
    val cs = MiuixTheme.colorScheme
    val shape = RoundedCornerShape(14.dp)
    val fg = when { !enabled -> cs.onSurfaceVariantSummary.copy(alpha = 0.5f); on -> cs.primary; else -> cs.onSecondaryContainer }
    Box(mod.clip(shape).background(if (on && enabled) cs.primary.copy(alpha = 0.14f) else cs.secondaryContainer)
        .then(if (on && enabled) Modifier.border(1.dp, cs.primary, shape) else Modifier)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = 6.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
        Text(t, fontSize = 13.sp, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
    }
}

/** 播放列表底部弹窗：当前曲目高亮并自动滚到它，点一项跳过去并关闭 */
@Composable
private fun QueueSheet(m: PlayerModel, onDismiss: () -> Unit, onPick: (Long) -> Unit) {
    val cs = MiuixTheme.colorScheme
    val q = m.queue.orEmpty()
    val st = rememberLazyListState()
    val cur = q.indexOfFirst { it.first == m.queueCur }
    LaunchedEffect(cur, q.size) { if (cur >= 0) st.scrollToItem((cur - 2).coerceAtLeast(0)) }
    WindowBottomSheet(show = true, title = m.queueTitle.ifBlank { tr("播放列表") }, onDismissRequest = onDismiss) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp), state = st) {
            itemsIndexed(q) { _, (id, title, sub) ->
                val on = id == m.queueCur
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (on) cs.primary.copy(alpha = 0.14f) else cs.surface.copy(alpha = 0f))
                    .clickable { if (on) onDismiss() else onPick(id) }.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Text(title.ifBlank { tr("未知曲目") }, fontSize = 15.sp, color = if (on) cs.primary else cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
                    if (sub.isNotBlank()) Text(sub, fontSize = 12.sp, color = cs.onSurfaceVariantSummary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        Spacer(Modifier.height(12.dp))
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
        Box(Modifier.weight(1f).fillMaxWidth()) {
            val l: Lyrics? = st.lyrics
            when {
                l != null && !l.isEmpty -> LyricList(l, posMs)
                !carLines.isNullOrEmpty() -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Bottom) {
                    carLines.forEachIndexed { i, t ->
                        val last = i == carLines.lastIndex
                        Text(t, Modifier.fillMaxWidth(), fontSize = if (last) 16.sp else 14.sp, textAlign = TextAlign.Start,
                            color = if (last) cs.primary else cs.onSurfaceVariantSummary, fontWeight = if (last) FontWeight.Bold else FontWeight.Normal)
                    }
                }
                st.loading -> Text(tr("正在在线查找歌词…"), Modifier.align(Alignment.CenterStart), fontSize = 13.sp, color = cs.onSurfaceVariantSummary)
                else -> Column(Modifier.align(Alignment.CenterStart), horizontalAlignment = Alignment.Start) {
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
 * 歌词列表：左对齐；同步歌词当前句高亮加粗，自动滚到视图区上部约三分之一处（上下留白 = 视图高的 1/3 与 2/3，滚到当前句即落在 1/3 处）。
 * 手指拖动时暂停自动跟随，松手（含惯性滑动开始）3 秒后恢复。
 */
@Composable
private fun LyricList(l: Lyrics, posMs: Long) {
    val cs = MiuixTheme.colorScheme
    val st = rememberLazyListState()
    val cur = l.indexAt(posMs)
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
                Text(line.text.ifBlank { " " }, Modifier.fillMaxWidth().padding(vertical = 3.dp), textAlign = TextAlign.Start,
                    fontSize = if (on) 16.sp else 14.sp, color = if (on) cs.primary else if (l.synced) cs.onSurfaceVariantSummary else cs.onSurface,
                    fontWeight = if (on) FontWeight.Bold else FontWeight.Normal)
            }
        }
    }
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
            tr("当前的变声服务版本过旧，不支持播放器控制：需重启变声服务（停止变声后再开始）。"), "", null, -1, loopLabel = null, shuffleLabel = null),
            PlayerActions({ 0L }, {}, {}, {}, {}), null)
        return
    }
    val title = when { n == null -> tr("没有检测到正在播放的媒体"); cap.carLyric -> cap.realTitle; else -> n.title.ifBlank { n.displayTitle } }
    val artist = n?.artist?.ifBlank { n.albumArtist }.orEmpty()
    val note = when {
        cap == null || !cap.connected -> null
        n == null -> tr("在音乐 App 里开始播放后这里会显示歌曲信息；读不到媒体会话时，播放键改发系统媒体键，拖动进度、循环、随机和列表不可用。")
        else -> null
    }
    androidx.compose.runtime.SideEffect {
        PlayerHub.track(n?.let { PlayerHub.TrackRef(1, it.pkg, title, artist, it.album, it.durMs) }, carLines = cap?.carLyric == true)
    }
    // 循环 / 随机：按通用标准命令发送（androidx MediaSessionCompat 约定的自定义动作），播放器当前模式读不到，按钮显示的是上次发出的模式；换了播放器就重置
    var rep by remember(n?.pkg) { mutableIntStateOf(-1) }
    var shuf by remember(n?.pkg) { mutableIntStateOf(-1) }
    val q = cap?.queue
    PlayerCard(
        PlayerModel(title, artist, n?.pkg?.let(appLabel).orEmpty(), cap?.art, n?.durMs ?: 0L, n?.playing == true,
            canPrev = n == null || n.can(MediaNow.A_PREV) || n.actions == 0L, canNext = n == null || n.can(MediaNow.A_NEXT) || n.actions == 0L,
            canSeek = n != null && n.can(MediaNow.A_SEEK), enabled = cap?.connected == true, note = note,
            queueTitle = q?.title.orEmpty(), queue = q?.items?.map { Triple(it.id, it.title, it.sub) }, queueCur = q?.activeId ?: -1,
            loopLabel = if (n == null) null else when (rep) { 0 -> tr("不循环"); 1 -> tr("单曲循环"); 2 -> tr("列表循环"); else -> tr("循环") }, loopOn = rep == 1 || rep == 2,
            shuffleLabel = if (n == null) null else when (shuf) { 0 -> tr("顺序播放"); 1 -> tr("随机播放"); else -> tr("随机") }, shuffleOn = shuf == 1),
        PlayerActions(
            pos = { PlayerHub.cap.value?.now?.posNow(android.os.SystemClock.elapsedRealtime()) ?: 0L },
            onPrev = { PlayerHub.ctl(MediaCmd.PREV) }, onToggle = { PlayerHub.ctl(MediaCmd.TOGGLE) }, onNext = { PlayerHub.ctl(MediaCmd.NEXT) },
            onSeek = { PlayerHub.ctl(MediaCmd.SEEK, it) }, onQueue = { PlayerHub.ctl(MediaCmd.QUEUE, it) },
            onLoop = { rep = when (rep) { 2 -> 1; 1 -> 0; else -> 2 }; PlayerHub.ctl(MediaCmd.REPEAT, rep.toLong()) },
            onShuffle = { shuf = if (shuf == 1) 0 else 1; PlayerHub.ctl(MediaCmd.SHUFFLE, shuf.toLong()) }),
        if (cap?.carLyric == true) cap.carLines else null)
}

/** 导入文件：元数据来自导入时读出的文件信息（[AccMeta]），播放控制直接控制本 App 的伴奏播放（注入进程或本地预览）；列表即伴奏列表，循环 = 伴奏循环方式，没有随机 */
@Composable
internal fun ImportPlayer(vm: MainViewModel, st: UiState, mt: MixMeter?) {
    val ctx = LocalContext.current
    PlayerHub.init(ctx)
    val item = st.accItems.firstOrNull { it.id == st.accCur } ?: return
    var pv by remember { mutableStateOf<com.taocrypt.micmask.AccPlay?>(null) }
    LaunchedEffect(st.liveOn, st.accCur) { if (st.liveOn) pv = null else while (true) { pv = vm.accPlay(null); delay(200) } }
    val ps = if (st.liveOn) mt?.let { com.taocrypt.micmask.AccPlay(it.playing, it.posMs, it.lenMs) } else pv
    val meta = remember(item.id) { AccMeta.get(ctx, item.id) }
    val art = remember(item.id) { AccMeta.art(ctx, item.id) }
    val title = meta?.title?.ifBlank { null } ?: item.name.substringBeforeLast('.', item.name)
    val artist = meta?.artist.orEmpty()
    androidx.compose.runtime.SideEffect { PlayerHub.track(PlayerHub.TrackRef(2, item.id, title, artist, meta?.album.orEmpty(), item.lenMs.toLong(), accId = item.id)) }
    val len = (ps?.lenMs?.takeIf { it > 0 } ?: st.accLenMs).toLong()
    val multi = st.accItems.size > 1
    val playing = ps?.playing == true
    val psNow by androidx.compose.runtime.rememberUpdatedState(ps)
    PlayerCard(
        PlayerModel(title, artist, listOf(meta?.album.orEmpty(), tr("导入文件")).filter { it.isNotBlank() }.joinToString(" · "), art, len, playing,
            canPrev = multi, canNext = multi, canSeek = true, enabled = true, note = null,
            queueTitle = tr("伴奏列表"), queue = st.accItems.mapIndexed { i, it -> Triple(i.toLong(), AccMeta.get(ctx, it.id)?.title?.ifBlank { null } ?: it.name, AccMeta.get(ctx, it.id)?.artist.orEmpty()) },
            queueCur = st.accItems.indexOfFirst { it.id == st.accCur }.toLong(),
            loopLabel = accLoopLabel(st.accLoopMode), loopOn = st.accLoopMode != com.taocrypt.micmask.AccLoop.ONE, shuffleLabel = null),
        PlayerActions(
            pos = { (psNow?.posMs ?: 0).toLong() },
            onPrev = { vm.stepAcc(-1) }, onToggle = { vm.accCtl(if (psNow?.playing == true) 2 else 1) }, onNext = { vm.stepAcc(1) },
            onSeek = { vm.accCtl(3, it.toFloat()) }, onQueue = { i -> st.accItems.getOrNull(i.toInt())?.let { vm.selectAcc(it.id) } },
            onLoop = { vm.setAccLoopMode(com.taocrypt.micmask.AccLoop.next(st.accLoopMode)) }),
        null)
}
