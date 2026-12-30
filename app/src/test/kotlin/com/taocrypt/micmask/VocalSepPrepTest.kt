package com.taocrypt.micmask

import micmask.core.NpuPrepGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.taocrypt.micmask.ResultTracks.Kind as K
import com.taocrypt.micmask.ResultTracks.Tier as T

/** test4：分离 NPU 首次准备超时 / 跳过的提示文字；伴奏 / 原人声按分离档命名与标签 */
class VocalSepPrepTest {
    @Test fun prepNote() {
        assertTrue(VocalSepPrepText.note(NpuPrepGuard.KIND_TIMEOUT).contains("超过 120 秒"))
        assertTrue(VocalSepPrepText.note(NpuPrepGuard.KIND_SKIP).contains("被跳过"))
        assertTrue(VocalSepPrepText.note(NpuPrepGuard.KIND_CANCEL).contains("被取消"))
        assertTrue(VocalSepPrepText.note(NpuPrepGuard.KIND_SKIP).contains("重试 NPU 准备"))
    }

    @Test fun tierSuffix() {
        assertEquals("_inst_std", ResultTracks.suffix(K.INST, ResultTracks.tierOf(false)))
        assertEquals("_inst_hq", ResultTracks.suffix(K.INST, ResultTracks.tierOf(true)))
        assertEquals("_vocal_orig_std", ResultTracks.suffix(K.VOCAL_ORIG, T.STD))
        assertEquals("_vocal_orig_hq", ResultTracks.suffix(K.VOCAL_ORIG, T.HQ))
        assertEquals("_vocal", ResultTracks.suffix(K.VOCAL, T.HQ))      // 变声人声、合并结果不带档
        assertEquals("_mix", ResultTracks.suffix(K.MIX, T.HQ))
    }

    @Test fun kindAndTierFromName() {
        assertEquals(K.INST, ResultTracks.kind("歌_micmask_1228_085115_inst_hq.wav"))
        assertEquals(T.HQ, ResultTracks.tier("歌_micmask_1228_085115_inst_hq.wav"))
        assertEquals(K.INST, ResultTracks.kind("歌_micmask_1_inst_std.m4a"))
        assertEquals(T.STD, ResultTracks.tier("歌_micmask_1_inst_std.m4a"))
        assertEquals(K.VOCAL_ORIG, ResultTracks.kind("歌_micmask_1_vocal_orig_hq.wav"))
        assertEquals(T.HQ, ResultTracks.tier("歌_micmask_1_vocal_orig_hq.wav"))
        // test4 以前的文件：照旧分类，无档
        assertEquals(K.INST, ResultTracks.kind("歌_micmask_1_inst.wav"))
        assertNull(ResultTracks.tier("歌_micmask_1_inst.wav"))
        // _std / _hq 只认在 _inst / _vocal_orig 后面
        assertEquals(K.MAIN, ResultTracks.kind("歌_micmask_1_hq.wav"))
        assertNull(ResultTracks.tier("歌_micmask_1_mix_hq.wav"))
        assertNull(ResultTracks.tier("歌_micmask_1_vocal_hq.wav"))
        assertEquals(K.MAIN, ResultTracks.kind("歌_micmask_1_vocal_hq.wav"))
    }

    @Test fun labels() {
        val std = { b: String -> "$b（标准）" }; val hq = { b: String -> "$b（高质量）" }
        assertEquals("伴奏（标准）", ResultTracks.label("伴奏", T.STD, std, hq))
        assertEquals("伴奏（高质量）", ResultTracks.label("伴奏", T.HQ, std, hq))
        assertEquals("原人声（高质量）", ResultTracks.label("原人声", ResultTracks.tier("x_vocal_orig_hq.wav"), std, hq))
        assertEquals("伴奏", ResultTracks.label("伴奏", ResultTracks.tier("x_inst.wav"), std, hq))
    }
}
