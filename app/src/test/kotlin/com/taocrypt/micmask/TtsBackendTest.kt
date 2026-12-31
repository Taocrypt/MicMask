package com.taocrypt.micmask

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsBackendTest {
    @Test fun cacheEvictsLeastRecentlyUsed() {
        val c = TtsPcmCache(maxSamples = 10)
        c.put("a", FloatArray(4) { 1f })
        c.put("b", FloatArray(4) { 2f })
        c.get("a")                       // a 变成最近使用
        c.put("c", FloatArray(4) { 3f }) // 超 10，挤掉 b
        assertNull(c.get("b"))
        assertArrayEquals(FloatArray(4) { 1f }, c.get("a"), 0f)
        assertEquals(2, c.size())
        c.put("huge", FloatArray(11))    // 单条超上限不收
        assertNull(c.get("huge"))
    }

    @Test fun cacheReturnsCopies() {
        val c = TtsPcmCache()
        val x = floatArrayOf(1f, 2f)
        c.put("k", x); x[0] = 9f
        val y = c.get("k")!!; y[1] = 9f
        assertArrayEquals(floatArrayOf(1f, 2f), c.get("k"), 0f)
    }

    /** 跨段续写：prev 进缓存 key；chainId 稳定、32 位 hex，随前缀链变化 */
    @Test fun continuationChainKeys() {
        val a = TtsRequest("第一段。", "lingguang", 7, 1f, 15, 1f, 1.35f)
        val b = TtsRequest("第二段。", "lingguang", 8, 1f, 15, 1f, 1.35f, opening = false, prev = a.chainId("m5"))
        assertEquals(a.cacheKey("m5"), TtsRequest("第一段。", "lingguang", 7, 1f, 15, 1f, 1.35f).cacheKey("m5"))
        assertTrue(a.chainId("m5").matches(Regex("[0-9a-f]{32}")))
        assertEquals(a.chainId("m5"), a.copy().chainId("m5"))
        assertNotEquals(b.cacheKey("m5"), b.copy(prev = "").cacheKey("m5"))
        assertTrue(b.cacheKey("m5").endsWith("|prev=" + a.chainId("m5")))
        // 上一段内容不同 → 下一段 key 不同（整条前缀在 key 里）
        val a2 = a.copy(text = "第一段！")
        assertNotEquals(b.cacheKey("m5"), b.copy(prev = a2.chainId("m5")).cacheKey("m5"))
        // 不续写时 key 与以前相同（旧缓存口径不变）
        assertEquals("m5|lingguang|7|1.0|15|1.0|1.35|第一段。", a.cacheKey("m5"))
    }

    @Test fun seedAndKey() {
        assertEquals(42L, TtsSeed.base(true, 42L))
        val r = TtsSeed.base(false, 42L, java.util.Random(1))
        assertTrue(r in 0 until Int.MAX_VALUE)
        assertEquals(45L, TtsSeed.forSegment(42L, 3))
        val a = TtsRequest("你好", "calm", 1, 1f, 15, 1f, 1.35f)
        assertEquals(a.cacheKey("gsv"), a.copy().cacheKey("gsv"))
        assertNotEquals(a.cacheKey("gsv"), a.copy(seed = 2).cacheKey("gsv"))
        assertNotEquals(a.cacheKey("gsv"), a.cacheKey("m5"))
    }

    /** Ming 已移除（2026-12-30）：旧配置存的 ming / 不认识的 id 都按 gsv；默认 gsv */
    @Test fun legacyMingBackendMapsToGsv() {
        assertEquals(listOf("gsv", "m5", "remote"), TtsHub.BACKENDS)
        assertEquals(TtsHub.GSV, TtsHub.normalizeBackend("ming"))
        assertEquals(TtsHub.GSV, TtsHub.normalizeBackend(null))
        assertEquals(TtsHub.GSV, TtsHub.normalizeBackend("xyz"))
        assertEquals(TtsHub.M5, TtsHub.normalizeBackend("m5"))
        assertEquals(TtsHub.REMOTE, TtsHub.normalizeBackend("remote"))
    }

    /** M5AssetStore 钉的大小 / sha256 与仓库里的 m5/hashes.json 草稿（docs/tts/m5-hashes.draft.json）一致，引擎要的文件都在清单里 */
    @Test fun m5PinsMatchHashesDraft() {
        val f = java.io.File(System.getProperty("user.dir")).resolve("../docs/tts/m5-hashes.draft.json")
        @Suppress("UNCHECKED_CAST")
        val files = (micmask.core.MiniJson.parse(f.readText()) as Map<String, Any?>)["files"] as List<Map<String, Any?>>
        val draft = files.associate { it["path"] as String to ((it["size"] as Number).toLong() to it["sha256"] as String) }
        val pins = (M5AssetStore.MODELS + M5AssetStore.LEGAL + M5AssetStore.CLONE).associate { it.file to (it.size to it.sha256) }
        assertEquals(pins, draft)
        assertTrue(micmask.core.M5Engine.FILES.all { n -> M5AssetStore.MODELS.any { it.file == n } })
        assertEquals(pins.keys, M5AssetStore.IMPORT_NAMES)
        assertTrue(M5AssetStore.UNIQUE_NAMES.all { it in M5AssetStore.IMPORT_NAMES })
    }
}
