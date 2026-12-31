package com.taocrypt.micmask

import com.taocrypt.micmask.SysTtsLang.Avail
import com.taocrypt.micmask.SysTtsLang.Lang
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SysTtsLangTest {
    @Test fun englishByBackend() {
        assertFalse(SysTtsLang.englishOk(TtsHub.GSV, enPackReady = false))
        assertTrue(SysTtsLang.englishOk(TtsHub.GSV, enPackReady = true))
        assertTrue(SysTtsLang.englishOk(TtsHub.M5, enPackReady = false))
        assertTrue(SysTtsLang.englishOk(TtsHub.REMOTE, enPackReady = false))
        assertFalse(SysTtsLang.englishOk("ming", enPackReady = false))   // 迁移前的旧 id 按 GSV
    }

    @Test fun avail() {
        // 中文：任何后端都报
        assertEquals(Avail.COUNTRY, SysTtsLang.availability("zho", "CHN", false))
        assertEquals(Avail.COUNTRY, SysTtsLang.availability("zh", "CN", false))
        assertEquals(Avail.LANG, SysTtsLang.availability("zho", "", false))
        assertEquals(Avail.LANG, SysTtsLang.availability("chi", null, false))
        assertEquals(Avail.LANG, SysTtsLang.availability("zho", "TWN", false))
        // 英文：取决于 englishOk
        assertEquals(Avail.NOT_SUPPORTED, SysTtsLang.availability("eng", "USA", false))
        assertEquals(Avail.COUNTRY, SysTtsLang.availability("eng", "USA", true))
        assertEquals(Avail.COUNTRY, SysTtsLang.availability("EN", "us", true))
        assertEquals(Avail.LANG, SysTtsLang.availability("eng", "GBR", true))
        assertEquals(Avail.LANG, SysTtsLang.availability("en", "", true))
        // 其它
        assertEquals(Avail.NOT_SUPPORTED, SysTtsLang.availability("jpn", "JPN", true))
        assertEquals(Avail.NOT_SUPPORTED, SysTtsLang.availability(null, null, true))
        assertEquals(Avail.NOT_SUPPORTED, SysTtsLang.availability("", "", true))
    }

    @Test fun codesMatchTextToSpeech() {
        // TextToSpeech.LANG_NOT_SUPPORTED = -2, LANG_AVAILABLE = 0, LANG_COUNTRY_AVAILABLE = 1
        assertEquals(-2, Avail.NOT_SUPPORTED.code)
        assertEquals(0, Avail.LANG.code)
        assertEquals(1, Avail.COUNTRY.code)
    }

    @Test fun loaded() {
        assertArrayEquals(arrayOf("eng", "USA", ""), SysTtsLang.loaded("eng", "USA", true))
        assertArrayEquals(arrayOf("eng", "", ""), SysTtsLang.loaded("en", "GBR", true))
        assertArrayEquals(arrayOf("zho", "CHN", ""), SysTtsLang.loaded("zh", "CN", false))
        assertNull(SysTtsLang.loaded("eng", "USA", false))
        assertNull(SysTtsLang.loaded("fra", "FRA", true))
    }

    @Test fun voices() {
        assertEquals(listOf(Lang.ZH), SysTtsLang.supported(false))
        assertEquals(listOf(Lang.ZH, Lang.EN), SysTtsLang.supported(true))
        for (l in Lang.values()) assertEquals(l, SysTtsLang.langOfVoice(SysTtsLang.voiceName(l)))
        assertEquals(Lang.EN, SysTtsLang.langOfVoice("en_US"))
        assertNull(SysTtsLang.langOfVoice("ja-JP"))
        assertNull(SysTtsLang.langOfVoice(null))
    }
}
