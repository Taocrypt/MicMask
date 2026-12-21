package com.taocrypt.micmask.kx

/**
 * kX「保存设置」文件（.kx）：GBK 编码 INI。[pgm_N] 里 guid / name / flag / p0..pn / conn_<本插件输入寄存器>=<来源 pgm> <来源寄存器>，
 * [microcode] mc_i = 第 i 个执行的 pgm。文件本身不含微码，只按 GUID 引用插件。
 */
class KxPgm(val id: Int, val guid: String, val name: String, val flag: Int, val params: IntArray, val conns: Map<Int, KxSrc>)

class KxDoc(val device: String, val pgms: List<KxPgm>, val order: List<Int>) {
    /** 按执行顺序排好的插件（[microcode] 里没列到的接在最后） */
    val ordered: List<KxPgm> get() {
        val byId = pgms.associateBy { it.id }
        val out = order.mapNotNull { byId[it] }.toMutableList()
        pgms.forEach { if (it !in out) out += it }
        return out
    }
}

object KxFile {
    const val MAX_BYTES = 2 shl 20

    private fun num(s: String): Long? {
        val t = s.trim()
        return runCatching { if (t.startsWith("0x") || t.startsWith("0X")) t.substring(2).toLong(16) else if (t.startsWith("-0x")) -t.substring(3).toLong(16) else t.toLong() }.getOrNull()
    }

    fun decode(bytes: ByteArray): String {
        // BOM / UTF-8 优先识别，否则按 GBK（kX 中文系统保存的默认编码）
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        val utf8 = runCatching { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString() }.getOrNull()
        if (utf8 != null) return utf8
        return String(bytes, charset("GBK"))
    }

    fun parse(bytes: ByteArray): KxDoc {
        require(bytes.size <= MAX_BYTES) { "too large" }
        return parseText(decode(bytes))
    }

    fun parseText(text: String): KxDoc {
        val secs = LinkedHashMap<String, LinkedHashMap<String, String>>()
        var cur: LinkedHashMap<String, String>? = null
        for (raw in text.lineSequence()) {
            val l = raw.trim()
            if (l.isEmpty() || l.startsWith(";")) continue
            if (l.startsWith("[") && l.endsWith("]")) { cur = LinkedHashMap(); secs[l.substring(1, l.length - 1).trim().lowercase()] = cur; continue }
            val eq = l.indexOf('=')
            if (eq > 0 && cur != null) cur[l.substring(0, eq).trim().lowercase()] = l.substring(eq + 1).trim()
        }
        val pgms = ArrayList<KxPgm>()
        for ((k, v) in secs) {
            if (!k.startsWith("pgm_")) continue
            val id = k.substring(4).toIntOrNull() ?: continue
            val guid = v["guid"]?.lowercase() ?: continue
            if (!Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}").matches(guid)) continue
            var n = 0; while (v.containsKey("p$n")) n++
            val ps = IntArray(n) { (num(v["p$it"]!!) ?: 0L).toInt() }
            val conns = HashMap<Int, KxSrc>()
            for ((ck, cv) in v) if (ck.startsWith("conn_")) {
                val reg = runCatching { ck.substring(5).toInt(16) }.getOrNull() ?: continue
                val f = cv.split(Regex("\\s+"))
                if (f.size < 2) continue
                val src = num(f[0])?.toInt() ?: continue; val sn = num(f[1])?.toInt() ?: continue
                conns[reg] = KxSrc(if (src < 0) -1 else src, sn)
            }
            pgms += KxPgm(id, guid, v["name"].orEmpty().take(64), (num(v["flag"] ?: "3") ?: 3L).toInt(), ps, conns)
            if (pgms.size > 255) break
        }
        val mc = secs["microcode"].orEmpty()
        val order = mc.entries.filter { it.key.startsWith("mc_") }.sortedBy { it.key.substring(3).toIntOrNull() ?: 0 }.mapNotNull { num(it.value)?.toInt() }
        return KxDoc(secs["general"]?.get("device_0").orEmpty(), pgms, order)
    }
}
