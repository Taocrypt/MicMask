package com.taocrypt.micmask.ui2

import android.content.Context
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.taocrypt.micmask.tr
import micmask.core.PinyinSearch
import top.yukonga.miuix.kmp.basic.TextField

/**
 * TTS 页列表（常用语音、生成历史、GSV / Ming 音色）的搜索：原文或拼音（全拼 / 首字母，多音字各读音都算）。
 * 读音表用 TTS 前端的 charmap.txt（APK assets），第一次搜索时才加载。
 */
internal object TtsSearch {
    /** 条目数达到这个数才显示搜索框 */
    const val MIN_ITEMS = 4
    @Volatile private var ps: PinyinSearch? = null

    private fun get(ctx: Context): PinyinSearch? = ps ?: synchronized(this) {
        ps ?: runCatching { ctx.assets.open("tts/charmap.txt").use { PinyinSearch.load(it) } }.getOrNull()?.also { ps = it }
    }

    fun <T> filter(ctx: Context, items: List<T>, query: String, text: (T) -> String): List<T> {
        if (query.isBlank()) return items
        val p = get(ctx)
        return items.filter { val t = text(it); p?.matches(t, query) ?: t.contains(query.trim(), ignoreCase = true) }
    }
}

/** 列表上方的搜索框；条目少于 [TtsSearch.MIN_ITEMS] 时不显示 */
@Composable
internal fun TtsSearchField(count: Int, query: String, onChange: (String) -> Unit) {
    if (count < TtsSearch.MIN_ITEMS && query.isEmpty()) return
    TextField(value = query, onValueChange = { onChange(it.take(40)) }, label = tr("搜索（原文或拼音首字母，如 nh = 你好）"), singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp))
}

@Composable
internal fun <T> rememberTtsFilter(items: List<T>, query: String, text: (T) -> String): List<T> {
    val ctx = LocalContext.current
    return androidx.compose.runtime.remember(items, query) { TtsSearch.filter(ctx, items, query, text) }
}
