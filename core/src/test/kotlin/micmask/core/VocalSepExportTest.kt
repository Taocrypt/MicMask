package micmask.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 阶段 B13（用户 12-23 16:20 / 16:25）：文件变声结果不再自动进 Music/MicMask，分离复用的 Music 一路只认用户导出过的 _vocal_orig / _inst。
 */
class VocalSepExportTest {
    private val store = object : VocalSepCache.Store { override fun open(uri: String) = File(uri).takeIf { it.isFile }?.inputStream() }
    private fun sizeSha(f: File) = f.inputStream().use { VocalSepCache.sizeSha(it) }

    @Test fun onlyExportedOutputsAreReused() {
        val d = Files.createTempDirectory("vsepexp").toFile()
        try {
            val out = File(d, "output").also { it.mkdirs() }; val music = File(d, "Music").also { it.mkdirs() }
            val orig = File(out, "心照_micmask_1_vocal_orig.wav").also { it.writeBytes(ByteArray(5000) { 1 }) }
            val inst = File(out, "心照_micmask_1_inst.wav").also { it.writeBytes(ByteArray(5000) { 2 }) }
            val fp = "f".repeat(40)
            val c = VocalSepCache(File(d, "c"), File(d, "idx.json"))
            val (on, oh) = sizeSha(orig); val (inN, ih) = sizeSha(inst)
            // 另存：只记 output/ 文件属于哪首歌，不算 Music 来源
            c.recordOutput(fp, VocalSepCache.KIND_ORIG, orig.name, on, oh)
            c.recordOutput(fp, VocalSepCache.KIND_INST, inst.name, inN, ih)
            assertFalse(c.hasMusic(fp)); assertNull(c.findMusic(fp, store))
            // 只导出原人声：还不够
            val mo = orig.copyTo(File(music, orig.name))
            assertEquals(VocalSepCache.KIND_ORIG, c.exported(orig.name, mo.path, on, oh))
            assertNull(c.findMusic(fp, store))
            // 再导出伴奏：可以复用；索引写盘重读仍在（@outputs 也在）
            val mi = inst.copyTo(File(music, inst.name))
            assertEquals(VocalSepCache.KIND_INST, c.exported(inst.name, mi.path, inN, ih))
            val c2 = VocalSepCache(File(d, "c"), File(d, "idx.json"))
            assertNotNull(c2.findMusic(fp, store))
            assertNotNull(c2.output(orig.name))
            // 导出的不是另存的原人声 / 伴奏（_mix、普通结果）或内容对不上（M4A、被改过）：不记
            assertNull(c2.exported("心照_micmask_1_mix.wav", "x", 1, "a"))
            assertNull(c2.exported(orig.name, "y", on, "0".repeat(64)))
            // Music 里的伴奏被删：不复用，只清伴奏那条；用户再导出一次又能用
            mi.delete()
            assertNull(c2.findMusic(fp, store))
            assertFalse(c2.hasMusic(fp))
            val mi2 = inst.copyTo(File(music, "心照_micmask_1_inst (1).wav"))
            assertEquals(VocalSepCache.KIND_INST, c2.exported(inst.name, mi2.path, inN, ih))
            assertTrue(c2.hasMusic(fp)); assertNotNull(c2.findMusic(fp, store))
        } finally { d.deleteRecursively() }
    }

    @Test fun outputsAreCapped() {
        val d = Files.createTempDirectory("vsepexp2").toFile()
        try {
            val c = VocalSepCache(File(d, "c"), File(d, "idx.json"))
            repeat(VocalSepCache.MAX_OUTS + 5) { c.recordOutput("p$it", VocalSepCache.KIND_INST, "s${it}_inst.wav", 1, "a") }
            assertNull(c.output("s0_inst.wav"))
            assertNotNull(c.output("s${VocalSepCache.MAX_OUTS + 4}_inst.wav"))
        } finally { d.deleteRecursively() }
    }
}
