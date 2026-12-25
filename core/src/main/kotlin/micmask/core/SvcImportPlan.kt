package micmask.core

import java.io.File
import java.io.InputStream

/**
 * 文件变声页「导入 SVC 模型」选到的文件怎么分组（阶段 B1 + B3 + zip）。
 *
 * 两种模型：
 *  - 电脑导出的：<名字>_SoVits.onnx + <名字>.json（MoeVS），可附训练用 config（核对 speech_encoder）；
 *  - 训练出来的：G_xxx.pth（或 compress_model.py 的 release.pth）+ 训练用 config，手机上转成 ONNX。
 * 训练用 config 的文件名不限：config.json、<名字>_config.json 都认（按内容认，调用方判断后给 [Kind.CONFIG]）。
 * zip 先流式解压到临时目录（[extractZip]），里面的文件带着 zip 内的目录一起参与分组；一个 zip 里可以有多组。
 */
object SvcImportPlan {
    /** 阶段 B4：CLUSTER = 聚类模型 kmeans_xxx.pt，INDEX = 特征检索 feature_and_index.pkl（或单独的 faiss .index） */
    enum class Kind { ONNX, PTH, MOEVS, CONFIG, CLUSTER, INDEX, OTHER }

    /** @param dir zip 里的目录（直接选的文件为 ""）；@param ref 调用方自己的下标 */
    class Item(val name: String, val dir: String, val kind: Kind, val ref: Int)

    class OnnxGroup(val onnx: Item, val json: Item, val config: Item?, val stem: String)
    class PthGroup(val pth: Item, val config: Item, val nameHint: String?)

    enum class Issue {
        NO_JSON,        // onnx 没配上 <名字>.json
        NO_CONFIG,      // pth 没配上训练用 config
        ORPHAN_JSON,    // MoeVS json 没有对应的 onnx
        NOTHING,        // 只选了 json / config，没有模型
        UNKNOWN,        // 直接选的文件既不是 onnx / pth / json
        AUX_ALONE,      // 阶段 B4：只选了聚类 / 检索文件，没有模型（要在已导入的模型上「附加」）
        AUX_AMBIGUOUS,  // 阶段 B4：一次导入好几个模型，聚类 / 检索文件分不清属于哪个
    }

    /** 阶段 B4：聚类 / 检索文件挂到同一次导入的哪个模型上（[onnx] / [pth] 二选一） */
    class AuxLink(val item: Item, val onnx: OnnxGroup?, val pth: PthGroup?)

    class Plan(val onnx: List<OnnxGroup>, val pth: List<PthGroup>, val issues: List<Pair<Item?, Issue>>, val aux: List<AuxLink> = emptyList())

    /** 按扩展名初分：json 要看内容，返回 null 由调用方读了再定 MOEVS / CONFIG；D_xxx.pth（判别器）不算模型 */
    fun kindOfName(name: String): Kind? {
        val n = name.substringAfterLast('/').lowercase()
        return when {
            n.endsWith(".onnx") -> Kind.ONNX
            n.endsWith(".pth") -> if (Regex("^d_\\d+\\.pth$").matches(n)) Kind.OTHER else Kind.PTH
            n.endsWith(".json") -> null
            n.endsWith(".pt") -> Kind.CLUSTER
            n.endsWith(".pkl") || n.endsWith(".index") -> Kind.INDEX
            else -> Kind.OTHER
        }
    }

    fun onnxStem(name: String): String = name.substringBeforeLast('.').let { if (it.endsWith("_SoVits", true)) it.dropLast(7) else it }

    /** <名字>_config.json / <名字>.config.json 里的名字；config.json 等返回 null */
    fun configStem(name: String): String? {
        val s = name.substringBeforeLast('.')
        return when {
            s.endsWith("_config", true) -> s.dropLast(7).ifEmpty { null }
            s.endsWith(".config", true) -> s.dropLast(7).ifEmpty { null }
            else -> null
        }
    }

    fun group(items: List<Item>): Plan {
        val onnxs = items.filter { it.kind == Kind.ONNX }
        val pths = items.filter { it.kind == Kind.PTH }
        val jsons = items.filter { it.kind == Kind.MOEVS }
        val cfgs = items.filter { it.kind == Kind.CONFIG }
        val issues = ArrayList<Pair<Item?, Issue>>()
        items.filter { it.kind == Kind.OTHER && it.dir.isEmpty() }.forEach { issues += it to Issue.UNKNOWN }
        val auxs = items.filter { it.kind == Kind.CLUSTER || it.kind == Kind.INDEX }
        if (onnxs.isEmpty() && pths.isEmpty()) {
            if (jsons.isNotEmpty() || cfgs.isNotEmpty()) issues += null to Issue.NOTHING
            auxs.forEach { issues += it to Issue.AUX_ALONE }
            return Plan(emptyList(), emptyList(), issues)
        }
        val stems = onnxs.map { onnxStem(it.name).lowercase() }.toSet() + pths.mapNotNull { SvcPthImport.nameFromPth(it.name)?.lowercase() }
        /** 给名字为 stem、在 dir 里的模型找 config：同名 _config.json 优先；其次同目录唯一的 config；再次全部只有一个 config */
        fun cfgFor(stem: String?, dir: String): Item? {
            if (stem != null) cfgs.firstOrNull { it.dir == dir && configStem(it.name).equals(stem, true) }?.let { return it }
            if (stem != null) cfgs.firstOrNull { configStem(it.name).equals(stem, true) }?.let { return it }
            // 名字明确属于另一个模型的 config 不拿来用
            val free = cfgs.filter { c -> configStem(c.name)?.lowercase()?.let { it !in stems || it == stem?.lowercase() } ?: true }
            free.filter { it.dir == dir }.singleOrNull()?.let { return it }
            return free.singleOrNull()
        }
        val usedJson = HashSet<Item>()
        val og = ArrayList<OnnxGroup>()
        for (o in onnxs) {
            val stem = onnxStem(o.name)
            val js = jsons.firstOrNull { it.dir == o.dir && it.name.substringBeforeLast('.').equals(stem, true) }
                ?: jsons.firstOrNull { it.name.substringBeforeLast('.').equals(stem, true) }
                ?: jsons.singleOrNull()?.takeIf { onnxs.size == 1 }
            if (js == null) { issues += o to Issue.NO_JSON; continue }
            usedJson += js
            og += OnnxGroup(o, js, cfgFor(stem, o.dir), stem)
        }
        val pg = ArrayList<PthGroup>()
        for (p in pths) {
            val nm = SvcPthImport.nameFromPth(p.name)
            val c = cfgFor(nm, p.dir) ?: (if (pths.size == 1 && cfgs.size == 1) cfgs.first() else null)
            if (c == null) { issues += p to Issue.NO_CONFIG; continue }
            val hint = configStem(c.name) ?: nm ?: p.dir.trimEnd('/').substringAfterLast('/').ifEmpty { null }
            pg += PthGroup(p, c, hint)
        }
        for (j in jsons) if (j !in usedJson && onnxs.isNotEmpty()) issues += j to Issue.ORPHAN_JSON
        // 聚类 / 检索文件：同目录（zip 里同一文件夹）只有一个模型就挂上；整次只有一个模型也挂上；否则说不清
        val links = ArrayList<AuxLink>()
        val total = og.size + pg.size
        for (a in auxs) {
            val o = og.filter { it.onnx.dir == a.dir }; val p = pg.filter { it.pth.dir == a.dir }
            links += when {
                o.size + p.size == 1 -> AuxLink(a, o.firstOrNull(), p.firstOrNull())
                total == 1 -> AuxLink(a, og.firstOrNull(), pg.firstOrNull())
                total == 0 -> continue
                else -> { issues += a to Issue.AUX_AMBIGUOUS; continue }
            }
        }
        return Plan(og, pg, issues, links)
    }

    // ---------------------------------------------------------------- zip

    class Extracted(val name: String, val dir: String, val file: File)

    /**
     * 流式解压 zip：只取 .onnx / .pth / .json 与聚类 / 检索文件 .pt / .pkl / .index（其它文件跳过），每个文件写到 [dir] 下的独立文件名，不整包进内存。
     * zip 里的路径只用来分组，不拿来拼磁盘路径（防 ../ 穿越）。[tick] 每写 1 MB 回调一次（文件名，已写字节）。
     */
    fun extractZip(ins: InputStream, dir: File, tick: (String, Long) -> Unit = { _, _ -> }): List<Extracted> {
        dir.mkdirs()
        val out = ArrayList<Extracted>()
        java.util.zip.ZipInputStream(ins.buffered(1 shl 16)).use { z ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val e = z.nextEntry ?: break
                if (e.isDirectory) continue
                val path = e.name.replace('\\', '/')
                val base = path.substringAfterLast('/')
                if (base.startsWith("._") || path.startsWith("__MACOSX/")) continue
                val k = kindOfName(base)
                if (k == Kind.OTHER) continue
                val f = File(dir, "%03d_".format(out.size) + base.replace(Regex("[^\\p{L}\\p{N}_.-]+"), "_").take(80))
                var n = 0L; var next = 1L shl 20
                f.outputStream().use { o ->
                    while (true) { val r = z.read(buf); if (r < 0) break; o.write(buf, 0, r); n += r
                        if (n >= next) { tick(base, n); next += 1L shl 20 } }
                }
                out += Extracted(base, path.substringBeforeLast('/', ""), f)
            }
        }
        return out
    }
}
