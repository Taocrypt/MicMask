package com.taocrypt.micmask.repo

import com.taocrypt.micmask.RefFeatureStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-12-31：GSV 中文内置参考（"tts2" 里的 ref/ref_zh_*，不顶替日语参考）、导入落点、中文 / 日语回落 */
class TtsZhRefsTest {
    private fun f(p: String, size: Long = 1) = ModelRepo.RTts(p, "tts/$p", "", size)
    private val zh = listOf("joy", "sad", "angry", "calm").map { f("ref/ref_zh_$it.refbin", 1_500_000) } + f("ref/ref_zh_phones.txt", 1943)

    @Test fun tts2ZhRefsAddWithoutReplacingJapanese() {
        val base = listOf(f("bert.onnx"), f("ref/ref_joy.refbin"), f("ref/ref_phones.txt"))
        val out = ModelRepo.mergeTts(base, zh.map { it to "" })
        assertEquals(base + zh, out)
        val man = ModelRepo.Manifest(emptyList(), emptyList(), tts = out)
        assertEquals(zh, ModelRepo.zhRefFiles(man))
        assertEquals(zh.sumOf { it.size }, ModelRepo.zhRefFiles(man).sumOf { it.size })
        assertTrue(ModelRepo.zhRefFiles(ModelRepo.Manifest(emptyList(), emptyList(), tts = base)).isEmpty())
    }

    @Test fun importTargets() {
        assertEquals("ref/ref_zh_joy.refbin", RefFeatureStore.importTarget("ref_zh_joy.refbin"))
        assertEquals("ref/ref_zh_phones.txt", RefFeatureStore.importTarget("ref_zh_phones.txt"))
        assertEquals("ref/ref_calm.refbin", RefFeatureStore.importTarget("ref_calm.refbin"))
        // gsv-zh-refs-model.zip 里的示例音频、说明、许可不导入
        assertNull(RefFeatureStore.importTarget("zh_joy.wav"))
        assertNull(RefFeatureStore.importTarget("README.txt"))
        assertNull(RefFeatureStore.importTarget("LICENSE-CSEMOTIONS.txt"))
        assertNull(RefFeatureStore.importTarget("ref_zh_joy.wav"))
    }

    @Test fun chooseZhOrJapanese() {
        // 首选中文：中文在用中文；中文没装回落日语
        assertTrue(RefFeatureStore.chooseZh(wantZh = true, zhOk = true, jaOk = true))
        assertFalse(RefFeatureStore.chooseZh(wantZh = true, zhOk = false, jaOk = true))
        // 首选日语：日语在用日语；日语没装用中文
        assertFalse(RefFeatureStore.chooseZh(wantZh = false, zhOk = true, jaOk = true))
        assertTrue(RefFeatureStore.chooseZh(wantZh = false, zhOk = true, jaOk = false))
        // 都没装按首选（之后读文件报缺参考）
        assertTrue(RefFeatureStore.chooseZh(true, false, false)); assertFalse(RefFeatureStore.chooseZh(false, false, false))
    }
}
