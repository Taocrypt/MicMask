package micmask.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.io.SequenceInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.nio.channels.FileChannel

/**
 * SVC 模型的附加文件：聚类模型与特征检索索引（feat/file-vc 阶段 B4，so-vits-svc 4.1，读码 4.1-Stable 730930d）。
 *
 * 官方怎么用（inference/infer_tool.py Svc.get_unit_f0，读码）：内容特征先按 unit_interpolate_mode（默认 left）展开到 f0 帧
 * （44.1 kHz / 512 ≈ 86 帧/秒），然后在这个 [T, 768] 特征上：
 *  - 聚类（cluster/__init__.py）：kmeans_10000.pt = torch.save 的 dict {说话人名: {n_features_in_, _n_threads, cluster_centers_}}，
 *    cluster_centers_ 是 numpy float32 [10000, 768]；每帧取欧氏距离最近的中心（KMeans.predict），c = r·中心 + (1−r)·c。
 *  - 特征检索（train_index.py / utils.train_index）：feature_and_index.pkl = pickle 的 dict {说话人编号: faiss.IndexIVFFlat}，
 *    faiss 对象序列化成 {"this": write_index 字节}（文件头 IwFl）；每帧 nprobe=1 搜 k=8，权重 (1/score)²，
 *    加权平均 reconstruct_n 出来的原向量，c = r·检索结果 + (1−r)·c。和 RVC 同一算法，所以转成 App 现有的 ATRIIDX1，
 *    用 [FaissImport] / [FaissIvfIndex] 同一套代码。
 * r = cluster_infer_ratio；两种只能用一种（官方用 feature_retrieval 开关选）。
 *
 * 手机端文件（App 存在模型旁边，按说话人在 Characters 里的位置编号）：
 *  - 聚类：SVCCLU01 = char[8] "SVCCLU01"、int32 K、int32 D、float32 centers[K·D]（小端）；推理时内存映射，最近中心用一张
 *    ORT 小图（Gemm + ArgMin）整块算，和 sklearn 一样是精确最近邻；
 *  - 检索：ATRIIDX1（[FaissIvfIndex] 的格式），不抽样、不合并倒排表（和官方逐帧一致），只在超过内存上限时按倒排表等比例抽样。
 * 本文件为本项目自写代码，只按文件格式读写，不含 so-vits-svc / faiss 源码。
 */
object SvcAux {
    enum class Kind { CLUSTER, INDEX }

    /** 读出来的一份（一个说话人）：[key] 聚类是说话人名，检索是说话人编号（字符串），单独的 .index 文件可能为 null */
    class Part(val kind: Kind, val key: String?, val file: File, val rows: Int, val dim: Int, val total: Long = rows.toLong(), val capped: Boolean = false)

    const val CLU_MAGIC = "SVCCLU01"
    private val FAISS_HEADS = setOf("IwFl", "IvFl", "IwSq", "IvSQ")

    /**
     * 按文件头认附加文件：zip（新版 torch.save）或旧版 torch.save 的 .pt → 聚类；pickle 的 .pkl → 检索；faiss 文件头 → 单独的检索索引。
     * 认不出返回 null。[head] 至少给 16 字节。
     */
    fun kindOf(name: String, head: ByteArray): Kind? {
        val n = name.lowercase()
        if (head.size >= 4 && String(head, 0, 4, Charsets.ISO_8859_1) in FAISS_HEADS) return Kind.INDEX
        val zip = head.size >= 2 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()
        val pickle = head.isNotEmpty() && (head[0].toInt() and 0xff) == 0x80
        return when {
            n.endsWith(".pkl") && pickle -> Kind.INDEX
            (n.endsWith(".pt") || n.endsWith(".pth")) && (zip || pickle) -> Kind.CLUSTER
            else -> null
        }
    }

    // ---------------------------------------------------------------- 大块数据落盘

    /** pickle 里的大块字节（流式落到 [file]） */
    class Blob(val file: File, val len: Long)
    /** 已经转好的 faiss 索引 */
    class IndexBlob(val file: File, val info: FaissImport.Info)

    private fun blobHandler(work: File, maxBytes: Long, onIndex: Boolean): (PickleStream.Big, Long, InputStream) -> Any? = { kind, len, ins ->
        val f = File(work, "blob_${System.nanoTime()}.bin")
        if (kind == PickleStream.Big.BYTES && onIndex) {
            // faiss 序列化字节：直接边读边转成 ATRIIDX1，不先落一份原文件
            val head = ByteArray(4); var got = 0
            while (got < 4) { val r = ins.read(head, got, 4 - got); if (r < 0) break; got += r }
            if (got == 4 && String(head, Charsets.ISO_8859_1) in FAISS_HEADS) {
                val b = PickleStream.Bounded(ins, len - 4)
                val fi = File(work, "idx_${System.nanoTime()}.bin")
                val info = FaissImport.convert(SequenceInputStream(head.inputStream(), b), fi, cap = Int.MAX_VALUE, maxLists = Int.MAX_VALUE, maxBytes = maxBytes)
                b.drain()
                IndexBlob(fi, info)
            } else {
                f.outputStream().buffered(1 shl 16).use { o -> o.write(head, 0, got); PickleStream.Bounded(ins, len - got).copyTo(o, 1 shl 16) }
                Blob(f, len)
            }
        } else if (kind == PickleStream.Big.STR) {
            var n = 0L
            f.outputStream().buffered(1 shl 16).use { o -> PickleStream.latin1FromUtf8(ins, len) { a, k -> o.write(a, 0, k); n += k } }
            Blob(f, n)
        } else {
            f.outputStream().buffered(1 shl 16).use { o -> PickleStream.Bounded(ins, len).copyTo(o, 1 shl 16) }
            Blob(f, len)
        }
    }

    // ---------------------------------------------------------------- 聚类

    /**
     * 读 kmeans_10000.pt（新版 zip 或旧版 torch.save），每个说话人写一份 SVCCLU01 到 [work]。
     * 只取 cluster_centers_；data.pkl 流式读，numpy 数组的原始字节先落盘再转（不整份进内存）。
     */
    fun importCluster(f: File, work: File): List<Part> {
        work.mkdirs()
        val head = f.inputStream().use { i -> ByteArray(2).also { i.read(it) } }
        val zipped = head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()
        val zip = if (zipped) MiniZip(f) else null
        try {
            val root: Any? = if (zip != null) {
                val pkl = zip.entries.firstOrNull { it.name.endsWith("data.pkl") } ?: throw IllegalArgumentException("不是聚类模型（压缩包里没有 data.pkl）")
                zip.open(pkl).use { PickleStream(it, big = blobHandler(work, Long.MAX_VALUE, false)).load() }
            } else f.inputStream().buffered(1 shl 16).use { ins ->
                // 旧版 torch.save：魔数、协议号、系统信息、对象 四个 pickle 首尾相接（只有 numpy 数组时后面没有张量数据）
                val ps = PickleStream(ins, big = blobHandler(work, Long.MAX_VALUE, false))
                val magic = ps.load()
                if (magic !is Number) throw IllegalArgumentException("不是 torch 保存的聚类模型")
                ps.load(); ps.load(); ps.load()
            }
            val m = root as? Map<*, *> ?: throw IllegalArgumentException("不是聚类模型（根对象不是字典）")
            val out = ArrayList<Part>()
            for ((k, v) in m) {
                val d = v as? Map<*, *> ?: continue
                val cc = d["cluster_centers_"] ?: continue
                val dst = File(work, "clu_${out.size}_${System.nanoTime()}.bin")
                val (rows, dim) = writeCenters(cc, zip, dst)
                out += Part(Kind.CLUSTER, k?.toString(), dst, rows, dim)
            }
            if (out.isEmpty()) throw IllegalArgumentException("不是 so-vits-svc 的聚类模型（没有 cluster_centers_）")
            return out
        } finally { zip?.close(); work.listFiles()?.filter { it.name.startsWith("blob_") }?.forEach { it.delete() } }
    }

    /** numpy 数组（或 torch 张量）→ SVCCLU01；返回 (K, D) */
    private fun writeCenters(cc: Any, zip: MiniZip?, dst: File): Pair<Int, Int> {
        // numpy：_reconstruct(ndarray, (0,), b'b') + BUILD (版本, 形状, dtype, 列优先, 数据)
        if (cc is PickleStream.Obj && cc.fn.name == "_reconstruct") {
            val st = cc.state as? List<*> ?: throw IllegalArgumentException("numpy 数组格式不对")
            val shape = (st.getOrNull(1) as? List<*>)?.map { (it as Number).toInt() } ?: throw IllegalArgumentException("numpy 数组没有形状")
            val dt = st.getOrNull(2) as? PickleStream.Obj
            val code = dt?.args?.getOrNull(0)?.toString() ?: "f4"
            val order = ((dt?.state as? List<*>)?.getOrNull(1) as? String) ?: "<"
            val fortran = st.getOrNull(3) == true
            require(shape.size == 2) { "聚类中心应为二维，实际 $shape" }
            val es = when (code) { "f4" -> 4; "f8" -> 8; "f2" -> 2; else -> throw IllegalArgumentException("不支持的聚类中心类型 $code") }
            val bo = if (order == ">") ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
            val (k, d) = shape[0] to shape[1]
            val n = k.toLong() * d
            val raw: InputStream = when (val data = st.getOrNull(4)) {
                is Blob -> { require(data.len == n * es) { "聚类中心数据长度不符" }; data.file.inputStream().buffered(1 shl 16) }
                is ByteArray -> { require(data.size.toLong() == n * es) { "聚类中心数据长度不符" }; data.inputStream() }
                else -> throw IllegalArgumentException("聚类中心没有数据")
            }
            raw.use { writeClu(dst, k, d) { sink -> readFloats(it, n, es, bo, fortran, k, d, sink) } }
            return k to d
        }
        // torch 张量（_rebuild_tensor_v2(storage, offset, size, stride)）：只收连续的 FloatStorage
        if (cc is PickleStream.Obj && cc.fn.name.startsWith("_rebuild_tensor")) {
            val pid = (cc.args[0] as? PickleStream.PersId)?.id as? List<*> ?: throw IllegalArgumentException("张量格式不对")
            val type = (pid.getOrNull(1) as? PickleStream.Global)?.name ?: pid.getOrNull(1).toString()
            val key = pid.getOrNull(2).toString()
            val off = (cc.args[1] as Number).toLong()
            val shape = (cc.args[2] as List<*>).map { (it as Number).toInt() }
            require(shape.size == 2 && type == "FloatStorage") { "聚类中心张量应为二维 float32" }
            val z = zip ?: throw IllegalArgumentException("张量数据缺失")
            val e = z.entries.firstOrNull { it.name.endsWith("/data/$key") || it.name == "data/$key" } ?: throw IllegalArgumentException("缺少张量数据 $key")
            val (k, d) = shape[0] to shape[1]
            z.open(e).use { ins -> PickleStream.skipFully(ins, off * 4); writeClu(dst, k, d) { sink -> readFloats(ins, k.toLong() * d, 4, ByteOrder.LITTLE_ENDIAN, false, k, d, sink) } }
            return k to d
        }
        throw IllegalArgumentException("认不出聚类中心的格式（${cc.javaClass.simpleName}）")
    }

    private fun readFloats(ins: InputStream, n: Long, es: Int, bo: ByteOrder, fortran: Boolean, k: Int, d: Int, sink: (FloatArray, Int) -> Unit) {
        if (fortran) {   // 列优先：整份读进来再转置（只在少见的情况下）
            val all = FloatArray((n).toInt()); var i = 0
            readFloats(ins, n, es, bo, false, k, d) { a, c -> System.arraycopy(a, 0, all, i, c); i += c }
            val t = FloatArray(all.size); for (r in 0 until k) for (c in 0 until d) t[r * d + c] = all[c * k + r]
            sink(t, t.size); return
        }
        val buf = ByteArray(es * 16384); val fa = FloatArray(16384); var left = n
        while (left > 0) {
            val m = minOf(left, 16384L).toInt()
            var got = 0; while (got < m * es) { val r = ins.read(buf, got, m * es - got); if (r < 0) throw IllegalArgumentException("聚类中心数据不完整"); got += r }
            val bb = ByteBuffer.wrap(buf, 0, m * es).order(bo)
            for (i in 0 until m) fa[i] = when (es) { 4 -> bb.getFloat(); 8 -> bb.getDouble().toFloat(); else -> FaissImport.half(bb.getShort().toInt() and 0xffff) }
            sink(fa, m); left -= m
        }
    }

    private fun writeClu(dst: File, k: Int, d: Int, body: ((FloatArray, Int) -> Unit) -> Unit) {
        require(k > 0 && d > 0 && k.toLong() * d < Int.MAX_VALUE) { "聚类中心大小不对（$k × $d）" }
        DataOutputStream(dst.outputStream().buffered(1 shl 16)).use { o ->
            val h = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN); h.put(CLU_MAGIC.toByteArray(Charsets.US_ASCII)); h.putInt(k); h.putInt(d)
            o.write(h.array())
            val bb = ByteBuffer.allocate(16384 * 4).order(ByteOrder.LITTLE_ENDIAN)
            body { a, n -> bb.clear(); for (i in 0 until n) bb.putFloat(a[i]); o.write(bb.array(), 0, n * 4) }
        }
        require(dst.length() == 16L + k.toLong() * d * 4) { "聚类中心写出长度不符" }
    }

    /** 读 SVCCLU01 头：(K, D)，不是这个格式返回 null */
    fun cluHeader(f: File): Pair<Int, Int>? = runCatching {
        RandomAccessFile(f, "r").use { r ->
            val h = ByteArray(16); r.readFully(h)
            if (String(h, 0, 8, Charsets.US_ASCII) != CLU_MAGIC) return null
            val bb = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN); val k = bb.getInt(8); val d = bb.getInt(12)
            if (f.length() != 16L + k.toLong() * d * 4) null else k to d
        }
    }.getOrNull()

    // ---------------------------------------------------------------- 特征检索

    /**
     * 读 feature_and_index.pkl（{说话人编号: faiss 索引}），每个索引流式转成 ATRIIDX1 写到 [work]。
     * [maxBytes] = 保留向量的内存上限（超了按倒排表等比例抽样，[Part.capped] = true）。
     */
    fun importIndexPkl(ins: InputStream, work: File, maxBytes: Long): List<Part> {
        work.mkdirs()
        try {
            val root = PickleStream(ins.buffered(1 shl 16), big = blobHandler(work, maxBytes, true)).load()
            val m = root as? Map<*, *> ?: throw IllegalArgumentException("不是特征检索文件（根对象不是字典）")
            val out = ArrayList<Part>()
            for ((k, v) in m) {
                val ib = findIndex(v, work, maxBytes) ?: continue
                out += Part(Kind.INDEX, keyOf(k), ib.file, ib.info.kept, ib.info.d, ib.info.ntotal, ib.info.memCapped || ib.info.kept < ib.info.ntotal)
            }
            if (out.isEmpty()) throw IllegalArgumentException("不是 so-vits-svc 的特征检索文件（里面没有 faiss 索引）")
            return out
        } finally { work.listFiles()?.filter { it.name.startsWith("blob_") }?.forEach { it.delete() } }
    }

    private fun keyOf(k: Any?): String? = when (k) { is Number -> k.toLong().toString(); null -> null; else -> k.toString() }

    /** faiss 对象：新版 {"this": 字节}，旧版 numpy uint8 数组；字节已在读的时候转好（[IndexBlob]），否则从落盘的 [Blob] 再转 */
    private fun findIndex(v: Any?, work: File, maxBytes: Long): IndexBlob? {
        when (v) {
            is IndexBlob -> return v
            is ByteArray -> {   // 小索引（< 1 MB）没走流式，直接在内存里转
                if (v.size < 4 || String(v, 0, 4, Charsets.ISO_8859_1) !in FAISS_HEADS) return null
                val f = File(work, "idx_${System.nanoTime()}.bin")
                return IndexBlob(f, FaissImport.convert(v.inputStream(), f, cap = Int.MAX_VALUE, maxLists = Int.MAX_VALUE, maxBytes = maxBytes))
            }
            is Blob -> {
                val h = v.file.inputStream().use { i -> ByteArray(4).also { i.read(it) } }
                if (String(h, Charsets.ISO_8859_1) !in FAISS_HEADS) return null
                val f = File(work, "idx_${System.nanoTime()}.bin")
                return IndexBlob(f, v.file.inputStream().buffered(1 shl 20).use { FaissImport.convert(it, f, cap = Int.MAX_VALUE, maxLists = Int.MAX_VALUE, maxBytes = maxBytes) })
            }
            is PickleStream.Obj -> { findIndex(v.state, work, maxBytes)?.let { return it }; for (a in v.args) findIndex(a, work, maxBytes)?.let { return it } }
            is Map<*, *> -> for (x in v.values) findIndex(x, work, maxBytes)?.let { return it }
            is List<*> -> for (x in v) findIndex(x, work, maxBytes)?.let { return it }
        }
        return null
    }

    /** 单独的 faiss .index（export_index_for_onnx.py 导出的 Index-<编号>.index）：编号从文件名取，取不到为 null */
    fun importRawIndex(ins: InputStream, name: String, work: File, maxBytes: Long): Part {
        work.mkdirs()
        val f = File(work, "idx_${System.nanoTime()}.bin")
        val info = FaissImport.convert(ins.buffered(1 shl 20), f, cap = Int.MAX_VALUE, maxLists = Int.MAX_VALUE, maxBytes = maxBytes)
        val key = Regex("(?i)index[-_](\\d+)\\.index$").find(name)?.groupValues?.get(1)
        return Part(Kind.INDEX, key, f, info.kept, info.d, info.ntotal, info.memCapped || info.kept < info.ntotal)
    }

    // ---------------------------------------------------------------- 对到说话人

    /** 训练用 config.json 的 spk 字典（说话人名 → 编号）；读不到返回 null */
    fun spkIds(configText: String?): Map<String, Int>? = runCatching {
        val m = MiniJson.parse((configText ?: return null).removePrefix("\uFEFF")) as? Map<*, *> ?: return null
        val spk = m["spk"] as? Map<*, *> ?: return null
        spk.entries.mapNotNull { (k, v) -> (v as? Number)?.let { k.toString() to it.toInt() } }.toMap().ifEmpty { null }
    }.getOrNull()

    class Assigned(val cluster: Map<Int, Part>, val index: Map<Int, Part>, val unmatched: List<Part>, val badDim: List<Part>)

    /**
     * 把读出来的各份对到模型的说话人（[characters] 的位置）。
     *  - 聚类按说话人名对（kmeans 的键是训练集里的说话人文件夹名 = config 的 spk 名）；
     *  - 检索按说话人编号对（pkl 的键是 config spk 字典的值）：[spkIds] 有就用，没有按 Characters 的顺序当编号
     *    （preprocess_flist_config.py 生成的 spk 就是按顺序 0、1、2…）；
     *  - 模型只有一个说话人、文件里也只有一份时，不看名字 / 编号直接对上。
     * 维度和模型的内容特征维度（[dim]：vec768l12 = 768，vec256l9 = 256）不一样的不收。
     */
    fun assign(parts: List<Part>, characters: List<String>, spkIds: Map<String, Int>? = null, dim: Int = SvcModel.DIM): Assigned {
        val ok = parts.filter { it.dim == dim }
        val used = HashSet<Part>()
        fun one(kind: Kind): Map<Int, Part> {
            val ps = ok.filter { it.kind == kind }
            val by = LinkedHashMap<Int, Part>()
            if (ps.isEmpty()) return by
            if (characters.size == 1 && ps.size == 1) { by[0] = ps[0]; used += ps[0]; return by }
            for ((i, name) in characters.withIndex()) {
                val p = when (kind) {
                    Kind.CLUSTER -> ps.firstOrNull { it.key == name } ?: ps.firstOrNull { it.key.equals(name, true) }
                    Kind.INDEX -> { val id = (spkIds?.get(name) ?: i).toString(); ps.firstOrNull { it.key == id } }
                } ?: continue
                if (p in used) continue
                by[i] = p; used += p
            }
            return by
        }
        val c = one(Kind.CLUSTER); val x = one(Kind.INDEX)
        return Assigned(c, x, ok.filter { it !in used }, parts.filter { it.dim != dim })
    }

    // ---------------------------------------------------------------- 推理

    /** 聚类 / 检索混合器：输入输出都是展平的 [t·维度]（对齐到合成帧率之后） */
    interface Mixer : AutoCloseable {
        val kind: Kind
        val desc: String
        fun mix(c: FloatArray, t: Int, ratio: Float): FloatArray
    }

    /** 特征检索（复用 RVC 的 [FaissIvfIndex]） */
    class IndexMixer(val index: FaissIvfIndex, private val threads: Int) : Mixer {
        override val kind = Kind.INDEX
        override val desc get() = "检索 ${index.ntotal} 条 / ${index.nlist} 表"
        override fun mix(c: FloatArray, t: Int, ratio: Float) = index.mixFlat(c, t, ratio, threads)
        override fun close() {}
    }

    /**
     * 聚类：最近中心。中心文件内存映射（不占 Java 堆 / 原生堆），一张小图 Gemm(x, 中心ᵀ, ‖中心‖², α=−2) + ArgMin
     * 按 [chunk] 帧一块算距离（每块中间结果 chunk×K×4 字节，K=10000 时 256 帧约 10 MB），再按编号取中心混合。
     */
    class ClusterMixer(private val env: OrtEnvironment, file: File, threads: Int, private val chunk: Int = 256) : Mixer {
        override val kind = Kind.CLUSTER
        val k: Int; val d: Int
        private val centers: FloatBuffer
        private val cenT: OnnxTensor
        private val normT: OnnxTensor
        private val opts = OrtSession.SessionOptions()
        private val sess: OrtSession
        override val desc get() = "聚类 $k 个中心"
        init {
            val (kk, dd) = cluHeader(file) ?: throw IllegalArgumentException("聚类文件损坏：${file.name}")
            k = kk; d = dd
            val mb = FileChannel.open(file.toPath()).use { ch -> ch.map(FileChannel.MapMode.READ_ONLY, 16, k.toLong() * d * 4) }
            centers = mb.order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val nrm = ByteBuffer.allocateDirect(k * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val row = FloatArray(d)
            for (i in 0 until k) { centers.position(i * d); centers.get(row); var s = 0.0; for (v in row) s += v * v.toDouble(); nrm.put(i, s.toFloat()) }
            centers.position(0)
            var ct: OnnxTensor? = null; var nt: OnnxTensor? = null
            try {
                ct = OnnxTensor.createTensor(env, centers, longArrayOf(k.toLong(), d.toLong()))
                nt = OnnxTensor.createTensor(env, nrm, longArrayOf(k.toLong()))
                if (threads > 0) opts.setIntraOpNumThreads(threads)
                opts.setInterOpNumThreads(1)
                FileVcOrt.applyFileMode(opts)
                sess = env.createSession(graph(d), opts)
            } catch (t: Throwable) { ct?.close(); nt?.close(); opts.close(); throw t }
            cenT = ct; normT = nt
        }

        /** 每帧最近中心的编号 */
        fun nearest(c: FloatArray, t: Int): IntArray {
            val out = IntArray(t)
            var a = 0
            while (a < t) {
                val n = minOf(chunk, t - a)
                OnnxTensor.createTensor(env, FloatBuffer.wrap(c, a * d, n * d).slice(), longArrayOf(n.toLong(), d.toLong())).use { x ->
                    sess.run(mapOf("x" to x, "cen" to cenT, "cn" to normT)).use { r ->
                        val lb: LongBuffer = (r.get(0) as OnnxTensor).longBuffer
                        for (i in 0 until n) out[a + i] = lb.get(i).toInt()
                    }
                }
                a += n
            }
            return out
        }

        override fun mix(c: FloatArray, t: Int, ratio: Float): FloatArray {
            val idx = nearest(c, t)
            val out = FloatArray(t * d); val row = FloatArray(d); val cb = centers.duplicate()
            for (f in 0 until t) {
                cb.position(idx[f] * d); cb.get(row)
                val o = f * d
                for (j in 0 until d) out[o + j] = ratio * row[j] + (1f - ratio) * c[o + j]
            }
            return out
        }

        override fun close() { runCatching { sess.close() }; runCatching { cenT.close() }; runCatching { normT.close() }; runCatching { opts.close() } }

        companion object {
            /** ONNX：x[T,D]、cen[K,D]、cn[K] → idx[T]（int64）；Gemm(α=−2, β=1, transB=1) + ArgMin(axis=1) */
            fun graph(d: Int): ByteArray = Pb().apply {
                int(1, 8)                                   // ir_version
                msg(8) { str(1, ""); int(2, 13) }           // opset 13
                msg(7) {
                    msg(1) { str(1, "x"); str(1, "cen"); str(1, "cn"); str(2, "s"); str(3, "gemm"); str(4, "Gemm")
                        msg(5) { str(1, "alpha"); f32(2, -2f); int(20, 1) }
                        msg(5) { str(1, "beta"); f32(2, 1f); int(20, 1) }
                        msg(5) { str(1, "transB"); int(3, 1); int(20, 2) } }
                    msg(1) { str(1, "s"); str(2, "idx"); str(3, "argmin"); str(4, "ArgMin")
                        msg(5) { str(1, "axis"); int(3, 1); int(20, 2) }
                        msg(5) { str(1, "keepdims"); int(3, 0); int(20, 2) } }
                    str(2, "svc_cluster")
                    vinfo(11, "x", 1, listOf("T", d.toLong()))
                    vinfo(11, "cen", 1, listOf("K", d.toLong()))
                    vinfo(11, "cn", 1, listOf("K"))
                    vinfo(12, "idx", 7, listOf("T"))
                }
            }.o.toByteArray()
        }
    }

    /** 极简 protobuf 写入（只够写上面这张小图） */
    private class Pb {
        val o = ByteArrayOutputStream()
        fun v(x: Long) { var y = x; while (true) { if (y and 0x7fL.inv() == 0L) { o.write(y.toInt()); return }; o.write(((y and 0x7f) or 0x80).toInt()); y = y ushr 7 } }
        fun tag(num: Int, w: Int) = v(((num shl 3) or w).toLong())
        fun int(num: Int, x: Long) { tag(num, 0); v(x) }
        fun int(num: Int, x: Int) = int(num, x.toLong())
        fun f32(num: Int, x: Float) { tag(num, 5); val b = java.lang.Float.floatToIntBits(x); for (i in 0 until 4) o.write((b ushr (8 * i)) and 0xff) }
        fun bytes(num: Int, b: ByteArray) { tag(num, 2); v(b.size.toLong()); o.write(b) }
        fun str(num: Int, s: String) = bytes(num, s.toByteArray(Charsets.UTF_8))
        fun msg(num: Int, f: Pb.() -> Unit) = bytes(num, Pb().apply(f).o.toByteArray())
        /** ValueInfoProto：维度是 Long 写 dim_value，是 String 写 dim_param */
        fun vinfo(num: Int, name: String, elem: Int, dims: List<Any>) = msg(num) {
            str(1, name); msg(2) { msg(1) { int(1, elem); msg(2) { dims.forEach { dd -> msg(1) { if (dd is String) str(2, dd) else int(1, (dd as Number).toLong()) } } } } }
        }
    }
}
