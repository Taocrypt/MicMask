package com.taocrypt.micmask.ui2

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.taocrypt.micmask.MainViewModel
import com.taocrypt.micmask.inject.AwCatalog
import com.taocrypt.micmask.inject.AwCfg
import com.taocrypt.micmask.inject.AwSlot
import com.taocrypt.micmask.inject.Airwindows
import com.taocrypt.micmask.tr
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

/**
 * feat/airwindows：声卡「高级（JamesDSP）」卡里的「airwindows 效果」分组内容：3 个插槽，每个选择效果（按分类分组，中文名 + 一句中文说明）、
 * 开关、通用参数滑块（参数名与数值文本取插件自带，界面不翻译）。分组外框与组开关用 V2App 的 JdspGroup。
 * 参数名 / 显示文本由 App 进程里的探针实例查询（[Airwindows]，每个已选插槽一个，离开界面时释放），不碰注入进程里的实例。
 */
@Composable
internal fun ColumnScope.AwSlots(vm: MainViewModel, aw: AwCfg) {
    for (i in 0 until AwCfg.SLOTS) AwSlotUi(vm, aw.slot(i), i)
    Text(tr("airwindows 效果接在 JamesDSP 之后（不受上面 JamesDSP 总开关影响），三个插槽按顺序串联，之后再过一次输出限幅。单声道处理：两个声道送入同一路声音，输出取两声道平均。参数名称与数值为插件原文。"),
        fontSize = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
}

/** 分类名 */
internal fun awCatLabel(c: Int): String = when (c) {
    AwCatalog.CAT_TAPE -> tr("磁带")
    AwCatalog.CAT_CONSOLE -> tr("调音台")
    AwCatalog.CAT_WARM -> tr("温暖 / 谐波")
    AwCatalog.CAT_COMP -> tr("性格压缩")
    AwCatalog.CAT_BRIGHT -> tr("明亮 / 去齿音")
    AwCatalog.CAT_SPACE -> tr("混响 / 空间")
    AwCatalog.CAT_FIX -> tr("修复")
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
private fun AwSlotUi(vm: MainViewModel, s: AwSlot, i: Int) {
    var pick by remember { mutableStateOf(false) }
    val supported = s.fx.isNotEmpty() && s.fx in Airwindows.builtIn
    Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(tr("插槽 {0}", i + 1), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                Text(awFxLabel(s.fx), fontSize = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                SmallBtn(tr("选择"), outline = true) { pick = true }
                if (s.fx.isNotEmpty()) SmallBtn("×") { vm.setAwFx(i, "") }
            }
            Switch(checked = s.active, onCheckedChange = { on -> if (s.fx.isEmpty()) { if (on) pick = true } else vm.setAw(vm.aw.value.with(i, vm.aw.value.slot(i).copy(on = on))) },
                modifier = Modifier.scale(0.78f))
        }
        if (supported) AwParams(vm, s, i)
    }
    if (pick) AwPicker(s.fx, onDismiss = { pick = false }) { name -> pick = false; vm.setAwFx(i, name) }
}

/** 已选效果的说明 + 参数滑块（0..1，名称 / 数值取插件自带）+ 恢复插件默认值 */
@Composable
private fun AwParams(vm: MainViewModel, s: AwSlot, i: Int) {
    // 探针实例：只在界面线程用；换效果时重建，离开组合时释放
    val probe = remember(s.fx) { Airwindows(s.fx, 48000) }
    DisposableEffect(probe) { onDispose { probe.release() } }
    val defaults = remember(probe) { probe.defaults() }
    val n = probe.numParams
    AwCatalog.find(s.fx)?.let { Text(tr(it.desc), fontSize = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary) }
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
                val c = vm.aw.value; val cs = c.slot(i)
                if (cs.fx == s.fx) {
                    val full = FloatArray(n) { cs.p.getOrElse(it) { defaults.getOrElse(it) { 0.5f } } }
                    full[k] = x.coerceIn(0f, 1f)
                    vm.setAw(c.with(i, cs.copy(p = full.toList())))
                }
            }, enabled = s.active)
        }
    }
    if (n > 0) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        SmallBtn(tr("恢复插件默认值")) { val c = vm.aw.value; val cs = c.slot(i); if (cs.fx == s.fx) vm.setAw(c.with(i, cs.copy(p = defaults.toList()))) }
    }
}

/** 选择效果：按分类分组，每项中文名（原名）+ 一句中文说明；顶部「不使用」 */
@Composable
private fun AwPicker(cur: String, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val cs = MiuixTheme.colorScheme
    WindowDialog(show = true, title = tr("选择 airwindows 效果"), onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            AwPickRow(tr("不使用"), null, cur.isEmpty()) { onPick("") }
            for (c in AwCatalog.CATS) {
                val list = AwCatalog.ALL.filter { it.cat == c && it.name in Airwindows.builtIn }
                if (list.isEmpty()) continue
                Text(awCatLabel(c), Modifier.padding(top = 8.dp, start = 4.dp), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = cs.primary)
                list.forEach { f -> AwPickRow(tr("{0}（{1}）", tr(f.zh), f.name), tr(f.desc), f.name == cur) { onPick(f.name) } }
            }
        }
    }
}

@Composable
private fun AwPickRow(title: String, desc: String?, sel: Boolean, onClick: () -> Unit) {
    val cs = MiuixTheme.colorScheme
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
        .background(if (sel) cs.secondaryContainer else cs.surfaceContainer.copy(alpha = 0f))
        .clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 8.dp)) {
        Text(title, fontSize = 14.sp, color = if (sel) cs.primary else cs.onSurface, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal)
        if (desc != null) Text(desc, fontSize = 12.sp, color = cs.onSurfaceVariantSummary)
    }
}
