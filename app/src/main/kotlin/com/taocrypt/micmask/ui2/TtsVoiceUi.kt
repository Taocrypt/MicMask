package com.taocrypt.micmask.ui2

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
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
import com.taocrypt.micmask.GsvVoices
import com.taocrypt.micmask.MainViewModel
import com.taocrypt.micmask.UiState
import com.taocrypt.micmask.tr
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Delete
import top.yukonga.miuix.kmp.icon.extended.Pause
import top.yukonga.miuix.kmp.icon.extended.Play
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

/**
 * GPT-SoVITS 音色卡片：内置音色（四种语气）+ 自定义音色（[GsvVoices]），选择 / 试听参考 / 改名 / 删除 / 新建。
 * 选中的音色写进主配置（ttsGsvVoice），TTS 页、系统 TTS、本机接口共用。
 */
@Composable
internal fun GsvVoiceCard(st: UiState, vm: MainViewModel, onImportModels: () -> Unit) {
    val ctx = LocalContext.current
    val clip = ClipPlayer.app
    val t = st.ts
    var newOpen by remember { mutableStateOf(false) }
    var renameId by remember { mutableStateOf<GsvVoices.Entry?>(null) }
    var delId by remember { mutableStateOf<GsvVoices.Entry?>(null) }
    SmallTitle(tr("GSV 音色"))
    Card(Modifier.fillMaxWidth().padding(Pad2)) {
        Column(Modifier.padding(vertical = 8.dp)) {
            VoiceRow(t.gsvVoice.isEmpty(), tr("内置音色"), tr("四种语气可选（见下方「语气」）"), !st.ttsBusy && t.gsvVoiceBusy.isEmpty()) { vm.setGsvVoice("") }
            var q by remember { mutableStateOf("") }
            TtsSearchField(t.gsvVoices.size, q) { q = it }
            rememberTtsFilter(t.gsvVoices, q) { it.name + " " + it.text }.forEach { v ->
                val sel = v.id == t.gsvVoice
                val f = GsvVoices.clipFile(ctx, v.id)
                val key = ClipKeys.ttsVoice(v.id)
                Row(Modifier.fillMaxWidth().clickable(enabled = !sel && !st.ttsBusy && t.gsvVoiceBusy.isEmpty()) { vm.setGsvVoice(v.id) }
                    .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text((if (sel) "● " else "○ ") + v.name, fontSize = 15.sp, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal)
                        Text(tr("%.1f 秒 · %s").format(v.seconds, v.text), fontSize = 11.sp, color = Dim, maxLines = 1)
                    }
                    if (f.isFile) IconButton(onClick = { vm.stopTtsStream(); clip.toggle(ctx, key, f) }) {
                        Icon(if (clip.isPlaying(key)) MiuixIcons.Pause else MiuixIcons.Play, tr("试听参考"))
                    }
                    Text(tr("改名"), Modifier.clickable { renameId = v }.padding(horizontal = 8.dp, vertical = 6.dp), fontSize = 13.sp, color = MiuixTheme.colorScheme.primary)
                    IconButton(onClick = { delId = v }, enabled = !st.ttsBusy) { Icon(MiuixIcons.Delete, tr("删除"), tint = Color(0xFFE5484D)) }
                }
            }
            Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                if (t.gsvVoiceBusy.isNotEmpty()) Text(t.gsvVoiceBusy, fontSize = 13.sp, color = MiuixTheme.colorScheme.primary)
                Text(if (t.gsvVoiceModels) tr("用一段 3–10 秒的清晰人声建音色，要填它说的原话（中文、英文或中英混合）。合成时模仿这段录音的音色和语气。")
                     else tr("建音色还需要两个模型（{0}、{1}，约 {2} MB），在模型仓库或「GPT-SoVITS 基础模型」包里，用「导入模型」导入。",
                        GsvVoices.SSL_MODEL, GsvVoices.SV_MODEL, GsvVoices.MODELS_MB),
                    Modifier.padding(top = 4.dp), fontSize = 12.sp, color = Dim)
                Spacer(Modifier.height(8.dp))
                if (t.gsvVoiceModels) TextButton(tr("新建音色"), onClick = { vm.discardRefClip(); newOpen = true },
                    enabled = t.gsvVoiceBusy.isEmpty() && !st.ttsBusy, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
                else TextButton(if (st.importing) tr("导入 {0}…", st.importDone) else tr("导入模型"), onClick = onImportModels,
                    enabled = !st.importing && st.dlId == null, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
    if (newOpen) NewVoiceDialog(st, vm, tr("新建 GSV 音色"), defaultName = remember { vm.gsvDefaultVoiceName() }, gsv = true,
        onDismiss = { newOpen = false; vm.discardRefClip() }) { name, text -> vm.createGsvVoice(name, text); newOpen = false }
    renameId?.let { v ->
        var name by remember(v.id) { mutableStateOf(v.name) }
        WindowDialog(show = true, title = tr("音色改名"), onDismissRequest = { renameId = null }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TextField(value = name, onValueChange = { name = it.take(24) }, label = tr("名称"), singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(tr("取消"), onClick = { renameId = null }, modifier = Modifier.weight(1f))
                    TextButton(tr("保存"), onClick = { vm.renameGsvVoice(v.id, name); renameId = null }, enabled = name.isNotBlank(),
                        modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
                }
            }
        }
    }
    delId?.let { v ->
        WindowDialog(show = true, title = tr("删除音色「{0}」", v.name), summary = tr("删除后用它合成的历史和常用语音还在，但不能再用这个音色合成。"), onDismissRequest = { delId = null }) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(tr("取消"), onClick = { delId = null }, modifier = Modifier.weight(1f))
                TextButton(tr("删除"), onClick = { clip.stopIf { it == ClipKeys.ttsVoice(v.id) }; vm.deleteGsvVoice(v.id); delId = null },
                    modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
}

@Composable
private fun VoiceRow(sel: Boolean, title: String, sub: String, enabled: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled && !sel, onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text((if (sel) "● " else "○ ") + title, fontSize = 15.sp, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal)
            Text(sub, fontSize = 11.sp, color = Dim)
        }
    }
}

/**
 * 新建音色对话框（GSV / Ming 共用）：参考片段（选文件或录音，可试听、重录）+ 名称 + 原话。
 * [gsv] 时按 GSV 上游的 3–10 秒检查时长；Ming 只要求 ≥ 2 秒（超过 10 秒截断）。
 */
@Composable
internal fun NewVoiceDialog(st: UiState, vm: MainViewModel, title: String, defaultName: String, gsv: Boolean,
                            onDismiss: () -> Unit, onCreate: (name: String, text: String) -> Unit) {
    var name by remember { mutableStateOf(defaultName) }
    var text by remember { mutableStateOf("") }
    val c = st.ts.refClip
    val recording = st.ts.refRecMs >= 0
    val minSec = if (gsv) GsvVoices.MIN_SEC else com.taocrypt.micmask.MingVoices.MIN_SEC.toFloat()
    val okLen = c != null && c.seconds >= minSec
    WindowDialog(show = true, title = title, summary = tr("录一段或选一段 3–10 秒的清晰人声，再填它说的原话，越准越像"),
        onDismissRequest = { if (!recording) onDismiss() }) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            RefClipBox(st, vm, gsv)
            TextField(value = name, onValueChange = { name = it.take(24) }, label = tr("名称"), singleLine = true)
            TextField(value = text, onValueChange = { text = it.take(200) }, label = if (gsv) tr("参考音频里说的原话（中文 / 英文 / 中英混合）") else tr("参考音频的文字"))
            Text(tr("只用你本人或已取得本人同意的声音，不得用于冒充、诈骗或侵犯他人权益。"), fontSize = 11.sp, color = Dim)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(tr("取消"), onClick = onDismiss, enabled = !recording, modifier = Modifier.weight(1f))
                TextButton(tr("建立"), onClick = { onCreate(name.ifBlank { defaultName }, text) },
                    enabled = okLen && !recording && text.isNotBlank(), modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
}

/** 参考片段：录音（16 kHz 优先，满 10 秒自动停，计时 + 电平）/ 选文件；有片段后显示时长检查、试听、重录 / 换一个 */
@Composable
private fun RefClipBox(st: UiState, vm: MainViewModel, gsv: Boolean) {
    val ctx = LocalContext.current
    val clip = ClipPlayer.app
    val t = st.ts
    val c = t.refClip
    val recording = t.refRecMs >= 0
    var rationale by remember { mutableStateOf(false) }
    var denied by remember { mutableStateOf(false) }
    val perm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) vm.startRefRec() else denied = true }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) vm.pickRefClip(u) }
    fun record() {
        clip.stopIf { it.startsWith(ClipKeys.TTS + "ref|") }
        // 没权限时先在对话框里说明用途（不叠第二个弹窗），用户点「继续」再弹系统授权
        if (vm.hasMicPermission()) vm.startRefRec() else rationale = true
    }
    Column {
        if (recording) {
            val maxMs = (GsvVoices.MAX_SEC * 1000).toLong()
            Text(tr("录音中 {0} / {1} 秒", "%.1f".format(t.refRecMs / 1000f), GsvVoices.MAX_SEC.toInt()), fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(4.dp))
            LinearProgressIndicator(progress = (t.refRecMs.toFloat() / maxMs).coerceIn(0f, 1f))
            Text(tr("音量"), fontSize = 11.sp, color = Dim, modifier = Modifier.padding(top = 4.dp))
            LinearProgressIndicator(progress = t.refRecLevel.coerceIn(0f, 1f))
            Text(tr("满 10 秒自动停。照着要填的原话念，别有背景音乐和杂音。"), fontSize = 11.sp, color = Dim, modifier = Modifier.padding(top = 4.dp))
            Spacer(Modifier.height(6.dp))
            TextButton(tr("停止录音"), onClick = { vm.stopRefRec() }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
        } else if (c != null) {
            val key = ClipKeys.ttsRef(c.file)
            val min = if (gsv) GsvVoices.MIN_SEC else com.taocrypt.micmask.MingVoices.MIN_SEC.toFloat()
            val warn = when {
                c.seconds < min -> tr("有效语音只有 %.1f 秒，至少要 %d 秒，请重录或换一段").format(c.seconds, min.toInt())
                c.seconds > GsvVoices.MAX_SEC -> tr("有效语音 %.1f 秒，超过 10 秒，只会用前 10 秒；原话也只填前 10 秒说的").format(c.seconds)
                c.peakDb < -30f -> tr("声音太小，建议靠近麦克风重录")
                c.peakDb > -0.2f -> tr("音量过大可能削波，建议离麦克风远一点重录")
                else -> null
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text((if (c.recorded) tr("录音") else tr("所选音频")) + tr(" · 有效 %.1f 秒").format(c.seconds), fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    if (c.rawSeconds - c.seconds > 0.3f) Text(tr("已去掉首尾静音（原长 %.1f 秒）").format(c.rawSeconds), fontSize = 11.sp, color = Dim)
                }
                IconButton(onClick = { vm.stopTtsStream(); clip.toggle(ctx, key, c.file) }) { Icon(if (clip.isPlaying(key)) MiuixIcons.Pause else MiuixIcons.Play, tr("试听")) }
            }
            if (warn != null) Text(warn, fontSize = 12.sp, color = if (c.seconds < min) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.primary)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(tr("重录"), onClick = { record() }, modifier = Modifier.weight(1f))
                TextButton(tr("换一个文件"), onClick = { clip.stopIf { it.startsWith(ClipKeys.TTS + "ref|") }; picker.launch(arrayOf("audio/*")) }, modifier = Modifier.weight(1f))
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(tr("录音"), onClick = { record() }, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
                TextButton(tr("选择音频"), onClick = { picker.launch(arrayOf("audio/*")) }, modifier = Modifier.weight(1f))
            }
        }
        if (rationale && !recording) Column(Modifier.padding(top = 6.dp)) {
            Text(tr("录音建音色要用麦克风。录音只存在手机里，只用来建这个音色。"), fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(tr("取消"), onClick = { rationale = false }, modifier = Modifier.weight(1f))
                TextButton(tr("允许麦克风"), onClick = { rationale = false; denied = false; perm.launch(android.Manifest.permission.RECORD_AUDIO) },
                    modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
        if (denied) Text(tr("没有麦克风权限，无法录音。可以在系统设置里给 MicMask 开麦克风权限，或改用「选择音频」。"),
            fontSize = 12.sp, color = MiuixTheme.colorScheme.error, modifier = Modifier.padding(top = 4.dp))
    }
}
