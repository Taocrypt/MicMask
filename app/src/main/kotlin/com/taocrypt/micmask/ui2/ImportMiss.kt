package com.taocrypt.micmask.ui2

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.taocrypt.micmask.repo.ResourcePage
import com.taocrypt.micmask.tr
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.window.WindowDialog

/**
 * test13：「从文件导入场景预设」「导入机架」「导入皮肤」的文件选择器什么都没选就返回时，问一句「没有想导入的 xx？」，
 * 按钮跳到官网资源页「虚拟声卡」类目（[ResourcePage.VSC]）。[state] 的值 = 要显示的类别名（已翻译），null = 不显示。
 */
@Composable
internal fun rememberImportMiss(): MutableState<String?> = remember { mutableStateOf(null) }

@Composable
internal fun ImportMissDialog(state: MutableState<String?>) {
    val what = state.value ?: return
    val ctx = LocalContext.current
    WindowDialog(show = true, title = tr("没有想导入的{0}？", what), summary = tr("官网资源页「虚拟声卡」类目里有网盘分享，下载后回到这里导入。"),
        onDismissRequest = { state.value = null }) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(tr("取消"), onClick = { state.value = null }, modifier = Modifier.weight(1f))
            TextButton(tr("去官网资源页"), onClick = { state.value = null; openUrl(ctx, ResourcePage.url(ResourcePage.VSC)) }, modifier = Modifier.weight(1f),
                colors = ButtonDefaults.textButtonColorsPrimary())
        }
    }
}
