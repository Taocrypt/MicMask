package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** QQ 频道 / 语音房：先 mqqapi://forward/url 唤起 QQ 打开 pd.qq.com 网页，失败回退网页（mqqguild 唤起白屏，不再使用） */
class QqLinksTest {
    private val sampleWeb = "https://pd.qq.com/qqweb/qunpro/share?_wv=3&_wwv=128&appChannel=share&attaContentID=52e2f61d5f1b4354a3fc33b79c39a447&biz=ka&businessType=9&from=246610&inviteCode=2ShAXwM1bvp&mainSourceId=share&subSourceId=others"

    @Test fun channelUsesLongShareLink() {
        assertEquals(sampleWeb, QqLinks.CHANNEL_WEB)
        assertEquals(QqLinks.CHANNEL_WEB, com.taocrypt.micmask.ui2.AboutLinks.QQ_CHANNEL)
        assertEquals("MicMask001", com.taocrypt.micmask.ui2.AboutLinks.QQ_CHANNEL_NO)
    }

    /** 用户在真机 QQ 网页里抓到的「加入频道」唤起地址（t=1796231926962），逐字节一致 */
    @Test fun forwardMatchesCapturedSample() {
        val expected = "mqqapi://forward/url?src_type%3Dweb%26version%3D1%26url_prefix%3D" +
            "aHR0cHM6Ly9wZC5xcS5jb20vcXF3ZWIvcXVucHJvL3NoYXJlP193dj0zJl93d3Y9MTI4JmFwcENoYW5uZWw9c2hhcmUmYXR0YUNvbnRlbnRJRD01MmUyZjYxZDVmMWI0MzU0YTNmYzMzYjc5YzM5YTQ0NyZiaXo9a2EmYnVzaW5lc3NUeXBlPTkmZnJvbT0yNDY2MTAmaW52aXRlQ29kZT0yU2hBWHdNMWJ2cCZtYWluU291cmNlSWQ9c2hhcmUmc3ViU291cmNlSWQ9b3RoZXJz" +
            "%26t%3D1796231926962&plg_auth=1"
        assertEquals(expected, QqLinks.forward(sampleWeb, 1796231926962L))
        // Base64 部分解码回原网页地址
        val b64 = expected.substringAfter("url_prefix%3D").substringBefore("%26t%3D")
        assertEquals(sampleWeb, String(java.util.Base64.getDecoder().decode(b64), Charsets.UTF_8))
    }

    @Test fun forwardPaddingAndSpecialChars() {
        // 长度不是 3 的倍数时带 '=' 补齐，补齐号也随内层串编码成 %3D
        val f = QqLinks.forward("https://pd.qq.com/s/329kebisgn?b=4", 1L)
        assertEquals("mqqapi://forward/url?src_type%3Dweb%26version%3D1%26url_prefix%3DaHR0cHM6Ly9wZC5xcS5jb20vcy8zMjlrZWJpc2duP2I9NA%3D%3D%26t%3D1&plg_auth=1", f)
        // encodeURIComponent 规则：+ / 被编码，unreserved 原样
        assertEquals("a%2Bb%2Fc%3D-_.!~*'()", QqLinks.encodeUriComponent("a+b/c=-_.!~*'()"))
    }

    @Test fun mqqguildMappedToWeb() {
        // 以前 App 里用的频道唤起链接（旧邀请码）、新邀请码 → 官方频道网页
        assertEquals(QqLinks.CHANNEL_WEB, QqLinks.web("mqqguild://guild/share?_wv=3&_wwv=128&appChannel=share&inviteCode=0u1o5c1sow"))
        assertEquals(QqLinks.CHANNEL_WEB, QqLinks.web("mqqguild://guild/share?inviteCode=2ShAXwM1bvp"))
        // 其他频道 / 语音房分享 → 对应的 pd.qq.com/s/<inviteCode>
        assertEquals("https://pd.qq.com/s/abc123XYZ", QqLinks.web("MQQGUILD://guild/share?inviteCode=abc123XYZ&from=room"))
        // 认不出目标的 mqqguild → 官方频道网页；非法 inviteCode 不拼进链接
        assertEquals(QqLinks.CHANNEL_WEB, QqLinks.web("mqqguild://guild/open?guildId=1"))
        assertEquals(QqLinks.CHANNEL_WEB, QqLinks.web("mqqguild://guild/share?inviteCode=a%2Fb%3F"))
    }

    @Test fun pdQqWebLinks() {
        // 官方频道旧短链 → 新长链接；语音房等其他 pd.qq.com 链接原样（也会先经 QQ 唤起）
        assertEquals(QqLinks.CHANNEL_WEB, QqLinks.channelWeb(QqLinks.CHANNEL_SHORT))
        assertEquals("https://pd.qq.com/s/329kebisgn?b=4", QqLinks.channelWeb("https://pd.qq.com/s/329kebisgn?b=4"))
        assertEquals(QqLinks.CHANNEL_WEB, QqLinks.channelWeb(QqLinks.CHANNEL_WEB))
    }

    @Test fun otherLinksUntouched() {
        for (u in listOf("https://qm.qq.com/q/WHDZb3bXws", "mqqapi://card/show_pslcard?uin=1", "https://github.com/Taocrypt/MicMask", "https://evilpd.qq.com/s/x", "not a url")) {
            assertNull(QqLinks.channelWeb(u))
            assertEquals(u, QqLinks.web(u))
        }
    }
}
