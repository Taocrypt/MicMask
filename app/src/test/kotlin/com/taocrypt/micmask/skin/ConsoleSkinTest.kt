package com.taocrypt.micmask.skin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** test17：调音台皮肤 = 普通 .mkxs（同 kX 皮肤一套校验），配色往返、内置皮肤、存储 */
class ConsoleSkinTest {
    private fun same(a: ConsoleSkin, b: ConsoleSkin) {
        assertEquals(a.panel, b.panel); assertEquals(a.accent, b.accent); assertEquals(a.track, b.track)
        assertEquals(a.text, b.text); assertEquals(a.sub, b.sub); assertEquals(a.onAccent, b.onAccent)
        assertEquals(a.ball, b.ball); assertEquals(a.ballStroke, b.ballStroke); assertEquals(a.ballIcon, b.ballIcon)
        assertEquals(a.stroke, b.stroke); assertEquals(a.radius, b.radius, 1e-3f)
    }

    @Test fun builtinsRoundTripThroughValidatedPackage() {
        assertTrue(ConsoleSkin.BUILTIN.size in 3..4)
        for (s in ConsoleSkin.BUILTIN) {
            val (zip, r) = s.toDoc().build()   // 整包校验（与导入同一套）
            assertEquals(s.id, r.manifest.id)
            same(s, ConsoleSkin.fromPackage(zip))
        }
    }

    @Test fun firstBuiltinKeepsOriginalTeal() {
        val d = ConsoleSkin.BUILTIN[0]
        assertEquals(ConsoleSkin.DEFAULT_ID, d.id)
        assertEquals(0xE6127A70.toInt(), d.ball)
        assertEquals(0xFF2EC4B6.toInt(), d.accent)
        assertEquals(0xF21B1F22.toInt(), d.panel)
        // 青绿方块保持原样
        assertEquals(0x55FFFFFF, d.ballStroke)
        assertEquals(0xFFFFFFFF.toInt(), d.ballIcon)
    }

    private fun rgb(c: Int) = intArrayOf((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF)
    private fun lum(c: Int) = rgb(c).let { 0.2126 * it[0] + 0.7152 * it[1] + 0.0722 * it[2] }
    private fun argmax(c: Int) = rgb(c).let { v -> v.indices.maxByOrNull { v[it] }!! }

    /** test18：方块随皮肤换色——四套各不相同、主色调与各自强调色一致、都不是 kX 那种深灰、图标与底色对比够 */
    @Test fun builtinBallsDistinctMatchPanelNotGray() {
        val all = ConsoleSkin.BUILTIN
        assertEquals(all.size, all.map { it.ball }.toSet().size)
        assertEquals(all.size, all.map { it.ball to it.ballStroke to it.ballIcon }.toSet().size)
        for (s in all) {
            val v = rgb(s.ball)
            val chroma = v.max() - v.min()
            assertTrue("${s.id} 方块不能是深灰", chroma >= 60 || lum(s.ball) >= 200)
            assertTrue("${s.id} 方块不透明度够", (s.ball ushr 24) >= 0xC0)
            assertEquals("${s.id} 方块主色调与强调色一致", argmax(s.accent), argmax(s.ball))
            assertTrue("${s.id} 图标与方块对比", kotlin.math.abs(lum(s.ballIcon) - lum(s.ball)) >= 100)
        }
    }

    @Test fun hexIsRgbaOrder() {
        assertEquals("#2EC4B6FF", ConsoleSkin.hex(0xFF2EC4B6.toInt()))
        assertEquals("#1B1F22F2", ConsoleSkin.hex(0xF21B1F22.toInt()))
    }

    @Test fun storeImportSaveDelete() {
        val dir = Files.createTempDirectory("cskin").toFile()
        try {
            val st = ConsoleSkinStore(dir)
            assertEquals(ConsoleSkin.BUILTIN.size, st.list().size)
            val mine = ConsoleSkin.BUILTIN[2].copy(id = st.newId(), name = "我的", accent = 0xFFFF0000.toInt())
            st.save(mine)
            assertEquals(ConsoleSkin.BUILTIN.size + 1, st.list().size)
            same(mine, st.load(mine.id))
            // 内置 id 不能被覆盖
            val bad = runCatching { st.import(ConsoleSkin.BUILTIN[1].toDoc().toZip()) }
            assertTrue(bad.exceptionOrNull() is SkinError)
            // 不存在 / 坏 id 回落默认
            assertEquals(ConsoleSkin.DEFAULT_ID, st.load("nope").id)
            assertEquals(ConsoleSkin.DEFAULT_ID, st.load("../x").id)
            st.delete(mine.id)
            assertEquals(ConsoleSkin.BUILTIN.size, st.list().size)
        } finally { dir.deleteRecursively() }
    }
}
