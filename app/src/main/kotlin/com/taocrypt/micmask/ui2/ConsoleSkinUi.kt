package com.taocrypt.micmask.ui2

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.taocrypt.micmask.ConsoleSkins
import com.taocrypt.micmask.L
import com.taocrypt.micmask.MainViewModel
import com.taocrypt.micmask.skin.ConsoleSkin
import com.taocrypt.micmask.skin.SkinError
import com.taocrypt.micmask.skin.SkinStore
import com.taocrypt.micmask.tr
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

/**
 * test17：调音台悬浮窗皮肤（声卡页调音台卡底部）。与 kX 悬浮面板皮肤同一套 .mkxs 格式：
 * 横排缩略图点选（内置 4 套 + 导入 / 自制的）；导入 .mkxs、分享当前皮肤、编辑（复制当前再改：名字 + 配色，复用 kX 皮肤编辑器的取色器）、删除自制。
 * 缩略图画的是悬浮窗的样子：面板底色、强调色推子、右侧贴边青绿方块。
 */
@Composable
internal fun ConsoleSkinSection(vm: MainViewModel) {
    val ctx = LocalContext.current
    val store = remember { ConsoleSkins.store(ctx) }
    var rev by remember { mutableIntStateOf(0) }
    val all = remember(rev) { store.list() }
    var cur by remember(rev) { mutableStateOf(ConsoleSkins.currentId(ctx)) }
    val curSkin = all.firstOrNull { it.id == cur } ?: all.first()
    var editing by remember { mutableStateOf<ConsoleSkin?>(null) }
    var askDel by remember { mutableStateOf(false) }
    val summary = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u == null) return@rememberLauncherForActivityResult
        runCatching {
            val b = ctx.contentResolver.openInputStream(u)!!.use { s -> s.readBytes() }
            if (b.size > com.taocrypt.micmask.skin.SkinPackage.MAX_PACKAGE) throw SkinError("皮肤包过大（上限 {0} MB）", com.taocrypt.micmask.skin.SkinPackage.MAX_PACKAGE shr 20)
            store.import(b)
        }.onSuccess { s -> L.i("UI 调音台皮肤导入：${s.id}"); ConsoleSkins.setCurrent(ctx, s.id); rev++; vm.toast(tr("皮肤已导入并启用")) }
            .onFailure { e -> L.w("调音台皮肤导入失败：${e.message}"); vm.toast(tr("导入皮肤失败：{0}", (e as? SkinError)?.let { tr(it.key, *it.args) } ?: e.message.orEmpty())) }
    }
    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("悬浮窗皮肤"), Modifier.weight(1f), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(ConsoleSkins.label(curSkin), fontSize = 12.sp, color = summary)
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (s in all) SkinThumb(s, s.id == curSkin.id) { ConsoleSkins.setCurrent(ctx, s.id); cur = s.id; L.i("UI 调音台皮肤 → ${s.id}") }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            MiniBtn(tr("导入")) { picker.launch(SkinStore.PICK_MIME) }
            MiniBtn(tr("编辑")) { editing = if (curSkin.builtin) curSkin.copy(id = store.newId(), name = ConsoleSkins.label(curSkin) + " " + tr("副本")) else curSkin }
            MiniBtn(tr("分享")) { shareConsoleSkin(vm, store.packageBytes(curSkin.id), curSkin.id) }
            if (!curSkin.builtin) MiniBtn(tr("删除")) { askDel = true }
        }
        Text(tr("与 kX 皮肤同为 .mkxs 格式；调音台只用其中的配色。内置皮肤的侧边方块都是青绿色，区别于 kX 的深灰方块。"), fontSize = 12.sp, color = summary)
    }
    editing?.let { e -> ConsoleSkinEditor(e, { editing = null }) { s ->
        runCatching { store.save(s) }.onSuccess { saved -> ConsoleSkins.setCurrent(ctx, saved.id); editing = null; rev++; vm.toast(tr("皮肤已保存并启用")) }
            .onFailure { x -> vm.toast((x as? SkinError)?.let { tr(it.key, *it.args) } ?: tr("保存皮肤失败")) }
    } }
    if (askDel) WindowDialog(show = true, title = tr("删除这套皮肤？"), summary = ConsoleSkins.label(curSkin), onDismissRequest = { askDel = false }) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(tr("取消"), onClick = { askDel = false }, modifier = Modifier.weight(1f))
            TextButton(tr("删除"), onClick = { askDel = false; store.delete(curSkin.id); ConsoleSkins.setCurrent(ctx, ConsoleSkin.DEFAULT_ID); rev++ }, modifier = Modifier.weight(1f),
                colors = ButtonDefaults.textButtonColorsPrimary())
        }
    }
}

private fun shareConsoleSkin(vm: MainViewModel, bytes: ByteArray, id: String) {
    val ctx = vm.getApplication<android.app.Application>()
    runCatching {
        val d = java.io.File(ctx.cacheDir, "skinshare").apply { mkdirs() }
        val f = java.io.File(d, "console-" + id.replace(Regex("[^A-Za-z0-9._-]"), "_") + SkinStore.EXT).apply { writeBytes(bytes) }
        val uri = androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
        val i = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = SkinStore.SHARE_MIME
            putExtra(android.content.Intent.EXTRA_STREAM, uri); putExtra(android.content.Intent.EXTRA_TITLE, f.name)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(android.content.Intent.createChooser(i, tr("分享")).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    }.onFailure { L.e("分享调音台皮肤失败", it); vm.toast(tr("分享失败：{0}", it.message)) }
}

/** 缩略图：面板底色 + 三根强调色推子 + 右侧贴边方块（皮肤方块色）；选中时外圈强调色 */
@Composable
private fun SkinThumb(s: ConsoleSkin, sel: Boolean, onClick: () -> Unit) {
    val cs = MiuixTheme.colorScheme
    Column(Modifier.width(72.dp).clip(RoundedCornerShape(10.dp)).clickable { onClick() }.padding(2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(68.dp, 48.dp).border(if (sel) 2.dp else 1.dp, if (sel) cs.primary else Color(0x33808080), RoundedCornerShape(10.dp)).padding(3.dp)) {
            Canvas(Modifier.fillMaxWidth().height(42.dp)) {
                val r = 7.dp.toPx()
                drawRoundRect(Color(s.panel), size = Size(size.width - 10.dp.toPx(), size.height), cornerRadius = CornerRadius(r))
                for (k in 0..2) {
                    val x = 10.dp.toPx() + k * 12.dp.toPx(); val top = 8.dp.toPx(); val bot = size.height - 8.dp.toPx()
                    drawLine(Color(s.track), Offset(x, top), Offset(x, bot), 3.dp.toPx())
                    val y = bot - (bot - top) * floatArrayOf(0.7f, 0.45f, 0.85f)[k]
                    drawLine(Color(s.accent), Offset(x, y), Offset(x, bot), 3.dp.toPx())
                }
                drawRoundRect(Color(s.ball), topLeft = Offset(size.width - 8.dp.toPx(), size.height * 0.2f), size = Size(8.dp.toPx(), size.height * 0.6f), cornerRadius = CornerRadius(3.dp.toPx()))
            }
        }
        Text(ConsoleSkins.label(s), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (sel) cs.primary else cs.onSurface)
    }
}

/** 编辑：名字 + 七项配色（点色块打开 kX 皮肤编辑器同款取色器）；保存时打成 .mkxs 并走整包校验 */
@Composable
private fun ConsoleSkinEditor(init: ConsoleSkin, onDismiss: () -> Unit, onSave: (ConsoleSkin) -> Unit) {
    var s by remember { mutableStateOf(init) }
    var name by remember { mutableStateOf(init.name) }
    var pick by remember { mutableStateOf<Int?>(null) }
    val fields = listOf(
        tr("面板底色") to s.panel, tr("强调色") to s.accent, tr("轨道 / 按钮底") to s.track, tr("文字") to s.text,
        tr("次要文字") to s.sub, tr("强调色上的文字") to s.onAccent, tr("侧边方块") to s.ball)
    fun set(i: Int, c: Int) { s = when (i) { 0 -> s.copy(panel = c); 1 -> s.copy(accent = c, stroke = (c and 0xFFFFFF) or 0x66000000); 2 -> s.copy(track = c); 3 -> s.copy(text = c)
        4 -> s.copy(sub = c); 5 -> s.copy(onAccent = c); else -> s.copy(ball = c) } }
    WindowDialog(show = true, title = tr("编辑调音台皮肤"), onDismissRequest = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextField(value = name, onValueChange = { name = it.take(64) }, label = tr("名称"), singleLine = true, modifier = Modifier.fillMaxWidth())
            SkinThumb(s.copy(name = name), true) {}
            fields.forEachIndexed { i, (label, c) ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { pick = i }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(label, Modifier.weight(1f), fontSize = 14.sp)
                    Text(toHex(c), fontSize = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, modifier = Modifier.padding(end = 8.dp))
                    Swatch(c, 26.dp)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton(tr("取消"), onClick = onDismiss, modifier = Modifier.weight(1f))
                TextButton(tr("保存"), onClick = { onSave(s.copy(name = name.trim().ifEmpty { s.name })) }, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
    pick?.let { i -> ColorPickerDialog(fields[i].first, toHex(fields[i].second), { pick = null }) { h -> h?.let { parseHex(it) }?.let { set(i, it) }; pick = null } }
}

