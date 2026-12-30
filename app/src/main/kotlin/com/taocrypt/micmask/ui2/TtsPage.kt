package com.taocrypt.micmask.ui2

import com.taocrypt.micmask.ui2.chrome.FoldContent
import com.taocrypt.micmask.tr

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.getValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.taocrypt.micmask.MainViewModel
import com.taocrypt.micmask.RefFeatureStore
import com.taocrypt.micmask.TtsAssetStore
import com.taocrypt.micmask.TtsLibrary
import com.taocrypt.micmask.UiState
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Delete
import top.yukonga.miuix.kmp.icon.extended.Pause
import top.yukonga.miuix.kmp.icon.extended.Play
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File
import kotlin.math.roundToInt

internal val Pad2 = PaddingValues(horizontal = 12.dp)
internal val Dim @Composable get() = MiuixTheme.colorScheme.onSurfaceVariantSummary

// 试听播放器 ClipPlayer 移到 ClipPlayer.kt（阶段 B13：全 App 一个）

/** 03:07；超过一小时 1:02:03 */
internal fun fmtClock(ms: Int): String {
    val s = (ms.coerceAtLeast(0) + 500) / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)
}

/**
 * 试听进度条（阶段 B6，文件变声的最新结果和历史结果）：显示已播 / 总长。
 * 拖动时不再跟着播放进度刷新，松手后跳到新位置；没在播时松手就从那里开始播。
 */
@Composable
internal fun ClipSeekBar(clip: ClipPlayer, key: String, file: File, totalMs: Int, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val playing = clip.isPlaying(key)
    var drag by remember(key, file) { mutableStateOf<Float?>(null) }
    var pos by remember(key, file) { mutableStateOf(0) }
    LaunchedEffect(playing, key, file) {
        if (!playing) { if (drag == null) pos = 0; return@LaunchedEffect }
        while (true) {
            if (drag == null) pos = clip.positionMs()
            kotlinx.coroutines.delay(200)
        }
    }
    val dur = (if (playing) clip.durationMs() else 0).takeIf { it > 0 } ?: totalMs.coerceAtLeast(0)
    val top = dur.coerceAtLeast(1).toFloat()
    val shown = (drag ?: pos.toFloat()).coerceIn(0f, top)
    Column(modifier) {
        Slider(value = shown, onValueChange = { drag = it }, valueRange = 0f..top,
            onValueChangeFinished = {
                val t = (drag ?: return@Slider).roundToInt()
                pos = t; drag = null
                if (clip.isPlaying(key)) clip.seekTo(t) else clip.play(ctx, key, file, t)
            })
        Row(Modifier.fillMaxWidth().padding(top = 2.dp)) {
            Text(fmtClock(shown.roundToInt()), fontSize = 12.sp, color = Dim)
            Spacer(Modifier.weight(1f))
            Text(fmtClock(dur), fontSize = 12.sp, color = Dim)
        }
    }
}

/** wav 时长（毫秒，读 44 字节头的 byteRate）；读不到为 0 */
internal fun wavMs(f: File): Int = runCatching {
    java.io.RandomAccessFile(f, "r").use { r ->
        val h = ByteArray(44); r.readFully(h)
        val br = java.nio.ByteBuffer.wrap(h).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(28)
        if (br > 0) ((f.length() - 44) * 1000L / br).toInt() else 0
    }
}.getOrDefault(0)

/** 带标题、数值和说明的滑块 */
@Composable
internal fun LabeledSlider(title: String, value: String, hint: String?, v: Float, range: ClosedFloatingPointRange<Float>,
                           steps: Int = 0, enabled: Boolean = true, onValueClick: (() -> Unit)? = null, onChange: (Float) -> Unit) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), fontSize = 15.sp)
            Text(value, fontSize = 13.sp, color = MiuixTheme.colorScheme.primary, modifier = if (onValueClick != null && enabled) Modifier.clickable { onValueClick() } else Modifier)
        }
        if (hint != null) Text(hint, fontSize = 12.sp, color = Dim)
        Spacer(Modifier.height(6.dp))
        Slider(value = v.coerceIn(range.start, range.endInclusive), onValueChange = onChange, valueRange = range, steps = steps, enabled = enabled)
    }
}

/** 文本转语音（GPT-SoVITS）页 */
@Composable
internal fun TtsPage(vm: MainViewModel, st: UiState) {
    val ctx = LocalContext.current
    val clip = ClipPlayer.app
    // 阶段 B13：全 App 一个播放器；离开本页只停本页的（转场时别的页已开始播的不停）
    DisposableEffect(Unit) { onDispose { clip.stopIf { it.startsWith(ClipKeys.TTS) }; vm.stopTtsStream() } }
    // 页面上已经没有的条目（结果换了、常用语音删了）还在播就停
    val ttsKeys = listOfNotNull(st.ttsResultFile?.let { ClipKeys.ttsResult(it) }) + st.library.map { ClipKeys.ttsLib(it.file) } +
        st.ts.history.map { ClipKeys.ttsHist(java.io.File(it.fileName)) } + listOfNotNull(st.ts.refClip?.let { ClipKeys.ttsRef(it.file) }) +
        st.ts.gsvVoices.map { ClipKeys.ttsVoice(it.id) }
    LaunchedEffect(ttsKeys) { clip.keepOnly(ClipKeys.TTS, ttsKeys) }
    LaunchedEffect(Unit) { vm.refreshTtsModels(); vm.refreshLibrary(); vm.refreshTtsHistory(); if (st.repoTtsSize == 0L && st.repoUrl.isNotBlank()) vm.refreshRepo() }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { vm.importTtsFiles(it) }
    var delOpen by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 24.dp)) {
        com.taocrypt.micmask.ui2.chrome.ChromeTopSpacer()
        if (com.taocrypt.micmask.BuildConfig.DEBUG) BenchCard(st, vm)

        // ---- 后端 ----
        SmallTitle(tr("合成引擎"))
        Card(Modifier.fillMaxWidth().padding(Pad2)) {
            Column(Modifier.padding(vertical = 12.dp)) {
                val primary = MiuixTheme.colorScheme.primary
                val opts = listOf(com.taocrypt.micmask.TtsHub.GSV to tr("GPT-SoVITS"), com.taocrypt.micmask.TtsHub.M5 to tr("M5（实验）"), com.taocrypt.micmask.TtsHub.REMOTE to tr("远程服务"))
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp).clip(RoundedCornerShape(14.dp))
                    .background(MiuixTheme.colorScheme.secondaryContainer).padding(3.dp)) {
                    opts.forEach { (id, label) ->
                        val sel = st.ts.backend == id
                        val bg by androidx.compose.animation.animateColorAsState(if (sel) primary else Color.Transparent, label = "be")
                        Box(Modifier.weight(1f).height(38.dp).clip(RoundedCornerShape(11.dp)).background(bg)
                            .clickable(enabled = !sel && !st.ttsBusy) { vm.setTtsBackend(id) }, contentAlignment = Alignment.Center) {
                            Text(label, fontSize = 14.sp, maxLines = 1, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (sel) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onSecondaryContainer)
                        }
                    }
                }
                Text(when (st.ts.backend) {
                    com.taocrypt.micmask.TtsHub.M5 -> if (st.ts.m5Ready) tr("端侧 M5-TTS 50M Lite，中英文，24 kHz，边合成边出声；实验功能，建议旗舰机。内置一个音色，也能用自己的录音建音色") else tr("先在下方「M5 离线模型」下载模型（约 {0} MB），建议旗舰机", "%.0f".format(com.taocrypt.micmask.M5AssetStore.TOTAL_BYTES / 1048576.0))
                    com.taocrypt.micmask.TtsHub.REMOTE -> tr("调用你自己的合成服务（电脑上的 GPT-SoVITS api_v2，或 OpenAI 兼容接口），需要网络")
                    else -> tr("端侧 GPT-SoVITS v2ProPlus，只读中文；内置音色有四种语气，也能用自己的录音建音色")
                }, Modifier.padding(horizontal = 16.dp).padding(top = 8.dp), fontSize = 12.sp, color = Dim)
            }
        }
        if (st.ts.backend == com.taocrypt.micmask.TtsHub.REMOTE) RemoteConfigCard(st, vm)
        if (st.ts.backend == com.taocrypt.micmask.TtsHub.M5 && st.ts.m5Ready) M5VoiceCard(st, vm)
        if (st.ts.backend == com.taocrypt.micmask.TtsHub.GSV) GsvVoiceCard(st, vm) { picker.launch(arrayOf("*/*")) }

        // ---- 模型状态 ----
        val dl = st.dlId == "tts"
        if (st.ts.backend == com.taocrypt.micmask.TtsHub.GSV && (!st.ttsReady || dl)) {
            SmallTitle(tr("模型"))
            Card(Modifier.fillMaxWidth().padding(Pad2)) {
                Column(Modifier.padding(16.dp)) {
                    Text(tr("合成模型未就绪"), fontWeight = FontWeight.SemiBold)
                    val miss = st.ttsMissing.size + (RefFeatureStore.EMOTIONS.size - st.ttsRefsReady.size)
                    Text(tr("还缺 {0} 个文件。从模型仓库一键下载（只下缺的），或导入模型 zip / 文件。", miss), fontSize = 13.sp, color = Dim)
                    if (dl) {
                        Spacer(Modifier.height(10.dp))
                        LinearProgressIndicator(progress = st.dlProgress)
                        Text("%.0f%%  %s".format(st.dlProgress * 100, st.dlName), fontSize = 12.sp, color = Dim)
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            when { dl -> tr("下载中…"); st.repoTtsSize > 0 -> tr("从仓库下载（%.0f MB）").format(st.repoTtsSize / 1048576f); st.repoLoading -> tr("读取仓库…"); else -> tr("从仓库下载") },
                            onClick = { vm.downloadTts() }, enabled = st.dlId == null && !st.repoLoading,
                            modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
                        TextButton(if (st.importing) tr("导入 {0}…", st.importDone) else tr("从手机导入"), onClick = { picker.launch(arrayOf("*/*")) },
                            enabled = !st.importing && st.dlId == null, modifier = Modifier.weight(1f))
                    }
                }
            }
            // 推荐位 model_download：TTS 模型下载中显示在进度卡片下方，下载结束自动收起
            if (dl) BeaconSlotCard("model_download", st.liveOn, Modifier.fillMaxWidth().padding(Pad2).padding(top = 12.dp))
        }

        // ---- 文字 ----
        SmallTitle(tr("要读的文字"))
        Card(Modifier.fillMaxWidth().padding(Pad2)) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                val onSurface = MiuixTheme.colorScheme.onSurface
                androidx.compose.foundation.text.BasicTextField(
                    value = st.ttsText, onValueChange = { vm.setTtsText(it) },
                    textStyle = androidx.compose.ui.text.TextStyle(fontSize = 16.sp, lineHeight = 24.sp, color = onSurface),
                    cursorBrush = androidx.compose.ui.graphics.SolidColor(MiuixTheme.colorScheme.primary),
                    minLines = 4, maxLines = 10, modifier = Modifier.fillMaxWidth(),
                    decorationBox = { inner ->
                        Box {
                            if (st.ttsText.isEmpty()) Text(tr("在这里输入要读的文字…"), fontSize = 16.sp, color = Dim)
                            inner()
                        }
                    })
                Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    val enPack = remember(st.ttsModelItems, st.importing) { vm.ttsEnReady() }
                    Text(if (st.ts.backend != com.taocrypt.micmask.TtsHub.GSV) tr("中英文都可以；中文里的数字会读成汉字")
                         else if (enPack) tr("中英文都可以（中英混合按 GPT-SoVITS「中英混合」处理）；中文里的数字读成汉字，英文里的数字读英文")
                         else tr("仅中文：数字读成汉字，英文会略过（导入可选的英文前端包后可读英文和中英混合）"), Modifier.weight(1f), fontSize = 12.sp, color = Dim)
                    if (st.ttsText.isNotEmpty()) Text(tr("清空"), Modifier.clip(RoundedCornerShape(10.dp)).clickable { vm.setTtsText("") }
                        .padding(horizontal = 8.dp, vertical = 2.dp), fontSize = 12.sp, color = MiuixTheme.colorScheme.primary)
                    Text(tr("{0} 字", st.ttsText.count { !it.isWhitespace() }), Modifier.padding(start = 8.dp), fontSize = 12.sp, color = Dim)
                }
            }
        }

        // ---- 语气 / 语速 ----
        if (st.ts.backend == com.taocrypt.micmask.TtsHub.GSV) SmallTitle(tr("语气"))
        if (st.ts.backend == com.taocrypt.micmask.TtsHub.GSV) Card(Modifier.fillMaxWidth().padding(Pad2)) {
            Column(Modifier.padding(vertical = 12.dp)) {
                val custom = st.ts.gsvVoices.firstOrNull { it.id == st.ts.gsvVoice }
                if (custom != null) Text(tr("当前是自定义音色「{0}」：语气跟着它的参考录音走，换语气就用另一种语气的录音再建一个音色。四种语气只对内置音色有效。", custom.name),
                    Modifier.padding(horizontal = 16.dp).padding(bottom = 4.dp), fontSize = 12.sp, color = Dim)
                if (custom == null) {
                val emos = RefFeatureStore.EMOTIONS
                // 分段选择：等宽四格，不截断；缺参考音频的格子变灰不可选
                val primary = MiuixTheme.colorScheme.primary
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp).clip(RoundedCornerShape(14.dp))
                    .background(MiuixTheme.colorScheme.secondaryContainer).padding(3.dp)) {
                    emos.forEach { e ->
                        val ok = e in st.ttsRefsReady
                        val sel = e == st.ttsEmotion
                        val bg by androidx.compose.animation.animateColorAsState(if (sel) primary else Color.Transparent, label = "emo")
                        Box(Modifier.weight(1f).height(38.dp).clip(RoundedCornerShape(11.dp)).background(bg)
                            .clickable(enabled = ok && !sel) { vm.setTtsEmotion(e) }, contentAlignment = Alignment.Center) {
                            Text(RefFeatureStore.LABELS[e]?.let { tr(it) } ?: e, fontSize = 14.sp, maxLines = 1,
                                fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                                color = when { sel -> MiuixTheme.colorScheme.onPrimary; ok -> MiuixTheme.colorScheme.onSecondaryContainer; else -> Dim.copy(alpha = 0.5f) })
                        }
                    }
                }
                if (emos.any { it !in st.ttsRefsReady }) Text(tr("灰色的语气缺参考音频，下载或导入 TTS 模型后可用"),
                    Modifier.padding(horizontal = 16.dp).padding(top = 6.dp), fontSize = 11.sp, color = Dim)
                Text(tr("每种语气配了一段参考原声，合成时模仿它的起伏和节奏；音色不变。"),
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp), fontSize = 12.sp, color = Dim)
                }
                LabeledSlider(tr("语速"), "%.2fx".format(st.ttsSpeed), null, st.ttsSpeed, 0.5f..2f, 29) { vm.setTtsSpeed(it) }
            }
        }

        // ---- 高级参数 ----
        SmallTitle(tr("高级参数"))
        Card(Modifier.fillMaxWidth().padding(Pad2)) {
            SwitchPreference(checked = st.ttsAdvanced, onCheckedChange = { vm.setTtsAdvanced(it) }, title = tr("显示高级参数"),
                summary = tr("不熟的话保持默认，默认值最稳"))
            FoldContent(st.ttsAdvanced) {
                LabeledSlider(tr("采样温度"), "%.2f".format(st.ttsTemperature), tr("越低越稳但平，越高起伏越大也越易跑调"),
                    st.ttsTemperature, 0.1f..2f, 37) { vm.setTtsTemperature(it) }
                LabeledSlider("Top-K", "${st.ttsTopK}", tr("每步只从概率最高的 K 个里挑"), st.ttsTopK.toFloat(), 1f..50f, 48) { vm.setTtsTopK(it.roundToInt()) }
                LabeledSlider("Top-P", "%.2f".format(st.ttsTopP), tr("和 Top-K 一起控制随机程度"), st.ttsTopP, 0.1f..1f, 17) { vm.setTtsTopP(it) }
                LabeledSlider(tr("重复惩罚"), "%.2f".format(st.ttsRepetition), tr("越大越不容易拖音、重复吐字"), st.ttsRepetition, 1f..2f, 19) { vm.setTtsRepetition(it) }
                SwitchPreference(checked = st.ts.seedLocked, onCheckedChange = { vm.setTtsSeedLocked(it) },
                    enabled = st.ts.seedLocked || st.ts.seed >= 0 || st.ts.lastSeed >= 0,
                    title = tr("锁定种子"),
                    summary = when {
                        st.ts.seedLocked -> tr("固定用 {0}：同样的文字和参数会读得一样，改了一句时其余句子直接复用", st.ts.seed)
                        st.ts.lastSeed >= 0 -> tr("每次随机，上次用的是 {0}", st.ts.lastSeed)
                        else -> tr("每次随机；合成一次后可以锁定喜欢的读法")
                    })
                if (st.ts.lastSeed >= 0 && !(st.ts.seedLocked && st.ts.seed == st.ts.lastSeed)) {
                    Text(tr("锁定上次的种子（{0}）", st.ts.lastSeed), Modifier.padding(horizontal = 16.dp).clip(RoundedCornerShape(10.dp))
                        .clickable { vm.reuseLastTtsSeed() }.padding(vertical = 6.dp, horizontal = 4.dp),
                        fontSize = 14.sp, color = MiuixTheme.colorScheme.primary)
                }
            }
        }
        Text(tr("恢复默认参数"), Modifier.padding(horizontal = 16.dp).clip(RoundedCornerShape(10.dp))
            .clickable { vm.resetTtsParams() }.padding(vertical = 6.dp, horizontal = 4.dp),
            fontSize = 14.sp, color = MiuixTheme.colorScheme.primary)

        // ---- 生成方式（C2-19/20） ----
        SmallTitle(tr("生成方式"))
        Card(Modifier.fillMaxWidth().padding(Pad2)) {
            SwitchPreference(checked = st.ts.streamPlay, onCheckedChange = { vm.setTtsStreamPlay(it) }, title = tr("边生成边播"),
                summary = tr("第一段一出来就开始播，不用等整段合成完；手机慢时段与段之间可能多停一下"))
            if (st.ts.backend == com.taocrypt.micmask.TtsHub.GSV) SwitchPreference(checked = st.ts.leadChunk, onCheckedChange = { vm.setTtsLeadChunk(it) },
                enabled = st.ts.cut != com.taocrypt.micmask.TtsText.Cut.NONE.id,
                title = tr("首句先出短段"), summary = tr("把第一句在逗号处切出一小段先合成，更快听到声音"))
            if (st.ts.streamPlay) SwitchPreference(checked = st.ts.holdStart, onCheckedChange = { vm.setTtsHoldStart(it) },
                title = tr("起播前多攒一点"),
                summary = tr("估计手机算得比播得慢时，晚一点开播（最多到开始合成后约 6–10 秒，文本越长越久），换后面段与段之间少断"))
            // INT8 SoVITS：INT8 与原版 vits.onnx 都装了才显示开关（2026-12-31 起新装只带 INT8；段内流式 2026-12-30 起已移除）
            if (st.ts.backend == com.taocrypt.micmask.TtsHub.GSV) {
                val q8 = remember(st.ttsModelItems, st.importing) { vm.ttsVitsBothReady() }
                if (q8) SwitchPreference(checked = st.ts.gsvVitsInt8, onCheckedChange = { vm.setTtsGsvVitsInt8(it) }, enabled = !st.ttsBusy,
                    title = tr("SoVITS 用 INT8 量化版"),
                    summary = tr("已装 INT8 模型包：声码器约快一倍，段与段之间更少断；音质与原版有细微差别，觉得不好可以关掉"))
            }
            val cuts = cutLabels()
            val ci = cuts.indexOfFirst { it.first == st.ts.cut }.coerceAtLeast(0)
            com.taocrypt.micmask.ui2.chrome.GlassDropdownPreference(items = cuts.map { it.second }, selectedIndex = ci, title = tr("切句方式"),
                summary = cutHint(cuts[ci].first), enabled = !st.ttsBusy) { vm.setTtsCut(cuts[it].first) }
            LabeledSlider(tr("段间停顿"), tr("%.2f 秒").format(st.ts.pauseMs / 1000f), tr("每段之间插入的静音，段落之间再多 0.2 秒"),
                st.ts.pauseMs / 1000f, 0f..2f, 39) { vm.setTtsPause((it * 1000).roundToInt()) }
        }

        // ---- 合成 ----
        Spacer(Modifier.height(16.dp))
        Card(Modifier.fillMaxWidth().padding(Pad2)) {
            Column(Modifier.padding(16.dp)) {
                TextButton(
                    when { st.ttsBusy -> tr("合成中…"); !st.ttsReady -> tr("合成模型未就绪"); st.ttsText.isBlank() -> tr("请先输入文字"); else -> tr("开始合成") },
                    onClick = { vm.synthesizeTts() }, enabled = !st.ttsBusy && st.ttsReady && st.ttsText.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
                if (st.ttsBusy) {
                    Spacer(Modifier.height(10.dp))
                    LinearProgressIndicator(progress = st.ttsProgress)
                    Text("${st.ttsStage}  ${(st.ttsProgress * 100).roundToInt()}%", fontSize = 12.sp, color = Dim)
                } else Text(tr("全在手机上算，一句要几十秒。"), Modifier.padding(top = 6.dp), fontSize = 12.sp, color = Dim)
                if (st.ts.streaming) {
                    Spacer(Modifier.height(8.dp))
                    TextButton(tr("停止播放"), onClick = { vm.stopTtsStream() }, modifier = Modifier.fillMaxWidth())
                }
            }
        }

        // ---- 结果 ----
        st.ttsResultFile?.let { f ->
            SmallTitle(tr("合成结果"))
            Card(Modifier.fillMaxWidth().padding(Pad2)) {
                Column(Modifier.padding(16.dp)) {
                    Text(tr("%s · %.2f 秒 · 用时 %.1f 秒").format(vm.gsvVoiceLabel(if (st.ts.gsvVoice.isNotEmpty()) com.taocrypt.micmask.GsvVoices.PREFIX + st.ts.gsvVoice else st.ttsEmotion),
                        st.ttsResultSeconds, st.ttsElapsedMs / 1000.0), fontWeight = FontWeight.Medium)
                    if (st.ts.firstChunkMs > 0) Text(tr("首块 %.1f 秒出声").format(st.ts.firstChunkMs / 1000.0), fontSize = 12.sp, color = Dim)
                    // C2-22：波形进度条，已播部分高亮，点击 / 拖动跳转（没在播就从那里开始播）
                    WaveSeekBar(clip, ClipKeys.ttsResult(f), android.net.Uri.fromFile(f), (st.ttsResultSeconds * 1000).roundToInt(),
                        rememberWavPeaks(f), Modifier.fillMaxWidth().padding(top = 10.dp), onBeforePlay = { vm.stopTtsStream() })
                    Text(tr("已加入常用语音"), fontSize = 12.sp, color = Dim)
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(if (clip.isPlaying(ClipKeys.ttsResult(f))) tr("停止") else tr("试听"), onClick = { vm.stopTtsStream(); clip.toggle(ctx, ClipKeys.ttsResult(f), f) }, modifier = Modifier.weight(1f))
                        TextButton(tr("送麦"), onClick = { clip.stop(); vm.sendFileToMic(f, st.ttsText) }, modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.textButtonColorsPrimary())
                    }
                }
            }
        }

        if (st.ttsResultFile != null) BeaconSlotCard("file_result", st.liveOn, Modifier.fillMaxWidth().padding(Pad2).padding(top = 12.dp))

        // ---- 常用语音 ----
        SmallTitle(tr("常用语音  {0}/{1}", st.library.size, TtsLibrary.MAX))
        var libQuery by remember { mutableStateOf("") }
        val libShown = rememberTtsFilter(st.library, libQuery) { it.preview + " " + vm.gsvVoiceLabel(it.emotion) }
        Card(Modifier.fillMaxWidth().padding(Pad2)) {
            if (st.library.isEmpty()) Text(tr("合成一条就会出现在这里。用得多的一直留着，少用的自动清掉。"),
                Modifier.padding(16.dp), fontSize = 13.sp, color = Dim)
            TtsSearchField(st.library.size, libQuery) { libQuery = it }
            if (libQuery.isNotBlank() && libShown.isEmpty()) Text(tr("没有匹配的条目"), Modifier.padding(16.dp), fontSize = 13.sp, color = Dim)
            libShown.forEach { e ->
                val key = ClipKeys.ttsLib(e.file)
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(e.preview, fontSize = 14.sp, maxLines = 2)
                        Text(tr("%s · %.1f 秒 · 用过 %d 次").format(vm.gsvVoiceLabel(e.emotion), e.seconds, e.count),
                            fontSize = 11.sp, color = Dim)
                    }
                    IconButton(onClick = {
                        val was = clip.isPlaying(key); clip.toggle(ctx, key, e.file); if (!was) vm.touchLibrary(e)
                    }) { Icon(if (clip.isPlaying(key)) MiuixIcons.Pause else MiuixIcons.Play, tr("试听")) }
                    TextButton(tr("送麦"), onClick = { clip.stop(); vm.touchLibrary(e); vm.sendFileToMic(e.file, e.preview) },
                        colors = ButtonDefaults.textButtonColorsPrimary())
                    IconButton(onClick = { vm.deleteLibrary(e) }) { Icon(MiuixIcons.Delete, tr("删除"), tint = Color(0xFFE5484D)) }
                }
            }
        }

        // ---- 生成历史（C2-21） ----
        TtsHistoryCard(st, vm)

        // ---- M5 离线模型（实验） ----
        SmallTitle(tr("M5 离线模型（实验）"))
        Card(Modifier.fillMaxWidth().padding(Pad2)) {
            Column(Modifier.padding(16.dp)) {
                val mdl = st.dlId == "m5"
                Text(tr("M5-TTS 50M Lite 是另一套更轻的合成模型：中英文，24 kHz，边合成边出声（首块不到 1 秒）。音色还原不如 GPT-SoVITS，实验功能，建议旗舰机。也可以「导入模型」导入 {0}。", com.taocrypt.micmask.M5AssetStore.PACK), fontSize = 13.sp, color = Dim)
                Text(when {
                    st.ts.m5Ready -> tr("已下载（{0} MB）", "%.0f".format(st.ts.m5Bytes / 1048576.0))
                    st.ts.m5Bytes > 0 -> tr("下载了一部分（{0} MB），继续下载只补缺的", "%.0f".format(st.ts.m5Bytes / 1048576.0))
                    else -> tr("未下载，共约 {0} MB", "%.0f".format(com.taocrypt.micmask.M5AssetStore.TOTAL_BYTES / 1048576.0))
                }, Modifier.padding(top = 6.dp), fontSize = 13.sp)
                if (mdl) {
                    Spacer(Modifier.height(10.dp))
                    LinearProgressIndicator(progress = st.dlProgress)
                    Text("%.0f%%  %s".format(st.dlProgress * 100, st.dlName), fontSize = 12.sp, color = Dim)
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!st.ts.m5Ready) TextButton(if (mdl) tr("下载中…") else tr("下载（自动测速选镜像）"), onClick = { vm.downloadM5() },
                        enabled = st.dlId == null, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
                    if (st.ts.m5Bytes > 0 && !mdl) TextButton(tr("删除"), onClick = { vm.deleteM5() }, modifier = Modifier.weight(1f))
                }
                Text(tr("模型 Apache-2.0 许可：ASLP-lab/M5-TTS-50M-ONNX，INT8 版 watertang/M5-TTS-50M-ONNX-iOS-Lite；codec 来自 Qwen3-TTS（Apache-2.0）"),
                    Modifier.padding(top = 8.dp), fontSize = 11.sp, color = Dim)
                if (st.ts.legacyMingBytes > 0) {
                    Text(tr("旧版 Ming 离线模型已不再使用，还占 {0} MB。", "%.0f".format(st.ts.legacyMingBytes / 1048576.0)), Modifier.padding(top = 10.dp), fontSize = 13.sp)
                    TextButton(tr("删除旧版 Ming 模型"), onClick = { vm.deleteLegacyMing() }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                }
            }
        }

        // ---- 外部接口 ----
        ExternalApiCard(st, vm)

        // ---- 模型管理 ----
        val delBytes = remember(st.ttsModelItems, st.ttsReady) { vm.ttsModelBytes() }
        if (delBytes > 0 && !dl) {
            SmallTitle(tr("模型管理"))
            Card(Modifier.fillMaxWidth().padding(Pad2)) {
                // 模型装好后也能导入：替换 / 更新模型文件，或补上建音色模型（同名文件覆盖，先释放引擎）
                ArrowPreference(title = if (st.importing) tr("导入 {0}…", st.importDone) else tr("导入模型"),
                    summary = tr("选模型 zip 或单个文件，同名文件会被替换；也用来导入建音色模型、多音字模型、英文前端包和 INT8 声码器（包里带 SHA256SUMS 时自动校验）"),
                    enabled = !st.importing && st.dlId == null && !st.ttsBusy, onClick = { picker.launch(arrayOf("*/*")) })
                val g2pwOk = remember(st.ttsModelItems, st.importing) { vm.ttsG2pwReady() }
                Text(if (g2pwOk) tr("多音字模型（G2PW）：已装，中文多音字按整句上下文判读（如「银行 / 行走」「长大 / 很长」）")
                     else tr("多音字模型（G2PW，可选，约 {0} MB）：未装，多音字按词典读。导入「GPT-SoVITS 多音字模型」包（g2pw.onnx + g2pw_meta.txt）后自动启用", TtsAssetStore.G2PW_MB),
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp), fontSize = 12.sp, color = Dim)
                val q8Ok = remember(st.ttsModelItems, st.importing) { vm.ttsVitsInt8Ready() }
                Text(if (q8Ok) tr("INT8 声码器（vits_int8.onnx）：已装，合成更快（可在「生成方式」里关掉）")
                     else tr("INT8 声码器（可选，约 {0} MB）：未装。手机合成跟不上播放（段与段之间卡顿）时，导入「GPT-SoVITS INT8 声码器」包（{1}）可快约一倍", TtsAssetStore.VITS_INT8_MB, TtsAssetStore.VITS_INT8_PACK),
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp), fontSize = 12.sp, color = Dim)
                val enOk = remember(st.ttsModelItems, st.importing) { vm.ttsEnReady() }
                Text(if (enOk) tr("英文前端包：已装，可读英文和中英混合文本")
                     else tr("英文前端包（可选，约 {0} MB）：未装，英文单词会略过、只读中文。要读英文或中英混合，导入「GPT-SoVITS 英文前端」包（{1}）", TtsAssetStore.EN_MB, TtsAssetStore.EN_PACK),
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp), fontSize = 12.sp, color = Dim)
                ArrowPreference(title = tr("删除合成模型"),
                    summary = tr("约 {0} MB，常用语音保留", "%.0f".format(delBytes / 1048576.0)), onClick = { delOpen = true })
            }
        }
    }
    if (delOpen) {
        top.yukonga.miuix.kmp.window.WindowDialog(show = true, title = tr("删除合成模型"), summary = tr("删除后文字转语音不可用，需要时可重新从仓库下载或导入。"), onDismissRequest = { delOpen = false }) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(tr("取消"), onClick = { delOpen = false }, modifier = Modifier.weight(1f))
                TextButton(tr("删除"), onClick = { clip.stop(); vm.deleteTtsModels(); delOpen = false }, modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
}

/** 生成历史（C2-21）：点一条展开参数和操作；试听 / 复用种子与参数 / 复制文案 / 填入 / 分享 / 导出 / 删除 */
@Composable
private fun TtsHistoryCard(st: UiState, vm: MainViewModel) {
    val ctx = LocalContext.current
    val clip = ClipPlayer.app
    val hist = st.ts.history
    var open by remember { mutableStateOf<String?>(null) }
    var exporting by remember { mutableStateOf<com.taocrypt.micmask.TtsHistory.Entry?>(null) }
    var clearOpen by remember { mutableStateOf(false) }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
        val e = exporting; exporting = null
        if (uri != null && e != null) vm.exportTtsHistory(e, uri)
    }
    val fmt = remember { java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US) }
    SmallTitle(tr("生成历史  {0}/{1}", hist.size, com.taocrypt.micmask.TtsHistory.MAX))
    var query by remember { mutableStateOf("") }
    val shown = rememberTtsFilter(hist, query) { it.text + " " + backendLabel(it.backend) + " " + voiceLabel(it, vm) }
    Card(Modifier.fillMaxWidth().padding(Pad2)) {
        if (hist.isEmpty()) Text(tr("每次合成的文本、引擎、语气、种子和参数都会记在这里，可以一键复用。"),
            Modifier.padding(16.dp), fontSize = 13.sp, color = Dim)
        TtsSearchField(hist.size, query) { query = it }
        if (query.isNotBlank() && shown.isEmpty()) Text(tr("没有匹配的条目"), Modifier.padding(16.dp), fontSize = 13.sp, color = Dim)
        shown.forEach { e ->
            val f = com.taocrypt.micmask.TtsHistory.file(ctx, e)
            val key = ClipKeys.ttsHist(java.io.File(e.fileName))
            val expanded = open == e.id
            Column(Modifier.fillMaxWidth().clickable { open = if (expanded) null else e.id }.padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(e.text.replace('\n', ' '), fontSize = 14.sp, maxLines = if (expanded) 8 else 2)
                        Text("%s · %s · %s · %s".format(fmt.format(java.util.Date(e.time)), backendLabel(e.backend), voiceLabel(e, vm),
                            tr("种子 {0}", e.seed)) + tr(" · %.1f 秒").format(e.seconds), fontSize = 11.sp, color = Dim)
                    }
                    IconButton(onClick = { vm.stopTtsStream(); clip.toggle(ctx, key, f) }) {
                        Icon(if (clip.isPlaying(key)) MiuixIcons.Pause else MiuixIcons.Play, tr("试听"))
                    }
                }
                FoldContent(expanded) {
                    Column(Modifier.padding(end = 12.dp, top = 4.dp)) {
                        if (expanded) WaveSeekBar(clip, key, android.net.Uri.fromFile(f), (e.seconds * 1000).roundToInt(), rememberWavPeaks(f),
                            Modifier.fillMaxWidth().padding(bottom = 6.dp), onBeforePlay = { vm.stopTtsStream() })
                        Text(tr("温度 %.2f · Top-K %d · Top-P %.2f · 重复惩罚 %.2f").format(e.temperature, e.topK, e.topP, e.repetition) + "\n" +
                            tr("切句 {0} · 段间停顿 {1} 秒", cutLabels().firstOrNull { it.first == e.cut }?.second ?: e.cut, "%.2f".format(e.pauseMs / 1000f)) +
                            (if (e.firstChunkMs > 0) tr(" · 首块 %.1f 秒").format(e.firstChunkMs / 1000.0) else "") +
                            tr(" · 用时 %.1f 秒").format(e.elapsedMs / 1000.0),
                            fontSize = 12.sp, color = Dim)
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(tr("复用种子和参数"), onClick = { vm.reuseTtsHistory(e) }, enabled = !st.ttsBusy, modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.textButtonColorsPrimary())
                            TextButton(tr("填入文本"), onClick = { vm.useTtsHistoryText(e) }, modifier = Modifier.weight(1f))
                        }
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            TextButton(tr("复制文案"), onClick = { vm.copyTtsHistoryText(e) }, modifier = Modifier.weight(1f))
                            TextButton(tr("分享"), onClick = { vm.shareTtsHistory(e) }, modifier = Modifier.weight(1f))
                            TextButton(tr("导出"), onClick = { exporting = e; saver.launch(vm.ttsExportName(e)) }, modifier = Modifier.weight(1f))
                            IconButton(onClick = { if (clip.isPlaying(key)) clip.stop(); vm.deleteTtsHistory(e) }) { Icon(MiuixIcons.Delete, tr("删除"), tint = Color(0xFFE5484D)) }
                        }
                    }
                }
            }
        }
        if (hist.isNotEmpty()) Text(tr("清空历史"), Modifier.padding(horizontal = 12.dp, vertical = 8.dp).clip(RoundedCornerShape(10.dp))
            .clickable { clearOpen = true }.padding(vertical = 6.dp, horizontal = 4.dp), fontSize = 14.sp, color = MiuixTheme.colorScheme.primary)
    }
    if (clearOpen) {
        top.yukonga.miuix.kmp.window.WindowDialog(show = true, title = tr("清空生成历史"), summary = tr("历史里的录音和参数都会删掉，常用语音不受影响。"), onDismissRequest = { clearOpen = false }) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(tr("取消"), onClick = { clearOpen = false }, modifier = Modifier.weight(1f))
                TextButton(tr("清空"), onClick = { clip.stopIf { it.startsWith(ClipKeys.TTS + "hist|") }; vm.clearTtsHistory(); clearOpen = false },
                    modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
}

private fun backendLabel(id: String): String = when (id) {
    com.taocrypt.micmask.TtsHub.M5 -> "M5 Lite"
    com.taocrypt.micmask.TtsHub.REMOTE -> tr("远程服务")
    else -> "GPT-SoVITS"
}

private fun voiceLabel(e: com.taocrypt.micmask.TtsHistory.Entry, vm: MainViewModel): String = when (e.backend) {
    com.taocrypt.micmask.TtsHub.GSV -> vm.gsvVoiceLabel(e.voice)
    com.taocrypt.micmask.TtsHub.M5 -> if (e.voice == com.taocrypt.micmask.M5Voices.BUILTIN) tr("内置（灵光）") else e.voice
    else -> "-"
}

/** 切句方式（C2-20，对应桌面版 GPT-SoVITS cut0–cut5），默认按标点符号 */
private fun cutLabels(): List<Pair<String, String>> = listOf(
    com.taocrypt.micmask.TtsText.Cut.PUNCT.id to tr("按标点符号切（默认）"),
    com.taocrypt.micmask.TtsText.Cut.NONE.id to tr("不切"),
    com.taocrypt.micmask.TtsText.Cut.FOUR.id to tr("凑四句一切"),
    com.taocrypt.micmask.TtsText.Cut.FIFTY.id to tr("凑50字一切"),
    com.taocrypt.micmask.TtsText.Cut.ZH_PERIOD.id to tr("按中文句号。切"),
    com.taocrypt.micmask.TtsText.Cut.EN_PERIOD.id to tr("按英文句号.切"),
)

private fun cutHint(id: String): String = when (com.taocrypt.micmask.TtsText.Cut.of(id)) {
    com.taocrypt.micmask.TtsText.Cut.NONE -> tr("整段一次合成（只按换行分段）；太长仍会按逗号切开")
    com.taocrypt.micmask.TtsText.Cut.FOUR -> tr("按标点切成小句，每四句合成一次")
    com.taocrypt.micmask.TtsText.Cut.FIFTY -> tr("按标点切成小句，凑到约 50 字合成一次")
    com.taocrypt.micmask.TtsText.Cut.ZH_PERIOD -> tr("只在「。」处切")
    com.taocrypt.micmask.TtsText.Cut.EN_PERIOD -> tr("只在英文句号处切（小数点不算）")
    com.taocrypt.micmask.TtsText.Cut.PUNCT -> tr("在句号、问号、感叹号等句末标点处切，太长再按逗号切")
}

@Composable
private fun RemoteConfigCard(st: UiState, vm: MainViewModel) {
    val c = st.ts.remote
    var url by remember(c.baseUrl) { mutableStateOf(c.baseUrl) }
    var key by remember(c.apiKey) { mutableStateOf(c.apiKey) }
    var ref by remember(c.refAudioPath) { mutableStateOf(c.refAudioPath) }
    var prompt by remember(c.promptText) { mutableStateOf(c.promptText) }
    var model by remember(c.model) { mutableStateOf(c.model) }
    var voice by remember(c.voice) { mutableStateOf(c.voice) }
    fun save(k: String = c.kind) = vm.setTtsRemote(c.copy(kind = k, baseUrl = url.trim(), apiKey = key.trim(), refAudioPath = ref.trim(),
        promptText = prompt.trim(), model = model.trim(), voice = voice.trim()))
    SmallTitle(tr("远程服务"))
    Card(Modifier.fillMaxWidth().padding(Pad2)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(tr("GPT-SoVITS api_v2"), onClick = { save("gsv") }, modifier = Modifier.weight(1f),
                    colors = if (c.kind == "gsv") ButtonDefaults.textButtonColorsPrimary() else ButtonDefaults.textButtonColors())
                TextButton(tr("OpenAI 兼容"), onClick = { save("openai") }, modifier = Modifier.weight(1f),
                    colors = if (c.kind == "openai") ButtonDefaults.textButtonColorsPrimary() else ButtonDefaults.textButtonColors())
            }
            top.yukonga.miuix.kmp.basic.TextField(value = url, onValueChange = { url = it }, label = tr("服务地址，如 http://192.168.1.5:9880"), singleLine = true)
            top.yukonga.miuix.kmp.basic.TextField(value = key, onValueChange = { key = it }, label = tr("API Key（可空）"), singleLine = true)
            if (c.kind == "gsv") {
                top.yukonga.miuix.kmp.basic.TextField(value = ref, onValueChange = { ref = it }, label = tr("参考音频路径（服务器上的）"), singleLine = true)
                top.yukonga.miuix.kmp.basic.TextField(value = prompt, onValueChange = { prompt = it }, label = tr("参考音频的文字"), singleLine = true)
            } else {
                top.yukonga.miuix.kmp.basic.TextField(value = model, onValueChange = { model = it }, label = tr("模型"), singleLine = true)
                top.yukonga.miuix.kmp.basic.TextField(value = voice, onValueChange = { voice = it }, label = tr("音色"), singleLine = true)
            }
            TextButton(tr("保存"), onClick = { save() }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
        }
    }
}

@Composable
private fun ExternalApiCard(st: UiState, vm: MainViewModel) {
    val ctx = LocalContext.current
    val t = st.ts
    SmallTitle(tr("外部接口"))
    Card(Modifier.fillMaxWidth().padding(Pad2)) {
        SwitchPreference(checked = t.httpOn, onCheckedChange = { vm.setTtsHttp(it) }, title = tr("本机 HTTP 接口"),
            summary = if (t.httpOn) tr("POST /v1/audio/speech 或 GET /tts?text=…，端口 {0}", t.httpPort) else tr("让别的 App / 脚本调用这里的合成（OpenAI 兼容）"))
        SwitchPreference(checked = t.httpLan, onCheckedChange = { vm.setTtsHttp(t.httpOn, lan = it) }, title = tr("允许局域网访问"),
            summary = if (t.httpLan) tr("令牌：{0}（请求头 Authorization: Bearer 令牌）", t.httpToken) else tr("默认只允许本机访问"))
        if (t.httpLan) ArrowPreference(title = tr("重新生成令牌"), onClick = { vm.resetTtsHttpToken() })
        ArrowPreference(title = tr("设为系统文字转语音引擎"), summary = tr("在系统设置里选 MicMask，读屏和阅读 App 就会用这里的合成"),
            onClick = {
                runCatching { ctx.startActivity(android.content.Intent("com.android.settings.TTS_SETTINGS").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .onFailure { Toast.makeText(ctx, tr("打不开系统设置"), Toast.LENGTH_SHORT).show() }
            })
    }
    SmallTitle(tr("自测"))
    Card(Modifier.fillMaxWidth().padding(Pad2)) {
        Column(Modifier.padding(16.dp)) {
            Text(tr("依次测各引擎（冷启动、长短句、缓存）、本机接口和系统引擎，结果写进报告文件。会占用几分钟。"), fontSize = 13.sp, color = Dim)
            if (t.selfTest.isNotBlank()) Text(t.selfTest, Modifier.padding(top = 8.dp), fontSize = 12.sp)
            Spacer(Modifier.height(8.dp))
            TextButton(if (t.selfTestRunning) tr("自测中…") else tr("开始自测"), onClick = { vm.runTtsSelfTest() },
                enabled = !t.selfTestRunning && !st.ttsBusy, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
        }
    }
}

@Composable
private fun M5VoiceCard(st: UiState, vm: MainViewModel) {
    val t = st.ts
    var newOpen by remember { mutableStateOf(false) }
    var delName by remember { mutableStateOf<String?>(null) }
    SmallTitle(tr("M5 音色"))
    Card(Modifier.fillMaxWidth().padding(Pad2)) {
        Column(Modifier.padding(vertical = 8.dp)) {
            SwitchPreference(checked = t.m5Parallel, onCheckedChange = { vm.setM5Parallel(it) },
                title = tr("解码与生成并行"), summary = tr("声码器单独开一个线程，和生成同时跑；多核手机更快，声音不变。卡顿或发热时可关"))
            var mq by remember { mutableStateOf("") }
            TtsSearchField(t.m5Voices.size, mq) { mq = it }
            rememberTtsFilter(t.m5Voices, mq) { if (it == com.taocrypt.micmask.M5Voices.BUILTIN) tr("内置（灵光）") else it }.forEach { v ->
                val sel = v == t.m5Voice
                Row(Modifier.fillMaxWidth().clickable(enabled = !sel && !st.ttsBusy) { vm.setM5Voice(v) }.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text((if (sel) "● " else "○ ") + if (v == com.taocrypt.micmask.M5Voices.BUILTIN) tr("内置（灵光）") else v,
                        Modifier.weight(1f), fontSize = 15.sp, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal)
                    if (v != com.taocrypt.micmask.M5Voices.BUILTIN) IconButton(onClick = { delName = v }) { Icon(MiuixIcons.Delete, tr("删除"), tint = Color(0xFFE5484D)) }
                }
            }
            Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                if (t.m5CloneBusy.isNotEmpty()) Text(t.m5CloneBusy, fontSize = 13.sp, color = MiuixTheme.colorScheme.primary)
                if (st.dlId == "m5_clone") {
                    LinearProgressIndicator(progress = st.dlProgress)
                    Text("%.0f%%  %s".format(st.dlProgress * 100, st.dlName), fontSize = 12.sp, color = Dim)
                }
                Text(if (t.m5CloneReady) tr("用一段 3–10 秒的清晰人声建音色，需要填它说的原话。")
                     else tr("建音色另需下载约 {0} MB 模型。", "%.0f".format(com.taocrypt.micmask.M5AssetStore.CLONE_BYTES / 1048576.0)),
                    Modifier.padding(top = 4.dp), fontSize = 12.sp, color = Dim)
                Spacer(Modifier.height(8.dp))
                if (t.m5CloneReady) TextButton(tr("新建音色"), onClick = { vm.discardRefClip(); newOpen = true }, enabled = t.m5CloneBusy.isEmpty() && !st.ttsBusy,
                    modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
                else TextButton(if (st.dlId == "m5_clone") tr("下载中…") else tr("下载建音色模型"), onClick = { vm.downloadM5Clone() }, enabled = st.dlId == null,
                    modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
    // 新建音色：与 GSV 共用对话框（录音或选文件、试听、重录），建好后删掉临时片段
    if (newOpen) NewVoiceDialog(st, vm, tr("新建 M5 音色"), defaultName = "voice", gsv = false,
        onDismiss = { newOpen = false; vm.discardRefClip() }) { name, text ->
        st.ts.refClip?.let { c -> vm.createM5Voice(c.file, name.ifBlank { "voice" }, text) }
        newOpen = false
    }
    delName?.let { n ->
        top.yukonga.miuix.kmp.window.WindowDialog(show = true, title = tr("删除音色「{0}」", n), onDismissRequest = { delName = null }) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(tr("取消"), onClick = { delName = null }, modifier = Modifier.weight(1f))
                TextButton(tr("删除"), onClick = { vm.deleteM5Voice(n); delName = null }, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
}

/** 基准模式（只在 debug / bench 包里显示），给 issue #40 外部测试者跑同口径数据 */
@Composable
private fun BenchCard(st: UiState, vm: MainViewModel) {
    val t = st.ts
    val view = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(t.benchRunning) { view.keepScreenOn = t.benchRunning; onDispose { view.keepScreenOn = false } }
    SmallTitle(tr("基准模式"))
    Card(Modifier.fillMaxWidth().padding(Pad2)) {
        Column(Modifier.padding(16.dp)) {
            Text(tr("依次测 GPT-SoVITS（整段 / 段内流式）和 M5 Lite（并行 / 串行解码；装了建音色模型时先在端上建音色）：每条语料预热 1 次 + 测 3 次取中位数。先把两个模型下好。全程约 20–40 分钟，屏幕保持常亮，别切后台。"),
                fontSize = 13.sp, color = Dim)
            LabeledSlider(tr("线程数"), "${t.benchThreads}", null, t.benchThreads.toFloat(), 1f..8f, 6) { vm.setBenchThreads(it.roundToInt()) }
            if (t.bench.isNotBlank()) Text(t.bench, Modifier.padding(top = 8.dp), fontSize = 12.sp)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(if (t.benchRunning) tr("测试中…") else tr("开始基准"), onClick = { vm.runTtsBench() },
                    enabled = !t.benchRunning && !t.selfTestRunning && !st.ttsBusy, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
                TextButton(tr("打包分享结果"), onClick = { vm.shareTtsBench() }, enabled = !t.benchRunning, modifier = Modifier.weight(1f))
            }
        }
    }
}
