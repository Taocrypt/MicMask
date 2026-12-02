package com.taocrypt.micmask

import java.net.URLDecoder

/**
 * QQ 频道 / 语音房链接（纯逻辑，便于单测）。`mqqguild://` 直接唤起 QQ 时实测白屏，App 内一律打开 pd.qq.com 网页链接：
 * 网页链接装了 QQ 时系统可能交给 QQ 接管，否则用浏览器打开。
 */
object QqLinks {
    /** 官方频道 MicMask001 的分享链接 */
    const val CHANNEL_WEB = "https://pd.qq.com/s/0u1o5c1sow?b=9"

    /**
     * mqqguild:// 链接 → 对应网页链接：带 inviteCode（频道 / 语音房分享）→ `https://pd.qq.com/s/<inviteCode>`；
     * 其他 mqqguild 链接认不出目标 → 官方频道网页。不是 mqqguild 的链接原样返回。
     */
    fun web(url: String): String {
        val u = url.trim()
        if (!u.startsWith("mqqguild:", ignoreCase = true)) return url
        val code = u.substringAfter('?', "").split('&').firstNotNullOfOrNull { kv ->
            val k = kv.substringBefore('='); val v = kv.substringAfter('=', "")
            if (k.equals("inviteCode", true) && v.isNotEmpty()) runCatching { URLDecoder.decode(v, "UTF-8") }.getOrNull() else null
        }?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{4,64}")) }
        return when {
            code == null || CHANNEL_WEB.startsWith("https://pd.qq.com/s/$code?") -> CHANNEL_WEB
            else -> "https://pd.qq.com/s/$code"
        }
    }
}
