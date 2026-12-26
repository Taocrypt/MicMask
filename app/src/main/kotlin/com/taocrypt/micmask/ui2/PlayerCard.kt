package com.taocrypt.micmask.ui2

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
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
import top.yukonga.miuix.kmp.window.WindowDialog

/**
 * 伴奏播放器卡片（App 调音台卡「伴奏」里，抓取播放与导入文件共用；数据源不同，见 [CapturePlayer] / [ImportPlayer]）。
 * 上半区三页：封面 / 歌词 / 播放列表（有队列时才有）；点封面切到歌词、点歌词切回封面，左右滑动也可切换，下面一排文字页签可直接点。
 * 下面：歌名、歌手、来源，进度条（可拖动跳转），上一首 / 播放暂停 / 下一首，播放器自带的动作（循环、随机、喜欢等，按播放器给的名称显示）。
 */
class PlayerModel(
    val title: String, val artist: String, val source: String, val art: Bitmap?,
    val durMs: Long, val playing: Boolean, val canPrev: Boolean, val canNext: Boolean, val canSeek: Boolean, val enabled: Boolean,
    val note: String?, val queueTitle: String, val queue: List<Triple<Long, String, String>>?, val queueCur: Long,
    val actions: List<Pair<String, String>>, val compatModes: Boolean,
    /** 没有队列时点灰色「播放列表」页签显示的原因（null = 不显示这个页签） */
    val noQueueHint: String? = null,
)

class PlayerActions(
    val pos: () -> Long, val onPrev: () -> Unit, val onToggle: () -> Unit, val onNext: () -> Unit, val onSeek: (Long) -> Unit,
    val onQueue: (Long) -> Unit = {}, val onAction: (String) -> Unit = {}, val onRepeat: (Int) -> Unit = {}, val onShuffle: (Int) -> Unit = {},
    /** 导入文件自己的循环方式按钮（null = 不显示） */
    val loop: (@Composable () -> Unit)? = null,
)

private const val PG_COVER = 0; private const val PG_LYRIC = 1; private const val PG_QUEUE = 2

@Composable
internal fun PlayerCard(m: PlayerModel, a: PlayerActions, carLines: List<String>?) {
    val cs = MiuixTheme.colorScheme
    val summary = cs.onSurfaceVariantSummary
    var page by remember { mutableIntStateOf(PG_COVER) }
    var showQHint by remember { mutableStateOf(false) }
    val hasQ = !m.queue.isNullOrEmpty()
    if (page == PG_QUEUE && !hasQ) page = PG_COVER
    val pages = if (hasQ) 3 else 2
    // 进度：每 250 ms 重算一次（抓取按 PlaybackState 插值，导入按注入进程 / 预览的位置）
    var pos by remember { mutableLongStateOf(0L) }
    val posFn by androidx.compose.runtime.rememberUpdatedState(a.pos)
    LaunchedEffect(Unit) { while (true) { pos = posFn(); delay(250) } }
    var drag by remember { mutableFloatStateOf(-1f) }
    val len = m.durMs.coerceAtLeast(1)
    val shownPos = if (drag >= 0f) (drag * len).toLong() else pos
    val lyr by PlayerHub.lyrics.collectAsState()

    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(cs.secondaryContainer.copy(alpha = 0.45f)).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // ---- 三页区 ----
        Box(Modifier.fillMaxWidth().height(200.dp).clip(RoundedCornerShape(12.dp))
            .pointerInput(pages) {
                var acc = 0f
                detectHorizontalDragGestures(onDragStart = { acc = 0f }, onDragEnd = {
                    if (acc < -60f) page = (page + 1) % pages else if (acc > 60f) page = (page - 1 + pages) % pages
                }) { ch, dx -> acc += dx; ch.consume() }
            }) {
            when (page) {
                PG_COVER -> Box(Modifier.fillMaxSize().clickable { page = PG_LYRIC }, contentAlignment = Alignment.Center) {
                    if (m.art != null) Image(m.art.asImageBitmap(), tr("封面"), Modifier.size(196.dp).clip(RoundedCornerShape(12.dp)), contentScale = ContentScale.Crop)
                    else Box(Modifier.size(160.dp).clip(RoundedCornerShape(12.dp)).background(cs.secondaryContainer), contentAlignment = Alignment.Center) {
                        Text("♪", fontSize = 56.sp, color = summary)
                    }
                }
                PG_LYRIC -> Box(Modifier.fillMaxSize().clickable { page = PG_COVER }) { LyricPane(lyr, carLines, if (drag >= 0f) shownPos else pos) }
                else -> QueuePane(m, a)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
            val labels = listOf(tr("封面"), tr("歌词"), tr("播放列表")).take(pages)
            labels.forEachIndexed { i, t ->
                Text(t, Modifier.clip(RoundedCornerShape(8.dp)).clickable { page = i }.padding(horizontal = 10.dp, vertical = 2.dp),
                    fontSize = 12.sp, color = if (page == i) cs.primary else summary, fontWeight = if (page == i) FontWeight.SemiBold else FontWeight.Normal)
            }
            if (!hasQ && m.noQueueHint != null) Text(tr("播放列表"), Modifier.clip(RoundedCornerShape(8.dp)).clickable { showQHint = !showQHint }.padding(horizontal = 10.dp, vertical = 2.dp),
                fontSize = 12.sp, color = summary.copy(alpha = 0.5f))
        }
        if (showQHint && !hasQ && m.noQueueHint != null) Text(m.noQueueHint, fontSize = 12.sp, color = summary)
        // ---- 歌名 / 歌手 / 来源 ----
        Text(m.title.ifBlank { tr("未知曲目") }, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        val sub = listOf(m.artist, m.source).filter { it.isNotBlank() }.joinToString(" · ")
        if (sub.isNotEmpty()) Text(sub, fontSize = 13.sp, color = summary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (m.durMs > 0) AccProgress((shownPos.toFloat() / len).coerceIn(0f, 1f), fmt(shownPos), fmt(m.durMs), m.enabled && m.canSeek,
            onDrag = { drag = it }, onSeek = { if (drag >= 0f) a.onSeek((drag * len).toLong()); drag = -1f })
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            AccIconBtn(AccIcons.PREV, tr("上一首"), enabled = m.enabled && m.canPrev) { a.onPrev() }
            AccIconBtn(if (m.playing) AccIcons.PAUSE else AccIcons.PLAY, if (m.playing) tr("暂停") else tr("播放"), primary = true, btn = 40.dp, enabled = m.enabled) { a.onToggle() }
            AccIconBtn(AccIcons.NEXT, tr("下一首"), enabled = m.enabled && m.canNext) { a.onNext() }
            Spacer(Modifier.weight(1f))
            a.loop?.invoke()
        }
        if (m.actions.isNotEmpty() || m.compatModes) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            m.actions.take(4).forEach { (act, name) -> SmallBtn(name.ifBlank { act.substringAfterLast('.') }, outline = true) { a.onAction(act) } }
            if (m.compatModes) { var menu by remember { mutableStateOf(false) }
                SmallBtn(tr("循环 / 随机"), outline = true) { menu = true }
                if (menu) ModeDialog(a) { menu = false } }
        }
        if (!m.note.isNullOrBlank()) Text(m.note, fontSize = 12.sp, color = cs.primary)
    }
}

private fun fmt(ms: Long): String { val s = (ms.coerceAtLeast(0) / 1000); return "%d:%02d".format(s / 60, s % 60) }

/** 标准的循环 / 随机命令（androidx MediaSessionCompat 约定的前向兼容自定义动作）；播放器当前处于哪种模式读不到，只能设置 */
@Composable
private fun ModeDialog(a: PlayerActions, onDismiss: () -> Unit) {
    WindowDialog(show = true, title = tr("循环 / 随机"), summary = tr("按通用的标准命令发送，播放器不一定支持；当前处于哪种模式读不到，设置后以播放器里显示的为准。"),
        onDismissRequest = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SmallBtn(tr("不循环"), outline = true) { a.onRepeat(0); onDismiss() }
                SmallBtn(tr("单曲循环"), outline = true) { a.onRepeat(1); onDismiss() }
                SmallBtn(tr("列表循环"), outline = true) { a.onRepeat(2); onDismiss() }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SmallBtn(tr("随机播放"), outline = true) { a.onShuffle(1); onDismiss() }
                SmallBtn(tr("顺序播放"), outline = true) { a.onShuffle(0); onDismiss() }
            }
        }
    }
}

@Composable
private fun QueuePane(m: PlayerModel, a: PlayerActions) {
    val cs = MiuixTheme.colorScheme
    val q = m.queue.orEmpty()
    val st = rememberLazyListState()
    val cur = q.indexOfFirst { it.first == m.queueCur }
    LaunchedEffect(cur, q.size) { if (cur >= 0) st.scrollToItem((cur - 2).coerceAtLeast(0)) }
    Column(Modifier.fillMaxSize()) {
        if (m.queueTitle.isNotBlank()) Text(m.queueTitle, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        LazyColumn(Modifier.fillMaxSize(), state = st) {
            itemsIndexed(q) { _, (id, title, sub) ->
                val on = id == m.queueCur
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(if (on) cs.primary.copy(alpha = 0.14f) else cs.surface.copy(alpha = 0f))
                    .clickable(enabled = m.enabled && !on) { a.onQueue(id) }.padding(horizontal = 8.dp, vertical = 5.dp)) {
                    Text(title.ifBlank { tr("未知曲目") }, fontSize = 14.sp, color = if (on) cs.primary else cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
                    if (sub.isNotBlank()) Text(sub, fontSize = 12.sp, color = cs.onSurfaceVariantSummary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** 歌词页：同步歌词按进度高亮并滚到当前句；不同步歌词整篇可滚动；车载歌词显示最近几句（最后一句高亮）；都没有时说明怎么开 */
@Composable
private fun LyricPane(st: PlayerHub.LyricState, carLines: List<String>?, posMs: Long) {
    val cs = MiuixTheme.colorScheme
    val ctx = LocalContext.current
    val online by PlayerHub.onlineOn.collectAsState()
    var askOnline by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) msg = PlayerHub.pickLrc(ctx, u) }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            val l: Lyrics? = st.lyrics
            when {
                l != null && !l.isEmpty -> LyricList(l, posMs)
                !carLines.isNullOrEmpty() -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Bottom) {
                    carLines.forEachIndexed { i, t ->
                        val last = i == carLines.lastIndex
                        Text(t, Modifier.fillMaxWidth(), fontSize = if (last) 16.sp else 14.sp, textAlign = TextAlign.Center,
                            color = if (last) cs.primary else cs.onSurfaceVariantSummary, fontWeight = if (last) FontWeight.SemiBold else FontWeight.Normal)
                    }
                }
                st.loading -> Text(tr("正在在线查找歌词…"), Modifier.align(Alignment.Center), fontSize = 13.sp, color = cs.onSurfaceVariantSummary)
                else -> Column(Modifier.align(Alignment.Center).padding(horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(tr("没有歌词"), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    if (st.note.isNotBlank()) Text(st.note, fontSize = 12.sp, color = cs.primary, textAlign = TextAlign.Center)
                    Text(tr("可以在音乐 App 里打开「车载歌词」或「蓝牙歌词」，或打开下面的「在线查找歌词」，也可以给这首歌选一个 .lrc 文件。"),
                        fontSize = 12.sp, color = cs.onSurfaceVariantSummary, textAlign = TextAlign.Center)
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

@Composable
private fun LyricList(l: Lyrics, posMs: Long) {
    val cs = MiuixTheme.colorScheme
    val st = rememberLazyListState()
    val cur = l.indexAt(posMs)
    LaunchedEffect(cur) { if (cur >= 0) st.animateScrollToItem((cur - 2).coerceAtLeast(0)) }
    LazyColumn(Modifier.fillMaxSize(), state = st) {
        itemsIndexed(l.lines) { i, line ->
            val on = l.synced && i == cur
            Text(line.text.ifBlank { " " }, Modifier.fillMaxWidth().padding(vertical = 3.dp), textAlign = TextAlign.Center,
                fontSize = if (on) 16.sp else 14.sp, color = if (on) cs.primary else if (l.synced) cs.onSurfaceVariantSummary else cs.onSurface,
                fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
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
            tr("当前的变声服务版本过旧，不支持播放器控制：需重启变声服务（停止变声后再开始）。"), "", null, -1, emptyList(), false),
            PlayerActions({ 0L }, {}, {}, {}, {}), null)
        return
    }
    val title = when { n == null -> tr("没有检测到正在播放的媒体"); cap.carLyric -> cap.realTitle; else -> n.title.ifBlank { n.displayTitle } }
    val artist = n?.artist?.ifBlank { n.albumArtist }.orEmpty()
    val note = when {
        cap == null || !cap.connected -> null
        n == null -> tr("在音乐 App 里开始播放后这里会显示歌曲信息；读不到媒体会话时，按钮改发系统媒体键。")
        else -> null
    }
    androidx.compose.runtime.SideEffect {
        PlayerHub.track(n?.let { PlayerHub.TrackRef(1, it.pkg, title, artist, it.album, it.durMs) }, carLines = cap?.carLyric == true)
    }
    val q = cap?.queue
    PlayerCard(
        PlayerModel(title, artist, n?.pkg?.let(appLabel).orEmpty(), cap?.art, n?.durMs ?: 0L, n?.playing == true,
            canPrev = n == null || n.can(MediaNow.A_PREV) || n.actions == 0L, canNext = n == null || n.can(MediaNow.A_NEXT) || n.actions == 0L,
            canSeek = n != null && n.can(MediaNow.A_SEEK), enabled = cap?.connected == true, note = note,
            queueTitle = q?.title.orEmpty(), queue = q?.items?.map { Triple(it.id, it.title, it.sub) }, queueCur = q?.activeId ?: -1,
            actions = n?.custom.orEmpty().map { it.action to it.name }, compatModes = n != null,
            noQueueHint = if (n != null) tr("这个播放器没有公开播放列表（媒体会话里没有队列），所以看不到列表；可以回到播放器里切歌。") else null),
        PlayerActions(
            pos = { PlayerHub.cap.value?.now?.posNow(android.os.SystemClock.elapsedRealtime()) ?: 0L },
            onPrev = { PlayerHub.ctl(MediaCmd.PREV) }, onToggle = { PlayerHub.ctl(MediaCmd.TOGGLE) }, onNext = { PlayerHub.ctl(MediaCmd.NEXT) },
            onSeek = { PlayerHub.ctl(MediaCmd.SEEK, it) }, onQueue = { PlayerHub.ctl(MediaCmd.QUEUE, it) },
            onAction = { PlayerHub.ctl(MediaCmd.CUSTOM, 0L, it) }, onRepeat = { PlayerHub.ctl(MediaCmd.REPEAT, it.toLong()) }, onShuffle = { PlayerHub.ctl(MediaCmd.SHUFFLE, it.toLong()) }),
        if (cap?.carLyric == true) cap.carLines else null)
}

/** 导入文件：元数据来自导入时读出的文件信息（[AccMeta]），播放控制直接控制本 App 的伴奏播放（注入进程或本地预览） */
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
            queueTitle = tr("伴奏列表"), queue = if (multi) st.accItems.mapIndexed { i, it -> Triple(i.toLong(), AccMeta.get(ctx, it.id)?.title?.ifBlank { null } ?: it.name, AccMeta.get(ctx, it.id)?.artist.orEmpty()) } else null,
            queueCur = st.accItems.indexOfFirst { it.id == st.accCur }.toLong(), actions = emptyList(), compatModes = false),
        PlayerActions(
            pos = { (psNow?.posMs ?: 0).toLong() },
            onPrev = { vm.stepAcc(-1) }, onToggle = { vm.accCtl(if (psNow?.playing == true) 2 else 1) }, onNext = { vm.stepAcc(1) },
            onSeek = { vm.accCtl(3, it.toFloat()) }, onQueue = { i -> st.accItems.getOrNull(i.toInt())?.let { vm.selectAcc(it.id) } },
            loop = { AccIconBtn(AccIcons.loopKind(st.accLoopMode), accLoopLabel(st.accLoopMode), on = st.accLoopMode != com.taocrypt.micmask.AccLoop.ONE) {
                vm.setAccLoopMode(com.taocrypt.micmask.AccLoop.next(st.accLoopMode)) } }),
        null)
}
