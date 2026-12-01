package com.taocrypt.micmask.ui2

import android.app.ActivityManager
import android.content.Context
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.taocrypt.micmask.inject.MicInjector
import com.taocrypt.micmask.link.LinkHub
import com.taocrypt.micmask.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/*
 * 传音「三段式控制台」（console 分支）：输入 → 处理 → 输出，每栏一个下拉；四个旧模式变成一键预设。
 *  - 「保存并切换」= 把配置发给涉及的设备，全部确认才切换（LinkHub.saveRoute，协议 M_ROUTE）。
 *  - 栏间「果冻跳线」：两条下垂的贝塞尔线，选择变化时按弹簧（低阻尼）晃动，线上虚线随实时电平流动；
 *    本机在变声推理 / 为对方变声、低端机、CPU 高或温控、系统关了动画时降为静态连线（每 2 s 复查）。
 * 「处理」栏的电脑 = 电脑上的外部变声软件（预设「电脑软件变声」）。第一步只支持本机 + 一台对端；其余组合置灰并写一句原因。
 */

private val CGreen = Color(0xFF2FB45A)
private val CAmber = Color(0xFFF29A0C)

@Composable
internal fun LinkConsoleCard() {
    val ctx = LocalContext.current
    val ls by LinkHub.state.collectAsStateWithLifecycle()
    val devs by produceState(initialValue = LinkHub.consoleDevices()) {
        while (isActive) { value = withContext(Dispatchers.Default) { LinkHub.consoleDevices() }; delay(1000) }
    }
    val me = devs.firstOrNull { it.status == LinkHub.ST_SELF }?.id ?: ""
    // 预设用的对端：已连接优先，其次在线；代为变声类预设要手机，「电脑软件变声」要电脑
    fun pickPeer(f: (LinkHub.ConsoleDev) -> Boolean) = devs.filter { it.id != me && f(it) }.let { l ->
        l.firstOrNull { it.status == LinkHub.ST_CONNECTED } ?: l.firstOrNull { it.status == LinkHub.ST_ONLINE } ?: l.firstOrNull() }?.id ?: ""
    val peer = pickPeer { true }
    val peerPhone = pickPeer { it.phone }.ifEmpty { peer }
    val peerPc = pickPeer { !it.phone }.ifEmpty { peer }
    // 初值：上次保存的三栏；没有就按当前模式的预设
    val init = remember(me) {
        if (ls.routeIn.isNotEmpty() && ls.routeOut.isNotEmpty()) Triple(ls.routeIn, ls.routeProc, ls.routeOut)
        else LinkHub.presetRoute(when (ls.mode) { LinkHub.MODE_SEND -> 0; LinkHub.MODE_RECV -> 1; LinkHub.MODE_VC_NODE -> 2; else -> 3 }, peer)
    }
    var sIn by remember(init) { mutableStateOf(init.first) }
    var sProc by remember(init) { mutableStateOf(init.second) }
    var sOut by remember(init) { mutableStateOf(init.third) }
    var preset by remember { mutableStateOf(-1) }
    // 别的设备改了配置（后保存的生效）→ 跟着刷新
    LaunchedEffect(ls.routeIn, ls.routeProc, ls.routeOut) { if (ls.routeIn.isNotEmpty()) { sIn = ls.routeIn; sProc = ls.routeProc; sOut = ls.routeOut } }

    val problem = LinkHub.routeProblem(sIn, sProc, sOut, devs)
    val saved = sIn == ls.routeIn && sProc == ls.routeProc && sOut == ls.routeOut && ls.routePhase == 3
    val primary = MiuixTheme.colorScheme.primary
    val summary = MiuixTheme.colorScheme.onSurfaceVariantSummary

    // ---- 动画降级判断
    var animate by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val lowEnd = (am?.isLowRamDevice == true) || Runtime.getRuntime().availableProcessors() <= 4
        while (isActive) {
            val off = runCatching { android.provider.Settings.Global.getFloat(ctx.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }.getOrDefault(false)
            val (cpu, _, th) = withContext(Dispatchers.Default) { LinkHub.sysLoad() }
            val busy = MicInjector.liveOn || LinkHub.state.value.vcServing.isNotEmpty()
            animate = !(lowEnd || off || busy || cpu >= 70 || th >= 2)
            delay(2000)
        }
    }

    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // 预设
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(tr("发送变声"), tr("接收注入"), tr("为对方变声"), tr("请对方代为变声"), tr("电脑软件变声")).forEachIndexed { i, t ->
                    val on = preset == i
                    Text(t, fontSize = 13.sp, color = if (on) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onSurface, maxLines = 1,
                        modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(if (on) primary else MiuixTheme.colorScheme.secondaryContainer)
                            .clickable { preset = i; val r = LinkHub.presetRoute(i, when (i) { 2, 3 -> peerPhone; 4 -> peerPc; else -> peer }); sIn = r.first; sProc = r.second; sOut = r.third }
                            .padding(horizontal = 10.dp, vertical = 5.dp))
                }
            }
            ConsoleColumns(devs, me, sIn, sProc, sOut, problem == null, animate,
                onIn = { sIn = it; preset = -1 }, onProc = { sProc = it; preset = -1 }, onOut = { sOut = it; preset = -1 })
            val procPc = devs.firstOrNull { it.id == sProc }?.phone == false
            if (problem == null && procPc) Text(tr("处理 = 电脑上的外部变声软件：电脑把收到的原声播给软件（软件的输入选电脑「播放到」的设备），再把软件输出（电脑的「输入通道」）发回。本机发原声，不跑本机变声"), fontSize = 13.sp, color = summary)
            if (problem != null) Text(problem, fontSize = 13.sp, color = summary)
            else if (sProc == me && !MicInjector.liveOn && sIn == me) Text(tr("处理在本机：先在「变声」页开始变声，否则发出去的是原声"), fontSize = 13.sp, color = CAmber)
            if (ls.routeMsg.isNotEmpty()) {
                val c = when (ls.routePhase) { 1, 2 -> CAmber; 3 -> CGreen; 4 -> MiuixTheme.colorScheme.error; else -> summary }
                Text(ls.routeMsg, fontSize = 13.sp, color = c)
            }
            if (ls.routeBy.isNotEmpty() && ls.routePhase == 3) Text(tr("当前配置由「{0}」设置（后保存的生效）", ls.routeBy), fontSize = 12.sp, color = summary)
            TextButton(if (saved) tr("已生效") else tr("保存并切换"), onClick = { LinkHub.saveRoute(sIn, sProc, sOut, preset.coerceAtLeast(0)) },
                enabled = problem == null && !saved && ls.routePhase != 1 && ls.routePhase != 2,
                modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
        }
    }
}

@Composable
private fun ConsoleColumns(devs: List<LinkHub.ConsoleDev>, me: String, sIn: String, sProc: String, sOut: String, valid: Boolean, animate: Boolean,
                           onIn: (String) -> Unit, onProc: (String) -> Unit, onOut: (String) -> Unit) {
    val rects = remember { arrayOfNulls<Rect>(3) }
    var tick by remember { mutableStateOf(0) }
    val density = LocalDensity.current
    // 弹簧：选择变化时线「弹」一下（低阻尼 → 果冻感）
    val sag = remember { Animatable(1f) }
    LaunchedEffect(sIn, sProc, sOut) {
        sag.snapTo(0.25f)
        sag.animateTo(1f, spring(dampingRatio = 0.3f, stiffness = Spring.StiffnessLow))
    }
    var phase by remember { mutableFloatStateOf(0f) }
    var level by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(animate) {
        if (!animate) { level = 0f; return@LaunchedEffect }
        var last = 0L
        while (isActive) {
            withFrameNanos { t ->
                val dt = if (last == 0L) 0f else (t - last) / 1e9f
                last = t
                val target = LinkHub.meterLevel()
                level += (target - level) * (dt * 8f).coerceAtMost(1f)
                phase -= dt * (30f + 420f * level)
            }
        }
    }
    val on = MiuixTheme.colorScheme.primary
    val off = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.45f)
    Box(Modifier.fillMaxWidth()) {
        Canvas(Modifier.matchParentSize()) {
            if (tick < 0) return@Canvas   // 读 tick：栏位位置变了要重画
            val baseSag = with(density) { 26.dp.toPx() }
            val w = with(density) { 3.dp.toPx() }
            for (i in 0..1) {
                val a = rects[i] ?: continue; val b = rects[i + 1] ?: continue
                val p0 = Offset(a.center.x, a.bottom - with(density) { 4.dp.toPx() })
                val p1 = Offset(b.center.x, b.bottom - with(density) { 4.dp.toPx() })
                val wobble = if (animate) level * with(density) { 8.dp.toPx() } * kotlin.math.sin(phase / 40f + i).toFloat() else 0f
                val dip = baseSag * sag.value + wobble
                val path = Path().apply {
                    moveTo(p0.x, p0.y)
                    cubicTo(p0.x + (p1.x - p0.x) * 0.15f, p0.y + dip * 1.35f, p1.x - (p1.x - p0.x) * 0.15f, p1.y + dip * 1.35f, p1.x, p1.y)
                }
                val color = if (valid) on else off
                drawPath(path, color.copy(alpha = 0.28f), style = Stroke(width = w * 2.2f, cap = StrokeCap.Round))
                drawPath(path, color, style = Stroke(width = w, cap = StrokeCap.Round,
                    pathEffect = if (animate && valid) PathEffect.dashPathEffect(floatArrayOf(w * 3f, w * 2.5f), phase) else null))
                drawCircle(color, w * 1.6f, p0); drawCircle(color, w * 1.6f, p1)
            }
        }
        Row(Modifier.fillMaxWidth().padding(bottom = 40.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val cols = listOf(Triple(tr("输入"), sIn, onIn), Triple(tr("处理"), sProc, onProc), Triple(tr("输出"), sOut, onOut))
            cols.forEachIndexed { i, (title, sel, set) ->
                Box(Modifier.weight(1f).onGloballyPositioned { rects[i] = it.boundsInParent(); tick++ }) {
                    ConsolePicker(title, devs, me, sel, proc = i == 1, onPick = set)
                }
            }
        }
    }
}

private fun statusText(d: LinkHub.ConsoleDev): String = when (d.status) {
    LinkHub.ST_SELF -> tr("本机")
    LinkHub.ST_CONNECTED -> (if (d.rttMs >= 0) tr("已连接 · {0} ms", d.rttMs) else tr("已连接")) + (if (d.route == false) tr(" · 旧版") else "")
    LinkHub.ST_ONLINE -> tr("在线")
    else -> d.reason.ifEmpty { tr("离线") }
}

@Composable
private fun ConsolePicker(title: String, devs: List<LinkHub.ConsoleDev>, me: String, sel: String, proc: Boolean, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val summary = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val d = devs.firstOrNull { it.id == sel }
    val name = when { proc && sel.isEmpty() -> tr("不处理"); d == null -> tr("请选择"); d.id == me -> tr("本机"); proc && !d.phone -> tr("电脑（外部变声软件）"); else -> d.name }
    val dot = when { proc && sel.isEmpty() -> summary; d == null -> summary; d.status == LinkHub.ST_SELF || d.status == LinkHub.ST_CONNECTED -> CGreen; d.status == LinkHub.ST_ONLINE -> CAmber; else -> summary }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MiuixTheme.colorScheme.secondaryContainer).clickable { open = true }
        .padding(horizontal = 10.dp, vertical = 9.dp)) {
        Text(title, fontSize = 12.sp, color = summary)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
            Spacer(Modifier.width(6.dp))
            Text(name, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(if (d != null && !(proc && sel.isEmpty())) statusText(d) else " ", fontSize = 11.sp, color = summary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, modifier = Modifier.background(MiuixTheme.colorScheme.surface).widthIn(min = 200.dp)) {
            if (proc) PickRow(tr("不处理"), tr("原声直接传"), true, sel.isEmpty()) { open = false; onPick("") }
            devs.forEach { x ->
                // 「处理」栏里的电脑 = 电脑上的外部变声软件（alpha.17 的双向用法：手机原声 → 电脑软件 → 回手机注入）
                val pcInProc = proc && !x.phone
                PickRow(if (x.id == me) tr("本机（{0}）", x.name) else if (pcInProc) tr("{0}（外部变声软件）", x.name) else x.name,
                    statusText(x), x.selectable, x.id == sel) { open = false; onPick(x.id) }
            }
        }
    }
}

@Composable
private fun PickRow(title: String, sub: String, enabled: Boolean, selected: Boolean, onClick: () -> Unit) {
    val summary = MiuixTheme.colorScheme.onSurfaceVariantSummary
    Column(Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable(enabled = enabled, onClick = onClick)
        .background(if (selected) MiuixTheme.colorScheme.primary.copy(alpha = 0.10f) else Color.Transparent).padding(horizontal = 14.dp, vertical = 7.dp)) {
        Text(title, fontSize = 15.sp, color = if (enabled) MiuixTheme.colorScheme.onSurface else summary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(sub, fontSize = 12.sp, color = summary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
