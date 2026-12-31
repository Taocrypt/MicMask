package micmask.core

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * 模型包导入时的完整性校验（思路参考 tuxKOH/GPT-SoViTs-android 的 .gsvm 包 manifest + sha256，代码自写）：
 * 包里带 `SHA256SUMS`（sha256sum 格式，`<hex>  <文件名>` 或 `<hex> *<文件名>`）、`*.sha256` 或 `manifest.json`
 * （`{"files": {"名字": "hex"}}` 或 `{"files": [{"name": …, "sha256": …}]}`）时，逐个文件比对；没有清单就不校验（兼容旧包）。
 */
object PackCheck {
    fun isManifest(name: String): Boolean {
        val n = name.substringAfterLast('/')
        return n.equals("SHA256SUMS", true) || n.equals("SHA256SUMS.txt", true) || n.endsWith(".sha256", true) || n.equals("manifest.json", true)
    }

    /** 解析清单 → 文件名（只取最后一段）→ 小写 hex */
    fun parse(name: String, text: String): Map<String, String> {
        val out = HashMap<String, String>()
        val hex = Regex("^[0-9a-fA-F]{64}$")
        if (name.substringAfterLast('/').equals("manifest.json", true)) {
            val j = runCatching { MiniJson.parse(text) }.getOrNull() as? Map<*, *> ?: return out
            when (val f = j["files"]) {
                is Map<*, *> -> for ((k, v) in f) if (k is String && v is String && hex.matches(v)) out[k.substringAfterLast('/')] = v.lowercase()
                is List<*> -> for (e in f) (e as? Map<*, *>)?.let { m ->
                    val n = m["name"] as? String; val h = m["sha256"] as? String
                    if (n != null && h != null && hex.matches(h)) out[n.substringAfterLast('/')] = h.lowercase()
                }
            }
            return out
        }
        for (raw in text.split('\n')) {
            val l = raw.trim()
            if (l.isEmpty() || l.startsWith("#")) continue
            val sp = l.indexOfFirst { it == ' ' || it == '\t' }
            if (sp != 64) continue
            val h = l.substring(0, 64)
            if (!hex.matches(h)) continue
            val n = l.substring(64).trim().removePrefix("*").trim()
            if (n.isNotEmpty()) out[n.substringAfterLast('/')] = h.lowercase()
        }
        return out
    }

    /** 边拷贝边算 sha256，返回小写 hex */
    fun copyHashing(input: InputStream, output: OutputStream, bufSize: Int = 1 shl 20): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(bufSize)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n > 0) { md.update(buf, 0, n); output.write(buf, 0, n) }
        }
        return hex(md.digest())
    }

    /** 整块字节的 sha256（小写十六进制） */
    fun sha256Hex(b: ByteArray): String = hex(java.security.MessageDigest.getInstance("SHA-256").digest(b))

    fun hex(b: ByteArray): String {
        val d = "0123456789abcdef"
        val sb = StringBuilder(b.size * 2)
        for (x in b) { sb.append(d[(x.toInt() shr 4) and 15]); sb.append(d[x.toInt() and 15]) }
        return sb.toString()
    }
}
