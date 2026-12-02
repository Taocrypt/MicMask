package com.taocrypt.micmask

import micmask.core.VocoderSplit
import java.io.File

/** Only this dual-output export has been compared bit for bit with its v1 subgraph. */
internal object RvcHubertV1 {
    private const val SOURCE_SHA = "a2e68d92b6f172c5bbffcae0c957c21e2edfd638f91bd1833ecdd6c176f65cd0"
    private const val HEAD_SHA = "8b7b62da634853c0ece834336509aa549070ddec1f9c1a53bceb7008f47cf53c"
    private var verified = ""

    @Synchronized fun model(source: File): File? {
        if (source.length() != 123262434L) return null
        val out = File(source.absoluteFile.parentFile, ".ortcache/hubert-feat9-v1.onnx")
        fun identity() = "${source.absolutePath}:${source.lastModified()}:${out.lastModified()}:${out.length()}"
        if (verified == identity()) return out
        if (QnnPack.sha256(source) != SOURCE_SHA) return null
        if (out.length() != 101674419L || QnnPack.sha256(out) != HEAD_SHA) {
            writeAtomic(out) { tmp ->
                VocoderSplit.writeHubertV1(VocoderSplit.map(source), tmp)
                check(QnnPack.sha256(tmp) == HEAD_SHA) { "HuBERT v1 派生模型校验失败" }
            }
        }
        verified = identity()
        return out
    }
}
