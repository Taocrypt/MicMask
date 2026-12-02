package com.taocrypt.micmask

import java.net.URI
import java.net.URLDecoder
import java.util.Base64

/**
 * QQ 频道 / 语音房链接（纯逻辑，便于单测）。
 *
 * `mqqguild://` 直接唤起 QQ 实测白屏，改用 QQ 网页里「加入频道」按钮实际唤起的 `mqqapi://forward/url`：
 * 让 QQ 用内置浏览器打开对应的 pd.qq.com 网页（[forward]）；唤起失败（没装 QQ 等）再用浏览器打开网页（[web]）。
 */
object QqLinks {
    /** 官方频道 MicMask001 的分享网页（与 QQ 网页「加入频道」一致的 qunpro/share 长链接，保留 attaContentID） */
    const val CHANNEL_WEB = "https://pd.qq.com/qqweb/qunpro/share?_wv=3&_wwv=128&appChannel=share" +
        "&attaContentID=52e2f61d5f1b4354a3fc33b79c39a447&biz=ka&businessType=9&from=246610" +
        "&inviteCode=2ShAXwM1bvp&mainSourceId=share&subSourceId=others"
    /** 官方频道以前用的短链（旧版本 / 远程下发仍可能出现，认出来统一换成 [CHANNEL_WEB]） */
    const val CHANNEL_SHORT = "https://pd.qq.com/s/0u1o5c1sow?b=9"
    private val CHANNEL_CODES = setOf("2ShAXwM1bvp", "0u1o5c1sow")

    /** 优先交给的 QQ 客户端包名（QQ、TIM） */
    val QQ_PACKAGES = listOf("com.tencent.mobileqq", "com.tencent.tim")

    /**
     * pd.qq.com 网页地址 → QQ 唤起地址，格式严格照 QQ 网页「加入频道」实测：
     * `mqqapi://forward/url?` + encodeURIComponent(`src_type=web&version=1&url_prefix=<标准Base64(网页地址)>&t=<毫秒>`) + `&plg_auth=1`
     * （Base64 为标准字母表、带 `=` 补齐；内层串整体按 encodeURIComponent 编码，`=`→%3D、`&`→%26，`+`/`/` 也会被编码；plg_auth=1 不编码）
     */
    fun forward(webUrl: String, nowMs: Long): String {
        val b64 = Base64.getEncoder().encodeToString(webUrl.toByteArray(Charsets.UTF_8))
        return "mqqapi://forward/url?" + encodeUriComponent("src_type=web&version=1&url_prefix=$b64&t=$nowMs") + "&plg_auth=1"
    }

    /** 与 JS encodeURIComponent 相同：只保留 A-Z a-z 0-9 - _ . ! ~ * ' ( )，其余按 UTF-8 百分号编码（大写十六进制） */
    fun encodeUriComponent(s: String): String {
        val sb = StringBuilder()
        for (b in s.toByteArray(Charsets.UTF_8)) {
            val c = (b.toInt() and 0xff)
            val ch = c.toChar()
            if (c < 0x80 && (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch in "-_.!~*'()")) sb.append(ch)
            else sb.append('%').append("0123456789ABCDEF"[c shr 4]).append("0123456789ABCDEF"[c and 15])
        }
        return sb.toString()
    }

    /**
     * 频道 / 语音房链接 → 对应 pd.qq.com 网页地址；不是频道 / 语音房链接返回 null。
     * - mqqguild:// 带 inviteCode：官方频道（新旧邀请码）→ [CHANNEL_WEB]，其他 → `https://pd.qq.com/s/<inviteCode>`；认不出目标 → [CHANNEL_WEB]
     * - https://pd.qq.com/...：官方频道旧短链 → [CHANNEL_WEB]，其他原样（如语音房 `https://pd.qq.com/s/329kebisgn?b=4`）
     */
    fun channelWeb(url: String): String? {
        val u = url.trim()
        if (u.startsWith("mqqguild:", ignoreCase = true)) {
            val code = u.substringAfter('?', "").split('&').firstNotNullOfOrNull { kv ->
                val k = kv.substringBefore('='); val v = kv.substringAfter('=', "")
                if (k.equals("inviteCode", true) && v.isNotEmpty()) runCatching { URLDecoder.decode(v, "UTF-8") }.getOrNull() else null
            }?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{4,64}")) }
            return if (code == null || code in CHANNEL_CODES) CHANNEL_WEB else "https://pd.qq.com/s/$code"
        }
        val host = runCatching { URI(u).takeIf { it.scheme.equals("https", true) || it.scheme.equals("http", true) }?.host }.getOrNull()
        if (host == null || !host.equals("pd.qq.com", ignoreCase = true)) return null
        val path = runCatching { URI(u).path }.getOrNull().orEmpty()
        return if (path.trimEnd('/').equals("/s/0u1o5c1sow", ignoreCase = true)) CHANNEL_WEB else u
    }

    /** 打开链接前的网页地址：频道 / 语音房链接换成 [channelWeb]，其他原样（兼容旧调用） */
    fun web(url: String): String = channelWeb(url) ?: url
}
