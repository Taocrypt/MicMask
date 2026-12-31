package com.taocrypt.micmask.ui2

import com.taocrypt.micmask.ui2.chrome.FoldContent
import com.taocrypt.micmask.ui2.chrome.GlassDropdownPreference
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.widthIn
import top.yukonga.miuix.kmp.basic.Button
import com.taocrypt.micmask.tr

import com.taocrypt.micmask.ModelStore
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.state.ToggleableState
import top.yukonga.miuix.kmp.basic.Checkbox
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.taocrypt.micmask.MainViewModel
import com.taocrypt.micmask.UiState
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog
import java.io.File
import kotlin.math.roundToInt

/**
 * 文件变声：选音频或录音，按静音分段做 RVC 转换（支持音色检索、无声段保护、变调），然后试听 / 加入本地音频 / 送麦。
 * 引擎三种：RVC 音色（默认，文件模式 fp32 或 int8）、声纹音色（MeanVC2）、SVC 模型，见 FileVcRunner。
 * RVC 音色、声纹音色都可以在这里单独选一个，只影响文件变声，不改实时音色；默认用当前音色。原「亚托莉句级」已移除（阶段 B5）。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FilePage(vm: MainViewModel, st: UiState) {
    val ctx = LocalContext.current
    // 阶段 B13（用户 12-23 16:02）：全 App 一个试听播放器，key 带文件（ClipKeys）；离开本页只停本页的
    val clip = ClipPlayer.app
    DisposableEffect(Unit) { onDispose { clip.stopIf { it.startsWith(ClipKeys.FILE) } } }
    // 页面上能看到「停止」的条目：输入（不在录音 / 解码中）和结果区四条。换了输入或结果、开始转换、录音、解码时，正在播的那条不在这里了就停
    val srcKey = st.srcPlay?.let { ClipKeys.fileInput(it) }
    val liveKeys = listOfNotNull(srcKey?.takeIf { st.srcName != null && !st.recording && st.srcLoading == null }) +
        (st.resultFile?.let { rf -> (listOf(rf) + st.resultExtras).map { ClipKeys.fileResult(it) } } ?: emptyList())
    LaunchedEffect(liveKeys) { clip.keepOnly(ClipKeys.FILE, liveKeys) }
    LaunchedEffect(Unit) { vm.refreshModels(); if (!vm.state.value.modelsReady) vm.refreshRepo() }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            clip.stopIf { it.startsWith(ClipKeys.FILE) }
            runCatching { ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            vm.pickAudio(uri, record = true)
        }
    }
    // SVC 模型导入：<名字>_SoVits.onnx + <名字>.json（可附 config）、G_xxx.pth + config（阶段 B3，手机上转换），或装着它们的 zip
    // 阶段 B12（用户 12-23 15:02）：什么都没选就返回时弹窗（带「打开资源下载页」）
    val svcPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) vm.importSvc(it) else vm.importNoPick(MainViewModel.ImportHelp.SVC)
    }
    var svcHelp by remember { mutableStateOf(false) }
    var svcDel by remember { mutableStateOf<String?>(null) }
    // 阶段 B4：给已导入的模型附加聚类 / 检索文件
    var svcAuxFor by remember { mutableStateOf<String?>(null) }
    var svcAuxPickFor by remember { mutableStateOf<String?>(null) }
    val svcAuxPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { u -> svcAuxPickFor?.let { n -> if (u.isNotEmpty()) vm.attachSvcAux(n, u) }; svcAuxPickFor = null }
    LaunchedEffect(Unit) { vm.refreshSvc() }
    // 阶段 B11：导入人声分离模型（.pte 或 zip）
    val vsepPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) vm.vsepImport(u) else vm.importNoPick(MainViewModel.ImportHelp.VSEP)
    }
    // 阶段 B12：导入没选文件 / 选错时的弹窗
    val importHelp by vm.importHelp.collectAsState()
    importHelp?.let { h -> ImportHelpDialog(h.what, h.msg) { vm.importHelp.value = null } }
    var vsepDel by remember { mutableStateOf(false) }
    // 分离质量「高质量」：导入 nvs-p-v5.pte（或装着它的 zip）、删除确认
    // test5：没选文件也弹窗（test6 起和标准档同一套按钮：打开资源下载页 #vocal-sep / 去腾讯频道 / 取消）
    val vsepHqPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) vm.vsepHqImport(u) else vm.importNoPick(MainViewModel.ImportHelp.VSEP_HQ)
    }
    var vsepHqDel by remember { mutableStateOf(false) }
    val perm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) vm.startRecording() else Toast.makeText(ctx, tr("没有麦克风权限，无法录音"), Toast.LENGTH_LONG).show()
    }
    var recList by remember { mutableStateOf<List<MainViewModel.InputItem>?>(null) }
    var resList by remember { mutableStateOf<List<File>?>(null) }
    // 阶段 B13：单条和历史结果多选导出共用一个弹窗（一条时多「分享 WAV」）
    var expOpen by remember { mutableStateOf<List<File>?>(null) }
    val wave by vm.srcWave.collectAsState()

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 24.dp)) {
        com.taocrypt.micmask.ui2.chrome.ChromeTopSpacer()
        // ---- 引擎 ----
        SmallTitle(tr("变声引擎"))
        Card(Modifier.fillMaxWidth().padding(Pad2)) {
            val P = micmask.core.FileVcPick
            val engines = listOf(P.RVC, P.VOICEPRINT, P.SVC)
            Column(Modifier.padding(16.dp)) {
                // 阶段 B6：三个按钮单行显示（等宽；字体放大放不下时按内容变宽、整排可横向滚动，不缩字、不截断）
                OneLineChoice(listOf(tr("RVC 音色"), tr("声纹音色"), tr("SVC 模型")), engines.indexOf(st.fileEngine), !st.busy) { vm.setFileEngine(engines[it]) }
                Spacer(Modifier.height(10.dp))
                Text(when (st.fileEngine) {
                    P.VOICEPRINT -> tr("用你录过声纹的音色，不需要单独的模型文件，三种里最快，真机上大约是音频时长的 0.2 倍。像不像主要看声纹录音的质量。")
                    P.SVC -> tr("导入 so-vits-svc 训练的模型（onnx、pth 或 zip），通常最像、细节最好，但最慢，真机上大约和音频一样长，转换时会多占 0.3 到 0.7 GB 内存。可以挂聚类或检索文件，让音色更贴近。") +
                        (if (SVC_NPU_HINT) com.taocrypt.micmask.SvcNpuMtk.hint() else "")
                    else -> tr("用实时变声里的同一套音色，速度中等：真机上 int8 大约是音频时长的 0.4 倍，打开 fp32 音质更好，约 0.9 倍。像不像主要看音色本身。")
                }, fontSize = 13.sp, color = Dim)
            }
            if (st.fileEngine == P.RVC || st.fileEngine == P.VOICEPRINT) {
                // 阶段 B6：音色选择改用设置页同款下拉（GlassDropdownPreference），第一项「跟随当前音色」
                val mv2 = st.fileEngine == P.VOICEPRINT
                val list = remember(mv2, st.liveVoices) { vm.fileVoices(mv2) }
                val cur = remember(mv2, st.liveVoice, st.liveVoices) { vm.currentVoiceName() }
                val sel = if (mv2) st.fileMv2Sel else st.fileRvcSel
                val info = remember(mv2, st.fileFp32, st.fileRvcSel, st.fileMv2Sel, st.resultFile, st.liveVoice, st.liveVoices, st.busy) { if (mv2) vm.fileMv2Info() else vm.fileVoiceInfo() }
                // 阶段 B13（用户 12-23 16:23）：当前音色不是这一类时第一项写「当前未选择音色」（不再偷偷用列表第一个）
                val follow = cur?.takeIf { it in list }?.let { tr("跟随当前音色") + "（" + com.taocrypt.micmask.ModelStore.voiceLabel(ctx, it) + "）" }
                    ?: if (list.isNotEmpty()) tr("当前未选择音色") else tr("跟随当前音色")
                GlassDropdownPreference(
                    items = listOf(follow) + list.map { com.taocrypt.micmask.ModelStore.voiceLabel(ctx, it) },
                    selectedIndex = sel?.let { s -> list.indexOf(s).takeIf { it >= 0 }?.plus(1) } ?: 0,
                    title = if (mv2) tr("声纹音色") else tr("RVC 音色"),
                    summary = if (list.isEmpty()) info.second else info.second + "\n" + tr("只用于文件变声，不改变声页的当前音色"),
                    enabled = !st.busy && list.isNotEmpty(),
                    onSelectedIndexChange = { i -> vm.selectFileVoice(mv2, if (i == 0) null else list[i - 1]) })
            }
            if (st.fileSvc) {
                val conf = remember(st.fileSvcSel, st.svcModels) { vm.svcConf(st.fileSvcSel) }
                val has = st.fileSvcSel != null && st.fileSvcSel in st.svcModels
                GlassDropdownPreference(
                    items = st.svcModels,
                    selectedIndex = st.svcModels.indexOf(st.fileSvcSel).coerceAtLeast(0),
                    title = tr("SVC 模型"),
                    summary = if (st.svcModels.isEmpty()) tr("还没有 SVC 模型") else null,
                    enabled = !st.busy && !st.svcImporting && st.svcModels.isNotEmpty(),
                    onSelectedIndexChange = { i -> st.svcModels.getOrNull(i)?.let { vm.selectSvc(it) } })
                if (has && conf != null) {
                    val ax = remember(st.fileSvcSel, st.svcAuxRev) { vm.svcAux(st.fileSvcSel) }
                    Text(listOf(conf.encoder.config,
                        if (conf.characters.size > 1) tr("{0} 个说话人", conf.characters.size) else tr("单说话人"),
                        com.taocrypt.micmask.SvcModels.describeAux(ax, conf.characters.size)?.let { tr("已附加：{0}", it) } ?: tr("没有聚类 / 检索文件"),
                    ).joinToString(" · "), fontSize = 12.sp, color = Dim, modifier = Modifier.padding(horizontal = 16.dp))
                }
                // 导入 / 附加文件 / 删除：后两个只在选中了模型时显示。阶段 B7：和引擎按钮一样保证单行（不换行、不缩字、不加省略号，放不下整排横向滚动）
                val canAct = !st.busy && !st.svcImporting
                OneLineButtons(listOfNotNull(
                    LineBtn(if (st.svcImporting) tr("导入中…") else tr("导入模型"), 1.4f, canAct) { svcPicker.launch(arrayOf("*/*")) },
                    if (has) LineBtn(tr("附加文件"), 1f, canAct) { svcAuxFor = st.fileSvcSel } else null,
                    if (has) LineBtn(tr("删除"), 1f, canAct) { svcDel = st.fileSvcSel } else null,
                ), Modifier.padding(horizontal = 16.dp).padding(top = 8.dp, bottom = 4.dp))
                if (st.svcImporting) Text(tr("导入中 · {0}", st.svcImportName), fontSize = 12.sp, color = Dim, modifier = Modifier.padding(horizontal = 16.dp))
                if (conf != null && conf.characters.size > 1) GlassDropdownPreference(items = conf.characters,
                    selectedIndex = st.fileSvcSpk.coerceIn(0, conf.characters.size - 1), title = tr("说话人"),
                    enabled = !st.busy, onSelectedIndexChange = { vm.setSvcSpk(it) })
                ArrowPreference(title = tr("SVC 模型怎么导入"), summary = tr("训练出来的 .pth 可以直接导入；其它配置用电脑导出 ONNX"), onClick = { svcHelp = true })
            }
            ArrowPreference(title = tr("释放模型内存"), summary = tr("转换完模型会留在内存里，下次更快；点击释放"),
                onClick = { vm.unloadEngine() })
        }

        // ---- 输入 ----
        SmallTitle(tr("输入"))
        Card(Modifier.fillMaxWidth().padding(Pad2)) {
            Column(Modifier.padding(16.dp)) {
                if (st.srcLoading != null) {
                    // 读取/解码中：大文件要几秒，在这里显示，不然看起来像没反应
                    Text(st.srcLoading, fontWeight = FontWeight.Medium, maxLines = 1)
                    Text(tr("正在读取并解码，长音频要几秒…"), fontSize = 12.sp, color = Dim)
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator()
                } else {
                Text(st.srcName ?: tr("未选择"), fontWeight = FontWeight.Medium)
                Text(st.srcInfo ?: tr("支持 wav / mp3 / m4a / flac / ogg，最长 {0} 分钟，或直接录一段", MainViewModel.MAX_FILE_SEC / 60), fontSize = 12.sp, color = Dim)
                // 阶段 B8：输入也能试听（选文件、录音、从历史输入选的都算），波形条可点击 / 拖动跳转
                val srcUri = remember(st.srcPlay) { st.srcPlay?.let { android.net.Uri.parse(it) } }
                if (srcUri != null && st.srcName != null && !st.recording) {
                    val sk = ClipKeys.fileInput(st.srcPlay!!)
                    WaveSeekBar(clip, sk, srcUri, st.srcMs, wave, Modifier.fillMaxWidth().padding(top = 8.dp))
                    TextButton(if (clip.isPlaying(sk)) tr("停止") else tr("试听输入"), onClick = { clip.toggle(ctx, sk, srcUri) },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                } else wave?.takeIf { it.isNotEmpty() && st.srcName != null }?.let { WaveThumb(it) }
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(if (st.srcName == null) tr("选择音频") else tr("换一个"), onClick = { picker.launch(arrayOf("audio/*")) },
                        enabled = !st.busy && !st.recording, modifier = Modifier.weight(1f))
                    TextButton(if (st.recording) tr("停止录音") else tr("录音"), onClick = {
                        if (!st.recording) clip.stopIf { it.startsWith(ClipKeys.FILE) }
                        when { st.recording -> vm.stopRecording(); vm.hasMicPermission() -> vm.startRecording()
                            else -> perm.launch(android.Manifest.permission.RECORD_AUDIO) }
                    }, enabled = !st.busy, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
                }
                // round5：悬浮窗录音（复用快捷录音悬浮窗：录麦克风 / 其他 App 的声音），录完回到这里作为待转换文件
                Spacer(Modifier.height(8.dp))
                QuickRecButton(vm, com.taocrypt.micmask.QuickRec.TARGET_FILE, Modifier.fillMaxWidth(), enabled = !st.busy && !st.recording, live = st.liveOn)
                if (st.recording) {
                    Spacer(Modifier.height(10.dp))
                    Text(tr("录音中 %02d:%02d · %.1f kHz").format(st.recElapsedMs / 60000, st.recElapsedMs / 1000 % 60, st.recSampleRate / 1000f), fontSize = 13.sp)
                    LevelMeter(st.recLevel)
                    Text(when { st.recLevel > 0.95f -> tr("音量偏大，可能削波"); st.recLevel < 0.12f -> tr("声音太小，靠近一点"); else -> tr("电平正常") },
                        fontSize = 12.sp, color = Dim)
                }
            }
            // 阶段 B7：始终显示，条数每次现查。阶段 B8：「历史录音」改名「历史输入」，除了 App 录的音，还列出「选择音频」选过的外部文件（只记位置）
            val recN = remember(st.recCount, st.recFile, recList, st.inputHistRev, st.srcPlay) { vm.listInputHistory().size }
            ArrowPreference(title = tr("历史输入"), summary = if (recN > 0) tr("{0} 条", recN) else tr("还没有记录"), onClick = { recList = vm.listInputHistory() })
        }

        // ---- 参数 ----
        SmallTitle(tr("参数"))
        Card(Modifier.fillMaxWidth().padding(Pad2)) {
            // 第 6 轮：±24 半音、精度 0.1；点数值可直接输入
            var pitchInput by remember { mutableStateOf(false) }
            val mv2Eng = st.fileEngine == micmask.core.FileVcPick.VOICEPRINT
            LabeledSlider(tr("变调"), tr("{0} 半音", fmtSigned(st.pitchShift)),
                if (mv2Eng) tr("声纹音色会自动把音高换到目标音域，一般保持 0；这里是对结果整体移调") else tr("男声转女声一般 +8 ~ +12"), st.pitchShift, -24f..24f, onValueClick = { pitchInput = true }) { vm.setPitch(snapTo(it, 0.1f)) }
            if (pitchInput) NumberInputDialog(tr("变调"), tr("半音"), st.pitchShift, -24f, 24f, 0.1f, { pitchInput = false }) { vm.setPitch(it) }
            // 阶段 B8：其余数字滑块也能点数值直接输入（同一个 NumberInputDialog；超出范围夹取、按滑块步长取整）
            var numEdit by remember { mutableStateOf<NumEdit?>(null) }
            numEdit?.let { e -> NumberInputDialog(e.title, e.unit, e.value, e.min, e.max, e.step, { numEdit = null }, signed = false, decimals = e.decimals, clamp = true) { e.onOk(it) } }
            if (kotlin.math.abs(st.pitchShift) > 12f) Text(tr("超过 ±12 半音：音高超出模型常见范围，可能失真、发虚"), fontSize = 12.sp, color = MiuixTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp))
            if (st.fileSvc) {
                LabeledSlider(tr("噪声比例"), "%.2f".format(st.fileSvcNoise), tr("SVC 的 noise_scale，默认 0.4；调小更稳、调大更有变化"), st.fileSvcNoise, 0f..1f,
                    onValueClick = { numEdit = NumEdit(tr("噪声比例"), tr("比例"), st.fileSvcNoise, 0f, 1f, 0.01f, 2) { vm.setSvcNoise(it) } }) { vm.setSvcNoise(it) }
                // 阶段 B4：聚类 / 检索占比（cluster_infer_ratio），没挂文件时置灰并说明
                val aux = remember(st.fileSvcSel, st.svcAuxRev, st.svcModels) { vm.svcAux(st.fileSvcSel) }
                val kinds = aux.kinds(st.fileSvcSpk)
                val both = kinds.size == 2
                val useCluster = kinds.singleOrNull() == micmask.core.SvcAux.Kind.CLUSTER || (both && st.fileSvcMixMode == "cluster")
                LabeledSlider(tr("聚类 / 检索占比"), if (kinds.isEmpty()) tr("未附加") else "%.2f".format(st.fileSvcMix),
                    when {
                        kinds.isEmpty() && aux.any -> tr("当前说话人没有对应的聚类或检索文件，这一项不起作用")
                        kinds.isEmpty() -> tr("这个模型还没附加聚类或特征检索文件，这一项不起作用；点上面的「附加文件」添加")
                        useCluster -> tr("用聚类模型：越大音色越像目标、越少串音，咬字会变含糊；默认 0 不改变结果")
                        else -> tr("用特征检索：越大音色越像目标、越少串音，比聚类咬字清楚一些，稍慢；默认 0 不改变结果")
                    }, st.fileSvcMix, 0f..1f, enabled = kinds.isNotEmpty(),
                    onValueClick = { numEdit = NumEdit(tr("聚类 / 检索占比"), tr("比例"), st.fileSvcMix, 0f, 1f, 0.01f, 2) { vm.setSvcMix(it) } }) { vm.setSvcMix(it) }
                if (both) Row(Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(tr("特征检索"), onClick = { vm.setSvcMixMode("index") }, enabled = !st.busy, modifier = Modifier.weight(1f),
                        colors = if (!useCluster) ButtonDefaults.textButtonColorsPrimary() else ButtonDefaults.textButtonColors())
                    TextButton(tr("聚类"), onClick = { vm.setSvcMixMode("cluster") }, enabled = !st.busy, modifier = Modifier.weight(1f),
                        colors = if (useCluster) ButtonDefaults.textButtonColorsPrimary() else ButtonDefaults.textButtonColors())
                }
            } else if (!mv2Eng) {
            SwitchPreference(checked = st.useIndex, onCheckedChange = { vm.setUseIndex(it) }, title = tr("音色检索"),
                summary = tr("更像目标音色，慢一点；需要检索文件"))
            if (st.useIndex) LabeledSlider(tr("检索混合比例"), "%.2f".format(st.indexRate), null, st.indexRate, 0f..1f,
                onValueClick = { numEdit = NumEdit(tr("检索混合比例"), tr("比例"), st.indexRate, 0f, 1f, 0.01f, 2) { vm.setIndexRate(it) } }) { vm.setIndexRate(it) }
            LabeledSlider(tr("无声段保护"), "%.2f".format(st.protect), tr("越小越贴近检索音色，太小静音段易出杂音，默认 0.33"), st.protect, 0f..0.5f,
                onValueClick = { numEdit = NumEdit(tr("无声段保护"), tr("比例"), st.protect, 0f, 0.5f, 0.01f, 2) { vm.setProtect(it) } }) { vm.setProtect(it) }
            }
            // ---- 阶段 B11：分离人声和伴奏（默认关；模型不进 APK，没有时在开关下方给下载 / 导入） ----
            // 阶段 B12：模型没就绪时开关和「另存人声和伴奏」都置灰（[com.taocrypt.micmask.SepSwitch]）
            val sepSw = com.taocrypt.micmask.SepSwitch.of(st.fileSep, st.fileSepKeep, st.vsepReady, st.busy)
            // 阶段 B12（用户 12-22 21:49）：灰掉时点整行弹 Toast 说原因（[GreyTap]）
            GreyTap(sepSw.enabled, com.taocrypt.micmask.GreyTip.sep(st.vsepReady, st.busy)) {
                SwitchPreference(checked = sepSw.checked, onCheckedChange = { vm.setFileSep(it) }, enabled = sepSw.enabled, title = tr("分离人声和伴奏"),
                    summary = tr("翻唱带伴奏的歌时打开：先把人声和伴奏分开，只给人声变声，再混回原伴奏。纯人声录音不用开"))
            }
            // 阶段 B12：按用户要求删掉开关下的「导入时选…」「模型由…发布，仅限非商用」两行（出处与许可仍在关于页、NOTICE、手册）
            if (!st.vsepReady) Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp)) {
                run {
                    Text(tr("先下载或导入分离模型"), fontSize = 13.sp)
                    Spacer(Modifier.height(6.dp))
                    if (st.vsepBusy != null) {
                        Text(st.vsepBusy, fontSize = 12.sp, color = Dim)
                        if (st.vsepBusy != tr("正在导入并校验…"))
                            TextButton(tr("取消下载"), onClick = { vm.vsepCancelDownload() }, modifier = Modifier.fillMaxWidth())
                    } else OneLineButtons(listOf(   // test4：两个按钮等宽、单行（窄屏 / 英文不折行）
                        LineBtn(tr("下载模型"), 1f, !st.busy, primary = true) { vm.vsepDownload() },
                        LineBtn(tr("导入模型文件"), 1f, !st.busy) { vsepPicker.launch(arrayOf("*/*")) }))
                }
            }
            if (sepSw.checked) {
                var sepEdit by remember { mutableStateOf<NumEdit?>(null) }
                sepEdit?.let { e -> NumberInputDialog(e.title, e.unit, e.value, e.min, e.max, e.step, { sepEdit = null }, signed = false, decimals = e.decimals, clamp = true) { e.onOk(it) } }
                LabeledSlider(tr("人声音量"), "%.2f".format(st.fileSepVolV), tr("变声后的人声混回去时乘的倍数，1.0 = 和原曲人声一样响"), st.fileSepVolV, 0f..MainViewModel.SEP_VOL_MAX,
                    onValueClick = { sepEdit = NumEdit(tr("人声音量"), tr("倍"), st.fileSepVolV, 0f, MainViewModel.SEP_VOL_MAX, 0.01f, 2) { vm.setFileSepVolV(it) } }) { vm.setFileSepVolV(it) }
                LabeledSlider(tr("伴奏音量"), "%.2f".format(st.fileSepVolA), tr("分离出的伴奏乘的倍数，1.0 = 原样"), st.fileSepVolA, 0f..MainViewModel.SEP_VOL_MAX,
                    onValueClick = { sepEdit = NumEdit(tr("伴奏音量"), tr("倍"), st.fileSepVolA, 0f, MainViewModel.SEP_VOL_MAX, 0.01f, 2) { vm.setFileSepVolA(it) } }) { vm.setFileSepVolA(it) }
                // ---- 分离质量：标准（默认，nvs-m-v1，ORT）/ 高质量（nvs-p-v5，ExecuTorch CPU）。总内存 < 8 GB 整行灰掉（点了提示原因），8–12 GB 提示可能较慢；
                // 高质量模型没下载时这里给下载 / 导入（没下载时转换照样按标准档分离并提示）；署名与许可（CC BY-NC-SA 4.0，非商用）写在下面
                run {
                    val tot = vm.totalMemBytes
                    val memOk = com.taocrypt.micmask.VocalSepTier.hqAllowed(tot)
                    val hqOn = com.taocrypt.micmask.VocalSepTier.hqEffective(st.fileSepHq, tot)
                    GreyTap(memOk && !st.busy, com.taocrypt.micmask.GreyTip.sepQuality(memOk, st.busy)) {
                        GlassDropdownPreference(items = listOf(tr("标准"), tr("高质量")), selectedIndex = if (hqOn) 1 else 0, title = tr("分离质量"),
                            summary = when {
                                !memOk -> tr("本机内存不足 8 GB，高质量档不可用")
                                hqOn && com.taocrypt.micmask.VocalSepTier.hqSlow(tot) -> tr("高质量：人声更干净、伴奏里人声残留更少，比标准慢 3–4 倍。本机内存不到 12 GB，可能较慢、占内存较多")
                                hqOn -> tr("高质量：人声更干净、伴奏里人声残留更少，比标准慢 3–4 倍")
                                else -> tr("标准：速度快，模型约 27 MB。高质量：人声更干净，慢 3–4 倍，模型约 110 MB，需要 8 GB 以上内存")
                            },
                            enabled = memOk && !st.busy, onSelectedIndexChange = { vm.setFileSepQuality(it == 1) })
                    }
                    if (hqOn) Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp)) {
                        if (!st.vsepHqReady) {
                            Text(tr("先下载或导入高质量模型（nvs-p-v5，约 110 MB）；没有时仍按标准档分离"), fontSize = 13.sp)
                            Spacer(Modifier.height(6.dp))
                            if (st.vsepHqBusy != null) {
                                Text(st.vsepHqBusy, fontSize = 12.sp, color = Dim)
                                if (st.vsepHqBusy != tr("正在导入并校验…"))
                                    TextButton(tr("取消下载"), onClick = { vm.vsepHqCancelDownload() }, modifier = Modifier.fillMaxWidth())
                            } else OneLineButtons(listOf(   // test4（用户 12-28：「下载高质量模型」在手机上折成两行）：上面已写明是高质量模型，按钮只写「下载模型」；等宽、单行
                                LineBtn(tr("下载模型"), 1f, !st.busy, primary = true) { vm.vsepHqDownload() },
                                LineBtn(tr("导入模型文件"), 1f, !st.busy) { vsepHqPicker.launch(arrayOf("*/*")) }))
                            Spacer(Modifier.height(6.dp))
                        }
                        Text(tr("高质量模型 nvs-p-v5 由 NeriPlayer 作者 cwuom 发布，许可为 CC BY-NC-SA 4.0（派生自 musetric 的 Apache-2.0 模型，这部分仍按 Apache-2.0），仅限非商业用途、不得商用；模型不随 App 分发，下载或导入的是原版文件"),
                            fontSize = 12.sp, color = Dim)
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            for ((label, url) in listOf(tr("发布页") to com.taocrypt.micmask.VocalSepStore.HQ_RELEASE, tr("NOTICE") to com.taocrypt.micmask.VocalSepStore.HQ_NOTICE,
                                    tr("许可协议") to com.taocrypt.micmask.VocalSepStore.HQ_LICENSE))
                                Text(label, Modifier.clip(RoundedCornerShape(8.dp)).clickable { openUrl(ctx, url) }.padding(vertical = 6.dp, horizontal = 4.dp),
                                    fontSize = 12.sp, color = MiuixTheme.colorScheme.primary)
                        }
                        if (st.vsepHqReady) Text(tr("删除高质量模型"), Modifier.clip(RoundedCornerShape(10.dp))
                            .clickable(enabled = !st.busy) { vsepHqDel = true }.padding(vertical = 6.dp, horizontal = 4.dp),
                            fontSize = 13.sp, color = MiuixTheme.colorScheme.primary)
                    }
                }
                // test9（用户 12-29）：「删除人声分离模型」（标准档）只在分离质量为「标准」时出现；高质量档有自己的「删除高质量模型」
                if (st.vsepReady && !com.taocrypt.micmask.VocalSepTier.hqEffective(st.fileSepHq, vm.totalMemBytes)) Text(tr("删除人声分离模型"), Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp).clip(RoundedCornerShape(10.dp))
                    .clickable(enabled = !st.busy) { vsepDel = true }.padding(vertical = 6.dp, horizontal = 4.dp),
                    fontSize = 13.sp, color = MiuixTheme.colorScheme.primary)
            }
            // 阶段 B12：「另存人声和伴奏」用 SepSwitch 的 keepChecked / keepEnabled，模型没就绪或主开关关着时置灰（点了弹 Toast）；
            // _inst、_vocal_orig 是分离出的原样，不乘伴奏音量、不限幅（用户 12-22 未反对，按此做）
            GreyTap(sepSw.keepEnabled, com.taocrypt.micmask.GreyTip.keep(st.vsepReady, sepSw.checked, st.busy)) {
                SwitchPreference(checked = sepSw.keepChecked, onCheckedChange = { vm.setFileSepKeep(it) }, enabled = sepSw.keepEnabled, title = tr("另存人声和伴奏"),
                    summary = tr("除了合并结果 _mix，再存三条：变声人声 _vocal、伴奏 _inst、原人声 _vocal_orig（后两条名字带分离档：标准 _std、高质量 _hq），都在历史结果里，方便自己混音。伴奏和原人声是分离出的原样，不乘伴奏音量、不限幅；会多占大约 2.5 倍空间"))
            }
            // ---- 高级参数（阶段 B6：从单独的卡片挪进参数卡片，开关展开，默认折叠；文案不变） ----
            var advOpen by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
            SwitchPreference(checked = advOpen, onCheckedChange = { advOpen = it }, title = tr("显示高级参数"),
                summary = tr("精度、分段、推理线程等，不熟的话保持默认"))
            FoldContent(advOpen) {
                Column {
                // 阶段 B14（用户 12-23 17:13）：只在引擎为「RVC 音色」时显示，声纹音色 / SVC 模型下隐藏（不置灰）；设置值照存，恢复默认照常恢复
                if (st.fileEngine == micmask.core.FileVcPick.RVC)
                SwitchPreference(checked = st.fileFp32, onCheckedChange = { vm.setFileFp32(it) }, title = tr("文件模式 fp32"),
                    summary = tr("RVC 音色用 fp32 合成器，音质更好、更吃内存；低端机可以关掉，关掉后用 int8。也决定导入 .pth 时是否生成 fp32 模型"))
                // 阶段 B14（用户 12-23 17:11）：骁龙还没下载 NPU 组件时「NPU 加速」「音高用 NPU」置灰（点了提示「先下载 NPU 组件」），
                // 下面放 AI 变声页同一个 NpuPack（下载、进度、失败提示都是那一套）；下载完开关变可用但不自动打开；组件被删时已存的开改成关。天玑不需要组件，不变。
                val qnnArch = remember { vm.npuArch() }
                var qnnHave by remember { mutableStateOf(vm.qnnPackPresent()) }
                val qnnLife = androidx.lifecycle.compose.LocalLifecycleOwner.current
                androidx.compose.runtime.DisposableEffect(qnnLife) {
                    val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
                        if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME && qnnArch != null && !vm.npuBusy()) qnnHave = vm.qnnPackPresent()
                    }
                    qnnLife.lifecycle.addObserver(obs)
                    onDispose { qnnLife.lifecycle.removeObserver(obs) }
                }
                androidx.compose.runtime.LaunchedEffect(qnnHave) { vm.syncNpuNoPack(qnnHave) }
                // 12-31 用户要求：「音高算法」挪到 SVC「NPU 加速」上面（显示条件、置灰不变）；状态提到外面，下面「音高用 NPU」照用 astraSel。
                // 以「是否声纹音色」为键，切回 RVC 音色 / SVC 模型时现查 AstraF0 在不在（同原来进入组合时现查）
                val f0Shown = st.fileEngine != micmask.core.FileVcPick.VOICEPRINT
                var astraHave by remember(f0Shown) { mutableStateOf(vm.astraReady()) }
                var astraAsk by remember(f0Shown) { mutableStateOf(false) }
                val astraProg by vm.astraProgress.collectAsState()
                val astraSel = st.fileF0 == "astraf0" && astraHave
                if (f0Shown) {
                    // 音高算法（RVC 音色、SVC 模型）：RMVPE（默认）/ AstraF0（模型从模型仓库按需下载，没下载时选它先弹下载框）
                    GlassDropdownPreference(items = listOf("RMVPE", "AstraF0"), selectedIndex = if (astraSel) 1 else 0,
                        title = tr("音高算法"),
                        summary = astraProg ?: when {
                            astraSel -> tr("AstraF0：更快、更抗噪，实验；只用 CPU。和 RMVPE 有少量音高差别，不满意就切回 RMVPE")
                            astraHave -> tr("RMVPE：默认，最稳。也可选 AstraF0：更快、更抗噪，实验")
                            else -> tr("RMVPE：默认，最稳。也可选 AstraF0：更快、更抗噪，实验；需额外下载约 4.4 MB")
                        },
                        enabled = !st.busy && !vm.astraBusy(),
                        onSelectedIndexChange = { i ->
                            if (i == 1 && !vm.astraReady()) { if (vm.hasRepo()) astraAsk = true else vm.astraMiss.value = true }
                            else vm.setFileF0(if (i == 1) "astraf0" else "rmvpe")
                        })
                    val astraPick = rememberPitchPicker(vm, "astraf0") { ok -> if (ok) { astraHave = true; vm.setFileF0("astraf0") } }
                    PitchImportHelpDialog(vm)
                    if (astraAsk) AstraF0DownloadDialog(vm, onDismiss = { astraAsk = false }, onImport = astraPick) { ok -> astraHave = ok; if (ok) vm.setFileF0("astraf0") }
                    AstraF0MissDialog(vm)
                }
                // 阶段 B13（用户 12-23 16:02）：SVC 的「NPU 加速」挪到「音高用 NPU」上面
                if (st.fileSvc) {
                    // 阶段 B6 / S3：合成器 dec 上骁龙 NPU（默认关，失败自动回 CPU）
                    val (npuOk, npuPack) = remember(st.fileSvcNpu, st.busy, qnnHave) { vm.svcNpuState(qnnHave) }
                    val npuUse = npuOk && npuPack
                    GreyTap(npuUse && !st.busy, com.taocrypt.micmask.GreyTip.svcNpu(npuOk, npuPack, st.busy)) {
                    SwitchPreference(checked = st.fileSvcNpu && npuUse, onCheckedChange = { vm.setSvcNpu(it) }, enabled = npuUse && !st.busy,
                        // 阶段 B10-MTK：天玑机型也显示（阶段 B12 起标题不分芯片，见 SvcNpuMtk）
                        title = com.taocrypt.micmask.SvcNpuMtk.title(),
                        summary = com.taocrypt.micmask.SvcNpuMtk.summary(npuOk, npuPack))
                    }
                }
                // 阶段 B12：本机或当前设置用不了就置灰（不再写芯片）。阶段 B14（用户 12-23 17:14）：声纹音色自带音高，开关直接不显示（值照存）
                if (f0Shown) {
                    val f0Why = remember(st.fileEngine, qnnHave) { vm.fileNpuF0Why(st, qnnHave) }
                    val f0Ok = f0Why == null && !astraSel
                    GreyTap(f0Ok && !st.busy, com.taocrypt.micmask.GreyTip.f0(f0Why, st.busy, astraSel)) {
                        SwitchPreference(checked = st.fileNpuF0 && f0Ok, onCheckedChange = { vm.setFileNpuF0(it) }, enabled = f0Ok && !st.busy, title = tr("音高用 NPU"),
                            summary = when {
                                f0Why == com.taocrypt.micmask.GreyTip.Why.NPU_NO_PACK -> tr("先下载 NPU 组件")
                                astraSel -> tr("音高算法是 AstraF0 时不用 NPU，只用 CPU")
                                else -> tr("和实时变声共用同一张 NPU 音高图；不可用时自动用 CPU")
                            })
                    }
                }
                // vocalsep-npu：「分离用 NPU」放在「音高用 NPU」正下方（声纹音色不显示音高开关时也显示，分离和引擎无关）。默认关；
                // 不支持的芯片、骁龙没下载 NPU 组件时置灰（复用 GreyTip 的原因），忙时禁用
                // 分离质量选了「高质量」（nvs-p-v5 只有 ExecuTorch CPU）时整行灰掉，提示「高质量档暂不支持 NPU」；开关存的值不动，换回标准档照旧
                run {
                    val sepHq = com.taocrypt.micmask.VocalSepTier.hqEffective(st.fileSepHq, vm.totalMemBytes)
                    val sepWhy = remember(qnnHave) { vm.fileSepNpuWhy(qnnHave) }
                    val sepOk = sepWhy == null && !sepHq
                    // test4：上次首次准备超时 / 被跳过 / 被取消时（同版本不再自动试），开关下说明并给「重试 NPU 准备」（清结论）
                    var prepFail by remember { mutableStateOf<String?>(null) }
                    androidx.compose.runtime.LaunchedEffect(st.busy) { if (!st.busy) prepFail = vm.sepNpuPrepFail() }
                    val prepNote = if (sepOk && st.fileSepNpu) prepFail?.let { k -> com.taocrypt.micmask.VocalSepPrepText.note(k) } else null
                    // feat/qnn-shim：长按开关切换「强制显示诊断入口」（真机测试用临时入口，校验通过的手机也能跑诊断）
                    val longCtx = LocalContext.current
                    var diagForce by remember { mutableStateOf(vm.sepNpuDiagForce()) }
                    GreyTap(sepOk && !st.busy, com.taocrypt.micmask.GreyTip.sepNpu(sepWhy, st.busy, sepHq)) {
                        Box(Modifier.longPressNoClick {
                            diagForce = vm.toggleSepNpuDiagForce()
                            Toast.makeText(longCtx, if (diagForce) tr("已显示 NPU 分离精度诊断入口（测试用，再长按隐藏）") else tr("已隐藏 NPU 分离精度诊断入口"), Toast.LENGTH_SHORT).show()
                        }) {
                        SwitchPreference(checked = st.fileSepNpu && sepOk, onCheckedChange = { vm.setFileSepNpu(it) }, enabled = sepOk && !st.busy, title = tr("分离用 NPU"),
                            summary = if (sepHq) tr("高质量档暂不支持 NPU") else if (prepNote != null) prepNote else when (sepWhy) {
                                com.taocrypt.micmask.GreyTip.Why.NPU_NO_PACK -> tr("先下载 NPU 组件")
                                com.taocrypt.micmask.GreyTip.Why.NPU_UNSUPPORTED -> tr("本机不支持")
                                else -> if (com.taocrypt.micmask.MtkVocoder.supported) tr("人声分离放到 NPU 上算；首次要准备，校验不过自动用 CPU。这类手机还没有真机实测过")
                                    else tr("人声分离放到 NPU 上算；首次要准备，校验不过自动用 CPU")
                            })
                        }
                    }
                    if (prepNote != null) Text(tr("重试 NPU 准备"), Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp).clip(RoundedCornerShape(10.dp))
                        .clickable(enabled = !st.busy) { vm.sepNpuPrepRetry(); prepFail = vm.sepNpuPrepFail() }.padding(vertical = 6.dp, horizontal = 4.dp),
                        fontSize = 13.sp, color = MiuixTheme.colorScheme.primary)
                    // test9：「NPU 分离精度诊断」平时隐藏，只在本机 NPU 分离校验没通过后出现（骁龙、天玑；标准档模型就绪时；诊断不改正常路径结论）
                    var diagShow by remember { mutableStateOf(false) }
                    androidx.compose.runtime.LaunchedEffect(st.busy, st.vsepReady, diagForce) { if (!st.busy) diagShow = vm.sepNpuDiagAvailable() }
                    if (sepWhy == null && !sepHq && st.vsepReady && diagShow) {
                        var diagOpen by remember { mutableStateOf(false) }
                        val diagProg by com.taocrypt.micmask.VocalSepNpuDiag.progress.collectAsState()
                        val forcedOnly = remember(diagForce, diagShow, st.busy) { diagForce && !vm.sepNpuCheckFailed() }
                        Text(if (diagProg != null) tr("NPU 分离精度诊断进行中…（点开查看）") else if (forcedOnly) tr("NPU 分离精度诊断（测试入口）") else tr("NPU 校验没通过：精度诊断（开发者）"),
                            Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp).clip(RoundedCornerShape(10.dp))
                                .clickable { diagOpen = true }.padding(vertical = 6.dp, horizontal = 4.dp),
                            fontSize = 13.sp, color = MiuixTheme.colorScheme.primary)
                        if (diagOpen) VocalSepNpuDiagDialog(vm, st.busy, forcedOnly) { diagOpen = false }
                    }
                }
                // 骁龙没下载组件：NPU 开关下面放下载按钮（下载中也留着显示进度，下载完 qnnHave 变 true 后收起）
                if (qnnArch != null && !qnnHave) Box(Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp)) { NpuPack(vm, qnnArch, qnnHave) { qnnHave = it } }
                LabeledSlider(tr("分段长度上限"), tr("{0} 秒", st.fileMaxSec.roundToInt()), tr("长音频在静音处切段，每段不超过这个长度；内存小的手机调短一些"),
                    st.fileMaxSec, micmask.core.FileSegments.MAX_SEC_MIN..micmask.core.FileSegments.MAX_SEC_MAX, 9,
                    onValueClick = { numEdit = NumEdit(tr("分段长度上限"), tr("秒"), st.fileMaxSec, micmask.core.FileSegments.MAX_SEC_MIN, micmask.core.FileSegments.MAX_SEC_MAX, 5f, 0) { vm.setFileMaxSec(it) } }) { vm.setFileMaxSec(it) }
                LabeledSlider(tr("段间重叠"), tr("%.1f 秒").format(st.fileOverlap), tr("相邻两段多算这么长并交叉淡化，接缝更自然"),
                    st.fileOverlap, micmask.core.FileSegments.OVERLAP_MIN..micmask.core.FileSegments.OVERLAP_MAX, 4,
                    onValueClick = { numEdit = NumEdit(tr("段间重叠"), tr("秒"), st.fileOverlap, micmask.core.FileSegments.OVERLAP_MIN, micmask.core.FileSegments.OVERLAP_MAX, 0.1f, 1) { vm.setFileOverlap(it) } }) { vm.setFileOverlap(it) }
                if (st.fileSvc) {
                    // 阶段 B6 / S0：SVC 引擎单独的 CPU 线程（自动 / 2 / 4 / 6）
                    val ch = micmask.core.SvcThreads.CHOICES
                    GlassDropdownPreference(items = ch.map { if (it == 0) tr("自动") else "$it" }, selectedIndex = ch.indexOf(st.fileSvcThreads).coerceAtLeast(0),
                        title = tr("SVC 推理线程"), summary = tr("自动 = 系统决定、大小核都用；选 2 / 4 / 6 会绑到频率最高的几个核上。改后重新加载模型"),
                        enabled = !st.busy, onSelectedIndexChange = { vm.setSvcThreads(ch[it]) })
                } else
                LabeledSlider(tr("推理线程"), if (st.threads == 0) tr("自动") else "${st.threads}", tr("本机 {0} 核，0 = 自动；改后需重新加载", Runtime.getRuntime().availableProcessors()),
                    st.threads.toFloat(), 0f..8f, 7,
                    onValueClick = { numEdit = NumEdit(tr("推理线程"), tr("线程，0 = 自动"), st.threads.toFloat(), 0f, 8f, 1f, 0) { vm.setThreads(it.roundToInt()) } }) { vm.setThreads(it.roundToInt()) }
                }
            }
        }
        Text(tr("恢复默认参数"), Modifier.padding(horizontal = 16.dp).clip(RoundedCornerShape(10.dp))
            .clickable { vm.resetFileParams() }.padding(vertical = 6.dp, horizontal = 4.dp),
            fontSize = 14.sp, color = MiuixTheme.colorScheme.primary)

        // ---- 转换 ----
        Spacer(Modifier.height(16.dp))
        Card(Modifier.fillMaxWidth().padding(Pad2)) {
            Column(Modifier.padding(16.dp)) {
                // 阶段 B15（用户 12-23 17:54）：当前引擎没选到可用的音色 / 模型时按钮置灰，点一下弹原因（GreyTap，文案 fileStartText）。
                // 没选输入、录音中、读取中、转换中照原来的处理（按钮灰、文字说明，不弹 Toast）
                val startWhy = remember(st.fileEngine, st.fileRvcSel, st.fileMv2Sel, st.liveVoice, st.liveVoices, st.fileSvcSel, st.svcModels) { vm.fileStartWhy(st) }
                val pickGrey = startWhy != null && st.srcName != null && st.srcLoading == null && !st.busy && !st.recording
                GreyTap(!pickGrey, startWhy) {
                    TextButton(when { st.recording -> tr("先停止录音"); st.srcLoading != null -> tr("正在读取音频…"); st.busy -> tr("转换中…"); st.srcName == null -> tr("请先选择音频或录音"); else -> tr("开始变声") },
                        onClick = { clip.stopIf { it.startsWith(ClipKeys.FILE) }; vm.convert() }, enabled = st.srcName != null && startWhy == null && !st.busy && !st.recording,
                        modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
                }
                if (st.busy && st.srcLoading == null) {
                    Spacer(Modifier.height(10.dp))
                    LinearProgressIndicator(progress = st.progress)
                    Text("${st.stage}  ${(st.progress * 100).roundToInt()}%", fontSize = 12.sp, color = Dim)
                    // test4：人声分离首次准备 NPU 时多一个「跳过，用 CPU」（只跳过 NPU 准备，转换继续）；「取消转换」照旧取消整个转换
                    val prepWait by com.taocrypt.micmask.VocalSepNpu.prepWaiting.collectAsState()
                    if (st.fileVcStarted && prepWait != null) {
                        OneLineButtons(listOf(
                            LineBtn(tr("跳过，用 CPU"), 1f, true, primary = true) { com.taocrypt.micmask.VocalSepNpu.requestSkip() },
                            LineBtn(tr("取消转换"), 1f, true) { vm.cancelFileVc() }))
                    } else if (st.fileVcStarted) TextButton(tr("取消转换"), onClick = { vm.cancelFileVc() }, modifier = Modifier.fillMaxWidth())
                }
            }
        }

        // ---- 结果 ----
        var addOpen by remember { mutableStateOf(false) }
        st.resultFile?.let { rf ->
            SmallTitle(tr("结果"))
            Card(Modifier.fillMaxWidth().padding(Pad2)) {
                Column(Modifier.padding(16.dp)) {
                    Text(tr("时长 %.1f 秒 · 用时 %.1f 秒").format(st.resultSeconds, st.elapsedMs / 1000.0), fontWeight = FontWeight.Medium)
                    if (st.fileEngineInfo.isNotEmpty()) Text(st.fileEngineInfo, fontSize = 12.sp, color = Dim)
                    Text(st.resultDisplay ?: rf.name, fontSize = 11.sp, color = Dim)
                    // 阶段 B6：试听进度条（已播 / 总长，可拖动）；阶段 B8 改成可拖动的波形条
                    // 阶段 B12：点哪一条的「试听」，波形和进度就切到哪一条（峰值从 WavePeaks 缓存读，写结果时已算好，不整文件解码）
                    var resSel by remember(rf) { mutableStateOf(rf) }
                    val shown = com.taocrypt.micmask.ResultTracks.shown(rf, st.resultExtras, resSel)
                    if (st.resultExtras.isNotEmpty()) TrackTag(shown, short = false, modifier = Modifier.padding(top = 6.dp))
                    WaveSeekBar(clip, ClipKeys.fileResult(shown), remember(shown) { android.net.Uri.fromFile(shown) },
                        remember(shown) { wavMs(shown) }.takeIf { it > 0 } ?: (if (shown == rf) (st.resultSeconds * 1000).roundToInt() else 0),
                        rememberWavPeaks(shown), Modifier.fillMaxWidth().padding(top = 8.dp))
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(if (clip.isPlaying(ClipKeys.fileResult(rf))) tr("停止") else tr("试听"), onClick = { resSel = rf; clip.toggle(ctx, ClipKeys.fileResult(rf), rf) }, modifier = Modifier.weight(1f))
                        TextButton(tr("导出"), onClick = { expOpen = listOf(rf) }, enabled = st.exportBusy == null, modifier = Modifier.weight(1f))
                        TextButton(if (st.speakerMode) tr("设为待发送") else tr("送麦"), onClick = { clip.stop(); vm.sendOrArm(rf) }, modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.textButtonColorsPrimary())
                    }
                    ExportProgress(st, vm, Modifier.padding(top = 4.dp))
                    // 阶段 B6：原「加入音效包」改为加入「本地音频」（与语音页、分享导入的叫法一致），单独一行
                    Spacer(Modifier.height(8.dp))
                    TextButton(tr("加入本地音频"), onClick = { addOpen = true }, modifier = Modifier.fillMaxWidth())
                    // 阶段 B11：另存的变声人声、伴奏（送麦和加入本地音频用上面的合并结果）；阶段 B12：加「原人声」，试听时波形切过去
                    st.resultExtras.forEach { ef ->
                        Spacer(Modifier.height(8.dp))
                        Text(trackLabel(ef) + " · " + ef.name, fontSize = 12.sp, color = Dim)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val key = ClipKeys.fileResult(ef)
                            TextButton(if (clip.isPlaying(key)) tr("停止") else tr("试听"), onClick = { resSel = ef; clip.toggle(ctx, key, ef) }, modifier = Modifier.weight(1f))
                            TextButton(tr("导出"), onClick = { expOpen = listOf(ef) }, enabled = st.exportBusy == null, modifier = Modifier.weight(1f))
                        }
                    }
                    if (st.speakerMode) Text(tr("未授权 Shizuku：设为待发送后，在变声页用悬浮球外放"), fontSize = 11.sp, color = Dim, modifier = Modifier.padding(top = 6.dp))
                    if (addOpen) {
                        var nm by remember(rf) { mutableStateOf(rf.nameWithoutExtension.substringBefore("_micmask_").take(40)) }
                        WindowDialog(show = true, title = tr("加入本地音频"), summary = tr("加入后在语音页的「本地音频」里，可以送麦或外放"), onDismissRequest = { addOpen = false }) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                top.yukonga.miuix.kmp.basic.TextField(value = nm, onValueChange = { nm = it.take(40) }, label = tr("名称"), singleLine = true)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(tr("取消"), onClick = { addOpen = false }, modifier = Modifier.weight(1f))
                                    TextButton(tr("加入"), onClick = { vm.addFileToLocal(rf, nm); addOpen = false },
                                        modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
                                }
                            }
                        }
                    }
                }
            }
        }

        // alpha91：点开始变声就显示（转换中+完成后保持同一条；BeaconHub 每次启动每位置只挑一次）
        if (st.fileVcStarted || st.resultFile != null) BeaconSlotCard("file_result", st.liveOn, Modifier.fillMaxWidth().padding(Pad2).padding(top = 12.dp))

        val resCount = remember(st.resultFile, resList) { vm.listResults().size }
        if (resCount > 0) Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(top = 12.dp)) {
            ArrowPreference(title = tr("历史结果"), summary = tr("{0} 条，保留最近 {1} 条", resCount, MainViewModel.MAX_RESULTS), onClick = { resList = vm.listResults() })
        }
    }

    if (svcHelp) {
        WindowDialog(show = true, title = tr("SVC 模型怎么导入"), onDismissRequest = { svcHelp = false }) {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr("支持编码器为 vec768l12 或 vec256l9 的 so-vits-svc 4.1 模型，也支持 so-vits-svc 4.0 模型（4.0 用的就是 vec256l9）。下面两种文件都可以直接选，也可以装进一个 zip 一起选，一个 zip 里可以放好几个模型。"), fontSize = 14.sp)
                Text(tr("直接导入训练出来的模型"), fontWeight = FontWeight.Medium, fontSize = 14.sp)
                Text(tr("选 G_xxx.pth（compress_model.py 压缩过的 release.pth 也可以）和训练时用的 config.json，配置文件名也可以是 <名字>_config.json。手机上会转换成可用的模型，要等一会儿，存储空间要留出几百 MB。"), fontSize = 14.sp)
                Text(tr("目前支持 preprocess_flist_config.py 用 vec768l12 或 vec256l9 默认生成的 44.1 kHz 配置，以及 4.0 的默认配置，带不带音量嵌入、单说话人或多说话人都可以。改过采样率、use_depthwise_conv、flow_share_parameter、use_transformer_flow 等结构的模型，导入时会提示暂不支持，请按下面的方法在电脑上导出。"), fontSize = 12.sp, color = Dim)
                Text(tr("在电脑上导出 ONNX 后导入"), fontWeight = FontWeight.Medium, fontSize = 14.sp)
                Text(tr("1. 下载 so-vits-svc 的 4.1-Stable 分支，按它的说明装好 Python 依赖。"), fontSize = 14.sp)
                Text(tr("2. 在仓库根目录新建文件夹 checkpoints/<名字>/，把训练用的 config.json 放进去，把模型 G_xxx.pth 复制进去并改名为 model.pth。"), fontSize = 14.sp)
                Text(tr("3. 在仓库根目录运行 python onnx_export.py -n <名字>。"), fontSize = 14.sp)
                Text(tr("4. 得到 checkpoints/<名字>/<名字>_SoVits.onnx 和 checkpoints/<名字>.json 两个文件，传到手机。"), fontSize = 14.sp)
                Text(tr("5. 回到这里点「导入 SVC 模型」，两个文件一起选，或打成一个 zip 选（也可以把 config.json 一起选上，用来核对编码器）。"), fontSize = 14.sp)
                Text(tr("聚类模型和特征检索文件"), fontWeight = FontWeight.Medium, fontSize = 14.sp)
                Text(tr("训练时生成的 kmeans_10000.pt（聚类）和 feature_and_index.pkl（特征检索）可以减少串音、让音色更像目标。导入模型时一起选上（或一起放进 zip）会自动挂到这个模型上；已经导入的模型，选中后点「附加文件」再选。多说话人模型可以把训练用的 config.json 一起选上，用来对说话人编号。"), fontSize = 14.sp)
                Text(tr("挂上以后在参数里调「聚类 / 检索占比」，默认 0 不改变结果，0.5 左右是常用值。两种都挂了可以选用哪一种，同一时间只用一种。"), fontSize = 12.sp, color = Dim)
                Text(tr("导入时会核对采样率、Hop、编码器、说话人和音量嵌入；对不上会写明哪一项不对。浅扩散模型暂不支持。手机上转换 .pth 用到的模型结构模板来自 so-vits-svc（AGPL-3.0），见关于页的参考项目。"), fontSize = 12.sp, color = Dim)
                TextButton(tr("知道了"), onClick = { svcHelp = false }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
    svcAuxFor?.let { n ->
        val ax = remember(n, st.svcAuxRev) { vm.svcAux(n) }
        val c = remember(n) { vm.svcConf(n) }
        WindowDialog(show = true, title = tr("聚类 / 检索文件"), summary = com.taocrypt.micmask.SvcModels.describeAux(ax, c?.characters?.size ?: 1)?.let { tr("「{0}」已附加：{1}", n, it) }
            ?: tr("「{0}」还没有附加文件", n), onDismissRequest = { svcAuxFor = null }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr("选训练时生成的 kmeans_10000.pt（聚类）或 feature_and_index.pkl（特征检索），可以一起选，也可以选装着它们的 zip。多说话人模型可以把 config.json 一起选上。同类文件再选一次会替换旧的。"), fontSize = 14.sp)
                TextButton(tr("选择文件"), onClick = { svcAuxPickFor = n; svcAuxFor = null; svcAuxPicker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth(),
                    enabled = !st.busy && !st.svcImporting, colors = ButtonDefaults.textButtonColorsPrimary())
                if (ax.any) TextButton(tr("移除已附加的文件"), onClick = { vm.removeSvcAux(n); svcAuxFor = null }, modifier = Modifier.fillMaxWidth(), enabled = !st.busy)
                TextButton(tr("关闭"), onClick = { svcAuxFor = null }, modifier = Modifier.fillMaxWidth())
            }
        }
    }
    svcDel?.let { n ->
        val mb = remember(n, st.svcAuxRev) { vm.svcSize(n) } / 1048576.0
        WindowDialog(show = true, title = tr("删除 SVC 模型"), summary = tr("删除「{0}」的模型文件和附加的聚类 / 检索文件，释放约 {1} MB，需要时重新导入。", n, "%.0f".format(mb)), onDismissRequest = { svcDel = null }) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(tr("取消"), onClick = { svcDel = null }, modifier = Modifier.weight(1f))
                TextButton(tr("删除"), onClick = { vm.deleteSvc(n); svcDel = null }, modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
    if (vsepHqDel) {
        val mb = remember { vm.vsepHqSizeMb() }
        WindowDialog(show = true, title = tr("删除高质量模型"), summary = tr("释放约 {0} MB，需要时重新下载或导入。", mb), onDismissRequest = { vsepHqDel = false }) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(tr("取消"), onClick = { vsepHqDel = false }, modifier = Modifier.weight(1f))
                TextButton(tr("删除"), onClick = { vm.vsepHqDelete(); vsepHqDel = false }, modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
    if (vsepDel) {
        val mb = remember { vm.vsepSizeMb() }
        WindowDialog(show = true, title = tr("删除人声分离模型"), summary = tr("释放约 {0} MB，需要时重新下载或导入。", mb), onDismissRequest = { vsepDel = false }) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(tr("取消"), onClick = { vsepDel = false }, modifier = Modifier.weight(1f))
                TextButton(tr("删除"), onClick = { vm.vsepDelete(); vsepDel = false }, modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }

    resList?.let { list ->
        var sel by remember(list) { mutableStateOf(setOf<File>()) }
        var picking by remember(list) { mutableStateOf(false) }
        var delAsk by remember(list) { mutableStateOf(false) }
        val all = sel.size == list.size && list.isNotEmpty()
        WindowDialog(show = true, title = tr("历史结果"), summary = if (picking) tr("已选 {0} 条", sel.size) else tr("点一条设为当前结果，长按多选"),
            onDismissRequest = { clip.stop(); resList = null }) {
            Column {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    list.forEach { f ->
                        val on = f in sel
                        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(14.dp))
                            .background(if (on) MiuixTheme.colorScheme.primary.copy(alpha = 0.12f) else MiuixTheme.colorScheme.secondaryContainer)
                            .combinedClickable(
                                onClick = { if (picking) sel = if (on) sel - f else sel + f else { clip.stop(); vm.useResult(f); resList = null } },
                                onLongClick = { picking = true; sel = sel + f })
                            .padding(horizontal = 14.dp, vertical = 10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    // 阶段 B13（用户 12-23 16:15）：每条加输出类型标签，和结果卡片里的标签同一个组件（TrackTag）
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(f.nameWithoutExtension.substringBefore("_micmask_").ifBlank { f.nameWithoutExtension }, fontSize = 15.sp, fontWeight = FontWeight.Medium,
                                            maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                        TrackTag(f, short = true, modifier = Modifier.padding(start = 6.dp))
                                    }
                                    Text(java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(f.lastModified())) + " · " + recInfo(f), fontSize = 12.sp, color = Dim)
                                }
                                // 阶段 B7：去掉每条的「试听」（B6 加的）；点一条设为当前结果后在结果卡片里试听
                                if (picking) Checkbox(state = ToggleableState(on), onClick = { sel = if (on) sel - f else sel + f })
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                if (picking) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        // 阶段 B15（用户 12-23 17:54）：和「历史输入」一样写「全不选」
                        TextButton(if (all) tr("全不选") else tr("全选"), onClick = { sel = if (all) emptySet() else list.toSet() }, modifier = Modifier.weight(1f))
                        // 阶段 B13（用户 12-23 16:25）：「删除」旁边加「导出」，选中的几条按列表顺序逐条导出
                        // 阶段 B14（用户 12-23 17:18）：按钮不带数字，选了几条看弹窗副标题「已选 N 条」
                        TextButton(tr("导出"), enabled = sel.isNotEmpty() && st.exportBusy == null,
                            onClick = { expOpen = list.filter { it in sel } }, modifier = Modifier.weight(1f))
                        TextButton(tr("删除"), enabled = sel.isNotEmpty(), colors = ButtonDefaults.textButtonColorsPrimary(),
                            onClick = { delAsk = true }, modifier = Modifier.weight(1f))
                    }
                    ExportProgress(st, vm, Modifier.padding(top = 6.dp))
                    Spacer(Modifier.height(8.dp))
                    TextButton(tr("取消多选"), onClick = { picking = false; sel = emptySet() }, modifier = Modifier.fillMaxWidth())
                } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(tr("多选删除"), onClick = { clip.stop(); picking = true }, modifier = Modifier.weight(1f))
                    TextButton(tr("关闭"), onClick = { clip.stop(); resList = null }, modifier = Modifier.weight(1f))
                }
            }
        }
        if (delAsk) {
            WindowDialog(show = true, title = tr("删除历史结果"), summary = tr("删除选中的 {0} 条结果，删除后不能恢复。", sel.size), onDismissRequest = { delAsk = false }) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(tr("取消"), onClick = { delAsk = false }, modifier = Modifier.weight(1f))
                    TextButton(tr("删除"), onClick = {
                        clip.stop(); vm.deleteResults(sel); val left = vm.listResults(); sel = emptySet(); picking = false; delAsk = false
                        resList = if (left.isEmpty()) null else left
                    }, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
                }
            }
        }
    }

    recList?.let { list ->
        var sel by remember(list) { mutableStateOf(setOf<String>()) }
        var picking by remember(list) { mutableStateOf(false) }
        var delAsk by remember(list) { mutableStateOf(false) }
        var gone by remember(list) { mutableStateOf<MainViewModel.InputItem?>(null) }
        fun refresh() { val left = vm.listInputHistory(); sel = emptySet(); picking = false; recList = left }
        WindowDialog(show = true, title = tr("历史输入"), summary = if (picking) tr("已选 {0} 条", sel.size) else tr("点一条用作输入，长按多选"),
            onDismissRequest = { recList = null }) {
            Column {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    if (list.isEmpty()) Text(tr("还没有记录"), color = Dim, modifier = Modifier.padding(vertical = 16.dp))
                    list.forEach { it0 ->
                        val on = it0.key in sel
                        fun tog() { sel = if (on) sel - it0.key else sel + it0.key }
                        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(14.dp))
                            .background(if (on) MiuixTheme.colorScheme.primary.copy(alpha = 0.12f) else MiuixTheme.colorScheme.secondaryContainer)
                            .combinedClickable(
                                onClick = {
                                    if (picking) tog()
                                    else {
                                        val e = it0.ext; val f = it0.file
                                        clip.stop()
                                        if (e != null) { if (vm.useExternalInput(e)) recList = null else gone = it0 }
                                        else if (f != null) { vm.useRecordingAsInput(f); recList = null }
                                    }
                                },
                                onLongClick = { picking = true; sel = sel + it0.key })
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(it0.ext?.name ?: it0.file?.let { recTitle(it) } ?: "", fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1,
                                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                    SmallTag(if (it0.ext != null) tr("外部") else tr("录音"),
                                        if (it0.ext != null) MiuixTheme.colorScheme.primary else Dim, Modifier.padding(start = 6.dp))
                                }
                                Text(it0.ext?.let { extInfo(it) } ?: it0.file?.let { recInfo(it) } ?: "", fontSize = 12.sp, color = Dim)
                            }
                            if (picking) Checkbox(state = ToggleableState(on), onClick = { tog() })
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                if (picking) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(if (sel.size == list.size) tr("全不选") else tr("全选"), onClick = { sel = if (sel.size == list.size) emptySet() else list.map { it.key }.toSet() },
                            modifier = Modifier.weight(1f))
                        TextButton(tr("删除"), enabled = sel.isNotEmpty(), colors = ButtonDefaults.textButtonColorsPrimary(),
                            onClick = { delAsk = true }, modifier = Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(8.dp))
                    TextButton(tr("取消多选"), onClick = { picking = false; sel = emptySet() }, modifier = Modifier.fillMaxWidth())
                } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(tr("多选删除"), enabled = list.isNotEmpty(), onClick = { picking = true }, modifier = Modifier.weight(1f))
                    TextButton(tr("关闭"), onClick = { recList = null }, modifier = Modifier.weight(1f))
                }
            }
        }
        if (delAsk) {
            val items = list.filter { it.key in sel }
            val nRec = items.count { it.file != null }; val nExt = items.count { it.ext != null }
            WindowDialog(show = true, title = when { nExt == 0 -> tr("删除录音"); nRec == 0 -> tr("只移除记录"); else -> tr("删除录音并移除记录") },
                summary = listOfNotNull(
                    if (nRec > 0) tr("删除录音：{0} 条录音文件会被删除，不能恢复。", nRec) else null,
                    if (nExt > 0) tr("只移除记录：{0} 条外部文件只从列表里移除，手机里的原文件不会被删除。", nExt) else null,
                ).joinToString("\n"), onDismissRequest = { delAsk = false }) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(tr("取消"), onClick = { delAsk = false }, modifier = Modifier.weight(1f))
                    TextButton(if (nRec > 0) tr("删除") else tr("移除"), onClick = { vm.deleteInputs(items); delAsk = false; refresh() },
                        modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
                }
            }
        }
        gone?.let { g ->
            WindowDialog(show = true, title = tr("这个文件已被移动或删除"),
                summary = tr("「{0}」打不开了（可能被移动、删除，或者读取权限已失效）。可以把它从列表里移除，只移除记录，不会删除任何文件。", g.ext?.name ?: ""),
                onDismissRequest = { gone = null }) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(tr("取消"), onClick = { gone = null }, modifier = Modifier.weight(1f))
                    TextButton(tr("从列表移除"), onClick = { vm.deleteInputs(listOf(g)); gone = null; refresh() },
                        modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
                }
            }
        }
    }
    // 导出弹窗放在最后，从「历史结果」多选里打开时盖在列表上面
    expOpen?.let { fs -> ExportDialog(vm, fs) { expOpen = null } }
}

/**
 * 导出弹窗（单条导出和「历史结果」多选导出共用）：WAV / M4A 写进「音乐/MicMask」；只有一条时多一个「分享 WAV」。
 * 阶段 B12：主色在 WAV（用户要求「控件着色到 WAV 按钮」）。
 */
@Composable
private fun ExportDialog(vm: MainViewModel, fs: List<File>, onDismiss: () -> Unit) {
    WindowDialog(show = true, title = if (fs.size > 1) tr("导出 {0} 条", fs.size) else tr("导出"),
        summary = if (fs.size > 1) tr("逐条存进「音乐/MicMask」") else tr("存进「音乐/MicMask」，或直接分享"), onDismissRequest = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(tr("WAV（无损，体积大）"), onClick = { vm.exportResults(fs, m4a = false); onDismiss() }, modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.textButtonColorsPrimary())
            TextButton(tr("M4A（AAC 128k，约小 5 倍）"), onClick = { vm.exportResults(fs, m4a = true); onDismiss() }, modifier = Modifier.fillMaxWidth())
            if (fs.size == 1) TextButton(tr("分享 WAV"), onClick = { vm.shareResult(fs[0]); onDismiss() }, modifier = Modifier.fillMaxWidth())
            TextButton(tr("取消"), onClick = onDismiss, modifier = Modifier.fillMaxWidth())
        }
    }
}

/** 外部文件记录：时长 · 选择时间 */
private fun extInfo(e: micmask.core.InputHistory.Ext): String {
    val t = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.ROOT).format(java.util.Date(e.time))
    return (if (e.durMs > 0) tr("%.1f 秒 · ").format(e.durMs / 1000f) else "") + tr("{0} 选择", t)
}

/** rec_1120_004419.wav → 11-20 00:44:19 */
private fun recTitle(f: File): String =
    Regex("^rec_(\\d{2})(\\d{2})_(\\d{2})(\\d{2})(\\d{2})").find(f.name)?.groupValues?.let { g -> "${g[1]}-${g[2]} ${g[3]}:${g[4]}:${g[5]}" } ?: f.nameWithoutExtension

/** 时长（读 wav 头）+ 大小 */
private fun recInfo(f: File): String {
    val sec = runCatching {
        java.io.RandomAccessFile(f, "r").use { r ->
            val h = ByteArray(44); r.readFully(h)
            val bb = java.nio.ByteBuffer.wrap(h).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val byteRate = bb.getInt(28)
            if (byteRate > 0) (f.length() - 44).toFloat() / byteRate else null
        }
    }.getOrNull()
    val kb = f.length() / 1024f
    val size = if (kb >= 1024) "%.1f MB".format(kb / 1024) else "%.0f KB".format(kb)
    return (if (sec != null) tr("%.1f 秒 · ").format(sec) else "") + size
}

/** 输入波形缩略图（峰值柱状） */
@Composable
private fun WaveThumb(w: FloatArray) {
    val c = MiuixTheme.colorScheme.primary
    androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().padding(top = 8.dp).height(40.dp)) {
        val n = w.size; val bw = size.width / n; val mid = size.height / 2
        for (i in 0 until n) {
            val h = maxOf(1f, w[i] * size.height * 0.95f)
            drawRect(c, topLeft = androidx.compose.ui.geometry.Offset(i * bw + bw * 0.15f, mid - h / 2),
                size = androidx.compose.ui.geometry.Size(bw * 0.7f, h))
        }
    }
}

@Composable
private fun LevelMeter(level: Float) {
    val pct = level.coerceIn(0f, 1f)
    val c = when { pct > 0.95f -> Color(0xFFE5484D); pct > 0.78f -> Color(0xFFE5A100); else -> MiuixTheme.colorScheme.primary }
    Box(Modifier.fillMaxWidth().padding(vertical = 6.dp).height(8.dp).clip(RoundedCornerShape(4.dp)).background(MiuixTheme.colorScheme.secondaryContainer)) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(pct.coerceAtLeast(0.02f)).clip(RoundedCornerShape(4.dp)).background(c))
    }
}

/**
 * 阶段 B14（真机 ph-1706 / 1708：M4A 导出只显示「导出 1/1」，217 s 音频编码 148 s，看起来像卡死）：
 * 导出进行中显示「导出 i/N · 百分比」（M4A 按已编码样本数）、进度条和「取消导出」；单条和多选导出共用。
 */
@Composable
private fun ExportProgress(st: UiState, vm: MainViewModel, modifier: Modifier = Modifier) {
    val busy = st.exportBusy ?: return
    Column(modifier.fillMaxWidth()) {
        val pct = st.exportPct
        Text(if (pct != null) busy + " · " + (pct * 100).roundToInt() + "%" else busy, fontSize = 12.sp, color = Dim)
        Spacer(Modifier.height(4.dp))
        LinearProgressIndicator(progress = pct)
        TextButton(tr("取消导出"), onClick = { vm.cancelExport() }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
    }
}

/** 阶段 B12：结果区每一条的名字（按文件名后缀，见 [com.taocrypt.micmask.ResultTracks]） */
/**
 * 小标签：历史输入的「外部 / 录音」原来就是这个样式（11sp、同色 12% 底、圆角 6dp、左右 6dp 上下 1dp）。
 * 阶段 B14（用户 12-23 17:03）：抽成一个组件，历史结果和结果卡片的类型标签也用它，不另写一套。
 */
@Composable
private fun SmallTag(text: String, color: androidx.compose.ui.graphics.Color, modifier: Modifier = Modifier) {
    Text(text, fontSize = 11.sp, color = color, maxLines = 1,
        modifier = modifier.clip(RoundedCornerShape(6.dp)).background(color.copy(alpha = 0.12f)).padding(horizontal = 6.dp, vertical = 1.dp))
}

/**
 * 阶段 B13：输出类型标签（结果卡片「现在显示的是哪一条」和历史结果每一条共用）。
 * 阶段 B14：样式改用 [SmallTag]（和历史输入的「外部」一样，主题色），两处一起改，保持一致。
 * [short] = 历史结果列表里的短名（合并 / 变声人声 / 原人声 / 伴奏，用户 12-23 16:15），结果卡片仍用原来的名字。
 * 普通变声（没分离）的结果在历史列表里不加标签：用户允许二选一；「变声」在翻译表里已是底栏页名（Voice），英文界面会被译成「Voice」，
 * 而且大多数历史结果是这种，不加标签时分离出的几条反而更显眼。
 */
@Composable
private fun TrackTag(f: File, short: Boolean, modifier: Modifier = Modifier) {
    val t = if (short) trackShort(f) else trackLabel(f)
    if (t != null) SmallTag(t, MiuixTheme.colorScheme.primary, modifier)
}

private fun trackShort(f: File): String? = when (com.taocrypt.micmask.ResultTracks.kind(f.name)) {
    com.taocrypt.micmask.ResultTracks.Kind.MIX -> tr("合并")
    com.taocrypt.micmask.ResultTracks.Kind.VOCAL -> tr("变声人声")
    com.taocrypt.micmask.ResultTracks.Kind.VOCAL_ORIG -> withTier(tr("原人声"), f)
    com.taocrypt.micmask.ResultTracks.Kind.INST -> withTier(tr("伴奏"), f)
    com.taocrypt.micmask.ResultTracks.Kind.MAIN -> null
}

/** test4（用户 12-28）：分离出的伴奏 / 原人声标明来自哪一档（文件名 _std / _hq，见 ResultTracks.Tier）；test4 以前的文件不带 */
private fun withTier(base: String, f: File): String = com.taocrypt.micmask.ResultTracks.label(base, com.taocrypt.micmask.ResultTracks.tier(f.name),
    { tr("{0}（标准）", it) }, { tr("{0}（高质量）", it) })

private fun trackLabel(f: File): String = when (com.taocrypt.micmask.ResultTracks.kind(f.name)) {
    com.taocrypt.micmask.ResultTracks.Kind.MIX -> tr("合并结果")
    com.taocrypt.micmask.ResultTracks.Kind.VOCAL -> tr("变声人声")
    com.taocrypt.micmask.ResultTracks.Kind.VOCAL_ORIG -> withTier(tr("原人声"), f)
    com.taocrypt.micmask.ResultTracks.Kind.INST -> withTier(tr("伴奏"), f)
    com.taocrypt.micmask.ResultTracks.Kind.MAIN -> tr("变声结果")
}

/** 阶段 B12：灰开关被点时的说明（[com.taocrypt.micmask.GreyTip]；NPU 类不写芯片名） */
private fun greyText(w: com.taocrypt.micmask.GreyTip.Why): String = when (w) {
    com.taocrypt.micmask.GreyTip.Why.NO_SEP_MODEL -> tr("先下载或导入分离模型")
    com.taocrypt.micmask.GreyTip.Why.SEP_OFF -> tr("先打开「分离人声和伴奏」")
    com.taocrypt.micmask.GreyTip.Why.NPU_UNSUPPORTED -> tr("本机不支持此项")
    com.taocrypt.micmask.GreyTip.Why.NPU_NO_PACK -> tr("先下载 NPU 组件")
    com.taocrypt.micmask.GreyTip.Why.F0_ASTRA_CPU -> tr("音高算法是 AstraF0，只用 CPU，不需要 NPU")
    com.taocrypt.micmask.GreyTip.Why.BUSY -> tr("转换进行中，结束后再改")
    com.taocrypt.micmask.GreyTip.Why.SEP_HQ_MEM -> tr("本机内存不足 8 GB，高质量档不可用")
    com.taocrypt.micmask.GreyTip.Why.SEP_HQ_NO_NPU -> tr("高质量档暂不支持 NPU")
    else -> com.taocrypt.micmask.fileStartText(w) ?: ""
}

/**
 * 阶段 B12（用户 12-22 21:49）：禁用的 Switch 收不到点击，所以在整行外面盖一层：[enabled] 为 false 时这层接住点击并弹 Toast 说明原因（[why]），
 * 为 true 时不盖，行为和原来一样。文件变声页所有会灰掉的开关都包这一层。
 */
@Composable
private fun GreyTap(enabled: Boolean, why: com.taocrypt.micmask.GreyTip.Why?, content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    Box {
        content()
        if (!enabled) Box(Modifier.matchParentSize().clickable(interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null) {
            val t = greyText(why ?: com.taocrypt.micmask.GreyTip.Why.BUSY)
            runCatching { com.taocrypt.micmask.L.i("UI 文件变声：点了灰掉的开关 / 按钮，提示「$t」") }
            Toast.makeText(ctx, t, Toast.LENGTH_SHORT).show()
        })
    }
}

/** 阶段 B8：文件变声页数字滑块的手动输入（标题、单位、当前值、范围、步长、小数位、确定后写回） */
private class NumEdit(val title: String, val unit: String, val value: Float, val min: Float, val max: Float, val step: Float, val decimals: Int, val onOk: (Float) -> Unit)

/** SVC 引擎介绍里是否提「可以打开 NPU 加速」（阶段 B6 / S3 做了「NPU 加速」开关，已打开） */
private const val SVC_NPU_HINT = true

/** [OneLineButtons] 的一个按钮：文字、正常字号下的宽度比例、是否可点、点击 */
private class LineBtn(val text: String, val weight: Float, val enabled: Boolean, val primary: Boolean = false, val onClick: () -> Unit)

/**
 * 一排普通按钮，保证单行（阶段 B7，做法同 [OneLineChoice]）：正常字号下按 weight 分宽度；字体放大放不下时每个按内容变宽
 * （不换行、不缩字、不截断、不加省略号），整排可横向滚动。
 */
@Composable
private fun OneLineButtons(items: List<LineBtn>, modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val gap = 8.dp
        val total = items.sumOf { it.weight.toDouble() }.toFloat().coerceAtLeast(1f)
        val free = maxWidth - gap * (items.size - 1)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(gap)) {
            items.forEach { b ->
                Button(onClick = b.onClick, enabled = b.enabled, modifier = Modifier.widthIn(min = free * (b.weight / total)),
                    colors = if (b.primary) ButtonDefaults.buttonColorsPrimary() else ButtonDefaults.buttonColors(), minWidth = 0.dp,
                    insideMargin = PaddingValues(horizontal = 10.dp, vertical = 12.dp)) {
                    val fg = when {
                        b.primary -> if (b.enabled) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.disabledOnPrimaryButton
                        b.enabled -> MiuixTheme.colorScheme.onSecondaryVariant
                        else -> MiuixTheme.colorScheme.disabledOnSecondaryVariant
                    }
                    Text(b.text, color = fg, fontSize = MiuixTheme.textStyles.button.fontSize, fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

/**
 * 一排单选按钮，保证单行：正常字号下等分宽度；字体放大放不下时每个按内容变宽（不换行、不缩字、不截断），整排可横向滚动。
 */
@Composable
private fun OneLineChoice(items: List<String>, selected: Int, enabled: Boolean, onPick: (Int) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gap = 8.dp
        val cell = (maxWidth - gap * (items.size - 1)) / items.size
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(gap)) {
            items.forEachIndexed { i, nm ->
                val on = i == selected
                Button(onClick = { onPick(i) }, enabled = enabled, modifier = Modifier.widthIn(min = cell),
                    colors = if (on) ButtonDefaults.buttonColorsPrimary() else ButtonDefaults.buttonColors(),
                    minWidth = 0.dp, insideMargin = PaddingValues(horizontal = 8.dp, vertical = 12.dp)) {
                    val fg = when {
                        !enabled -> if (on) MiuixTheme.colorScheme.disabledOnPrimaryButton else MiuixTheme.colorScheme.disabledOnSecondaryVariant
                        on -> MiuixTheme.colorScheme.onPrimary
                        else -> MiuixTheme.colorScheme.onSecondaryVariant
                    }
                    Text(nm, color = fg, fontSize = MiuixTheme.textStyles.button.fontSize, fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

/**
 * feat/qnn-shim：长按触发 [onLong]，不吃掉普通点击（子组件照常收到点按）；长按后把这次手势剩下的事件消费掉，松手不再触发子组件的点击。
 */
private fun Modifier.longPressNoClick(onLong: () -> Unit): Modifier = this.pointerInput(Unit) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) { waitForUpOrCancellation(PointerEventPass.Initial) }
        if (up == null) {
            onLong()
            while (true) {
                val ev = awaitPointerEvent(PointerEventPass.Initial)
                ev.changes.forEach { it.consume() }
                if (ev.changes.all { !it.pressed }) break
            }
        }
    }
}
