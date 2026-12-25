package micmask.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import micmask.core.SvcImportPlan.Item
import micmask.core.SvcImportPlan.Kind

/** 文件变声页「导入 SVC 模型」的分组规则与 zip 解压 */
class SvcImportPlanTest {
    private var n = 0
    private fun it(name: String, kind: Kind, dir: String = "") = Item(name, dir, kind, n++)

    @Test fun onnxJsonConfigByStem() {
        val p = SvcImportPlan.group(listOf(it("tim_SoVits.onnx", Kind.ONNX), it("tim.json", Kind.MOEVS), it("tim_config.json", Kind.CONFIG)))
        assertEquals(1, p.onnx.size); assertEquals(0, p.pth.size); assertTrue(p.issues.isEmpty())
        assertEquals("tim", p.onnx[0].stem); assertEquals("tim.json", p.onnx[0].json.name); assertEquals("tim_config.json", p.onnx[0].config!!.name)
    }

    @Test fun pthWithPlainConfig() {
        val p = SvcImportPlan.group(listOf(it("G_32000.pth", Kind.PTH), it("config.json", Kind.CONFIG)))
        assertEquals(1, p.pth.size); assertEquals("config.json", p.pth[0].config.name); assertNull(p.pth[0].nameHint)
    }

    @Test fun pthNamedConfigGivesName() {
        val p = SvcImportPlan.group(listOf(it("G_800.pth", Kind.PTH), it("nyaru_config.json", Kind.CONFIG)))
        assertEquals("nyaru", p.pth[0].nameHint)
        val q = SvcImportPlan.group(listOf(it("Tim_Cook.pth", Kind.PTH), it("config.json", Kind.CONFIG)))
        assertEquals("Tim_Cook", q.pth[0].nameHint)
    }

    @Test fun pthWithoutConfig() {
        val p = SvcImportPlan.group(listOf(it("G_1.pth", Kind.PTH)))
        assertEquals(0, p.pth.size); assertEquals(SvcImportPlan.Issue.NO_CONFIG, p.issues.single().second)
    }

    @Test fun zipWithSeveralModelsInFolders() {
        val p = SvcImportPlan.group(listOf(
            it("G_100.pth", Kind.PTH, "m.zip/a"), it("config.json", Kind.CONFIG, "m.zip/a"),
            it("G_200.pth", Kind.PTH, "m.zip/b"), it("config.json", Kind.CONFIG, "m.zip/b"),
            it("x_SoVits.onnx", Kind.ONNX, "m.zip/c"), it("x.json", Kind.MOEVS, "m.zip/c"),
            it("README.md", Kind.OTHER, "m.zip/c"),
        ))
        assertTrue(p.issues.isEmpty())
        assertEquals(2, p.pth.size); assertEquals(1, p.onnx.size)
        assertEquals("m.zip/a", p.pth[0].config.dir); assertEquals("m.zip/b", p.pth[1].config.dir)
        assertEquals("a", p.pth[0].nameHint); assertEquals("b", p.pth[1].nameHint)
    }

    @Test fun twoOnnxNeedMatchingNames() {
        val p = SvcImportPlan.group(listOf(it("a_SoVits.onnx", Kind.ONNX), it("b_SoVits.onnx", Kind.ONNX), it("a.json", Kind.MOEVS), it("c.json", Kind.MOEVS)))
        assertEquals(1, p.onnx.size)
        assertEquals(setOf(SvcImportPlan.Issue.NO_JSON, SvcImportPlan.Issue.ORPHAN_JSON), p.issues.map { it.second }.toSet())
    }

    @Test fun configOfAnotherModelIsNotBorrowed() {
        val p = SvcImportPlan.group(listOf(it("a.pth", Kind.PTH), it("b.pth", Kind.PTH), it("a_config.json", Kind.CONFIG), it("b_config.json", Kind.CONFIG)))
        assertEquals(listOf("a_config.json", "b_config.json"), p.pth.map { it.config.name })
    }

    @Test fun onlyJsonIsNothing() {
        val p = SvcImportPlan.group(listOf(it("tim.json", Kind.MOEVS)))
        assertEquals(SvcImportPlan.Issue.NOTHING, p.issues.single().second)
    }

    @Test fun kindOfName() {
        assertEquals(Kind.ONNX, SvcImportPlan.kindOfName("x_SoVits.ONNX"))
        assertEquals(Kind.PTH, SvcImportPlan.kindOfName("G_100.pth"))
        assertEquals(Kind.OTHER, SvcImportPlan.kindOfName("D_100.pth"))
        assertNull(SvcImportPlan.kindOfName("config.json"))
        assertEquals(Kind.CLUSTER, SvcImportPlan.kindOfName("kmeans_10000.pt"))   // 阶段 B4 起认作聚类模型
        assertEquals("tim", SvcImportPlan.configStem("tim_config.json")); assertNull(SvcImportPlan.configStem("config.json"))
    }

    @Test fun extractZipSkipsOtherFilesAndKeepsDirs() {
        val b = ByteArrayOutputStream()
        ZipOutputStream(b).use { z ->
            for ((n, s) in listOf("pack/a_SoVits.onnx" to "onnx", "pack/a.json" to "{}", "../evil/b.pth" to "pth", "pack/readme.txt" to "x", "__MACOSX/pack/._a.json" to "y")) {
                z.putNextEntry(ZipEntry(n)); z.write(s.toByteArray()); z.closeEntry()
            }
        }
        val dir = kotlin.io.path.createTempDirectory("svczip").toFile()
        try {
            val got = SvcImportPlan.extractZip(b.toByteArray().inputStream(), dir)
            assertEquals(listOf("a_SoVits.onnx", "a.json", "b.pth"), got.map { it.name })
            assertEquals(listOf("pack", "pack", "../evil"), got.map { it.dir })
            assertTrue(got.all { it.file.parentFile == dir })   // 不按 zip 里的路径落盘
            assertEquals("pth", got[2].file.readText())
        } finally { dir.deleteRecursively() }
    }

    /** 用户的测试包 SVC-测试模型-tim.zip（tim_SoVits.onnx + tim.json + tim_config.json）：解压、分类、分组、核对 json 与 config */
    @Test fun timTestZip() {
        val f = (listOfNotNull(System.getenv("MICMASK_SVC_TEST_ZIP")) + listOf("../../../../files/test/file-vc-b1/SVC-测试模型-tim.zip"))
            .map { File(it) }.firstOrNull { it.isFile }
        assumeTrue("没有测试包 SVC-测试模型-tim.zip", f != null)
        val dir = kotlin.io.path.createTempDirectory("timzip").toFile()
        try {
            val ex = f!!.inputStream().use { SvcImportPlan.extractZip(it, dir) }
            assertEquals(setOf("tim_SoVits.onnx", "tim.json", "tim_config.json"), ex.map { it.name }.toSet())
            val items = ex.mapIndexed { i, e ->
                val k = SvcImportPlan.kindOfName(e.name) ?: e.file.readText().let { t ->
                    when { SvcModel.configEncoder(t) != null || SvcPthImport.isTrainConfig(t) -> Kind.CONFIG; SvcModel.looksLikeMoeVs(t) -> Kind.MOEVS; else -> Kind.OTHER } }
                Item(e.name, "SVC-测试模型-tim.zip/" + e.dir, k, i)
            }
            val p = SvcImportPlan.group(items)
            assertTrue(p.issues.isEmpty()); assertEquals(1, p.onnx.size)
            val g = p.onnx[0]
            assertEquals("tim_config.json", g.config!!.name)
            SvcModel.checkConfigEncoder(ex[g.config!!.ref].file.readText())
            val c = SvcModel.parseConf(ex[g.json.ref].file.readText(), g.stem)
            assertEquals(44100, c.rate); assertEquals(listOf("Tim_Cook"), c.characters)
            assertEquals(135_771_730L, ex[g.onnx.ref].file.length())
            // 同一个 config 也能按 pth 规则走：结构在模板覆盖范围内
            assertEquals("v768_44k_one", SvcPthImport.parseConfig(ex[g.config!!.ref].file.readText()).key)
        } finally { dir.deleteRecursively() }
    }
}
