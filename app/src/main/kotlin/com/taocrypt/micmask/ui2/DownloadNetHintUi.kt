package com.taocrypt.micmask.ui2

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.taocrypt.micmask.repo.DownloadNetHint
import com.taocrypt.micmask.tr
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.window.WindowDialog

/** dl-net-hint：下载慢 / 中断的网络说明（同一次下载只弹一次；反馈分流选「下载慢 / 中断」也打开它）。App 内不写备用仓库地址 */
@Composable
internal fun DownloadNetHintDialog(openRepo: () -> Unit) {
    var show by DownloadNetHint.show
    if (!show) return
    val ctx = LocalContext.current
    WindowDialog(show = true, title = tr("下载慢或中断？"), onDismissRequest = { show = false }) {
        Text(tr("这通常是网络问题，与 App 无关。可以试试："), fontSize = 14.sp)
        listOf(
            tr("1. 换用备用仓库：在模型仓库设置里添加或切换，地址可在 QQ 群或腾讯频道获取"),
            tr("2. 换个网络，比如改用移动数据（很多用户反馈会变快）"),
            tr("3. 去腾讯频道「素材分享」板块，搜 #基础模型 下载两个基础模型，再下载需要的音色模型，回 App 导入"),
        ).forEach { Text(it, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp)) }
        TextButton(tr("打开模型仓库设置"), onClick = { show = false; openRepo() }, modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
        TextButton(tr("去腾讯频道"), onClick = { openQqChannel(ctx) }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
        TextButton(tr("知道了"), onClick = { show = false }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            colors = ButtonDefaults.textButtonColorsPrimary())
    }
}
