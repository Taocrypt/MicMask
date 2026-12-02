package com.taocrypt.micmask

import micmask.core.VocoderSplit
import java.io.File

/** Only this dual-output export has been compared bit for bit with its v1 subgraph. */
internal object RvcHubertV1 {
    private const val SOURCE_SHA = "a2e68d92b6f172c5bbffcae0c957c21e2edfd638f91bd1833ecdd6c176f65cd0"
    private const val HEAD_SHA = "8b7b62da634853c0ece834336509aa549070ddec1f9c1a53bceb7008f47cf53c"
    private const val SOURCE_SIZE = 123262434L
    private const val HEAD_SIZE = 101674419L
    private var verified = ""
    /** 本进程里已失败过的源（身份串）：不再重复读 123 MB 算 sha、不再重复生成 */
    private val failed = HashSet<String>()

    /**
     * 返回校验过的 feat9 派生模型；拿不到返回 null，调用方用完整 HuBERT（RVC_HUBERT fallback=full）。
     * sidefx 修正：
     * - 校验结果记在 .ortcache/hubert-feat9-v1.ok（源与派生文件的路径 / 大小 / 修改时间），之后的进程不再每次对 224 MB 算 sha256；
     * - 生成失败记在 .ortcache/hubert-feat9-v1.failed（源身份），同一个源不再反复生成；源文件换了（大小或时间变了）才重试；
     * - 剩余空间不足 2 × 派生大小时不生成（不记失败，空间够了再试）。
     */
    @Synchronized fun model(source: File): File? {
        if (source.length() != SOURCE_SIZE) return null
        val cache = File(source.absoluteFile.parentFile, ".ortcache")
        val out = File(cache, "hubert-feat9-v1.onnx")
        val okMark = File(cache, "hubert-feat9-v1.ok")
        val failMark = File(cache, "hubert-feat9-v1.failed")
        val src = "${source.absolutePath}:${source.length()}:${source.lastModified()}"
        fun identity() = "$src:${out.lastModified()}:${out.length()}"
        if (verified == identity()) return out
        if (src in failed) return null
        if (runCatching { failMark.readText() }.getOrNull() == src) { failed += src; return null }
        if (out.length() == HEAD_SIZE && runCatching { okMark.readText() }.getOrNull() == identity()) { verified = identity(); return out }
        if (QnnPack.sha256(source) != SOURCE_SHA) { failed += src; return null }
        if (out.length() != HEAD_SIZE || QnnPack.sha256(out) != HEAD_SHA) {
            cache.mkdirs()
            if (cache.usableSpace in 0 until 2 * HEAD_SIZE) {
                L.w("RVC_HUBERT 派生模型空间不足（剩 ${cache.usableSpace shr 20} MB），本次用完整 HuBERT"); failed += src; return null
            }
            try {
                writeAtomic(out) { tmp ->
                    VocoderSplit.writeHubertV1(VocoderSplit.map(source), tmp)
                    check(QnnPack.sha256(tmp) == HEAD_SHA) { "HuBERT v1 派生模型校验失败" }
                }
            } catch (e: Throwable) {
                if (e is InterruptedException || e is java.util.concurrent.CancellationException ||
                    (e !is Exception && e !is OutOfMemoryError)) throw e
                failed += src
                runCatching { writeAtomic(failMark) { it.writeText(src) } }
                L.w("RVC_HUBERT 派生模型生成失败，之后用完整 HuBERT，不再重复生成：${e.message}")
                return null
            }
        }
        verified = identity()
        runCatching { writeAtomic(okMark) { it.writeText(verified) } }
        failMark.delete()
        return out
    }
}
