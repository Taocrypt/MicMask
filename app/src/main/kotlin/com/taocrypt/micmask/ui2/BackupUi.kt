package com.taocrypt.micmask.ui2

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.taocrypt.micmask.L
import com.taocrypt.micmask.MainViewModel
import com.taocrypt.micmask.UiState
import com.taocrypt.micmask.backup.BackupCodec
import com.taocrypt.micmask.backup.BackupManager
import com.taocrypt.micmask.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

private fun sizeText(b: Long) = if (b >= 1048576) "%.1f MB".format(b / 1048576.0) else "${(b + 1023) / 1024} KB"

/** 设置 → 其他 →「备份与恢复」（电池白名单下面）：纯本地，SAF 选位置，单个 zip，不含模型 */
@Composable
fun BackupRestorePreference(vm: MainViewModel, st: UiState) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<BackupCodec.Unpacked?>(null) }
    var restarted by remember { mutableStateOf(false) }

    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = tr("正在备份…")
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { BackupManager.backup(ctx, uri) } }
            busy = null
            r.onSuccess { d ->
                vm.toast(tr("备份完成：{0} 项设置、{1} 个文件，共 {2}", d.manifest.prefs.values.sum(), d.manifest.roots.values.sumOf { it.files }, sizeText(d.bytes)))
            }.onFailure {
                L.w("备份与恢复：备份失败 ${it.javaClass.simpleName}")
                vm.toast(tr("备份失败：{0}", it.message ?: it.javaClass.simpleName))
            }
        }
    }
    val opener = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = tr("正在读取备份…")
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { BackupManager.inspect(ctx, uri) } }
            busy = null
            r.onSuccess { pending = it }.onFailure {
                L.w("备份与恢复：读取备份失败 ${it.javaClass.simpleName}")
                vm.toast(if (it is BackupCodec.BadBackup) tr("不是有效的 MicMask 备份文件") else tr("读取备份失败：{0}", it.message ?: it.javaClass.simpleName))
            }
        }
    }

    ArrowPreference(title = tr("备份与恢复"), summary = tr("把设置、预设、音效、声纹等备份到本地文件，不含模型"), onClick = { menu = true })

    if (menu) WindowDialog(show = true, title = tr("备份与恢复"),
        summary = tr("备份全部自定义内容：设置、用户预设、模型仓库地址、音色别名与排序、音效、声纹录入、常用语音。不含模型和音色文件，也不含日志、录音和输出。文件只保存在你选的位置，不会上传。"),
        onDismissRequest = { if (busy == null) menu = false }) {
        Column {
            busy?.let { Text(it, fontSize = 13.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, modifier = Modifier.padding(bottom = 8.dp)) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton(tr("备份到文件"), enabled = busy == null, onClick = { saver.launch(BackupManager.defaultName()) }, modifier = Modifier.weight(1f))
                TextButton(tr("从文件恢复"), enabled = busy == null, onClick = { opener.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream", "*/*")) }, modifier = Modifier.weight(1f))
            }
            TextButton(tr("关闭"), enabled = busy == null, onClick = { menu = false }, modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                colors = ButtonDefaults.textButtonColorsPrimary())
        }
    }

    pending?.let { u ->
        val m = u.manifest
        val running = st.liveOn || com.taocrypt.micmask.inject.MicInjector.liveOn
        val c = m.counts
        WindowDialog(show = true, title = tr("从备份恢复"), onDismissRequest = { if (busy == null) { pending = null; BackupManager.discard(ctx) } }) {
            Column {
                val lines = buildList {
                    add(tr("备份时间：{0}", m.createdAt.ifBlank { "?" }))
                    add(tr("来自版本：{0}", m.appVersionName))
                    add(tr("设置项：{0} 个（其中用户预设 {1} 个、模型仓库 {2} 个、音色别名 {3} 个）",
                        u.prefs.values.sumOf { it.size }, c["userPresets"] ?: 0, c["repos"] ?: 0, c["voiceAliases"] ?: 0))
                    add(tr("音效 {0} 个文件 · 声纹 {1} 个文件 · 常用语音 {2} 个文件",
                        u.files["sounds"].orEmpty().size, u.files["voiceprint"].orEmpty().size, u.files["tts_library"].orEmpty().size))
                }
                Text(lines.joinToString("\n"), fontSize = 14.sp)
                if (BackupManager.fromNewer(m)) Text(tr("这个备份来自更新的版本，本机版本不认识的设置会被忽略，其余照常恢复。"),
                    fontSize = 13.sp, color = MiuixTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
                if (running) Text(tr("变声正在运行，恢复前会先停止变声。"), fontSize = 13.sp, color = MiuixTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
                Text(tr("恢复会覆盖本机当前的设置、预设、音效、声纹和常用语音（已下载的模型不受影响），完成后需要重启 App。"),
                    fontSize = 13.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, modifier = Modifier.padding(top = 8.dp))
                busy?.let { Text(it, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp)) }
                Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TextButton(tr("取消"), enabled = busy == null, onClick = { pending = null; BackupManager.discard(ctx) }, modifier = Modifier.weight(1f))
                    TextButton(tr("恢复"), enabled = busy == null, onClick = {
                        if (running) { L.i("备份与恢复：恢复前停止变声"); vm.stopAll() }
                        busy = tr("正在恢复…")
                        scope.launch {
                            val r = withContext(Dispatchers.IO) { runCatching { BackupManager.apply(ctx, u) } }
                            busy = null; pending = null
                            r.onSuccess { menu = false; restarted = true }.onFailure {
                                L.w("备份与恢复：恢复失败 ${it.javaClass.simpleName}")
                                BackupManager.discard(ctx)
                                vm.toast(tr("恢复失败：{0}。部分内容可能已写入，建议重新恢复一次", it.message ?: it.javaClass.simpleName))
                            }
                        }
                    }, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
                }
            }
        }
    }

    // 恢复完成：必须重启（内存里的设置还是旧的，继续用可能把旧值写回去），不给关闭
    if (restarted) WindowDialog(show = true, title = tr("恢复完成"), summary = tr("需要重启 App 才能生效。"), onDismissRequest = {}) {
        TextButton(tr("立即重启"), onClick = { BackupManager.restart(ctx) }, modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.textButtonColorsPrimary())
    }
}
