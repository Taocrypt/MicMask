package micmask.core

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 前端对拍导出（需要环境变量，没设时跳过）：把 Kotlin 前端的音素序列写成 JSON，由 Python 侧与上游 GPT-SoVITS 比较。
 *   FRONTEND_DUMP=<输出目录> FRONTEND_SENTS=<目录，含 poly_sentences.txt / en_sentences.txt / mixed_sentences.txt>
 *   [G2PW_DIR=<g2pw 模型目录>] [GSV_EN_DIR=<英文前端包目录，默认 packs/gsv-en-frontend>] ./gradlew :core:test --tests micmask.core.FrontendDumpTest
 */
class FrontendDumpTest {
    private val assets = File(System.getProperty("user.dir")).resolve("../app/src/main/assets/tts").canonicalFile

    private fun esc(s: String) = buildString {
        for (c in s) when (c) { '"' -> append("\\\""); '\\' -> append("\\\\"); '\n' -> append("\\n"); else -> append(c) }
    }
    private fun arr(l: List<String>) = l.joinToString(",", "[", "]") { "\"${esc(it)}\"" }

    @Test fun dump() {
        val out = System.getenv("FRONTEND_DUMP")?.let(::File)
        val sd = System.getenv("FRONTEND_SENTS")?.let(::File)
        assumeTrue("未设 FRONTEND_DUMP / FRONTEND_SENTS，跳过", out != null && sd != null && sd.isDirectory)
        out!!.mkdirs()
        val symbols = File(assets, "symbols.txt").readLines().map { it.trimEnd('\r') }
        fun names(ids: IntArray) = ids.map { symbols[it] }
        val g2pw = System.getenv("G2PW_DIR")?.let(::File)?.takeIf { G2pw.present(it) }?.let { G2pw.open(it, File(assets, "bert_vocab.txt"), 4) }
        val plain = TextFrontend(assets)
        val withG = g2pw?.let { TextFrontend(assets, it) }
        val en = EnglishG2p((System.getenv("GSV_EN_DIR")?.let(::File) ?: File(assets, "../../../../../packs/gsv-en-frontend")).canonicalFile)

        // 1. 中文：无 / 有 G2PW
        val zh = File(sd, "poly_sentences.txt").readLines().filter { it.isNotBlank() }
        val t0 = System.currentTimeMillis()
        File(out, "zh.json").writeText(zh.joinToString(",\n", "[\n", "\n]\n") { s ->
            val a = plain.g2p(s); val b = withG?.g2p(s)
            "{\"s\":\"${esc(s)}\",\"norm\":\"${esc(a.norm)}\",\"plain\":${arr(names(a.phones))},\"g2pw\":${b?.let { arr(names(it.phones)) } ?: "null"}}"
        })
        println("zh ${zh.size} 句 ${System.currentTimeMillis() - t0} ms")

        // 2. 英文
        val es = File(sd, "en_sentences.txt").readLines().filter { it.isNotBlank() }
        val t1 = System.currentTimeMillis()
        File(out, "en.json").writeText(es.joinToString(",\n", "[\n", "\n]\n") { s ->
            val r = en.g2p(s, symbols.toSet())
            "{\"s\":\"${esc(s)}\",\"norm\":\"${esc(r.norm)}\",\"phones\":${arr(r.phones)}}"
        })
        println("en ${es.size} 句 ${System.currentTimeMillis() - t1} ms")

        // 3. 中英混合：切段 + 每段音素
        val ms = File(sd, "mixed_sentences.txt").readLines().filter { it.isNotBlank() }
        File(out, "mixed.json").writeText(ms.joinToString(",\n", "[\n", "\n]\n") { s ->
            val segs = LangSplit.split(s).joinToString(",", "[", "]") { "{\"lang\":\"${it.lang}\",\"text\":\"${esc(it.text)}\"}" }
            val parts = plain.g2pMixed(s, en).joinToString(",", "[", "]") { "{\"lang\":\"${it.lang}\",\"phones\":${arr(names(it.phones))}}" }
            "{\"s\":\"${esc(s)}\",\"segs\":$segs,\"parts\":$parts}"
        })
        g2pw?.close()
    }
}
