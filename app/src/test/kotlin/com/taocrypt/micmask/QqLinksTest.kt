package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Test

/** QQ 频道 / 语音房：mqqguild 唤起白屏，一律换成 pd.qq.com 网页链接 */
class QqLinksTest {
    @Test fun channelUsesWebLink() {
        assertEquals("https://pd.qq.com/s/0u1o5c1sow?b=9", QqLinks.CHANNEL_WEB)
        assertEquals(QqLinks.CHANNEL_WEB, com.taocrypt.micmask.ui2.AboutLinks.QQ_CHANNEL)
    }

    @Test fun mqqguildMappedToWeb() {
        // 以前 App 里用的频道唤起链接 → 官方频道网页（保留 ?b=9）
        assertEquals(QqLinks.CHANNEL_WEB, QqLinks.web("mqqguild://guild/share?_wv=3&_wwv=128&appChannel=share&inviteCode=0u1o5c1sow"))
        // 其他频道 / 语音房分享 → 对应的 pd.qq.com/s/<inviteCode>
        assertEquals("https://pd.qq.com/s/abc123XYZ", QqLinks.web("MQQGUILD://guild/share?inviteCode=abc123XYZ&from=room"))
        // 认不出目标的 mqqguild → 官方频道网页；非法 inviteCode 不拼进链接
        assertEquals(QqLinks.CHANNEL_WEB, QqLinks.web("mqqguild://guild/open?guildId=1"))
        assertEquals(QqLinks.CHANNEL_WEB, QqLinks.web("mqqguild://guild/share?inviteCode=a%2Fb%3F"))
    }

    @Test fun otherLinksUntouched() {
        for (u in listOf("https://pd.qq.com/s/0u1o5c1sow?b=9", "https://qm.qq.com/q/WHDZb3bXws", "mqqapi://card/show_pslcard?uin=1", "https://github.com/Taocrypt/MicMask"))
            assertEquals(u, QqLinks.web(u))
    }
}
