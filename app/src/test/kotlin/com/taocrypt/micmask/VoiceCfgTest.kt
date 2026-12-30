package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 音色独立配置：切换沿用 / 各自保留、恢复默认只动当前音色、清除全部、导出包 config 往返（纯逻辑，不调 tr()） */
class VoiceCfgTest {
    private val a0 = VoiceTune(semis = 12f, formant = 1.5f, formantAlgo = 1, index = 0.6f, protect = 0.2f, rms = 0.4f, gain = 3f, f0 = "fcpe", phaseLock = true)

    @Test fun firstSwitchInheritsPrevious() {
        // A 有配置（升级首次启动时用全局值建立），B 没有：切到 B 沿用 A 的当前值并存为 B 的配置
        val r = VoiceCfg.switch(mapOf("A" to VoiceCfg.FACTORY), "A", a0, "B")
        assertFalse(r.loaded)
        assertEquals(a0, r.apply)
        assertEquals(a0, r.store["A"])   // A 的当前值先存回 A
        assertEquals(a0, r.store["B"])
    }

    @Test fun switchBackAndForthKeepsEach() {
        var store: Map<String, VoiceTune> = mapOf("A" to a0)
        var cur = a0
        // A → B（沿用），在 B 上改音高与共振峰
        var r = VoiceCfg.switch(store, "A", cur, "B"); store = r.store; cur = r.apply.copy(semis = -3f, formant = -2f, f0 = "rmvpe")
        // B → A：加载 A，B 的改动存回 B
        r = VoiceCfg.switch(store, "B", cur, "A"); store = r.store; cur = r.apply
        assertTrue(r.loaded); assertEquals(a0, cur)
        assertEquals(a0.copy(semis = -3f, formant = -2f, f0 = "rmvpe"), store["B"])
        // 在 A 上改增益，再切 B：B 不受影响
        cur = cur.copy(gain = -6f)
        r = VoiceCfg.switch(store, "A", cur, "B"); store = r.store
        assertTrue(r.loaded)
        assertEquals(a0.copy(semis = -3f, formant = -2f, f0 = "rmvpe"), r.apply)
        assertEquals(a0.copy(gain = -6f), store["A"])
        // 来回再切一次，值不漂
        r = VoiceCfg.switch(store, "B", r.apply, "A"); assertEquals(a0.copy(gain = -6f), r.apply)
    }

    @Test fun switchFromDeletedDoesNotResurrect() {
        // 当前音色被删（from = null）：不存回，新音色无配置时沿用全局值
        val r = VoiceCfg.switch(mapOf("C" to a0), null, a0.copy(semis = 5f), "B")
        assertFalse(r.loaded); assertEquals(setOf("C", "B"), r.store.keys); assertEquals(5f, r.apply.semis)
        assertEquals(mapOf("B" to a0), VoiceCfg.remove(mapOf("A" to VoiceCfg.FACTORY, "B" to a0), "A"))
    }

    @Test fun resetOnlyTouchesCurrentVoice() {
        val other = a0.copy(semis = 7f)
        val (s, t) = VoiceCfg.resetStore(mapOf("A" to a0, "B" to other), "A", a0, clearAll = false)
        // 音高、增益不动；其余回出厂值
        assertEquals(VoiceTune(semis = 12f, gain = 3f), t)
        assertEquals(0f, t.formant); assertEquals(0, t.formantAlgo); assertEquals(0.3f, t.index); assertEquals(0.33f, t.protect)
        assertEquals(0f, t.rms); assertEquals("rmvpe", t.f0); assertFalse(t.phaseLock)
        assertEquals(t, s["A"])
        assertEquals(other, s["B"])   // 其他音色不动
    }

    @Test fun resetClearAll() {
        val other = a0.copy(semis = 7f)
        val (s, t) = VoiceCfg.resetStore(mapOf("A" to a0, "B" to other, "C" to a0), "A", a0, clearAll = true)
        // 清除全部后当前音色立即以恢复默认值重建：「已配置」只留当前音色，值与不勾选时恢复默认一致（音高、增益不动）
        assertEquals(setOf("A"), s.keys)
        assertEquals(VoiceCfg.reset(a0), t)
        assertEquals(t, s["A"])
        assertEquals(VoiceTune(semis = 12f, gain = 3f), s["A"])
        assertEquals(VoiceCfg.resetStore(mapOf("A" to a0, "B" to other), "A", a0, clearAll = false).second, t)
        // 清除后再切换：先存回当前音色，目标没有配置 → 沿用当前值
        val r = VoiceCfg.switch(s, "A", t, "B")
        assertFalse(r.loaded); assertEquals(setOf("A", "B"), r.store.keys); assertEquals(t, r.store["B"])
    }

    @Test fun resetClearAllThenTuneKeepsWriting() {
        // 清除全部后在当前音色上调滑块（vcfgTouch 照常写回：当前音色已有配置），切走再切回仍是调过的值；B 不被复活成旧值
        val (s0, t0) = VoiceCfg.resetStore(mapOf("A" to a0, "B" to a0.copy(semis = 7f)), "A", a0, clearAll = true)
        val tuned = t0.copy(formant = -2f, rms = 0.5f)
        val s1 = s0 + ("A" to tuned)   // 等价于 vcfgTouch：当前音色有配置 → 写回
        var r = VoiceCfg.switch(s1, "A", tuned, "B")
        assertFalse(r.loaded); assertEquals(tuned, r.apply)   // B 旧配置已清，沿用 A
        r = VoiceCfg.switch(r.store, "B", r.apply.copy(semis = -1f), "A")
        assertTrue(r.loaded); assertEquals(tuned, r.apply)
        // 没有当前音色时清除全部 = 全部清空
        val (e, _) = VoiceCfg.resetStore(mapOf("A" to a0), null, a0, clearAll = true)
        assertTrue(e.isEmpty())
    }

    @Test fun encodeDecodeRoundTrip() {
        for (t in listOf(VoiceCfg.FACTORY, a0, a0.copy(semis = -24f, gain = -24f, protect = 0.5f, formant = -0.1f))) {
            assertEquals(t, VoiceCfg.decode(VoiceCfg.encode(t)))
        }
        assertNull(VoiceCfg.decode(null)); assertNull(VoiceCfg.decode("")); assertNull(VoiceCfg.decode("{broken")); assertNull(VoiceCfg.decode("[1,2]"))
        // 缺字段取 base（合并），越界夹回
        val p = VoiceCfg.decode("{\"semis\": 99, \"f0\": \"xx\", \"index\": 0.8}", base = a0)!!
        assertEquals(24f, p.semis); assertEquals("rmvpe", p.f0); assertEquals(0.8f, p.index); assertEquals(a0.formant, p.formant); assertTrue(p.phaseLock)

        // AstraF0（音高算法第三种）原样往返
        val astra = a0.copy(f0 = "astraf0")
        assertEquals(astra, VoiceCfg.decode(VoiceCfg.encode(astra)))
        assertEquals("AstraF0", VoiceTune.f0Label("astraf0")); assertEquals("RMVPE", VoiceTune.f0Label("xx"))
    }

    @Test fun manifestConfigRoundTrip() {
        // 模拟 writeVoiceZip 写出的 micmask-voice.json（org.json toString(2) 风格：缩进、中文、转义的斜杠、数组）
        val man = """
            {
              "format": 1,
              "voice": "atri-v2",
              "name": "亚托莉 \"测试\" \/ 版",
              "app": "2.1.4-alpha.3",
              "exportedAt": 1765190000000,
              "files": [
                {"name": "atri-v2_stream_qdq.onnx", "size": 12345678},
                {"name": "atri-v2_stream_index.bin", "size": 1024}
              ],
              "config": ${VoiceCfg.encode(a0)},
              "note": "MicMask 音色导出包：请勿传播\n未经授权的音色。\u4e2d"
            }
        """.trimIndent()
        assertEquals(a0, VoiceCfg.configFromManifest(man))
        // 旧版导出包没有 config 字段 → null（导入时忽略）
        assertNull(VoiceCfg.configFromManifest(man.replace("\"config\": ${VoiceCfg.encode(a0)},", "")))
        assertNull(VoiceCfg.configFromManifest("not json"))
        // 导入判定
        assertEquals(VoiceCfg.Import.SAVE, VoiceCfg.importAction(null, a0))
        assertEquals(VoiceCfg.Import.SAME, VoiceCfg.importAction(a0, a0))
        assertEquals(VoiceCfg.Import.ASK, VoiceCfg.importAction(VoiceCfg.FACTORY, a0))
    }

    @Test fun keys() {
        assertEquals("vcfg:atri", VoiceCfg.key("atri"))
        assertEquals("atri", VoiceCfg.voiceOfKey("vcfg:atri"))
        assertNull(VoiceCfg.voiceOfKey(VoiceCfg.KEY_ACTIVE)); assertNull(VoiceCfg.voiceOfKey("vcfg:")); assertNull(VoiceCfg.voiceOfKey("ai_semis"))
    }
}
