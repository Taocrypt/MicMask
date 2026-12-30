package com.taocrypt.micmask.ui2

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.taocrypt.micmask.MainViewModel
import com.taocrypt.micmask.tr
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.window.WindowDialog

/**
 * AstraF0 音高模型的下载确认框与「还缺模型」提示（实时 AI 变声「音高算法」和文件变声页「音高算法」共用，口径同 FCPE）。
 * 模型只从已添加的模型仓库下载（清单 pitch 段），不进 APK、不写死地址。
 */
@Composable
internal fun AstraF0DownloadDialog(vm: MainViewModel, onDismiss: () -> Unit, onStart: () -> Unit = {}, onImport: () -> Unit, onDone: (Boolean) -> Unit) {
    // 12-28：加「导入」。[onImport] 打开的选择器由调用处用 rememberPitchPicker 建在弹窗外（弹窗一点按钮就关、组合被移除，选择器放里面会收不到结果）
    WindowDialog(show = true, title = tr("下载 AstraF0 音高模型"), onDismissRequest = onDismiss) {
        Text(tr("AstraF0 需要从已添加的模型仓库额外下载约 4.4 MB 的模型（MIT 许可，来自 KdaiP/AstraF0，由 MicMask 转成 ONNX），下载后校验完整性，只存在本机。\n\n已经从官网资源下载页「RVC 基础模型」下好了 astraf0_fp32.onnx，也可以点「导入」选它。"), fontSize = 14.sp)
        // 12-28 用户：「本地导入」一行三个按钮被挤压，按钮名改为「导入」，仍是一行
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(tr("取消"), onClick = onDismiss, modifier = Modifier.weight(1f))
            TextButton(tr("导入"), onClick = { onDismiss(); onImport() }, modifier = Modifier.weight(1f))
            TextButton(tr("下载"), onClick = { onDismiss(); onStart(); vm.astraDownload(onDone) }, modifier = Modifier.weight(1f),
                colors = ButtonDefaults.textButtonColorsPrimary())
        }
    }
}

/** 仓库里拿不到 AstraF0（没有启用的仓库 / 仓库清单里没有）：仍用 RMVPE */
@Composable
internal fun AstraF0MissDialog(vm: MainViewModel) {
    val miss by vm.astraMiss.collectAsStateWithLifecycle()
    miss?.let { noRepo ->
        WindowDialog(show = true, title = tr("还缺 AstraF0 模型"), onDismissRequest = { vm.dismissAstraMiss() }) {
            Text(if (noRepo) tr("AstraF0 音高模型和基础模型一样，要从模型仓库下载，这台手机上还没有添加（或已全部关闭）模型仓库。\n\n请先到「设置 → 模型仓库」添加官方模型仓库，再回来选 AstraF0。现在仍用 RMVPE。")
                 else tr("已添加的模型仓库里没有 AstraF0 音高模型。\n\n请先到「设置 → 模型仓库」添加官方模型仓库（官方仓库提供 AstraF0），再回来选 AstraF0。现在仍用 RMVPE。"), fontSize = 14.sp)
            TextButton(tr("知道了"), onClick = { vm.dismissAstraMiss() }, modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                colors = ButtonDefaults.textButtonColorsPrimary())
        }
    }
}

/**
 * 12-28：FCPE / AstraF0 音高模型「导入」的文件选择器（[which] = "fcpe" / "astraf0"），返回打开选择器的函数。
 * 选择器结果交给 MainViewModel.pitchImport（按内置大小 + sha256 认，不看文件名）；没选 / 选错由 [PitchImportHelpDialog] 弹窗。
 */
@Composable
internal fun rememberPitchPicker(vm: MainViewModel, which: String, onDone: (Boolean) -> Unit): () -> Unit {
    val l = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> vm.pitchImport(which, u, onDone) }
    return { l.launch(arrayOf("*/*")) }
}

/** 音高模型导入没选文件 / 选错：和其它导入没选文件同一个弹窗（NoPickDialog），说明写明要下载哪个文件 */
@Composable
internal fun PitchImportHelpDialog(vm: MainViewModel) {
    val h by vm.pitchHelp.collectAsStateWithLifecycle()
    val x = h ?: return
    val astra = x.which == "astraf0"
    val desc = if (astra) tr("AstraF0 音高模型是官网资源下载页「RVC 基础模型」里的 astraf0_fp32.onnx（约 4.4 MB），也可以去腾讯频道的「素材分享」板块找，下好后回来点「导入」选它。")
        else tr("FCPE 音高模型是官网资源下载页「RVC 基础模型」里的 fcpe_q8.onnx（约 15 MB），也可以去腾讯频道的「素材分享」板块找，下好后回来点「导入」选它。")
    val title = when {
        x.msg.isNotEmpty() -> if (astra) tr("没能导入 AstraF0 音高模型") else tr("没能导入 FCPE 音高模型")
        astra -> tr("没有 AstraF0 音高模型文件？")
        else -> tr("没有 FCPE 音高模型文件？")
    }
    NoPickDialog(title, com.taocrypt.micmask.repo.ResourcePage.RVC_BASE, onDismiss = { vm.pitchHelp.value = null },
        desc = if (x.msg.isEmpty()) desc else x.msg + "\n\n" + desc)
}
