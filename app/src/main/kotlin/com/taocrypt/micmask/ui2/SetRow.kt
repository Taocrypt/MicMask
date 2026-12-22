package com.taocrypt.micmask.ui2

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.taocrypt.micmask.tr
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** test12：设置行 = 标题 + 副标题（当前值，单行省略）+ 右侧小按钮（皮肤编辑器、声卡页 JamesDSP 脚本行共用） */
@Composable
internal fun SetRow(title: String, value: String?, modifier: Modifier = Modifier, actions: @Composable () -> Unit) {
    Row(modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(value ?: tr("无"), fontSize = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) { actions() }
    }
}

/** 设置行右侧的小号按钮：[primary] 实心主色；[outline] 描边（透明底）；否则浅色底 */
@Composable
internal fun SmallBtn(t: String, primary: Boolean = false, outline: Boolean = false, onClick: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    val base = Modifier.clip(shape)
    val m = when {
        primary -> base.background(MiuixTheme.colorScheme.primary)
        outline -> base.border(1.dp, MiuixTheme.colorScheme.primary, shape).background(Color.Transparent)
        else -> base.background(MiuixTheme.colorScheme.secondaryContainer)
    }
    Text(t, m.clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 5.dp), fontSize = 13.sp, maxLines = 1,
        color = when { primary -> MiuixTheme.colorScheme.onPrimary; outline -> MiuixTheme.colorScheme.primary; else -> MiuixTheme.colorScheme.onSecondaryContainer })
}
