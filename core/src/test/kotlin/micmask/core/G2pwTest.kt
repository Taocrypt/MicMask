package micmask.core

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * G2PW 对拍（需要模型包，没设环境变量时跳过）：
 *   G2PW_DIR=<含 g2pw.onnx + g2pw_meta.txt 的目录> G2PW_FIXTURE=<fixture.json> G2PW_SENTS=<句子文件> ./gradlew :core:test --tests micmask.core.G2pwTest
 * fixture.json 由上游 GPT-SoVITS 的 onnx_api（s2tw + _prepare_data + prepare_onnx_input）生成，见 notes/tts-roadmap 的 G2PW 一节。
 */
class G2pwTest {
    private val vocab = File(System.getProperty("user.dir")).resolve("../app/src/main/assets/tts/bert_vocab.txt").canonicalFile
    private fun dir(): File? = System.getenv("G2PW_DIR")?.let(::File)?.takeIf { G2pw.present(it) }

    /** s2tw、分组、input_ids、position_ids、char_ids 与上游逐项一致 */
    @Test fun preprocessingMatchesUpstream() {
        val d = dir(); val fx = System.getenv("G2PW_FIXTURE")?.let(::File)
        assumeTrue("未设 G2PW_DIR / G2PW_FIXTURE，跳过", d != null && fx != null && fx.isFile)
        val g = G2pw.dataOnly(File(d, G2pw.META), vocab)
        @Suppress("UNCHECKED_CAST")
        val items = MiniJson.parse(fx!!.readText()) as List<Map<String, Any?>>
        var groups = 0
        for (it in items) {
            val s = it["s"] as String
            assertEquals("s2tw「$s」", it["tr"], g.toTraditional(s))
            val bs = g.prepare(listOf(s))
            @Suppress("UNCHECKED_CAST") val want = it["groups"] as List<Map<String, Any?>>
            assertEquals("分组数「$s」", want.size, bs.size)
            for ((b, w) in bs.zip(want)) {
                assertEquals(w["text"], b.text)
                @Suppress("UNCHECKED_CAST")
                fun ints(k: String) = (w[k] as List<Number>).map { x -> x.toLong() }
                assertEquals("input_ids「$s」", ints("input_ids"), b.inputIds.toList())
                assertEquals("position_ids「$s」", ints("pos"), b.positionIds.toList())
                assertEquals("char_ids「$s」", ints("cid"), b.charIds.toList())
                assertEquals("query「$s」", ints("q"), b.queries.map { q -> q.charIdx.toLong() })
                groups++
            }
        }
        println("G2PW 预处理对拍：${items.size} 句、$groups 组全部一致")
    }

    /** 跑模型，把多音字预测写成与上游参考同格式的 JSON（由 Python 侧比对一致率） */
    @Test fun predictsSentences() {
        val d = dir(); val sf = System.getenv("G2PW_SENTS")?.let(::File)
        assumeTrue("未设 G2PW_DIR / G2PW_SENTS，跳过", d != null && sf != null && sf.isFile)
        val g = G2pw.open(d!!, vocab, threads = 4)
        val sents = sf!!.readLines().map { it.trim() }.filter { it.isNotEmpty() }
        val t0 = System.currentTimeMillis()
        val pred = sents.map { g.predict(listOf(it))[0] }
        val ms = System.currentTimeMillis() - t0
        val sb = StringBuilder("[\n")
        for ((k, s) in sents.withIndex()) {
            val tr = g.toTraditional(s)
            val poly = pred[k].withIndex().filter { it.value != null }
                .joinToString(",") { "\"${it.index}\":\"${it.value}\"" }
            sb.append("{\"s\":\"").append(s).append("\",\"poly\":{").append(poly).append("}}")
            if (k < sents.size - 1) sb.append(",\n")
            check(tr.length == s.length)
        }
        sb.append("\n]\n")
        val out = File(System.getenv("G2PW_OUT") ?: "build/g2pw/pred.json").also { it.parentFile.mkdirs() }
        out.writeText(sb.toString())
        println("G2PW 预测 ${sents.size} 句用时 $ms ms（${"%.1f".format(ms.toDouble() / sents.size)} ms/句），写到 $out")
        g.close()
    }
}
