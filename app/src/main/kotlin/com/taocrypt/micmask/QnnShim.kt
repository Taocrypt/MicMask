package com.taocrypt.micmask

import java.io.File
import java.util.concurrent.locks.ReentrantReadWriteLock

/**
 * QNN HTP 后端垫片（feat/qnn-shim，实验；原型与评估见 docs/notes/ort-qnn-fusion-eval-2026-12-29.md）。
 *
 * libmicmask_qnnshim.so 随 APK（arm64-v8a，约 12 KB，只链 libdl / liblog，不含高通代码）；QNN 库仍由用户下载（[QnnPack]），不进 APK。
 * 用法：某个 QNN 会话要在**首次编译**时加 HTP 自定义图配置（ORT 1.29 没有这个选项）时：
 *  1. [shimPath] 把垫片复制到这个进程的 QNN 加载目录（和 libQnnSystem.so 同目录：ORT 按 backend_path 同目录找它），
 *     设 MM_QNN_HTP_REAL = 同目录真 libQnnHtp.so 的绝对路径，System.load 垫片，[nProbe] 让它加载真库并把 graphCreate 换成包装函数；
 *     任何一步失败：本进程记 [broken]、返回 null，调用方直接用真库、不加配置（NPU 路径照旧，只是没有新写法）。
 *  2. [locked]：进程级读写锁。带配置的会话拿写锁「设 MM_QNN_GCFG → 建会话 → 清变量」；其余所有 QNN 会话（人声分离正常路径与诊断、
 *     文件变声 / 实时变声的 HuBERT、RMVPE、声码器，含 120 s 超时后仍在后台跑的编译）拿读锁——它们彼此照旧并行，只是不会和
 *     「变量已设」的那段时间重叠（垫片就地改了真库的提供者表，变量设着时任何新编译都会被加上配置）。
 *  3. 带配置编译出的缓存（上下文 / 结论）文件名加 [tag]（如 _g150），不复用旧缓存；不加配置时文件名不变（旧缓存照用）。
 * 从上下文缓存加载不调用 graphCreate，用真库 backend_path 即可（不依赖垫片）。
 * 未经真机验证（沙箱 x86 HTP 模拟器验证过原型链路）。
 */
object QnnShim {
    const val LIB = "libmicmask_qnnshim.so"
    const val ENV_CFG = "MM_QNN_GCFG"
    const val ENV_REAL = "MM_QNN_HTP_REAL"
    /** QNN_HTP_GRAPH_CONFIG_OPTION_ADVANCED_ACTIVATION_FUSION = false（同 onnxruntime-qnn PR #1315 的 disable_htp_advanced_activation_fusion=1） */
    const val CFG_NOFUSE = "15=0"
    /** QNN_HTP_GRAPH_CONFIG_OPTION_HIGH_PRECISION_SIGMOID = true（ORT 未暴露） */
    const val CFG_HPSIG = micmask.core.VocalSepNpuGraph.DEFAULT_CFG

    /**
     * 「HuBERT NPU 关激活融合」实验开关（默认关）。App 进程由 MainViewModel 从设置读（pref ai_hub_nofuse），
     * 注入进程由 [LiveRvc.setVocoder] 的 [LiveRvc.HUB_NOFUSE_FLAG] 位设。只影响 HuBERT 的 QNN 会话。
     */
    @Volatile var hubNoFuse = false
    /** HuBERT 首次编译要加的图配置，关时 null */
    fun hubCfg(): String? = if (hubNoFuse) CFG_NOFUSE else null

    /** 缓存文件名标记：null / 空 → ""；"15=0" → "_g150"；"15=0,16=1" → "_g150-161" */
    fun tag(cfg: String?): String = micmask.core.VocalSepNpuGraph.cfgTag(cfg)

    /** 日志用：配置的说明 */
    fun describe(cfg: String?): String = if (cfg.isNullOrBlank()) "无（原样）" else cfg.split(',').joinToString("，") { kv ->
        when (kv.trim()) {
            CFG_NOFUSE -> "关高级激活融合（15=0）"
            CFG_HPSIG -> "高精度 Sigmoid（16=1）"
            else -> kv.trim()
        }
    }

    // ---------------------------------------------------------------- 进程级锁

    private val rw = ReentrantReadWriteLock(true)
    /** 设 / 清环境变量（单测替换；value = null 表示清除） */
    @Volatile internal var setEnv: (String, String?) -> Unit = { k, v -> if (v == null) android.system.Os.unsetenv(k) else android.system.Os.setenv(k, v, true) }
    @Volatile internal var log: (String) -> Unit = { L.i(it) }

    /**
     * 建 QNN 会话的临界区。[cfg] 为空：读锁（不设变量，和其他不带配置的会话并行）；非空：写锁内设 MM_QNN_GCFG，[block] 结束（含异常）后清掉再放锁。
     * 同一线程持读锁时不能再要写锁（会死锁），直接抛 IllegalStateException。
     */
    fun <T> locked(cfg: String?, what: String, block: () -> T): T {
        if (cfg.isNullOrBlank()) {
            val r = rw.readLock()
            if (!r.tryLock()) { log("QNN 垫片锁：$what 等带图配置的 QNN 编译结束"); r.lock() }
            try { return block() } finally { r.unlock() }
        }
        check(rw.readHoldCount == 0) { "QNN 垫片锁：$what 在读锁里要写锁" }
        val w = rw.writeLock()
        if (!w.tryLock()) {
            val t0 = System.currentTimeMillis()
            log("QNN 垫片锁：$what（图配置 $cfg）等其他 QNN 会话建完（含可能仍在后台的编译）")
            w.lock()
            log("QNN 垫片锁：$what 等了 ${System.currentTimeMillis() - t0}ms")
        }
        try {
            setEnv(ENV_CFG, cfg)
            try { return block() } finally { runCatching { setEnv(ENV_CFG, null) } }
        } finally { w.unlock() }
    }

    /** 单测用：当前是否有人持锁（读或写） */
    internal fun busy(): Boolean = rw.isWriteLocked || rw.readLockCount > 0

    // ---------------------------------------------------------------- 部署

    /** App 进程启动时设（applicationInfo.nativeLibraryDir）；注入进程没有时靠 java.library.path / 已加载库的目录 / APK 里取 */
    @Volatile var nativeDir: String? = null
    /** 本进程垫片不可用的原因（之后不再尝试），可用或没试过为 null */
    @Volatile var broken: String? = null; private set
    private var loadedPath: String? = null
    private var probeDesc: String = ""

    @JvmStatic private external fun nProbe(real: String): String
    @JvmStatic private external fun nStatus(): String

    /** 垫片计数（日志用）；没加载过返回 "未加载" */
    fun status(): String = synchronized(this) { if (loadedPath == null) "未加载" else runCatching { nStatus() }.getOrElse { "读取失败：${it.message}" } }

    /** 带配置的图数（[status] 里 withCfg），没加载为 -1 */
    fun cfgCount(): Int = Regex("withCfg=(\\d+)").find(status())?.groupValues?.get(1)?.toIntOrNull() ?: -1

    /**
     * 带图配置建会话时用的 backend_path：垫片就绪返回它的绝对路径，否则 null（原因写日志，本进程不再试）。
     * [qnnDir] = 本进程实际加载 QNN 库的目录（含 libQnnHtp.so、libQnnSystem.so）。
     */
    @Synchronized fun shimPath(qnnDir: File): String? {
        broken?.let { return null }
        val real = File(qnnDir, "libQnnHtp.so")
        val dst = File(qnnDir, LIB)
        loadedPath?.let { lp ->
            if (lp == dst.absolutePath) return lp
            log("QNN 垫片：本进程已从 $lp 加载，和这次的 QNN 目录 ${qnnDir.path} 不同，这次不用垫片")
            return null
        }
        try {
            if (!real.isFile) throw IllegalStateException("QNN 目录里没有 libQnnHtp.so：${qnnDir.path}")
            val (bytes, from) = sourceBytes() ?: throw IllegalStateException("APK 里找不到 $LIB")
            if (!dst.isFile || dst.length() != bytes.size.toLong() || !dst.readBytes().contentEquals(bytes)) {
                val tmp = File(qnnDir, "$LIB.tmp")
                tmp.writeBytes(bytes)
                dst.delete()
                if (!tmp.renameTo(dst)) { tmp.delete(); throw IllegalStateException("改名失败 ${dst.path}") }
                log("QNN 垫片：已从 $from 复制到 ${dst.path}（${bytes.size} B）")
            }
            runCatching { dst.setReadable(true, false) }
            setEnv(ENV_REAL, real.absolutePath)
            System.load(dst.absolutePath)
            loadedPath = dst.absolutePath
            val r = nProbe(real.absolutePath)
            if (!r.startsWith("ok")) throw IllegalStateException("垫片探测失败：$r")
            probeDesc = r
            log("QNN 垫片就绪：$r（${dst.path}）")
            return dst.absolutePath
        } catch (e: Throwable) {
            val why = e.message ?: e.javaClass.simpleName
            broken = why
            L.w("QNN 垫片不可用（本进程不再尝试；带图配置的会话改为直接用真库、不加配置）：$why")
            return null
        }
    }

    /** 垫片 so 的内容与来源：nativeLibraryDir → java.library.path → 已加载的 libmicmask_vocoder.so 所在目录 → APK 里的 lib/arm64-v8a/ */
    private fun sourceBytes(): Pair<ByteArray, String>? {
        val maps = runCatching { File("/proc/self/maps").readLines() }.getOrDefault(emptyList())
        val dirs = LinkedHashSet<String>()
        nativeDir?.let { dirs += it }
        System.getProperty("java.library.path")?.split(':')?.filter { it.isNotBlank() }?.let { dirs += it }
        maps.mapNotNull { l -> l.substringAfter(' ', "").trim().split(Regex("\\s+")).lastOrNull()?.takeIf { it.endsWith("/libmicmask_vocoder.so") } }
            .forEach { dirs += File(it).parent ?: return@forEach }
        for (d in dirs) {
            val f = File(d, LIB)
            if (f.isFile && f.length() > 0) return runCatching { f.readBytes() to f.path }.getOrNull() ?: continue
        }
        val apks = LinkedHashSet<String>()
        System.getProperty("java.class.path")?.split(':')?.filter { it.endsWith(".apk") }?.let { apks += it }
        maps.mapNotNull { l -> l.trim().split(Regex("\\s+")).lastOrNull()?.takeIf { it.endsWith("/base.apk") && "taocrypt" in it } }.forEach { apks += it }
        for (a in apks) runCatching {
            java.util.zip.ZipFile(a).use { z ->
                val e = z.getEntry("lib/arm64-v8a/$LIB") ?: return@runCatching
                return z.getInputStream(e).use { it.readBytes() } to "$a!/lib/arm64-v8a/$LIB"
            }
        }
        return null
    }
}

/** QnnShim 的会话辅助（HuBERT 等调用方共用） */
internal object QnnShimUse {
    fun real(qnnDir: File): String = File(qnnDir, "libQnnHtp.so").absolutePath

    /** 首次编译用的 backend_path：带配置且垫片就绪 → 垫片，否则真库 */
    fun backend(qnnDir: File, cfg: String?): String = if (cfg.isNullOrBlank()) real(qnnDir) else QnnShim.shimPath(qnnDir) ?: real(qnnDir)

    /**
     * 想要的配置 [want] 实际用不用：带这个配置的缓存已在（[cached]，加载不需要垫片）或垫片就绪 → [want]，否则 null（照旧）
     */
    fun effective(qnnDir: File, want: String?, cached: () -> Boolean): String? =
        want?.takeIf { cached() || QnnShim.shimPath(qnnDir) != null }

    /** 日志：开关状态说明 */
    fun stateLine(want: String?, eff: String?): String = when {
        want == null -> "关"
        eff != null -> "开（HTP 图配置 ${QnnShim.describe(eff)}，缓存后缀 ${QnnShim.tag(eff)}）"
        else -> "开，但 QNN 垫片不可用（${QnnShim.broken ?: "?"}），这次照旧编译 / 加载"
    }

    /**
     * 首次编译：[QnnShim.locked] 里跑 [block]；带配置时前后读垫片计数，记一行「本次给几个图加了配置」（0 = 没经过垫片建图，配置没生效），
     * 并交给 [onCount]（-1 = 读不到计数）
     */
    fun <T> compile(cfg: String?, what: String, onCount: ((Int) -> Unit)? = null, block: () -> T): T {
        if (cfg.isNullOrBlank()) return QnnShim.locked(null, what, block)
        var n = -1
        val r = QnnShim.locked(cfg, what) {
            // 计数在写锁里读：别的带配置编译不会插进来
            val before = QnnShim.cfgCount()
            val x = block()
            val after = QnnShim.cfgCount()
            n = if (before >= 0 && after >= 0) after - before else -1
            x
        }
        onCount?.invoke(n)
        if (n > 0) L.i("$what：QNN 垫片给 $n 个图加了图配置 $cfg（${QnnShim.status()}）")
        else L.w("$what：QNN 垫片这次没给任何图加配置（$cfg 未生效，${QnnShim.status()}）")
        return r
    }

    /** 带配置的那次编译失败了（结论文件 ok=false 且原因是生成上下文失败）：调用方改用不带配置的再来一次 */
    fun genFailed(meta: File): Boolean = meta.isFile && runCatching {
        val j = org.json.JSONObject(meta.readText())
        !j.optBoolean("ok", true) && j.optString("why").let { it.contains("生成 QNN 上下文失败") || it.contains("没生成 QNN 上下文文件") || it.contains("后台编译出错") }
    }.getOrDefault(false)

    /** 对 CPU 参考的 SNR（dB）：10·log10(Σref² / Σ(ref−got)²)，按扁平数组前 min 长度 */
    fun snrDb(ref: FloatArray, got: FloatArray): Double {
        var s = 0.0; var e = 0.0
        for (i in 0 until minOf(ref.size, got.size)) { val a = ref[i].toDouble(); val d = a - got[i]; s += a * a; e += d * d }
        return if (e <= 0.0) 200.0 else 10 * kotlin.math.log10(s / e)
    }
    fun flat(a: Array<FloatArray>): FloatArray { val n = a.sumOf { it.size }; val o = FloatArray(n); var k = 0; for (r in a) { r.copyInto(o, k); k += r.size }; return o }
}
