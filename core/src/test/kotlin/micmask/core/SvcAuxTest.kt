package micmask.core

import ai.onnxruntime.OrtEnvironment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import micmask.core.SvcImportPlan.Item
import micmask.core.SvcImportPlan.Kind as PK

/**
 * 阶段 B4：SVC 聚类 / 特征检索。夹具在 resources/svcaux/（tools/svc_template/make_aux_fixtures.py 生成：sklearn KMeans 与 faiss IVF4,Flat，
 * 2 个说话人 alice=0 / bob=1；期望值 c_*.f32 是官方 so-vits-svc 4.1-Stable Svc.get_unit_f0 在占比 0.5 下的输出）。
 */
class SvcAuxTest {
    private fun res(n: String): File {
        val u = javaClass.getResource("/svcaux/$n") ?: error("缺夹具 $n")
        val f = File.createTempFile("svcaux", "_$n"); f.deleteOnExit()
        u.openStream().use { i -> f.outputStream().use { i.copyTo(it) } }
        return f
    }
    private fun floats(n: String): FloatArray { val b = ByteBuffer.wrap(res(n).readBytes()).order(ByteOrder.LITTLE_ENDIAN); return FloatArray(b.remaining() / 4) { b.getFloat() } }
    private fun work() = Files.createTempDirectory("svcaux").toFile().also { it.deleteOnExit() }
    private val T = 20; private val T50 = 12; private val D = 768
    /** 官方 repeat_expand_2d(left) 展开，等同 SvcModel.alignContent */
    private fun aligned(): FloatArray { val raw = floats("craw.f32"); return SvcModel.alignContent(Array(T50) { raw.copyOfRange(it * D, (it + 1) * D) }, T) }
    private fun maxErr(a: FloatArray, b: FloatArray): Float { assertEquals(a.size, b.size); var m = 0f; for (i in a.indices) m = maxOf(m, kotlin.math.abs(a[i] - b[i])); return m }

    @Test fun kindByHeader() {
        assertEquals(SvcAux.Kind.CLUSTER, SvcAux.kindOf("kmeans_10000.pt", byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4)))
        assertEquals(SvcAux.Kind.CLUSTER, SvcAux.kindOf("kmeans_legacy.pt", byteArrayOf(0x80.toByte(), 2)))
        assertEquals(SvcAux.Kind.INDEX, SvcAux.kindOf("feature_and_index.pkl", byteArrayOf(0x80.toByte(), 4)))
        assertEquals(SvcAux.Kind.INDEX, SvcAux.kindOf("Index-0.index", "IwFl".toByteArray()))
        assertEquals(null, SvcAux.kindOf("notes.pkl", "hello".toByteArray()))
    }

    @Test fun clusterZipAndLegacy() {
        val parts = SvcAux.importCluster(res("kmeans_6_pt.bin"), work())
        assertEquals(listOf("alice", "bob"), parts.map { it.key })
        parts.forEach { assertEquals(6, it.rows); assertEquals(D, it.dim); assertEquals(6 to D, SvcAux.cluHeader(it.file)) }
        val legacy = SvcAux.importCluster(res("kmeans_legacy_pt.bin"), work())
        assertEquals(listOf("bob"), legacy.map { it.key })
        assertTrue(parts[1].file.readBytes().contentEquals(legacy[0].file.readBytes()))
    }

    @Test fun clusterMixMatchesOfficial() {
        val env = OrtEnvironment.getEnvironment()
        val parts = SvcAux.importCluster(res("kmeans_6_pt.bin"), work())
        val a = SvcAux.assign(parts, listOf("alice", "bob"))
        for ((pos, spk) in listOf(0 to "alice", 1 to "bob")) {
            SvcAux.ClusterMixer(env, a.cluster.getValue(pos).file, 1, chunk = 7).use { m ->
                val got = m.mix(aligned(), T, 0.5f)
                val e = maxErr(got, floats("c_cluster_$spk.f32"))
                assertTrue("聚类 $spk 最大误差 $e", e < 1e-5f)
            }
        }
    }

    @Test fun indexPklMatchesOfficial() {
        val parts = SvcAux.importIndexPkl(res("feature_and_index.pkl").inputStream(), work(), Long.MAX_VALUE)
        assertEquals(listOf("0", "1"), parts.map { it.key })
        parts.forEach { assertEquals(40, it.rows); assertEquals(D, it.dim); assertTrue(!it.capped) }
        val a = SvcAux.assign(parts, listOf("alice", "bob"))
        for ((pos, spk) in listOf(0 to "alice", 1 to "bob")) {
            val idx = FaissIvfIndex.load(a.index.getValue(pos).file, D)
            for (th in listOf(1, 3)) {
                val got = SvcAux.IndexMixer(idx, th).mix(aligned(), T, 0.5f)
                val e = maxErr(got, floats("c_index_$spk.f32"))
                assertTrue("检索 $spk 线程 $th 最大误差 $e", e < 1e-5f)
            }
        }
    }

    @Test fun rawIndexSameAsPkl() {
        val raw = SvcAux.importRawIndex(res("Index-1_index.bin").inputStream(), "Index-1.index", work(), Long.MAX_VALUE)
        assertEquals("1", raw.key)
        val pkl = SvcAux.importIndexPkl(res("feature_and_index.pkl").inputStream(), work(), Long.MAX_VALUE).first { it.key == "1" }
        assertTrue(raw.file.readBytes().contentEquals(pkl.file.readBytes()))
    }

    @Test fun indexMemoryCap() {
        val parts = SvcAux.importIndexPkl(res("feature_and_index.pkl").inputStream(), work(), 20L * D * 4)
        parts.forEach { assertTrue(it.capped); assertTrue("保留 ${it.rows}", it.rows <= 20); assertEquals(40L, it.total) }
    }

    @Test fun assignRules() {
        fun p(k: SvcAux.Kind, key: String?, dim: Int = D) = SvcAux.Part(k, key, File("x"), 1, dim)
        // 单说话人：名字对不上也挂
        val one = SvcAux.assign(listOf(p(SvcAux.Kind.CLUSTER, "Tim_Cook"), p(SvcAux.Kind.INDEX, "3")), listOf("tim"))
        assertNotNull(one.cluster[0]); assertNotNull(one.index[0])
        // 多说话人：聚类按名字、检索按编号（默认 = 位置，可给 spk 表）
        val parts = listOf(p(SvcAux.Kind.CLUSTER, "b"), p(SvcAux.Kind.CLUSTER, "a"), p(SvcAux.Kind.INDEX, "0"), p(SvcAux.Kind.INDEX, "5"), p(SvcAux.Kind.INDEX, "1", 256))
        val m = SvcAux.assign(parts, listOf("a", "b"))
        assertEquals("a", m.cluster[0]!!.key); assertEquals("b", m.cluster[1]!!.key)
        assertEquals("0", m.index[0]!!.key); assertEquals(null, m.index[1])
        assertEquals(listOf("5"), m.unmatched.map { it.key }); assertEquals(1, m.badDim.size)
        val m2 = SvcAux.assign(parts, listOf("a", "b"), mapOf("a" to 5, "b" to 0))
        assertEquals("5", m2.index[0]!!.key); assertEquals("0", m2.index[1]!!.key)
    }

    @Test fun zeroRatioLeavesFeatures() {
        val parts = SvcAux.importIndexPkl(res("feature_and_index.pkl").inputStream(), work(), Long.MAX_VALUE)
        val c = aligned()
        val got = SvcAux.IndexMixer(FaissIvfIndex.load(parts[0].file, D), 1).mix(c, T, 0f)
        assertEquals(0f, maxErr(got, c))
    }

    @Test fun picklePrimitives() {
        // 协议 2：dict、LONG1 负数、BINFLOAT、_codecs.encode latin1（含 ≥0x80 的字节）
        val b = java.io.ByteArrayOutputStream()
        fun w(vararg x: Int) = x.forEach { b.write(it) }
        fun s(t: String) { val a = t.toByteArray(Charsets.UTF_8); w(0x58); for (i in 0 until 4) w((a.size ushr (8 * i)) and 0xff); b.write(a) }
        w(0x80, 2, 0x7d, 0x28)
        s("n"); w(0x8a, 1, 0xfe)                          // -2
        s("f"); w(0x47, 0x3f, 0xf8, 0, 0, 0, 0, 0, 0)        // 1.5
        s("b"); w(0x63); b.write("_codecs\nencode\n".toByteArray()); s("A\u00ff\u0080"); s("latin1"); w(0x86, 0x52)
        w(0x75, 0x2e)
        val m = PickleStream(b.toByteArray().inputStream()).load() as Map<*, *>
        assertEquals(-2L, m["n"]); assertEquals(1.5, m["f"])
        assertTrue((m["b"] as ByteArray).contentEquals(byteArrayOf(0x41, 0xff.toByte(), 0x80.toByte())))
        // latin1 流式还原
        val out = java.io.ByteArrayOutputStream()
        val src = "A\u00ff\u0080z".toByteArray(Charsets.UTF_8)
        PickleStream.latin1FromUtf8(src.inputStream(), src.size.toLong()) { a, n -> out.write(a, 0, n) }
        assertTrue(out.toByteArray().contentEquals(byteArrayOf(0x41, 0xff.toByte(), 0x80.toByte(), 0x7a)))
    }

    @Test fun importPlanAux() {
        var n = 0
        fun it(name: String, kind: PK, dir: String = "") = Item(name, dir, kind, n++)
        assertEquals(PK.CLUSTER, SvcImportPlan.kindOfName("kmeans_10000.pt"))
        assertEquals(PK.INDEX, SvcImportPlan.kindOfName("feature_and_index.pkl"))
        assertEquals(PK.INDEX, SvcImportPlan.kindOfName("Index-0.index"))
        val p = SvcImportPlan.group(listOf(it("Tim_Cook.pth", PK.PTH), it("config.json", PK.CONFIG), it("kmeans_10000.pt", PK.CLUSTER), it("feature_and_index.pkl", PK.INDEX)))
        assertEquals(2, p.aux.size); assertTrue(p.aux.all { it.pth === p.pth[0] }); assertTrue(p.issues.isEmpty())
        // zip 里两个模型各一个文件夹：按文件夹挂
        val q = SvcImportPlan.group(listOf(it("a_SoVits.onnx", PK.ONNX, "a"), it("a.json", PK.MOEVS, "a"), it("kmeans_10000.pt", PK.CLUSTER, "a"),
            it("b_SoVits.onnx", PK.ONNX, "b"), it("b.json", PK.MOEVS, "b"), it("feature_and_index.pkl", PK.INDEX, "b"), it("kmeans_x.pt", PK.CLUSTER)))
        assertEquals("a_SoVits.onnx", q.aux.first { it.item.name == "kmeans_10000.pt" }.onnx!!.onnx.name)
        assertEquals("b_SoVits.onnx", q.aux.first { it.item.name == "feature_and_index.pkl" }.onnx!!.onnx.name)
        assertEquals(SvcImportPlan.Issue.AUX_AMBIGUOUS, q.issues.single().second)
        // 只选了附加文件
        val r = SvcImportPlan.group(listOf(it("kmeans_10000.pt", PK.CLUSTER)))
        assertEquals(SvcImportPlan.Issue.AUX_ALONE, r.issues.single().second)
    }

    @Test fun clusterGraphNearestIsExact() {
        // 随机中心 + 随机特征：ORT 小图的最近中心 = 暴力 double 计算
        val env = OrtEnvironment.getEnvironment()
        val rnd = java.util.Random(3); val k = 50; val t = 33
        val cen = FloatArray(k * D) { rnd.nextGaussian().toFloat() }
        val f = File.createTempFile("clu", ".bin"); f.deleteOnExit()
        val bb = ByteBuffer.allocate(16 + cen.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(SvcAux.CLU_MAGIC.toByteArray()); bb.putInt(k); bb.putInt(D); cen.forEach { bb.putFloat(it) }
        f.writeBytes(bb.array())
        val c = FloatArray(t * D) { rnd.nextGaussian().toFloat() }
        SvcAux.ClusterMixer(env, f, 2, chunk = 8).use { m ->
            val got = m.nearest(c, t)
            for (i in 0 until t) {
                var best = 0; var bd = Double.MAX_VALUE
                for (j in 0 until k) { var s = 0.0; for (x in 0 until D) { val d = (c[i * D + x] - cen[j * D + x]).toDouble(); s += d * d }; if (s < bd) { bd = s; best = j } }
                assertEquals("第 $i 帧", best, got[i])
            }
        }
    }
}
