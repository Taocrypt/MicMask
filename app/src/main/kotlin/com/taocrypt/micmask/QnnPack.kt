package com.taocrypt.micmask

import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.Inflater

/**
 * 骁龙 NPU（QNN HTP）运行库：按需从官方 Maven 仓库下载，不随 App 分发、不由本项目托管。
 *
 * 高通 QNN 库的许可（AI Stack License，随 com.qualcomm.qti:qnn-runtime 发布）只允许并入应用分发，不允许单独分发，
 * 所以 App 只记录官方包的坐标和每个库的 SHA-256，首次使用前让用户同意许可，然后直接从 Maven Central 或其国内镜像
 * 读取官方 AAR 中本机需要的几个 .so（HTTP Range，只下需要的部分），逐个校验后放进 App 外部目录；
 * 注入进程（shell）启动推理时再复制到 /data/local/tmp/micmask-models/ 下加载（外部存储不能直接加载原生库）。
 */
object QnnPack {
    const val VERSION = "2.42.0"
    const val LICENSE_URL = "https://softwarecenter.qualcomm.com/api/download/software/licenses/ai_model_hub/v1/LICENSE.pdf"
    private const val QAIRT_252 = "2.52.0"
    private fun artifact(version: String) = "com/qualcomm/qti/qnn-runtime/$version/qnn-runtime-$version.aar"
    fun runtimeVersion(arch: String) = runtimeVersion(deviceSoc(), arch, BuildConfig.SNAPDRAGON_QAIRT_252)
    internal fun runtimeVersion(soc: String?, arch: String, snapdragonEdition: Boolean): String {
        val eligible = when (socKey(soc)) {
            "SM8350", "SM8450", "SM8475" -> true
            else -> rawHubertSupported(soc)
        }
        return if (snapdragonEdition && eligible && archOf(soc) == arch) QAIRT_252 else VERSION
    }
    private val qa252Hashes = mapOf(
        "libQnnHtp.so" to "10cefeda0429dd2ebe022d1b7e026ca6b04c2e7245c14d292b1ac93bc2a49a4b",
        "libQnnHtpPrepare.so" to "6197d31a0ae498d88e9ee70e922662c408f5b0c517cf0e475ed70e503e36c239",
        "libQnnSystem.so" to "dfad964db348edb8c2f1b5c663029e8a4b3220fe547742de7429a9c172f8c3fd",
        "libQnnHtpV68Skel.so" to "29f3ce85d4ae7d1a3c5e810b64b7170d588e237544eb33a8bf2b6512e0a9418d",
        "libQnnHtpV68Stub.so" to "9599b5a8229df026ff3becfcd74875ba42e1a879fefb874a5548c73ce9c8850c",
        "libQnnHtpV69Skel.so" to "69833dae685415d432a4b72c7538660e69e573bf21399e97b3202e22b956c38b",
        "libQnnHtpV69Stub.so" to "92423d6771148752c33826639742b054b35a1796d78c100be5595dcf777acd77",
        "libQnnHtpV73Skel.so" to "3c35288c0179311ae943ef9b65c1f166d973937450077925dc789afb43e8a41f",
        "libQnnHtpV73Stub.so" to "0a670eb1aa05a60b2a0449c5af873723b7879337712f9d253691f8ecfa021134",
        "libQnnHtpV75Skel.so" to "f6f6d9c0130ad13a47ea6693143baa62569bbaa35e0f7b5c5365782046d76d70",
        "libQnnHtpV75Stub.so" to "ed5584de3c74901a74aca989aeab4081a67e22f9fb6cfcc34a56e8efb4441a5e",
        "libQnnHtpV79Skel.so" to "3c65767ae10b2638be5e6893f284fd410ae76b0fa53ec617817c2ee3b91261ab",
        "libQnnHtpV79Stub.so" to "f0190e56f2069ad27f88b7b4d22482942da1258da9f7a54a568cdb4d4e387ae3",
        "libQnnHtpV81Skel.so" to "6779807367876702654a0101933f8a39c05610c37e7ddead2c4928d27de989d6",
        "libQnnHtpV81Stub.so" to "510c62597b69f10118dff4311cc9f7e36d5069a616ef7bee6d60866544043f3b",
        "libQnnHtpV85Skel.so" to "3535b31dfbcd2d79c748207a204d5826b8761f4499421ea90ea4b06ff6366e14",
        "libQnnHtpV85Stub.so" to "6824062449dd104ffb6758c1bd4894f19fa0fe4f4d5815eb448eb88c7bd66502",
    )
    private val qa252Sizes = mapOf(
        "V68" to 44841972L,
        "V69" to 44852201L,
        "V73" to 45132521L,
        "V75" to 45148513L,
        "V79" to 45190677L,
        "V81" to 45591500L,
        "V85" to 45573039L,
    )
    private fun hashes(version: String) = if (version == QAIRT_252) qa252Hashes else SHA256
    /** 同一个官方 AAR 的几个公开镜像（sha1 一致：ab1009dfc48ead8c096543a72d41a0e8ecd77d32） */
    val MIRRORS = listOf(
        "https://maven.aliyun.com/repository/central",
        "https://repo.huaweicloud.com/repository/maven",
        "https://mirrors.cloud.tencent.com/nexus/repository/maven-public",
        "https://repo1.maven.org/maven2",
    )
    private val SHA256 = mapOf(
        "libQnnHtp.so" to "429b74453f3dc95c6b94ca20894b4e5f08fbf8604bf339e37ef30fc17819e542",
        "libQnnHtpPrepare.so" to "6db1ae82a43610030e3be326f36cf5f5323ed0f2adf4bb9222e5445e98b86e03",
        "libQnnSystem.so" to "dcdef54ab054072c5713974feada8af8c56558da184b7d9228e2e116aa3c7016",
        "libQnnHtpV68Skel.so" to "160a5a95d3553a6a3e0f12927cf2db4b17e286318c90153c239209c5fe44a4f6",
        "libQnnHtpV68Stub.so" to "e1bb5a7c27be7900996172130320ea03ec0263b2ef3fbf323a95e884fb385f67",
        "libQnnHtpV69Skel.so" to "f9e6fc5a8bcb4dce64e30d63782591bfdc101e469d5e84696515b6e143bfc921",
        "libQnnHtpV69Stub.so" to "8d57cc81e9be654cd71d25d02fab457ad2c8182145c37cb499015cd6e1b96df7",
        "libQnnHtpV73Skel.so" to "5799de9978ccaefd6e560b0aab94cae3e6a93450694df8b21f4ec711e99755cc",
        "libQnnHtpV73Stub.so" to "e91d29f2d6d8077652ba2902c5670dc9045d3caee413662e2d41529dfa93317b",
        "libQnnHtpV75Skel.so" to "443c090f7324b1199c172d0800d080c8c92d9541109a380b8cd34b1941db4e50",
        "libQnnHtpV75Stub.so" to "bec31085d942b9f56bb417ccb81e11b61403fcc452f7011694cf9df1ba1ea5f8",
        "libQnnHtpV79Skel.so" to "b378e9dc83ab255058ff962b4ed334eaa791869c031e9db1c6ec2c780029ddd0",
        "libQnnHtpV79Stub.so" to "9954e242900de0b40cc7a13c1d28696a3e867aa7584a00afaff8191a12f002eb",
        "libQnnHtpV81Skel.so" to "62b289888051553ae9d8d9eb3e37c3db0dc020dffe13e447176d72ec24d134e7",
        "libQnnHtpV81Stub.so" to "2428bc53fe0c1108ab2a0aef784c294755d69caaccbf4f15a7ecedd585a3f62e",
    )
    /** 压缩后大小（字节，用于显示下载量） */
    private val ZSIZE = mapOf(
        "libQnnHtp.so" to 982010L, "libQnnHtpPrepare.so" to 33969994L, "libQnnSystem.so" to 967800L,
        "V68" to 3021828L + 228120L, "V69" to 3430102L + 228119L, "V73" to 3677710L + 230401L,
        "V75" to 3697261L + 230409L, "V79" to 3781239L + 230395L, "V81" to 4078025L + 259335L,
    )

    private fun socKey(soc: String?) = soc?.trim()?.uppercase()?.substringBefore('-')?.removeSuffix("P")

    // V73/V79/V81 也有非旗舰设备，共用架构不能作为 2.52.0 的准入条件。
    internal fun rawHubertSupported(soc: String?) = when (socKey(soc)) {
        "SM8550", "SM8635", "SM8650", "SM8735", "SM8750", "SM8845", "SM8850", "SM8950", "SM8975" -> true
        else -> false
    }

    // QNN 2.52.0 严格编译时这两款的原始浮点图缺少算子，避免每次开始变声都重试。
    internal fun rawHubertCanCompile(soc: String?) = when (socKey(soc)) {
        "SM8635", "SM8735" -> false
        else -> rawHubertSupported(soc)
    }

    /** SoC → HTP 架构。V75（骁龙 8 Gen 3）已通过旧组件真机验证。 */
    fun archOf(soc: String?): String? = when (socKey(soc)) {
        "SM8350" -> "V68"
        "SM8450", "SM8475" -> "V69"
        "SM8550", "SM7675", "SM7635", "SM8635", "SM8735" -> "V73"
        // round10 P2：骁龙 7 Gen 3。依据 Google LiteRT supported_soc.csv「Qualcomm,SM7550,v73」；未真机验证，靠试跑失败退回 ORT / NEON
        "SM7550" -> "V73"
        "SM8650" -> "V75"
        "SM8750" -> "V79"
        "SM8850", "SM8845" -> "V81"
        "SM8950", "SM8975" -> "V85"
        else -> null
    }
    fun deviceSoc(): String? = if (android.os.Build.VERSION.SDK_INT >= 31) android.os.Build.SOC_MODEL else null
    fun deviceArch(): String? = deviceArch(deviceSoc(), BuildConfig.SNAPDRAGON_QAIRT_252)
    internal fun deviceArch(soc: String?, qairt252: Boolean): String? = if (qairt252) archOf(soc) else when (socKey(soc)) {
        "SM8635" -> "V75"
        "SM8735" -> "V79"
        "SM8950", "SM8975" -> null
        else -> archOf(soc)
    }
    fun verified(arch: String) = arch == "V75" && runtimeVersion(arch) == VERSION

    fun files(arch: String) = listOf("libQnnSystem.so", "libQnnHtp${arch}Stub.so", "libQnnHtpV${arch.removePrefix("V")}Skel.so", "libQnnHtp.so", "libQnnHtpPrepare.so")
    fun downloadBytes(arch: String) = if (runtimeVersion(arch) == QAIRT_252) qa252Sizes.getValue(arch) else (ZSIZE["libQnnHtp.so"]!! + ZSIZE["libQnnHtpPrepare.so"]!! + ZSIZE["libQnnSystem.so"]!! + (ZSIZE[arch] ?: 0L))
    fun dirName(arch: String) = "qnn-${runtimeVersion(arch)}-$arch"
    private const val MARK = "ok.txt"

    /** App 侧目录（外部私有目录，shell 可读） */
    fun appDir(ctx: android.content.Context, arch: String) = File(ctx.getExternalFilesDir(null) ?: File(ctx.filesDir, "ext"), dirName(arch))

    /**
     * 外部目录建不出时的备用目录：App 内部 files/qnn-<版本>-<架构>。
     * App 通过 Binder 传递只读文件描述符，注入进程不需要直接访问这个目录。
     */
    fun fallbackDir(filesDir: File, arch: String) = File(filesDir, dirName(arch))

    /** App 侧候选目录（外部优先）；[allowInternal] 表示允许使用内部备用目录。 */
    fun appDirs(ctx: android.content.Context, arch: String, allowInternal: Boolean): List<File> =
        listOf(appDir(ctx, arch)) + if (allowInternal) listOf(fallbackDir(ctx.filesDir, arch)) else emptyList()

    /** 第一个已装好的目录；都没装返回 null。App 侧和注入侧都用这个查找 */
    fun installedDir(dirs: List<File>, arch: String): File? = dirs.firstOrNull { installed(it, arch) }

    fun installed(dir: File, arch: String): Boolean =
        File(dir, MARK).isFile && files(arch).all { n -> File(dir, n).let { it.isFile && it.length() > 0 } }

    /** 逐个校验 dir 里的组件（存在 + SHA-256）；全对返回 null，否则返回第一个问题（日志 / 异常用） */
    fun verifyFiles(dir: File, names: List<String>, hashes: Map<String, String?> = SHA256): String? {
        if (!dir.isDirectory) return "目录不存在：${dir.path}"
        for (n in names) {
            val f = File(dir, n)
            if (!f.isFile) return "缺少 $n"
            val h = runCatching { sha256(f) }.getOrElse { return "读取 $n 失败：$it" }
            if (h != hashes[n]) return "$n 校验不符（$h）"
        }
        return null
    }

    // ------------------------------------------------------------ 下载

    class Progress(val done: Long, val total: Long, val mirror: String, val file: String)

    @Volatile var cancel = false

    /**
     * 组件目录建不出来（gone=false）或下载中被外部删掉（gone=true）。属于本机存储问题，换镜像也没用：直接终止下载。
     * message 是中文原文（日志用）；界面按 [dir] / [gone] 自己出翻译文案。
     */
    class DirUnavailable(val dir: File, val gone: Boolean, val why: String? = null) : IllegalStateException(
        if (gone) "NPU 组件目录在下载过程中被删除：${dir.path}（可能被清理软件删除，请重新下载）"
        else "无法创建 NPU 组件目录：${dir.path}（可能被清理软件删除或无权限，请重启 App 再试）")

    /** 目录状态（日志用） */
    fun dirState(dir: File, storageState: String) =
        "目录 ${dir.path} 存在=${dir.isDirectory} 上级存在=${dir.parentFile?.isDirectory} 外部存储=$storageState"

    /**
     * 建目录并拿到真实原因：用 java.nio Files.createDirectories（失败会抛带原因的异常，mkdirs 只返回 false）。
     * 成功返回 null，失败返回原因文本（异常类名 + 信息）。
     */
    fun mkdirsWhy(dir: File): String? = Dirs.mkdirsWhy(dir)

    /**
     * 确保 dir 是目录：先建一次；不行就调一次 [recreate]（如 ctx.getExternalFilesDir(null) 让系统重建
     * Android/data/<包名>/files）再建；仍不行抛 [DirUnavailable]（带真实原因 why）。纯文件逻辑，便于单测。
     */
    fun ensureDir(dir: File, recreate: () -> Unit, log: (String) -> Unit = {}) {
        val why1 = mkdirsWhy(dir) ?: return
        log("QNN 下载：建不出目录（$why1），请系统重建外部目录后重试")
        runCatching { recreate() }.onFailure { log("QNN 下载：重建外部目录出错 $it") }
        val why2 = mkdirsWhy(dir)
        if (why2 != null) { log("QNN 下载：重建后仍建不出目录（$why2）"); throw DirUnavailable(dir, gone = false, why = why2) }
        log("QNN 下载：目录已重建 ${dir.path}")
    }

    /**
     * 选下载目录：先确保 [primary]（外部目录）；建不出且给了 [fallback]（系统权限模式下的内部备用目录）就改用它。
     * 两处都建不出抛 primary 的 [DirUnavailable]。返回实际使用的目录。
     */
    fun pickDir(primary: File, fallback: File?, recreate: () -> Unit, log: (String) -> Unit = {}): File {
        try { ensureDir(primary, recreate, log); return primary }
        catch (e: DirUnavailable) {
            if (fallback == null) throw e
            log("QNN 下载：外部目录不可用（${e.why}），改用 App 内部备用目录 ${fallback.path}")
            val why = mkdirsWhy(fallback)
            if (why != null) { log("QNN 下载：备用目录也建不出（$why）"); throw e }
            return fallback
        }
    }

    /**
     * 下载并安装到 dir。可断点续传（每个库的压缩数据先写 .part）；任一镜像失败自动换下一个（目录类错误除外，直接终止）。
     * [recreate]：目录建不出时让系统重建外部目录；[storageState]：外部存储状态（日志用）。
     */
    fun download(primary: File, arch: String, fallback: File? = null, recreate: () -> Unit = {}, storageState: () -> String = { "?" }, onProgress: (Progress) -> Unit): File {
        cancel = false
        com.taocrypt.micmask.repo.DownloadNetHint.begin()
        L.i("QNN 下载：开始，${dirState(primary, runCatching(storageState).getOrDefault("?"))}")
        val dir = pickDir(primary, fallback, recreate) { L.w("$it；${dirState(primary, runCatching(storageState).getOrDefault("?"))}") }
        val logDir: (String) -> Unit = { L.w("$it；${dirState(dir, runCatching(storageState).getOrDefault("?"))}") }
        val reDir: () -> Unit = if (dir == primary) recreate else ({})
        File(dir, MARK).delete()
        val version = runtimeVersion(arch)
        val path = artifact(version)
        val hashes = hashes(version)
        val mirrors = rankMirrors(path)
        L.i("QNN 下载：镜像顺序 ${mirrors.joinToString { host(it.first) + " " + it.second + "ms" }}")
        if (mirrors.isEmpty()) throw IllegalStateException("所有镜像都连不上")
        var lastErr: Throwable? = null
        for ((base, _) in mirrors) {
            try {
                val url = "$base/$path"
                val entries = centralDir(url)
                val want = files(arch)
                val total = want.sumOf { n -> entries[n]?.csize ?: throw IllegalStateException("官方包里没有 $n") }
                var doneBefore = 0L
                for (n in want) {
                    val e = entries.getValue(n)
                    val out = File(dir, n)
                    if (out.isFile && out.length() == e.usize && sha256(out) == hashes[n]) { doneBefore += e.csize; onProgress(Progress(doneBefore, total, host(base), n)); continue }
                    ensureDir(dir, reDir, logDir)   // 每个文件写 .part 前再确认一次（下载途中可能被清理软件删掉）
                    val part = File(dir, "$n.part")
                    val start = dataStart(url, e)
                    fetchTo(url, start, e.csize, part) { got -> onProgress(Progress(doneBefore + got, total, host(base), n)) }
                    inflateTo(part, e, out)
                    val h = sha256(out)
                    if (h != hashes[n]) { out.delete(); part.delete(); throw SecurityException("$n 校验不符（$h）") }
                    part.delete()
                    out.setReadable(true, false)
                    doneBefore += e.csize
                    L.i("QNN 下载：$n 完成（${e.usize shr 10} KB，来源 ${host(base)}）")
                }
                // 写 ok.txt 前再整体校验一次（下载途中可能被清理软件删掉部分文件）
                verifyFiles(dir, want, hashes)?.let { bad ->
                    if (!dir.isDirectory) throw DirUnavailable(dir, gone = true, why = bad)
                    throw IllegalStateException("下载完成后校验失败：$bad")
                }
                File(dir, MARK).writeText("qnn-runtime $version $arch\n" + want.joinToString("\n") { "$it ${hashes[it]}" })
                if (dir != primary) L.w("QNN 下载：已装到内部备用目录 ${dir.path}（外部目录不可用）")
                return dir
            } catch (t: Throwable) {
                if (cancel) throw InterruptedException("已取消")
                if (t is DirUnavailable) { logDir("QNN 下载：$t"); throw t }
                // 目录在下载途中没了（写 / 解压时 ENOENT）：换镜像也会一样失败，直接终止并说明
                if (!dir.isDirectory) { logDir("QNN 下载：目录被删除（$t）"); throw DirUnavailable(dir, gone = true) }
                lastErr = t
                L.w("QNN 下载：${host(base)} 失败，换下一个镜像：$t")
            }
        }
        throw lastErr ?: IllegalStateException("下载失败")
    }

    fun delete(dir: File) = dir.deleteRecursively()
    /** 两处（外部 + 内部备用）都删；全部删干净（或本来就没有）返回 true */
    fun deleteAll(dirs: List<File>) = dirs.map { !it.exists() || it.deleteRecursively() }.all { it }

    private fun host(u: String) = runCatching { URL(u).host }.getOrDefault(u)

    /** 并发试连每个镜像（取 1 KB），按耗时排序，连不上的剔除 */
    private fun rankMirrors(path: String): List<Pair<String, Long>> {
        val res = java.util.concurrent.ConcurrentHashMap<String, Long>()
        val ts = (MIRRORS + "https://repo.maven.apache.org/maven2").map { m ->
            Thread {
                runCatching {
                    val t = System.nanoTime()
                    val b = range("$m/$path", 0, 1024)
                    if (b.size == 1024) res[m] = (System.nanoTime() - t) / 1_000_000
                }.onFailure { L.w("QNN 镜像 ${host(m)} 不可用：$it") }
            }.also { it.start() }
        }
        ts.forEach { it.join(12_000) }
        return res.entries.sortedBy { it.value }.map { it.key to it.value }
    }

    private class Entry(val name: String, val method: Int, val csize: Long, val usize: Long, val lho: Long)

    private fun open(url: String, from: Long, to: Long): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000; readTimeout = 20_000
            setRequestProperty("Range", "bytes=$from-$to")
            setRequestProperty("User-Agent", "MicMask")
        }

    private fun range(url: String, from: Long, len: Int): ByteArray {
        val c = open(url, from, from + len - 1)
        try {
            if (c.responseCode != 206) throw IllegalStateException("不支持分段下载（HTTP ${c.responseCode}）")
            return c.inputStream.use { it.readBytes() }
        } finally { c.disconnect() }
    }

    private fun totalSize(url: String): Long {
        val c = open(url, 0, 0)
        try {
            if (c.responseCode != 206) throw IllegalStateException("HTTP ${c.responseCode}")
            return c.getHeaderField("Content-Range")?.substringAfter('/')?.trim()?.toLongOrNull() ?: throw IllegalStateException("没有 Content-Range")
        } finally { c.disconnect() }
    }

    private fun u16(b: ByteArray, o: Int) = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)
    private fun u32(b: ByteArray, o: Int) = u16(b, o).toLong() or (u16(b, o + 2).toLong() shl 16)

    /** 读 zip 中央目录：文件名（去掉路径）→ 条目 */
    private fun centralDir(url: String): Map<String, Entry> {
        val size = totalSize(url)
        val tailLen = minOf(size, 65_557L).toInt()
        val tail = range(url, size - tailLen, tailLen)
        var p = tailLen - 22
        while (p >= 0 && u32(tail, p) != 0x06054b50L) p--
        if (p < 0) throw IllegalStateException("不是 zip")
        val cdSize = u32(tail, p + 12); val cdOff = u32(tail, p + 16)
        val cd = range(url, cdOff, cdSize.toInt())
        val m = HashMap<String, Entry>()
        var q = 0
        while (q + 46 <= cd.size && u32(cd, q) == 0x02014b50L) {
            val method = u16(cd, q + 10); val cs = u32(cd, q + 20); val us = u32(cd, q + 24)
            val nl = u16(cd, q + 28); val xl = u16(cd, q + 30); val cl = u16(cd, q + 32); val lho = u32(cd, q + 42)
            val name = String(cd, q + 46, nl, Charsets.UTF_8)
            if (name.startsWith("jni/arm64-v8a/")) { val n = name.substringAfterLast('/'); m[n] = Entry(n, method, cs, us, lho) }
            q += 46 + nl + xl + cl
        }
        return m
    }

    private fun dataStart(url: String, e: Entry): Long {
        val h = range(url, e.lho, 30)
        if (u32(h, 0) != 0x04034b50L) throw IllegalStateException("本地文件头不对")
        return e.lho + 30 + u16(h, 26) + u16(h, 28)
    }

    /** 分块（4 MB）下载 [start, start+len) 到 part，已有部分续传；每块最多重试 3 次 */
    private fun fetchTo(url: String, start: Long, len: Long, part: File, prog: (Long) -> Unit) {
        RandomAccessFile(part, "rw").use { raf ->
            if (raf.length() > len) raf.setLength(0)
            var got = raf.length()
            raf.seek(got)
            val buf = ByteArray(64 * 1024)
            while (got < len) {
                if (cancel) throw InterruptedException("已取消")
                val end = minOf(len, got + 4L * 1024 * 1024)
                var ok = false; var err: Throwable? = null
                for (attempt in 0 until 3) {
                    try {
                        val c = open(url, start + got, start + end - 1)
                        try {
                            if (c.responseCode != 206) throw IllegalStateException("HTTP ${c.responseCode}")
                            c.inputStream.use { ins ->
                                while (got < end) {
                                    if (cancel) throw InterruptedException("已取消")
                                    val k = ins.read(buf, 0, minOf(buf.size.toLong(), end - got).toInt())
                                    if (k < 0) break
                                    raf.write(buf, 0, k); got += k; prog(got)
                                    com.taocrypt.micmask.repo.DownloadNetHint.bytes(k.toLong())
                                }
                            }
                        } finally { c.disconnect() }
                        if (got >= end) { ok = true; break }
                    } catch (t: InterruptedException) { throw t } catch (t: Throwable) { err = t; com.taocrypt.micmask.repo.DownloadNetHint.retry(t); Thread.sleep(500L * (attempt + 1)) }
                }
                if (!ok) throw err ?: IllegalStateException("下载中断")
            }
        }
    }

    private fun inflateTo(part: File, e: Entry, out: File) {
        val tmp = File(out.path + ".tmp")
        part.inputStream().buffered().use { ins ->
            tmp.outputStream().buffered().use { os ->
                if (e.method == 0) ins.copyTo(os)
                else if (e.method == 8) {
                    val inf = Inflater(true); val ib = ByteArray(64 * 1024); val ob = ByteArray(256 * 1024)
                    try {
                        while (!inf.finished()) {
                            if (inf.needsInput()) { val k = ins.read(ib); if (k < 0) break; inf.setInput(ib, 0, k) }
                            val n = inf.inflate(ob); if (n > 0) os.write(ob, 0, n)
                        }
                    } finally { inf.end() }
                } else throw IllegalStateException("不支持的压缩方式 ${e.method}")
            }
        }
        if (tmp.length() != e.usize) { tmp.delete(); throw IllegalStateException("${e.name} 解压后大小不符") }
        out.delete(); if (!tmp.renameTo(out)) throw IllegalStateException("写入 ${out.name} 失败")
    }

    fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins -> val b = ByteArray(256 * 1024); while (true) { val k = ins.read(b); if (k < 0) break; md.update(b, 0, k) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    // ------------------------------------------------------------ shell 侧

    const val SHELL_ROOT = "/data/local/tmp/micmask-models"

    /**
     * 注入侧找 App 下载的组件：外部目录（shell 可读）在前；[appFilesDir] 只在系统权限模式（注入服务在 App 进程里）传入，
     * 这时也认 App 内部备用目录（与 [fallbackDir] 同一规则）。
     */
    fun shellSources(pkg: String?, arch: String, appFilesDir: File? = null): List<File> =
        listOfNotNull(pkg, BuildConfig.APPLICATION_ID, "com.taocrypt.micmask").distinct().map { File("/storage/emulated/0/Android/data/$it/files", dirName(arch)) } +
            listOfNotNull(appFilesDir?.let { fallbackDir(it, arch) })

    /**
     * 注入进程用：返回可加载的 QNN 目录（/data/local/tmp/micmask-models/qnn-<版本>-<架构>）。
     * 没有就从 App 外部目录复制并逐个校验；App 没下载过或本机不是已知骁龙返回 null。
     */
    @Synchronized
    fun installFromApp(root: File, arch: String, copy: (File) -> Unit): File {
        val dst = File(root.canonicalFile, dirName(arch))
        check(dst == dst.canonicalFile) { "QNN 组件目录重定向" }
        if (installed(dst, arch)) return dst
        val marker = File(dst, MARK)
        check(!marker.exists() || marker.delete()) { "无法移除旧 QNN 安装标记" }
        val expected = hashes(runtimeVersion(arch))
        for (name in files(arch)) writeAtomic(File(dst, name)) { tmp ->
            copy(tmp)
            check(sha256(tmp) == expected.getValue(name)) { "$name 校验不符" }
        }
        writeAtomic(marker) { it.writeText("qnn-runtime ${runtimeVersion(arch)} $arch\n") }
        return dst
    }

    @Synchronized
    fun shellDir(pkg: String?, root: String = SHELL_ROOT, appFilesDir: File? = null): File? {
        val arch = deviceArch() ?: return null
        val hashes = hashes(runtimeVersion(arch))
        val dst = File(root, dirName(arch))
        if (installed(dst, arch)) return dst
        val src = installedDir(shellSources(pkg, arch, appFilesDir), arch) ?: return null
        return runCatching {
            dst.deleteRecursively(); dst.mkdirs()
            for (n in files(arch)) {
                val o = File(dst, n)
                File(src, n).copyTo(o, overwrite = true)
                if (sha256(o) != hashes[n]) throw SecurityException("$n 复制后校验不符")
                o.setReadable(true, false)
            }
            File(src, MARK).copyTo(File(dst, MARK), overwrite = true)
            L.i("QNN 库已从 ${src.path} 复制到 ${dst.path}")
            dst
        }.onFailure { L.e("QNN 库复制失败", it); dst.deleteRecursively() }.getOrNull()
    }
}
