package com.taocrypt.micmask.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle

/*
 * 12-19（用户定）：公告正文的简单 Markdown，与手机 ui2/BeaconUi.kt 的 md() 同一子集，后台写一份两端显示一致：
 * 行首 # 标题（加粗）、行首 - / * 列表（变 •）、**粗体**、[文字](https://…) 链接（点了用浏览器打开）。
 * 其它记号原样显示；换行保留。用于关于页公告、公告弹窗、传音页横幅。
 */
private val inlineMd = Regex("""\*\*(.+?)\*\*|\[([^\]]+)]\((https?://[^)\s]+)\)""")

/** 纯函数（自测 / 预览用）：[link] 为链接样式 */
internal fun noticeMdOf(src: String, link: TextLinkStyles? = null): AnnotatedString = buildAnnotatedString {
    src.lines().forEachIndexed { i, raw ->
        if (i > 0) append('\n')
        var l = raw.trimEnd()
        val head = l.startsWith("#")
        when {
            head -> l = l.trimStart('#').trim()
            l.trimStart().startsWith("- ") || l.trimStart().startsWith("* ") -> l = "• " + l.trimStart().drop(2)
        }
        val start = length
        var pos = 0
        for (m in inlineMd.findAll(l)) {
            append(l.substring(pos, m.range.first))
            val bold = m.groups[1]?.value
            if (bold != null) withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(bold) }
            else {
                val url = m.groupValues[3]
                withLink(LinkAnnotation.Url(url, link) { openUrl(url) }) { append(m.groupValues[2]) }
            }
            pos = m.range.last + 1
        }
        append(l.substring(pos))
        if (head) addStyle(SpanStyle(fontWeight = FontWeight.Bold), start, length)
    }
}

@Composable
internal fun noticeMd(src: String): AnnotatedString {
    val c = pri()
    return remember(src, c) { noticeMdOf(src, TextLinkStyles(SpanStyle(color = c))) }
}
