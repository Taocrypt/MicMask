package com.taocrypt.micmask.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.net.HttpURLConnection
import java.net.URL
import java.text.DecimalFormat

/**
 * 12-19（用户定）：关于页赞赏墙 / 贡献墙做成和手机一样的弹幕样式（照手机 ui2/SponsorWall.kt）：
 * 赞助者 / 贡献者两个标签；三条轨道不同速度向左循环，底色按赞助档位分色，带头像、金额、最近日期、留言（超过 12 字换第二行）；
 * 点一条弹幕只停这一条（再点或 5 秒后继续），其他弹幕盖灰色遮罩；按住轨道 5 倍速；下面可展开完整名单（当前 / 历史 / 贡献者）。
 * 长按标题行切换示例名单（只在本机显示，不联网），用来预览效果。
 */
private val avatarCache = HashMap<String, ImageBitmap?>()

private suspend fun loadAvatar(url: String): ImageBitmap? {
    if (url.isBlank()) return null
    synchronized(avatarCache) { if (avatarCache.containsKey(url)) return avatarCache[url] }
    val bmp = withContext(Dispatchers.IO) {
        runCatching {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000; readTimeout = 8000
                setRequestProperty("User-Agent", "MicMask-Desktop/${BuildInfo.VERSION}")
            }
            if (c.responseCode != 200) null
            else c.inputStream.use { it.readBytes() }.takeIf { it.size <= (4 shl 20) }
                ?.let { org.jetbrains.skia.Image.makeFromEncoded(it).toComposeImageBitmap() }
        }.getOrNull()
    }
    synchronized(avatarCache) { avatarCache[url] = bmp }
    return bmp
}

/** 秒级时间戳 → 日期；0 表示旧名单没有该字段 */
private fun day(sec: Long, pat: String) = if (sec <= 0) "" else java.text.SimpleDateFormat(pat, java.util.Locale.getDefault()).format(java.util.Date(sec * 1000))

/** 按爱发电档位（累计金额）分色：1月¥5 / 3月¥15 / 半年¥28.2 / 1年¥54 / 2年¥103.2 / 3年¥151.2（同手机） */
private fun tierColor(amount: Double): Color = Color(when {
    amount >= 151.2 -> 0xFFE0A030
    amount >= 103.2 -> 0xFFE0607A
    amount >= 54.0 -> 0xFF9A6CE0
    amount >= 28.2 -> 0xFF4C8DF0
    amount >= 15.0 -> 0xFF2FB39A
    else -> 0xFF8A94A6
})

private fun yuan(v: Double) = "¥" + DecimalFormat("#,##0.##").format(v)

/** 名单不是实时数据时的小字说明，如「数据更新于 2026-12-24 08:05」 */
@Composable
private fun AsOf(sec: Long) {
    if (sec <= 0) return
    Text(tr("数据更新于 {0}", day(sec, "yyyy-MM-dd HH:mm")), fontSize = S12, color = sub())
}

/** 预览用示例名单（同手机 demoDoc，只在本机显示，不联网） */
internal fun demoWall(): DeskBeacon.Wall {
    val now = System.currentTimeMillis() / 1000
    val names = listOf("小鹿乱撞", "夜猫子阿杰", "Kirito", "柠檬不酸", "momo", "一只咸鱼", "星河长明", "阿乌", "Lumi", "南瓜粥",
        "今天也要早睡", "风铃", "Echo", "芝士奶盖", "老王隔壁的", "Neko", "白开水", "七月", "Rain", "橘子汽水",
        "不吃香菜", "阿狸", "Moonlight", "冰美式", "鱼丸粗面", "Sakura", "晚风", "十一", "Pixel", "蓝莓派", "云朵", "Tofu")
    val remarks = listOf("开黑必备，支持！", "亚托莉太可爱了", "", "希望出更多男声", "", "加油作者", "用来整蛊室友哈哈", "", "催更 iOS 版", "")
    val list = names.mapIndexed { i, n ->
        val amt = listOf(200.0, 128.0, 66.6, 50.0, 30.0, 20.0, 18.8, 10.0, 6.0, 5.0)[i % 10] * (if (i < 3) 2 else 1)
        val exp = if (i < 7) now + 86400L * (30 - i) else now - 86400L * (i + 3)
        DeskBeacon.Entry(n, null, i < 7, false, remarks[i % remarks.size].ifEmpty { null }, amount = amt,
            since = now - 86400L * (40 + i * 5), last = if (i < 7) now - 86400L * i else now - 86400L * (i + 33), expire = exp)
    }.sortedByDescending { it.amount }
    val cons = listOf("Taocrypt" to "维护者", "Kirito" to "修了一个注入 bug", "Lumi" to "英文翻译").map { (n, r) -> DeskBeacon.Entry(n, null, true, true, r) }
    return DeskBeacon.Wall(list.size, list.sumOf { it.amount }, list, cons)
}

/** 赞赏墙 + 贡献墙。[w] 为 null 时由调用方显示加载 / 失败提示；[asOf]（Unix 秒）> 0 时（名单来自 GitHub 快照或本地缓存）显示「数据更新于 …」 */
@Composable
internal fun SponsorWallView(w: DeskBeacon.Wall?, emptyText: String, asOf: Long = 0L) {
    var demo by remember { mutableStateOf(false) }
    var tab by remember { mutableStateOf(0) }       // 0 赞助者 1 贡献者
    var open by remember { mutableStateOf(false) }   // 完整名单
    var showAll by remember { mutableStateOf(false) }
    val d = if (demo) demoWall() else w
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth().pointerInput(Unit) { detectTapGestures(onLongPress = { demo = !demo }) }, verticalAlignment = Alignment.CenterVertically) {
            Text(tr("赞赏墙"), fontSize = S14, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            if (demo) Text(tr("示例数据，仅预览显示效果 · 长按退出"), fontSize = S12, color = pri())
        }
        if (d == null) { Hint(emptyText); return@Column }
        val contrib = (d.sponsors.filter { it.contributor } + d.contributors).distinctBy { it.name.lowercase() }
        val sp = d.sponsors.filterNot { it.contributor }
        if (contrib.isNotEmpty()) Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(tr("赞助者"), tr("贡献者")).forEachIndexed { i, t ->
                val on = tab == i
                Text(t, fontSize = S13, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (on) MiuixTheme.colorScheme.onPrimary else sub(),
                    modifier = Modifier.clip(RoundedCornerShape(50)).background(if (on) pri() else MiuixTheme.colorScheme.secondaryContainer)
                        .clickable { tab = i; open = false }.padding(horizontal = 14.dp, vertical = 5.dp))
            }
        }
        if (tab == 1 && contrib.isNotEmpty()) {
            Text(tr("{0} 位贡献者，谢谢你们！", contrib.size), fontSize = S13, color = sub(), modifier = Modifier.padding(top = 6.dp))
            if (!demo) AsOf(asOf)
            Danmaku(contrib)
            Fold(tr("全部贡献者 {0} 位", contrib.size), open) { open = !open }
            if (open) contrib.forEach { WallRow(99, it) }
            return@Column
        }
        if (sp.isEmpty()) { Hint(tr("还没有赞助者，成为第一位吧")); return@Column }
        Text(tr("{0} 位赞助者 · 累计 {1}，谢谢你们！", d.count.coerceAtLeast(sp.size), yuan(if (d.total > 0) d.total else sp.sumOf { it.amount })),
            fontSize = S13, color = sub(), modifier = Modifier.padding(top = 6.dp))
        if (!demo) AsOf(asOf)
        // 完整名单：在期的在上，过期的进「历史赞助」，各自按金额从高到低；弹幕只放在期的，最近赞助的在前
        val cur = sp.filter { it.active }.sortedByDescending { it.amount }
        val past = sp.filterNot { it.active }.sortedByDescending { it.amount }
        if (cur.isNotEmpty()) Danmaku(cur.sortedByDescending { if (it.last > 0) it.last else it.since })
        else Text(tr("暂时没有在期的赞助"), fontSize = S13, color = sub(), modifier = Modifier.padding(vertical = 10.dp))
        Fold(tr("当前 {0} 位 · 历史 {1} 位", cur.size, past.size), open) { open = !open }
        if (open) {
            @Composable fun head(t: String) = Text(t, fontSize = S12, color = sub(), fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 8.dp))
            head(tr("当前赞助 {0}", cur.size))
            if (cur.isEmpty()) Hint(tr("暂时没有在期的赞助"))
            cur.forEachIndexed { i, s -> WallRow(i + 1, s) }
            if (past.isNotEmpty()) {
                head(tr("历史赞助 {0}", past.size))
                (if (showAll) past else past.take(20)).forEach { WallRow(99, it) }
                if (past.size > 20) Link(if (showAll) tr("收起") else tr("查看全部 {0} 位", past.size)) { showAll = !showAll }
            }
        }
    }
}

@Composable
private fun Fold(text: String, open: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), fontSize = S13, color = sub())
        Text(if (open) tr("收起 ▴") else tr("展开 ▾"), fontSize = S13, color = pri())
    }
}

@Composable
private fun Danmaku(list: List<DeskBeacon.Entry>) {
    val lanes = 3
    val byLane = List(lanes) { l -> list.filterIndexed { i, _ -> i % lanes == l } }.filter { it.isNotEmpty() }
    // 按住任意轨道：按住期间全部 5 倍速；点一条弹幕：只有这一条停住，再点或 5 秒后继续
    var fast by remember { mutableStateOf(false) }
    // 每条轨道当前滞留几条；只要有一条滞留，其他弹幕全部盖上灰色遮罩
    val held = remember { androidx.compose.runtime.mutableStateMapOf<Int, Int>() }
    val dim = held.values.sum() > 0
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        byLane.forEachIndexed { l, items ->
            DanmakuLane(items, speedDp = 26f + l * 9f, leadDp = l * 28f, fast = fast, onFast = { fast = it }, dim = dim, onHeld = { held[l] = it })
        }
    }
}

/** 一条弹幕：x 为左边缘（px），w 为测得宽度，paused 时原地滞留 */
private class Bullet(val id: Long, val s: DeskBeacon.Entry, x0: Float) {
    var x by mutableStateOf(x0)
    var w = 0
    var paused by mutableStateOf(false)
    var pauseAt = 0L
}

@Composable
private fun DanmakuLane(items: List<DeskBeacon.Entry>, speedDp: Float, leadDp: Float, fast: Boolean, onFast: (Boolean) -> Unit,
                        dim: Boolean, onHeld: (Int) -> Unit) {
    val density = androidx.compose.ui.platform.LocalDensity.current
    val gapPx = with(density) { 12.dp.toPx() }
    val speedPx = with(density) { speedDp.dp.toPx() }
    val leadPx = with(density) { leadDp.dp.toPx() }
    var laneW by remember { mutableStateOf(0) }
    val bullets = remember { androidx.compose.runtime.mutableStateListOf<Bullet>() }
    val fastNow by androidx.compose.runtime.rememberUpdatedState(fast)
    val onHeldNow by androidx.compose.runtime.rememberUpdatedState(onHeld)
    val maskA by androidx.compose.animation.core.animateFloatAsState(if (dim) 0.72f else 0f)
    val maskC = MiuixTheme.colorScheme.surface
    LaunchedEffect(items) {
        bullets.clear()
        var next = 0
        var seq = 0L
        var tail: Float? = leadPx   // 下一条的起点，跟着轨道一起左移；null = 最新一条还没测出宽度
        var last = 0L
        var heldNow = 0
        while (true) {
            androidx.compose.runtime.withFrameNanos { t ->
                val dt = if (last == 0L) 0f else (t - last) / 1e9f
                last = t
                val dx = dt * speedPx * (if (fastNow) 5f else 1f)
                val now = System.currentTimeMillis()
                for (b in bullets) {
                    if (b.paused && now - b.pauseAt > 5000) b.paused = false
                    if (!b.paused) b.x -= dx
                }
                bullets.removeAll { !it.paused && it.w > 0 && it.x + it.w < 0 }
                val h = bullets.count { it.paused }
                if (h != heldNow) { heldNow = h; onHeldNow(h) }
                if (tail == null) {
                    val nb = bullets.lastOrNull()
                    if (nb == null) tail = laneW.toFloat()
                    // 条数少时拉开间距：每条之间至少留出 轨道宽 / 条数 的一半
                    else if (nb.w > 0) tail = maxOf(nb.x, -1e6f) + nb.w + maxOf(gapPx, if (items.size < 4) laneW * 0.5f / items.size else 0f)
                } else tail = tail!! - dx
                val tl = tail
                if (laneW > 0 && tl != null && tl < laneW) {
                    bullets.add(Bullet(seq++, items[next % items.size], tl))
                    next++
                    tail = null
                }
            }
        }
    }
    Box(Modifier.fillMaxWidth().height(if (items.any { twoLine(it) }) 50.dp else 33.dp).clipToBounds()
        .onSizeChanged { laneW = it.width }
        .pointerInput(Unit) {
            detectTapGestures(
                onTap = { p ->
                    val hit = bullets.lastOrNull { it.paused && p.x >= it.x && p.x <= it.x + it.w }
                        ?: bullets.lastOrNull { p.x >= it.x && p.x <= it.x + it.w }
                    if (hit != null) { hit.paused = !hit.paused; hit.pauseAt = System.currentTimeMillis() }
                },
                onLongPress = { onFast(true) },
                onPress = { tryAwaitRelease(); onFast(false) },
            )
        }) {
        for (b in bullets) {
            androidx.compose.runtime.key(b.id) {
                Box(Modifier.align(Alignment.CenterStart).wrapContentWidth(Alignment.Start, unbounded = true)
                    .zIndex(if (b.paused) 1f else 0f)
                    .offset { androidx.compose.ui.unit.IntOffset(b.x.toInt(), 0) }
                    .onSizeChanged { b.w = it.width }) { DanmakuChip(b.s, held = b.paused) }
            }
        }
        // 灰度遮罩：盖在流动弹幕上、滞留弹幕下
        if (maskA > 0f) Box(Modifier.matchParentSize().zIndex(0.5f).background(maskC.copy(alpha = maskA)))
    }
}

/** 留言超过 12 字时弹幕改双行 */
private fun twoLine(s: DeskBeacon.Entry) = (s.remark ?: "").trim().length > 12

@Composable
private fun Avatar(s: DeskBeacon.Entry, size: androidx.compose.ui.unit.Dp, letter: androidx.compose.ui.unit.TextUnit) {
    var img by remember(s.avatar) { mutableStateOf(synchronized(avatarCache) { avatarCache[s.avatar] }) }
    LaunchedEffect(s.avatar) { if (img == null) img = loadAvatar(s.avatar) }
    Box(Modifier.size(size).clip(CircleShape).background(MiuixTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
        val b = img
        if (b != null) Image(b, null, Modifier.size(size), contentScale = ContentScale.Crop)
        else Text(s.name.take(1), fontSize = letter, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun DanmakuChip(s: DeskBeacon.Entry, held: Boolean) {
    val cs = MiuixTheme.colorScheme
    val dark = cs.background.luminance() < 0.5f
    val tc = if (s.contributor) cs.primary else tierColor(s.amount)
    val bg = lerp(cs.surface, tc, if (dark) 0.26f else 0.16f)
    val fg = lerp(tc, if (dark) Color.White else Color.Black, 0.2f)
    // 滞留时突出：略放大、档位色描边、底色加深
    val k by androidx.compose.animation.core.animateFloatAsState(if (held) 1f else 0f)
    val two = twoLine(s)
    val remark = (s.remark ?: "").trim()
    val shape = RoundedCornerShape(if (two) 22.dp else 50.dp)
    val av = if (two) 34.dp else 24.dp
    Row(Modifier
        .graphicsLayer { val sc = 1f + 0.06f * k; scaleX = sc; scaleY = sc }
        .clip(shape)
        .background(lerp(bg, lerp(cs.surface, tc, if (dark) 0.42f else 0.30f), k))
        .border((1.5f * k).dp, tc.copy(alpha = k), shape)
        .padding(start = 3.dp, end = 12.dp, top = 3.dp, bottom = 3.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Avatar(s, av, 11.sp)
        Spacer(Modifier.width(6.dp))
        @Composable fun head() {
            Text(s.name, fontSize = 13.sp, maxLines = 1, fontWeight = FontWeight.Medium, color = cs.onSurface)
            if (!s.contributor && s.amount > 0) Text("  " + yuan(s.amount), fontSize = 12.sp, maxLines = 1, color = fg)
            if (!s.contributor && s.last > 0) Text("  " + day(s.last, "MM-dd"), fontSize = 11.sp, maxLines = 1, color = cs.onSurfaceVariantSummary)
        }
        if (two) Column {
            Row(verticalAlignment = Alignment.CenterVertically) { head() }
            Text(remark.take(30), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = cs.onSurfaceVariantSummary, modifier = Modifier.widthIn(max = 260.dp))
        } else {
            head()
            if (remark.isNotEmpty()) Text("  $remark", fontSize = 12.sp, maxLines = 1, color = cs.onSurfaceVariantSummary)
        }
    }
}

@Composable
private fun WallRow(rank: Int, s: DeskBeacon.Entry) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Avatar(s, 38.dp, 15.sp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(s.name, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = if (rank <= 3) FontWeight.Bold else FontWeight.Normal)
            s.remark?.takeIf { it.isNotBlank() }?.let { Text(it, fontSize = S12, color = sub(), maxLines = 2, overflow = TextOverflow.Ellipsis) }
            val dates = if (s.contributor) listOfNotNull(s.commits.takeIf { it > 0 }?.let { tr("提交 {0} 次", it) }) else listOfNotNull(
                day(s.since, "yy-MM-dd").takeIf { it.isNotEmpty() }?.let { tr("首次 {0}", it) },
                day(s.last, "yy-MM-dd").takeIf { it.isNotEmpty() && s.last != s.since }?.let { tr("最近 {0}", it) },
                day(s.expire, "yy-MM-dd").takeIf { it.isNotEmpty() && s.active }?.let { tr("有效至 {0}", it) },
            )
            if (dates.isNotEmpty()) Text(dates.joinToString(" · "), fontSize = 11.sp, color = sub(), maxLines = 1, softWrap = false,
                modifier = Modifier.horizontalScroll(rememberScrollState()))
        }
        Spacer(Modifier.width(8.dp))
        if (!s.contributor && s.amount > 0) Text(yuan(s.amount), fontSize = S14, fontWeight = FontWeight.Medium, color = if (s.active) tierColor(s.amount) else sub())
    }
}
