package com.taocrypt.micmask.ui2

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.taocrypt.micmask.MainViewModel
import com.taocrypt.micmask.inject.AwCatalog
import com.taocrypt.micmask.inject.AwCfg
import com.taocrypt.micmask.inject.AwSlot
import com.taocrypt.micmask.inject.Airwindows
import com.taocrypt.micmask.tr
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.ExpandLess
import top.yukonga.miuix.kmp.icon.extended.ExpandMore
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

/**
 * feat/airwindows：声卡「高级（JamesDSP）」卡里的「airwindows 效果」分组内容：0–8 个插槽（默认没有，「添加效果」按需加），
 * 按顺序串联（= 处理顺序），按住左侧 ≡ 拖动排序（ReorderList，与音色 / 机架列表同一套交互）。
 * 每个插槽默认折叠成一行（≡、序号 + 效果名、▸、开关、×）；打开开关时自动展开显示说明与参数滑块，点标题行可手动折叠 / 展开（折叠状态只在界面里，不进预设）。
 * 参数名 / 显示文本由 App 进程里的探针实例查询（[Airwindows]，每个展开的插槽一个，折叠 / 离开界面时释放），不碰注入进程里的实例。
 */
@Composable
internal fun ColumnScope.AwSlots(vm: MainViewModel, aw: AwCfg) {
    // 折叠状态：插槽 id → 是否展开（只在界面里）
    val open = remember { mutableStateMapOf<Int, Boolean>() }
    // 选择效果弹窗：插槽 id（只有效果为空的插槽打开开关时用）；-1 = 添加新插槽
    var pickFor by remember { mutableStateOf<Int?>(null) }
    if (aw.slots.isEmpty()) Text(tr("还没有添加效果。点「添加效果」选一个，可添加多个（最多 {0} 个），按顺序串联。", AwCfg.MAX_SLOTS),
        fontSize = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
    else ReorderList(aw.slots, key = { it.id }, onMove = { a, b -> vm.moveAwSlot(a, b) }, dragOnLongPress = false) { s, handle, dragging ->
        val i = aw.indexOfId(s.id)
        AwSlotUi(vm, s, i, handle, dragging, open[s.id] == true, { open[s.id] = it }) { pickFor = s.id }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(if (aw.slots.size > 1) tr("按住左侧 ≡ 拖动可调整处理顺序") else "", Modifier.weight(1f), fontSize = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        if (aw.slots.size < AwCfg.MAX_SLOTS) SmallBtn(tr("添加效果"), primary = true) { pickFor = -1 }
        else Text(tr("最多 {0} 个效果", AwCfg.MAX_SLOTS), fontSize = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
    }
    Text(tr("airwindows 效果接在 JamesDSP 之后（不受上面 JamesDSP 总开关影响），各插槽按列表顺序串联，之后再过一次输出限幅。单声道处理：两个声道送入同一路声音，输出取两声道平均。参数名称与数值为插件原文。"),
        fontSize = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
    pickFor?.let { id ->
        val curFx = if (id > 0) aw.slots.firstOrNull { it.id == id }?.fx.orEmpty() else ""
        AwPicker(curFx, allowNone = id > 0, onDismiss = { pickFor = null }) { name ->
            pickFor = null
            if (id > 0) { vm.setAwFx(id, name); if (name.isNotEmpty()) open[id] = true }
            else if (name.isNotEmpty()) { val nid = vm.addAwSlot(name); if (nid > 0) open[nid] = true }
        }
    }
}

/** 分类名 */
internal fun awCatLabel(c: Int): String = when (c) {
    AwCatalog.CAT_TAPE -> tr("磁带")
    AwCatalog.CAT_CONSOLE -> tr("调音台")
    AwCatalog.CAT_WARM -> tr("温暖 / 谐波")
    AwCatalog.CAT_COMP -> tr("压缩 / 动态")
    AwCatalog.CAT_EQ -> tr("均衡 / 滤波")
    AwCatalog.CAT_BRIGHT -> tr("明亮 / 去齿音")
    AwCatalog.CAT_SPACE -> tr("混响 / 空间")
    AwCatalog.CAT_DELAY -> tr("延迟 / 回声")
    AwCatalog.CAT_MOD -> tr("调制 / 合唱")
    AwCatalog.CAT_FIX -> tr("修复")
    AwCatalog.CAT_AMP -> tr("音箱 / 失真")
    AwCatalog.CAT_WEIRD -> tr("怪声 / 变调")
    else -> tr("趣味 / 低保真")
}

/** 效果显示名：中文名（原名）；本机库里没有的（新版预设带来的）标注不支持 */
internal fun awFxLabel(name: String): String {
    if (name.isEmpty()) return tr("未选择")
    val f = AwCatalog.find(name)
    val base = if (f != null) tr("{0}（{1}）", tr(f.zh), name) else name
    return if (name in Airwindows.builtIn) base else base + " · " + tr("本机不支持，此插槽不生效")
}

@Composable
private fun AwSlotUi(vm: MainViewModel, s: AwSlot, i: Int, handle: Modifier, dragging: Boolean, expanded: Boolean, setExpanded: (Boolean) -> Unit, onPick: () -> Unit) {
    val cs = MiuixTheme.colorScheme
    val supported = s.fx.isNotEmpty() && s.fx in Airwindows.builtIn
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp).clip(RoundedCornerShape(10.dp))
        .background(if (dragging) cs.secondaryContainer else cs.surfaceContainer.copy(alpha = 0f))) {
        // 折叠时只有这一行：≡（拖动）· 序号 + 效果名（点击展开 / 折叠）· ▸ · 开关 · ×（删除）
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(handle.size(30.dp), contentAlignment = Alignment.Center) { Text("≡", fontSize = 16.sp, color = cs.onSurfaceVariantSummary) }
            Row(Modifier.weight(1f).clickable { setExpanded(!expanded) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${i + 1}  " + awFxLabel(s.fx), Modifier.weight(1f), fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                    color = if (s.active) cs.onSurface else cs.onSurfaceVariantSummary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (expanded) "▾" else "▸", fontSize = 13.sp, color = cs.onSurfaceVariantSummary, modifier = Modifier.padding(horizontal = 6.dp))
            }
            Switch(checked = s.active, onCheckedChange = { on ->
                if (s.fx.isEmpty()) { if (on) onPick() }
                else { vm.setAwOn(s.id, on); if (on) setExpanded(true) }
            }, modifier = Modifier.scale(0.78f))
            SmallBtn("×") { vm.removeAwSlot(s.id) }
        }
        if (expanded) Column(Modifier.fillMaxWidth().padding(start = 30.dp, bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(tr("插槽 {0}", i + 1), fontSize = 12.sp, color = cs.onSurfaceVariantSummary, maxLines = 1)
            if (supported) AwParams(vm, s)
            else if (s.fx.isEmpty()) Text(tr("未选择"), fontSize = 12.sp, color = cs.onSurfaceVariantSummary)
        }
    }
}

/** 已选效果的说明 + 参数滑块（0..1，名称 / 数值取插件自带）+ 恢复插件默认值；按插槽 id 改，拖动排序后不会改错插槽 */
@Composable
private fun AwParams(vm: MainViewModel, s: AwSlot) {
    // 探针实例：只在界面线程用；插槽效果变了（预设套用等）时重建，离开组合（折叠 / 删除 / 离开页面）时释放
    val probe = remember(s.fx) { Airwindows(s.fx, 48000) }
    DisposableEffect(probe) { onDispose { probe.release() } }
    val defaults = remember(probe) { probe.defaults() }
    val n = probe.numParams
    AwCatalog.find(s.fx)?.let {
        if (it.cpu == AwCatalog.CPU_HEAVY) AwHeavyTag()
        Text(tr(it.desc), fontSize = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
    }
    for (k in 0 until n) {
        val v = s.p.getOrElse(k) { defaults.getOrElse(k) { 0.5f } }.coerceIn(0f, 1f)
        probe.set(k, v)
        val shown = (probe.paramDisplay(k) + " " + probe.paramLabel(k)).trim()
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(probe.paramName(k), Modifier.weight(1f), fontSize = 13.sp, color = if (s.active) MiuixTheme.colorScheme.onSurface else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(shown, fontSize = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 1)
            }
            ThinSlider(value = v, onValueChange = { x ->
                vm.setAw(vm.aw.value.withId(s.id) { cs ->
                    if (cs.fx != s.fx) cs else {
                        val full = FloatArray(n) { cs.p.getOrElse(it) { defaults.getOrElse(it) { 0.5f } } }
                        full[k] = x.coerceIn(0f, 1f)
                        cs.copy(p = full.toList())
                    }
                })
            }, enabled = s.active)
        }
    }
    if (n > 0) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        SmallBtn(tr("恢复插件默认值")) { vm.setAw(vm.aw.value.withId(s.id) { cs -> if (cs.fx == s.fx) cs.copy(p = defaults.toList()) else cs }) }
    }
}

/**
 * 选择效果（80 多项）：顶部搜索框（按中文名 / 原名 / 说明匹配，有输入时平铺列出所有匹配项）；
 * 没有搜索时按分类分组（顺序见 [AwCatalog.CATS]），分组标题可点击折叠 / 展开（默认只展开当前效果所在的分类，都没有时全部折叠），标题后显示该类效果数；
 * 搜索框右边的图标按钮一键全部展开 / 全部折叠。
 * 算力档为「重」的效果标「较耗算力」小标签（沙箱实测，见 AwFx.cpu）。给效果为空的插槽（旧版 / 外部 JSON 带来）选效果时顶部有「不使用」（保持为空，插槽保留）。
 */
@Composable
private fun AwPicker(cur: String, allowNone: Boolean, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val cs = MiuixTheme.colorScheme
    var q by remember { mutableStateOf("") }
    val curCat = AwCatalog.find(cur)?.cat
    val openCats = remember { mutableStateMapOf<Int, Boolean>().apply { if (curCat != null) put(curCat, true) } }
    val avail = AwCatalog.ALL.filter { it.name in Airwindows.builtIn }
    WindowDialog(show = true, title = tr("选择 airwindows 效果"), onDismissRequest = onDismiss) { Column(Modifier.fillMaxWidth()) {
        // 搜索框 + 右边「全部展开 / 全部折叠」图标按钮：两者同高 AwSearchH（原约 56dp），按钮宽高相等保持方形；
        // 输入框收紧上下内边距、提示文字当占位符（不再上浮占一行），字号不变
        val cats = AwCatalog.CATS.filter { c -> avail.any { it.cat == c } }
        val allOpen = cats.isNotEmpty() && cats.all { openCats[it] == true }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextField(value = q, onValueChange = { q = it.take(40) }, label = tr("搜索效果"), useLabelAsPlaceholder = true, singleLine = true,
                insideMargin = DpSize(14.dp, 10.dp), modifier = Modifier.weight(1f).height(AwSearchH))
            val desc = if (allOpen) tr("全部折叠") else tr("全部展开")
            Box(Modifier.size(AwSearchH).clip(RoundedCornerShape(12.dp)).background(cs.secondaryContainer)
                .clickable(role = Role.Button, onClickLabel = desc) { if (allOpen) openCats.clear() else cats.forEach { openCats[it] = true } }, contentAlignment = Alignment.Center) {
                Icon(if (allOpen) MiuixIcons.ExpandLess else MiuixIcons.ExpandMore, desc, Modifier.size(24.dp), tint = cs.onSecondaryContainer)
            }
        }
        Column(Modifier.fillMaxWidth().padding(top = 6.dp).heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val key = q.trim()
            if (key.isNotEmpty()) {
                val hits = avail.filter { f ->
                    tr(f.zh).contains(key, true) || f.name.contains(key, true) || tr(f.desc).contains(key, true) || f.zh.contains(key, true)
                }
                if (hits.isEmpty()) Text(tr("没有匹配的效果"), Modifier.padding(8.dp), fontSize = 13.sp, color = cs.onSurfaceVariantSummary)
                hits.forEach { f -> AwPickRow(tr("{0}（{1}）", tr(f.zh), f.name), tr(f.desc), f.name == cur, f.cpu == AwCatalog.CPU_HEAVY, awCatLabel(f.cat)) { onPick(f.name) } }
            } else {
                if (allowNone) AwPickRow(tr("不使用"), null, cur.isEmpty()) { onPick("") }
                for (c in AwCatalog.CATS) {
                    val list = avail.filter { it.cat == c }
                    if (list.isEmpty()) continue
                    val opened = openCats[c] == true
                    Row(Modifier.fillMaxWidth().padding(top = 6.dp).clip(RoundedCornerShape(8.dp)).clickable { openCats[c] = !opened }
                        .padding(horizontal = 4.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(awCatLabel(c), Modifier.weight(1f), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = cs.primary)
                        Text(tr("{0} 个", list.size), fontSize = 12.sp, color = cs.onSurfaceVariantSummary)
                        Text(if (opened) "▾" else "▸", fontSize = 13.sp, color = cs.onSurfaceVariantSummary, modifier = Modifier.padding(start = 8.dp))
                    }
                    if (opened) list.forEach { f -> AwPickRow(tr("{0}（{1}）", tr(f.zh), f.name), tr(f.desc), f.name == cur, f.cpu == AwCatalog.CPU_HEAVY) { onPick(f.name) } }
                }
            }
        }
    } }
}

@Composable
private fun AwPickRow(title: String, desc: String?, sel: Boolean, heavy: Boolean = false, catLabel: String? = null, onClick: () -> Unit) {
    val cs = MiuixTheme.colorScheme
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
        .background(if (sel) cs.secondaryContainer else cs.surfaceContainer.copy(alpha = 0f))
        .clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f, fill = false), fontSize = 14.sp, color = if (sel) cs.primary else cs.onSurface, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal)
            if (heavy) AwHeavyTag(Modifier.padding(start = 6.dp))
        }
        if (catLabel != null) Text(catLabel, fontSize = 12.sp, color = cs.primary)
        if (desc != null) Text(desc, fontSize = 12.sp, color = cs.onSurfaceVariantSummary)
    }
}

/** 「较耗算力」小标签（算力档为重的效果；字号与说明文字相同，不缩小） */
@Composable
internal fun AwHeavyTag(modifier: Modifier = Modifier) {
    val cs = MiuixTheme.colorScheme
    Text(tr("较耗算力"), modifier.clip(RoundedCornerShape(6.dp)).background(cs.primary.copy(alpha = 0.12f)).padding(horizontal = 6.dp, vertical = 1.dp),
        fontSize = 12.sp, color = cs.primary, maxLines = 1)
}

/**
 * 超时自动暂停提示（「高级」卡顶部，卡片收起时也显示）：注入进程处理不过来时只暂停最后开启的那个插槽并把开关关掉，
 * 这里告诉用户暂停了哪个插槽、实测耗时多少、怎么恢复。用户重新打开该插槽或点「知道了」后消失。
 */
@Composable
internal fun AwOffNotice(pos: Int, e: com.taocrypt.micmask.inject.AwAutoOff, onDismiss: () -> Unit) {
    val ms = { us: Int -> "%.1f".format(us / 1000.0) }
    val name = AwCatalog.find(e.fx)?.let { tr(it.zh) } ?: e.fx
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp).clip(RoundedCornerShape(12.dp))
        .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.12f)).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("⚠ " + tr("设备算力不够，已暂停 airwindows 插槽 {0}（{1}）", pos, name), fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
            color = MiuixTheme.colorScheme.primary)
        Text(tr("实测本插槽每 10 ms 音频约耗时 {0} ms，airwindows 合计 {1} ms，超过预算 {2} ms。为保证声音不断，已自动关掉这个插槽的开关，其余插槽照常工作。", ms(e.slotUs), ms(e.totalUs), ms(e.budgetUs)),
            fontSize = 12.sp)
        Text(tr("恢复：在下面「airwindows 效果」里重新打开插槽 {0} 的开关即可。建议先关掉别的插槽或换更轻的效果，否则可能再次被暂停。", pos),
            fontSize = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { SmallBtn(tr("知道了"), outline = true, onClick = onDismiss) }
    }
}

/** airwindows 选择弹窗顶部搜索框与右侧方形按钮的共同高度 */
private val AwSearchH = 44.dp
