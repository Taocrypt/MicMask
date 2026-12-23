package com.taocrypt.micmask.ui2

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.taocrypt.micmask.tr
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.GridView
import top.yukonga.miuix.kmp.icon.extended.ListView
import top.yukonga.miuix.kmp.icon.extended.More
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

/** 一项：[fixed] = 内置项（不能改名 / 删除） */
class MItem(val id: String, val title: String, val sub: String, val fixed: Boolean = false)

/**
 * test12：皮肤 / kX 机架共用的管理列表（交互参照音效包与本地音色）：
 * - 卡片网格 / 紧凑列表两种布局，右上角小图标切换，记在 Prefs [layoutKey]（0 = 卡片，1 = 列表）；
 * - 多时自动折叠（[KxRackListFold]，当前使用项始终可见）+「展开全部 (N)」/「收起」；
 * - 拖动排序（列表布局下按住左侧 ≡ 拖动，置顶组 / 普通组内各自移动）、置顶；
 * - 长按进入多选：全选 / 全不选、批量分享、批量删除（需确认，内置项跳过）；
 * - 每项 ⋯ 菜单：置顶 / 取消置顶、重命名、分享、删除（需确认，内置项不可删）。
 * 顺序与置顶由调用方持久化（[items] 已按置顶 + 手动顺序排好，[onMove] 给完整列表里的下标）。
 */
@Composable
fun ManagedList(
    title: String, layoutKey: String, items: List<MItem>, cur: String, pins: Set<String>,
    onSelect: (String) -> Unit, onMove: (Int, Int) -> Unit, onPin: (String) -> Unit,
    onRename: (String, String) -> Unit, onDelete: (List<String>) -> Unit, onShare: (List<String>) -> Unit,
    thumb: (@Composable (MItem, Modifier) -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val pf = remember { com.taocrypt.micmask.Prefs.main(ctx) }
    var grid by remember { mutableStateOf(pf.getInt(layoutKey, 0) == 0) }
    var all by rememberSaveable(layoutKey) { mutableStateOf(false) }
    var sel by remember(layoutKey) { mutableStateOf<Set<String>?>(null) }
    var menu by remember { mutableStateOf<MItem?>(null) }
    var askDel by remember { mutableStateOf<List<String>?>(null) }
    var rename by remember { mutableStateOf<MItem?>(null) }
    val Summary = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val primary = MiuixTheme.colorScheme.primary
    val limit = if (grid) com.taocrypt.micmask.kx.KxRackListFold.CARD_N else com.taocrypt.micmask.kx.KxRackListFold.LIST_N
    val shownIdx = com.taocrypt.micmask.kx.KxRackListFold.visible(items.map { it.id }, cur, limit, all || sel != null)
    val shown = shownIdx.map { items[it] }

    Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("$title（${items.size}）", Modifier.weight(1f), fontSize = 13.sp, color = Summary)
        Box(Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).clickable { grid = !grid; pf.edit().putInt(layoutKey, if (grid) 0 else 1).apply() },
            contentAlignment = Alignment.Center) {
            Icon(if (grid) MiuixIcons.ListView else MiuixIcons.GridView, if (grid) tr("列表布局") else tr("卡片布局"), Modifier.size(18.dp), tint = Summary)
        }
    }
    // 多选栏
    sel?.let { s ->
        val deletable = items.filter { !it.fixed }.map { it.id }
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp).clip(RoundedCornerShape(12.dp)).background(MiuixTheme.colorScheme.secondaryContainer).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(tr("已选 {0} 个", s.size), Modifier.padding(start = 6.dp), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val allIds = items.map { it.id }.toSet()
                TextButton(if (s.containsAll(allIds)) tr("全不选") else tr("全选"), onClick = { sel = if (s.containsAll(allIds)) emptySet() else allIds }, modifier = Modifier.weight(1f))
                TextButton(tr("分享 {0}", s.size), enabled = s.isNotEmpty(), onClick = { onShare(items.map { it.id }.filter { it in s }) }, modifier = Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(tr("完成"), onClick = { sel = null }, modifier = Modifier.weight(1f))
                val n = s.count { it in deletable }
                TextButton(tr("删除 {0}", n), enabled = n > 0, onClick = { askDel = s.filter { it in deletable } }, modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
    @Composable fun moreBtn(e: MItem, tint: Color) {
        if (sel == null) Box(Modifier.size(32.dp).clip(RoundedCornerShape(16.dp)).clickable { menu = e }, contentAlignment = Alignment.Center) {
            Icon(MiuixIcons.More, tr("更多"), Modifier.size(18.dp), tint = tint)
        }
    }
    fun tap(e: MItem) { val s = sel; if (s != null) sel = if (e.id in s) s - e.id else s + e.id else onSelect(e.id) }
    fun long(e: MItem) { val s = sel; sel = (s ?: emptySet()) + e.id }

    if (grid) Column(Modifier.padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        shown.chunked(2).forEach { pair ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                pair.forEach { e ->
                    val using = e.id == cur
                    val picked = sel?.contains(e.id) == true
                    val bg = if (picked) primary.copy(alpha = 0.28f) else MiuixTheme.colorScheme.secondaryContainer
                    Column(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(bg)
                        .then(if (using) Modifier.background(primary.copy(alpha = 0.10f)) else Modifier)
                        .pointerInput(e.id, sel) { detectTapGestures(onTap = { tap(e) }, onLongPress = { long(e) }) }.padding(8.dp)) {
                        if (thumb != null) {
                            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp)).background(Color(0xFF2C2C2E))) {
                                thumb(e, Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                                if (using) Text(tr("使用中"), Modifier.align(Alignment.TopStart).padding(4.dp).clip(RoundedCornerShape(6.dp)).background(primary)
                                    .padding(horizontal = 6.dp, vertical = 1.dp), fontSize = 10.sp, color = MiuixTheme.colorScheme.onPrimary)
                            }
                            Spacer(Modifier.height(6.dp))
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).padding(start = 4.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (sel != null) Text(if (picked) "☑ " else "☐ ", fontSize = 13.sp, color = primary)
                                    if (e.id in pins) Text("↑ ", fontSize = 12.sp, color = primary)
                                    MarqueeText(e.title, Modifier.weight(1f), fontSize = 14.sp, color = if (using) primary else Color.Unspecified, key = "ml:$layoutKey:" + e.id)
                                }
                                Text((if (using && thumb == null) tr("使用中") + " · " else "") + e.sub, fontSize = 11.sp, color = Summary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            moreBtn(e, Summary)
                        }
                    }
                }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    } else Column(Modifier.padding(horizontal = 14.dp)) {
        ReorderList(shown, key = { it.id }, onMove = { a, b ->
            val (f, t) = com.taocrypt.micmask.VoiceFold.fullMove(items, shown, a, b)
            if (f >= 0 && t >= 0) onMove(f, t)
        }, onTap = { tap(it) }, onLongPress = { long(it) }) { e, handle, dragging ->
            val using = e.id == cur
            val picked = sel?.contains(e.id) == true
            Row(Modifier.fillMaxWidth().padding(vertical = 1.dp).clip(RoundedCornerShape(8.dp))
                .background(if (dragging) MiuixTheme.colorScheme.secondaryContainer else if (picked) primary.copy(alpha = 0.22f) else if (using) primary.copy(alpha = 0.14f) else Color.Transparent)
                // test13：点按 / 长按 / 长按后移动拖动统一由 ReorderList 处理（行上不再单独挂 detectTapGestures，免得长按同时触发多选和拖动）
                .padding(start = 2.dp, end = 2.dp, top = 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(handle.size(32.dp), contentAlignment = Alignment.Center) { Text("≡", fontSize = 16.sp, color = Summary) }
                Text(if (sel != null) (if (picked) "☑" else "☐") else if (using) "●" else "○", fontSize = 12.sp, color = if (using || picked) primary else Summary, modifier = Modifier.padding(end = 6.dp))
                if (e.id in pins) Text("↑", fontSize = 12.sp, color = primary, modifier = Modifier.padding(end = 4.dp))
                MarqueeText(e.title, Modifier.weight(1f), fontSize = 14.sp, key = "mll:$layoutKey:" + e.id)
                Text(e.sub, fontSize = 11.sp, color = Summary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 8.dp).weight(0.6f, fill = false))
                moreBtn(e, Summary)
            }
        }
    }
    if (items.size > limit && sel == null) Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        TextButton(if (all) tr("收起") else tr("展开全部 ({0})", items.size), onClick = { all = !all })
    }
    if (sel == null && items.size > 1) Text(if (grid) tr("长按多选；切到列表布局可按住 ≡ 拖动排序") else tr("按住 ≡ 或长按后直接移动可拖动排序；长按不动为多选"),
        Modifier.padding(horizontal = 18.dp), fontSize = 11.sp, color = Summary)

    menu?.let { e ->
        WindowDialog(show = true, title = e.title, onDismissRequest = { menu = null }) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(if (e.id in pins) tr("取消置顶") else tr("置顶"), onClick = { onPin(e.id); menu = null }, modifier = Modifier.fillMaxWidth())
                if (!e.fixed) TextButton(tr("重命名"), onClick = { rename = e; menu = null }, modifier = Modifier.fillMaxWidth())
                TextButton(tr("分享"), onClick = { onShare(listOf(e.id)); menu = null }, modifier = Modifier.fillMaxWidth())
                if (!e.fixed) TextButton(tr("删除"), onClick = { askDel = listOf(e.id); menu = null }, modifier = Modifier.fillMaxWidth())
                else Text(tr("内置默认皮肤不能改名或删除"), Modifier.padding(horizontal = 8.dp), fontSize = 12.sp, color = Summary)
                TextButton(tr("取消"), onClick = { menu = null }, modifier = Modifier.fillMaxWidth())
            }
        }
    }
    rename?.let { e ->
        var t by remember(e.id) { mutableStateOf(e.title) }
        WindowDialog(show = true, title = tr("重命名"), onDismissRequest = { rename = null }) {
            Column {
                TextField(value = t, onValueChange = { t = it.take(48) }, label = tr("名称"), singleLine = true)
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(tr("取消"), onClick = { rename = null }, modifier = Modifier.weight(1f))
                    TextButton(tr("保存"), enabled = t.isNotBlank(), onClick = { onRename(e.id, t); rename = null }, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
                }
            }
        }
    }
    askDel?.let { ids ->
        val names = items.filter { it.id in ids }.joinToString("、") { it.title }
        WindowDialog(show = true, title = tr("删除 {0} 项", ids.size), summary = tr("「{0}」会被删除，不能恢复。", names.take(120)), onDismissRequest = { askDel = null }) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(tr("取消"), onClick = { askDel = null }, modifier = Modifier.weight(1f))
                TextButton(tr("删除"), onClick = { onDelete(ids); askDel = null; sel = null }, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
}

/** 皮肤缩略图：把皮肤的紧凑态离屏画成位图（与悬浮调音台同一套渲染），按 id + 版本缓存；动态背景只取静态画面 */
@Composable
fun SkinThumb(vm: com.taocrypt.micmask.MainViewModel, id: String, rev: Any?, modifier: Modifier) {
    val ctx = LocalContext.current
    val key = "$id@$rev"
    val bmp by androidx.compose.runtime.produceState<android.graphics.Bitmap?>(ThumbCache.get(key), key) {
        if (value != null) return@produceState
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            val loaded = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val mem = HashMap<String, ByteArray>()
                    val r = com.taocrypt.micmask.skin.SkinPackage.read(vm.skinBytes(id) ?: return@runCatching null) { n, b -> mem[n] = b }
                    val l = r.layouts[com.taocrypt.micmask.skin.SkinDoc.COMPACT] ?: r.layouts.values.firstOrNull() ?: return@runCatching null
                    com.taocrypt.micmask.skin.SkinRes(com.taocrypt.micmask.skin.SkinStore.Loaded(r, null, mem), com.taocrypt.micmask.skin.SkinStore.builtin(ctx).r.styles.types, true) to l
                }.getOrNull()
            } ?: return@withContext null
            runCatching {
                val (res, l) = loaded
                val v = com.taocrypt.micmask.skin.SkinView(ctx, res, l, SkinPreviewHost, 1f)
                val u = android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED)
                v.measure(u, u)
                val w = v.measuredWidth.coerceAtLeast(1); val h = v.measuredHeight.coerceAtLeast(1)
                v.layout(0, 0, w, h)
                val sc = minOf(1f, 480f / w)
                val b = android.graphics.Bitmap.createBitmap((w * sc).toInt().coerceAtLeast(1), (h * sc).toInt().coerceAtLeast(1), android.graphics.Bitmap.Config.ARGB_8888)
                val c = android.graphics.Canvas(b); c.scale(sc, sc); v.draw(c)
                res.release()
                b.also { ThumbCache.put(key, it) }
            }.getOrNull()
        }
    }
    bmp?.let { androidx.compose.foundation.Image(it.asImageBitmap(), null, modifier, contentScale = androidx.compose.ui.layout.ContentScale.Fit) }
}


private object ThumbCache {
    private val m = object : LinkedHashMap<String, android.graphics.Bitmap>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, android.graphics.Bitmap>?) = size > 24
    }
    @Synchronized fun get(k: String) = m[k]
    @Synchronized fun put(k: String, b: android.graphics.Bitmap) { m[k] = b }
}
