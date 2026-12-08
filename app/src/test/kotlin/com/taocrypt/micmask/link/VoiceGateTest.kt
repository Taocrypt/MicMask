package com.taocrypt.micmask.link

import org.junit.Assert.assertEquals
import org.junit.Test

/** 协议修订 2（E8）：手机端远程切换音色的整机判定（VoiceRemote，纯函数） */
class VoiceGateTest {
    private val voices = listOf("default", "甜妹", "大叔")
    private fun g(id: String, allowed: Boolean = true, ready: Boolean = true, cur: String = "default", busy: Boolean = false, last: Long = 0L, now: Long = 10_000L) =
        VoiceRemote.gateSwitch(id, allowed, ready, voices, cur, busy, last, now)

    @Test fun deniedWhenNotAllowed() = assertEquals(MmVoiceInfo.R_DENIED, g("甜妹", allowed = false))
    @Test fun unavailableWithoutUi() { assertEquals(MmVoiceInfo.R_UNAVAILABLE, g("甜妹", ready = false)); assertEquals(MmVoiceInfo.R_UNAVAILABLE, VoiceRemote.gateSwitch("x", true, true, emptyList(), "", false, 0, 1)) }
    @Test fun noSuchVoice() = assertEquals(MmVoiceInfo.R_NO_SUCH, g("不存在"))
    @Test fun sameAsCurrentIsOk() = assertEquals(MmVoiceInfo.R_OK, g("default"))
    @Test fun busyWhileSwitchingOrBenching() = assertEquals(MmVoiceInfo.R_BUSY, g("甜妹", busy = true))
    @Test fun tooFastWithin1500ms() {
        assertEquals(MmVoiceInfo.R_TOO_FAST, g("甜妹", last = 9_000L, now = 10_000L))
        assertEquals(MmVoiceInfo.R_STARTED, g("甜妹", last = 8_400L, now = 10_000L))
    }
    @Test fun started() = assertEquals(MmVoiceInfo.R_STARTED, g("大叔"))
    @Test fun flagsAndState() {
        assertEquals(MmVoiceInfo.VF_BUILTIN or MmVoiceInfo.VF_CURRENT, VoiceRemote.itemFlags("default", true, false, "default"))
        assertEquals(MmVoiceInfo.VF_CFG, VoiceRemote.itemFlags("甜妹", false, true, "default"))
        assertEquals(MmVoiceInfo.ST_LIVE or MmVoiceInfo.ST_NODE, VoiceRemote.stateBits(true, true))
        assertEquals(0, VoiceRemote.stateBits(false, false))
    }
}
