package micmask.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * 阶段 B6 / S2：用真 SVC 模型核对拆分（只在本机有模型时跑：MICMASK_SVC_ONNX_DIR，目录下递归找 *.onnx；CI 跳过）。
 *  1. 校验图（原图 + z / har / cond 输出）跑一次，拿到整图 audio 和同一次的 z / har / cond；
 *  2. 前半图（剪枝）用同样输入再跑，z / cond 要和整图里的一致（前半图没有随机算子）；
 *  3. MMVOC16 写成 T=256 的 dec 图（cond 按帧），ORT CPU 跑，按 ctx 8 / xf 8 分块拼回，和整图 audio 比 SNR
 *     （沙箱 14 个模型 70–92 dB；误差主要来自 MMVOC16 按 fp16 存权重）；
 *  4. 同一个模型有官方导出（weight norm 子图）和模板生成（已折叠）两份时，比较两份 dec 权重。
 */
class SvcSplitRealTest {
    private val env = OrtEnvironment.getEnvironment()

    private fun inputs(s: OrtSession, t: Int, r: java.util.Random, nSpk: Int): LinkedHashMap<String, OnnxTensor> {
        val m = LinkedHashMap<String, OnnxTensor>()
        val f0 = FloatArray(t) { i -> if (i in 150..189) 0f else (180 + 60 * kotlin.math.sin(i / 25.0)).toFloat() }
        for ((n, info) in s.inputInfo) {
            val ti = info.info as TensorInfo
            m[n] = when (n) {
                "c" -> { val d = ti.shape[2].toInt(); OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(t * d) { (r.nextGaussian() * 0.5).toFloat() }), longArrayOf(1, t.toLong(), d.toLong())) }
                "f0" -> OnnxTensor.createTensor(env, FloatBuffer.wrap(f0), longArrayOf(1, t.toLong()))
                "uv" -> OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(t) { if (f0[it] > 0) 1f else 0f }), longArrayOf(1, t.toLong()))
                "mel2ph" -> OnnxTensor.createTensor(env, LongBuffer.wrap(LongArray(t) { it + 1L }), longArrayOf(1, t.toLong()))
                "noise" -> OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(192 * t) { (r.nextGaussian() * 0.4).toFloat() }), longArrayOf(1, 192, t.toLong()))
                "vol" -> OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(t) { 0.05f + 0.1f * r.nextFloat() }), longArrayOf(1, t.toLong()))
                "sid" -> if (ti.type == ai.onnxruntime.OnnxJavaType.INT64) OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(0)), longArrayOf(1))
                    else { val sp = ti.shape[1].toInt().takeIf { it > 0 } ?: nSpk; OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(t * sp) { if (it % sp == 0) 1f else 0f }), longArrayOf(t.toLong(), sp.toLong())) }
                else -> error("不认识的输入 $n")
            }
        }
        return m
    }

    private fun get(r: OrtSession.Result, n: String): Pair<FloatArray, LongArray> {
        val t = r.get(n).get() as OnnxTensor
        return FloatArray(t.floatBuffer.remaining()).also { t.floatBuffer.get(it) } to (t.info as TensorInfo).shape
    }

    @Test fun splitMatchesWholeGraph() {
        val root = System.getenv("MICMASK_SVC_ONNX_DIR")?.let { File(it) }
        assumeTrue("未设 MICMASK_SVC_ONNX_DIR", root?.isDirectory == true)
        val files = root!!.walkTopDown().filter { it.isFile && it.name.endsWith(".onnx") }.sortedWith(compareBy({ it.nameWithoutExtension.removeSuffix("_SoVits") }, { it.path })).toList()
        assumeTrue(files.isNotEmpty())
        val tmp = kotlin.io.path.createTempDirectory("svcsplit").toFile()
        val specs = HashMap<String, Pair<String, DecOnnx.Spec>>()
        try {
            for (f in files) {
                val tag = f.parentFile.name + "/" + f.name
                val blob = File(tmp, "dec.mmvoc"); val front = File(tmp, "front.onnx"); val chk = File(tmp, "chk.onnx"); val decF = File(tmp, "dec.onnx")
                val t0 = System.nanoTime()
                val plan = VocoderSplit.planSvc(VocoderSplit.map(f), blob)
                // CharaMix 模型 sid 是 [T, S]，S 可能是符号维：从 emb_g 的行数取
                val nSpk = plan.model.inits["emb_g.weight"]?.dims?.get(0)?.toInt() ?: 1
                VocoderSplit.write(plan, front, pruned = true)
                VocoderSplit.write(plan, chk, pruned = false)
                val sp = DecOnnx.parse(blob)
                assertEquals(512, sp.upp); assertEquals(1, sp.up); assertEquals(1, sp.dn); assertEquals(512, sp.perFrame)
                assertTrue(plan.nsfW!!.size == SvcNsfSource.HARMONICS + 1)
                val t = 600
                OrtSession.SessionOptions().use { so ->
                    so.setIntraOpNumThreads(2)
                    // 1. 整图 + z/har/cond
                    val (audio, z, har, cond, cShape) = env.createSession(chk.path, so).use { s ->
                        val ins = inputs(s, t, java.util.Random(11), nSpk)
                        try {
                            s.run(ins).use { r ->
                                val a = get(r, s.outputNames.first { it !in listOfNotNull(plan.z, plan.har, plan.cond) }).first
                                val (zz, zs) = get(r, plan.z); val (hh, _) = get(r, plan.har)
                                val cc = plan.cond?.let { get(r, it) }
                                assertEquals(t.toLong(), zs[2])
                                Res(a, zz, hh, cc?.first, cc?.second)
                            }
                        } finally { ins.values.forEach { it.close() } }
                    }
                    // 2. 前半图
                    env.createSession(front.path, so).use { s ->
                        val all = inputs(s, t, java.util.Random(11), nSpk)
                        val ins = all.filterKeys { it in s.inputNames }
                        try {
                            s.run(ins).use { r ->
                                val zz = get(r, plan.z).first
                                var e = 0f; for (i in zz.indices) e = maxOf(e, kotlin.math.abs(zz[i] - z[i]))
                                assertTrue("$tag 前半图 z 差 $e", e < 1e-4f)
                            }
                        } finally { all.values.forEach { it.close() } }
                    }
                    // 3. dec 分块
                    val c0 = sp.c0; val cz = sp.cin
                    val condFull = cond?.let { cb -> val cl = cShape!![2].toInt(); FloatArray(c0 * t) { k -> val q = k / t; val i = k % t; cb[q * cl + if (cl == 1) 0 else i] } }
                    DecOnnx.writeGraph(sp, SvcSplit.WIN, plan.cond != null, decF, condFrames = true)
                    // Runner 关会话
                    val y = DecOnnx.Runner(env, env.createSession(decF.path, so), sp, SvcSplit.WIN, plan.cond != null, true).use { run ->
                        SvcDecChunks.run(z, cz, har, condFull, c0, t, sp.upp, SvcSplit.WIN, SvcSplit.CTX, SvcSplit.XF, { a, b, c -> run.run(a, b, c) })
                    }
                    fun snrOf(yy: FloatArray): Double {
                        var sig = 0.0; var err = 0.0
                        for (i in audio.indices) { val d = (audio[i] - yy[i]).toDouble(); sig += audio[i].toDouble() * audio[i]; err += d * d }
                        return 10 * kotlin.math.log10(sig / maxOf(err, 1e-30))
                    }
                    val snr = snrOf(y)
                    // 诊断：一整块（不分块）跑同一张图，区分「fp16 权重」和「分块」各自的误差
                    println("B6SPLIT $tag ${plan.summary} 前半图 ${front.length() shr 20}MB dec 块=${SvcDecChunks.count(t, SvcSplit.WIN, SvcSplit.CTX, SvcSplit.XF)} SNR=${"%.1f".format(snr)}dB 用时 ${(System.nanoTime() - t0) / 1_000_000}ms")
                    assertTrue("$tag 分块 dec 对整图 SNR $snr", snr > 60)
                    // 阶段 B8：NPU 块长（upp=512 → 120 帧）分块同样要和整图一致
                    val nw = SvcSplit.npuWin(sp.upp)
                    val decN = File(tmp, "decn.onnx")
                    DecOnnx.writeGraph(sp, nw, plan.cond != null, decN, condFrames = true)
                    val yn = DecOnnx.Runner(env, env.createSession(decN.path, so), sp, nw, plan.cond != null, true).use { run ->
                        SvcDecChunks.run(z, cz, har, condFull, c0, t, sp.upp, nw, SvcSplit.CTX, SvcSplit.XF, { a, b, c -> run.run(a, b, c) })
                    }
                    val snrN = snrOf(yn)
                    println("B8SPLIT $tag T=$nw 块=${SvcDecChunks.count(t, nw, SvcSplit.CTX, SvcSplit.XF)} SNR=${"%.1f".format(snrN)}dB")
                    assertTrue("$tag NPU 块长 $nw 分块 dec 对整图 SNR $snrN", snrN > 60)
                    decN.delete()
                }
                // 4. 同名模型两份（官方导出 / 模板）
                val key = f.nameWithoutExtension.removeSuffix("_SoVits")
                specs[key]?.let { (other, o) ->
                    var e = 0f; var n = 0
                    fun cmp(a: FloatArray, b: FloatArray) { for (i in a.indices) { e = maxOf(e, kotlin.math.abs(a[i] - b[i]) / (1e-3f + kotlin.math.abs(b[i]))); n++ } }
                    cmp(sp.pre.w, o.pre.w); for (k in sp.stages.indices) { cmp(sp.stages[k].up.w, o.stages[k].up.w); sp.stages[k].res.flatten().zip(o.stages[k].res.flatten()).forEach { (a, b) -> cmp(a.w, b.w) } }
                    cmp(sp.post.w, o.post.w)
                    specs.remove(key)
                    println("B6WN $key $tag 对 $other：dec 权重 $n 个，最大相对误差 ${"%.2e".format(e)}")
                    assertTrue("weight norm 折叠误差 $e", e < 2e-2f)
                } ?: run { specs[key] = tag to sp }
                listOf(blob, front, chk, decF).forEach { it.delete() }
            }
        } finally { tmp.deleteRecursively() }
    }

    private data class Res(val audio: FloatArray, val z: FloatArray, val har: FloatArray, val cond: FloatArray?, val cShape: LongArray?)
}
