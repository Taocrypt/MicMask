package com.taocrypt.micmask.ui2

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.taocrypt.micmask.GsvVoices
import com.taocrypt.micmask.MainViewModel
import com.taocrypt.micmask.RefFeatureStore
import com.taocrypt.micmask.TtsAssetStore
import com.taocrypt.micmask.UiState
import com.taocrypt.micmask.tr
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference

/**
 * 文字转语音的二级页「模型管理」：GPT-SoVITS 模型（状态 / 从仓库下载 / 导入 / 删除）、可选模型包（状态 / 从模型仓库下载，2026-12-31）、M5 离线模型。
 * 原来都在 TtsPage 长页面底部，2026-12-31 拆出来；逻辑全在 MainViewModel，没改。
 */
@Composable
internal fun TtsModelsPage(vm: MainViewModel, st: UiState) {
    val clip = ClipPlayer.app
    LaunchedEffect(Unit) { vm.refreshTtsModels(); if (st.repoTtsSize == 0L && st.repoUrl.isNotBlank()) vm.refreshRepo() }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { vm.importTtsFiles(it) }
    var delOpen by remember { mutableStateOf(false) }
    val dl = st.dlId == "tts"
    val delBytes = remember(st.ttsModelItems, st.ttsReady) { vm.ttsModelBytes() }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 24.dp)) {
        com.taocrypt.micmask.ui2.chrome.ChromeTopSpacer()

        // ---- GPT-SoVITS ----
        SmallTitle(tr("GPT-SoVITS 模型"))
        Card(Modifier.fillMaxWidth().padding(Pad2)) {
            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp)) {
                if (st.ttsReady && !dl) {
                    Text(tr("已就绪"), fontWeight = FontWeight.SemiBold)
                    Text(tr("共约 {0} MB", "%.0f".format(delBytes / 1048576.0)), fontSize = 13.sp, color = Dim)
                    val ctxZh = LocalContext.current
                    // 早装好模型的：仓库里有中文内置参考音而本机没有时，单独补下（基础下载本来就带）
                    val zhReady = remember(st.ttsModelItems, st.importing, st.dlId) { RefFeatureStore.zhReady(ctxZh) }
                    val zhBytes = remember(st.repoTtsSize) { vm.repoZhRefBytes() }
                    if (!zhReady && zhBytes > 0) {
                        Spacer(Modifier.height(6.dp))
                        TextButton(tr("下载中文内置参考音（约 {0} MB）", "%.1f".format(zhBytes / 1048576.0)), onClick = { vm.downloadTtsZhRefs() },
                            enabled = st.dlId == null && !st.importing, modifier = Modifier.fillMaxWidth())
                    }
                } else {
                    Text(tr("合成模型未就绪"), fontWeight = FontWeight.SemiBold)
                    val miss = st.ttsMissing.size + (RefFeatureStore.EMOTIONS.size - st.ttsRefsReady.size)
                    Text(tr("还缺 {0} 个文件。从模型仓库一键下载（只下缺的），或导入模型 zip / 文件。", miss), fontSize = 13.sp, color = Dim)
                    if (dl) {
                        Spacer(Modifier.height(10.dp))
                        LinearProgressIndicator(progress = st.dlProgress)
                        Text("%.0f%%  %s".format(st.dlProgress * 100, st.dlName), fontSize = 12.sp, color = Dim)
                    }
                    Spacer(Modifier.height(10.dp))
                    TextButton(
                        when { dl -> tr("下载中…"); st.repoTtsSize > 0 -> tr("从仓库下载（%.0f MB）").format(st.repoTtsSize / 1048576f); st.repoLoading -> tr("读取仓库…"); else -> tr("从仓库下载") },
                        onClick = { vm.downloadTts() }, enabled = st.dlId == null && !st.repoLoading,
                        modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
                }
            }
            // 模型装好后也能导入：替换 / 更新模型文件，或补上建音色模型（同名文件覆盖，先释放引擎）
            ArrowPreference(title = if (st.importing) tr("导入 {0}…", st.importDone) else tr("导入模型"),
                summary = tr("选模型 zip 或单个文件，同名文件会被替换；也用来导入建音色模型、多音字模型、英文前端包和 INT8 声码器（包里带 SHA256SUMS 时自动校验）"),
                enabled = !st.importing && st.dlId == null && !st.ttsBusy, onClick = { picker.launch(arrayOf("*/*")) })
            if (delBytes > 0 && !dl) ArrowPreference(title = tr("删除合成模型"),
                summary = tr("约 {0} MB，生成历史保留", "%.0f".format(delBytes / 1048576.0)), onClick = { delOpen = true })
        }
        // 推荐位 model_download：TTS 模型下载中显示在进度卡片下方，下载结束自动收起
        if (dl) BeaconSlotCard("model_download", st.liveOn, Modifier.fillMaxWidth().padding(Pad2).padding(top = 12.dp))

        // ---- 可选模型包 ----
        SmallTitle(tr("可选模型包"))
        Card(Modifier.fillMaxWidth().padding(Pad2)) {
            Column(Modifier.padding(vertical = 6.dp)) {
                val g2pwOk = remember(st.ttsModelItems, st.importing) { vm.ttsG2pwReady() }
                Text(if (g2pwOk) tr("多音字模型（G2PW）：已装，中文多音字按整句上下文判读（如「银行 / 行走」「长大 / 很长」）")
                     else tr("多音字模型（G2PW，可选，约 {0} MB）：未装，多音字按词典读。导入「GPT-SoVITS 多音字模型」包（g2pw.onnx + g2pw_meta.txt）后自动启用", TtsAssetStore.G2PW_MB),
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp), fontSize = 12.sp, color = Dim)
                if (!g2pwOk) TtsPackDownload(vm, st, com.taocrypt.micmask.repo.ModelRepo.PACK_G2PW, tr("多音字模型"))
                val q8Ok = remember(st.ttsModelItems, st.importing) { vm.ttsVitsInt8Ready() }
                Text(if (q8Ok) tr("INT8 声码器（vits_int8.onnx）：已装，合成更快（可在「高级参数」里关掉）")
                     else tr("INT8 声码器（可选，约 {0} MB）：未装。手机合成跟不上播放（段与段之间卡顿）时，导入「GPT-SoVITS INT8 声码器」包（{1}）可快约一倍", TtsAssetStore.VITS_INT8_MB, TtsAssetStore.VITS_INT8_PACK),
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp), fontSize = 12.sp, color = Dim)
                val enOk = remember(st.ttsModelItems, st.importing) { vm.ttsEnReady() }
                Text(if (enOk) tr("英文前端包：已装，可读英文和中英混合文本")
                     else tr("英文前端包（可选，约 {0} MB）：未装，英文单词会略过、只读中文。要读英文或中英混合，导入「GPT-SoVITS 英文前端」包（{1}）", TtsAssetStore.EN_MB, TtsAssetStore.EN_PACK),
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp), fontSize = 12.sp, color = Dim)
                if (!enOk) TtsPackDownload(vm, st, com.taocrypt.micmask.repo.ModelRepo.PACK_EN, tr("英文前端包"))
                Text(if (st.ts.gsvVoiceModels) tr("建音色模型：已装，可以用自己的录音建 GSV 音色")
                     else tr("建音色还需要两个模型（{0}、{1}，约 {2} MB），在模型仓库或「GPT-SoVITS 基础模型」包里，用「导入模型」导入。",
                        GsvVoices.SSL_MODEL, GsvVoices.SV_MODEL, GsvVoices.MODELS_MB),
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp), fontSize = 12.sp, color = Dim)
                if (!st.ts.gsvVoiceModels) TtsPackDownload(vm, st, com.taocrypt.micmask.repo.ModelRepo.PACK_VOICE, tr("建音色模型"))
                // SoVITS 声码器上 NPU（实验，2026-12-31）：只在骁龙 8 Gen 2+ / 支持 NPU 的天玑上显示
                val npuSoc = remember { com.taocrypt.micmask.M5NpuStore.socSupported() }
                if (npuSoc) {
                    val npuCtx = LocalContext.current
                    val npuOk = remember(st.ttsModelItems, st.importing, st.dlId) { com.taocrypt.micmask.GsvNpuStore.ready(npuCtx) }
                    Text(if (npuOk) tr("NPU 声码器包：已装，可在「高级参数」里打开「SoVITS 声码器用 NPU（实验）」")
                         else tr("NPU 声码器包（实验，约 {0} MB）：未装。装了以后 SoVITS 声码器可以放到 NPU 上跑（未经真机验证），导入「{1}」或从仓库下载",
                            com.taocrypt.micmask.GsvNpuStore.packMb(), com.taocrypt.micmask.GsvNpuStore.PACK),
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp), fontSize = 12.sp, color = Dim)
                    if (!npuOk) TtsPackDownload(vm, st, com.taocrypt.micmask.repo.ModelRepo.PACK_NPU, tr("NPU 声码器包"))
                }
            }
        }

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

/**
 * 可选模型包的「从模型仓库下载」：启用的仓库里有这个包（清单 "ttsPacks"）才显示按钮，下载中显示进度；
 * 没有仓库提供时只给一行提示（用「导入模型」导入）。[label] 同时用作通知标题和完成 / 失败提示。
 */
@Composable
private fun TtsPackDownload(vm: MainViewModel, st: UiState, id: String, label: String) {
    val size = st.repoTtsPacks[id]
    val dl = st.dlId == "ttspack:$id"
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 6.dp)) {
        if (size == null) {
            Text(if (st.repoLoading) tr("读取仓库…") else tr("启用的模型仓库里没有这个包，请用上面的「导入模型」导入"), fontSize = 11.sp, color = Dim)
            return@Column
        }
        if (dl) {
            LinearProgressIndicator(progress = st.dlProgress)
            Text("%.0f%%  %s".format(st.dlProgress * 100, st.dlName), fontSize = 12.sp, color = Dim)
        }
        TextButton(if (dl) tr("下载中…") else tr("从模型仓库下载（{0} MB）", "%.0f".format(size / 1048576.0)),
            onClick = { vm.downloadTtsPack(id, label) }, enabled = st.dlId == null && !st.importing && !st.repoLoading,
            modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
    }
}

/** 文字转语音的二级页「接口」：远程服务设置、本机 HTTP 接口 / 局域网 / 令牌、系统文字转语音引擎、自测 */
@Composable
internal fun TtsApiPage(vm: MainViewModel, st: UiState) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 24.dp)) {
        com.taocrypt.micmask.ui2.chrome.ChromeTopSpacer()
        RemoteConfigCard(st, vm)
        if (st.ts.backend != com.taocrypt.micmask.TtsHub.REMOTE) Text(tr("在「合成引擎」里选「远程服务」时才用这里的设置"),
            Modifier.padding(horizontal = 16.dp).padding(top = 6.dp), fontSize = 12.sp, color = Dim)
        ExternalApiCard(st, vm)
    }
}

@Composable
internal fun RemoteConfigCard(st: UiState, vm: MainViewModel) {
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
internal fun ExternalApiCard(st: UiState, vm: MainViewModel) {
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

