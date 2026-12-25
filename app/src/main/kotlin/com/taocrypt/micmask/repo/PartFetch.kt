package com.taocrypt.micmask.repo

import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * 阶段 B13（用户 12-23 16:10，真机 ph-1610：CNB 下到第 10 秒 connection closed，整次下载作废）：分段下载，每段单独重试、续传。
 *
 *  - 每段先下到 [dir]/<键>.seg（键 = 地址里的 LFS oid，没有就用地址的 sha256 前 16 位），下完校验：地址里有 LFS oid（`/-/lfs/<64 位十六进制>`）
 *    就比这一段的 SHA-256（LFS oid 就是对象内容的 SHA-256），没有就比服务器给的长度；通过后写 <键>.ok（长度 + 修改时间），之后不重下。
 *  - 一段失败（断线、超时、SSL、长度不对、校验不对）最多重试 [RETRIES] 次，间隔按 [BACKOFF_MS] 退避；断线时已经写下的字节保留，
 *    下一次带 `Range: bytes=<已有>-` 续传（服务器回 206 接着写，回 200 就从头写）。
 *  - 取消（[InterruptedException]、CancellationException，或进度回调里抛的异常）不重试，已下的段留着下次续。
 *  - 全部段齐了按顺序拼成 [dst]，整体再核一次大小和 SHA-256（[size] / [sha256]），对上才算完成，然后删掉分段目录。
 * 纯逻辑：网络由 [Http] 提供，单测用假的（PartFetchTest）。
 */
class PartFetch(
    private val http: Http,
    private val log: (String) -> Unit = {},
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    /** 每读到一块数据调一次（慢速检测） */
    private val onBytes: (Long) -> Unit = {},
) {
    class Resp(val code: Int, val body: InputStream, val length: Long, private val closer: () -> Unit = {}) : java.io.Closeable {
        override fun close() { runCatching { body.close() }; closer() }
    }
    fun interface Http {
        /** 打开 [url]，[from] > 0 时带 Range: bytes=[from]-；返回 200 / 206（其它状态码由实现抛 IOException） */
        fun open(url: String, from: Long): Resp
    }

    /** 单段校验失败（内容不对，重试一次可能好；全部重试用完仍不对则不是网络问题） */
    class BadPart(msg: String) : java.io.IOException(msg)

    /**
     * 下载 [urls]（按顺序拼接）到 [dst]；[tag] 是日志前缀（例如「人声分离」），[progress] 收到已下总字节数，抛异常即中止。
     */
    fun fetch(tag: String, urls: List<String>, dir: File, dst: File, size: Long, sha256: String, progress: (Long) -> Unit) {
        require(urls.isNotEmpty())
        dir.mkdirs()
        val segs = urls.mapIndexed { i, u -> Seg(i, u, File(dir, key(u) + ".seg"), File(dir, key(u) + ".ok"), oid(u)) }
        var doneBytes = 0L
        for (s in segs) {
            if (s.okNow()) { doneBytes += s.file.length(); log("$tag：第 ${s.i + 1}/${segs.size} 段已下完并校验过（${s.file.length()} 字节），不重下"); progress(doneBytes); continue }
            val base = doneBytes
            fetchSeg(tag, s, segs.size) { have -> progress(base + have) }
            doneBytes += s.file.length()
            progress(doneBytes)
        }
        // 拼接 + 整体校验
        val tmp = File(dst.path + ".part"); tmp.delete()
        val md = MessageDigest.getInstance("SHA-256")
        tmp.outputStream().buffered(1 shl 20).use { o ->
            val buf = ByteArray(1 shl 16)
            for (s in segs) s.file.inputStream().use { ins -> while (true) { val n = ins.read(buf); if (n < 0) break; o.write(buf, 0, n); md.update(buf, 0, n) } }
        }
        val got = md.digest().joinToString("") { "%02x".format(it) }
        if (size > 0 && tmp.length() != size) {
            tmp.delete(); segs.forEach { it.drop() }
            throw java.io.IOException("拼接后长度 ${tmp.length()} ≠ $size，分段已清掉，下次重下")
        }
        if (sha256.isNotEmpty() && !got.equals(sha256, true)) {
            tmp.delete(); segs.forEach { it.drop() }
            throw java.io.IOException("拼接后 SHA-256 不符（${got.take(12)}…），分段已清掉，下次重下")
        }
        dst.delete()
        if (!tmp.renameTo(dst)) { tmp.delete(); throw java.io.IOException("改名失败：${dst.name}") }
        dir.deleteRecursively()
    }

    private inner class Seg(val i: Int, val url: String, val file: File, val ok: File, val oid: String?) {
        fun okNow(): Boolean {
            if (!file.isFile || !ok.isFile) return false
            val p = runCatching { ok.readText().trim().split(' ') }.getOrNull() ?: return false
            return p.size >= 2 && p[0].toLongOrNull() == file.length() && p[1].toLongOrNull() == file.lastModified()
        }
        fun markOk() { ok.writeText("${file.length()} ${file.lastModified()}") }
        fun drop() { file.delete(); ok.delete() }
    }

    private fun fetchSeg(tag: String, s: Seg, n: Int, progress: (Long) -> Unit) {
        s.ok.delete()
        var attempt = 0
        while (true) {
            val have0 = if (s.file.isFile) s.file.length() else 0L
            try {
                once(s, have0, progress)
                // 校验这一段
                if (s.oid != null) {
                    val h = sha(s.file)
                    if (!h.equals(s.oid, true)) { s.file.delete(); throw BadPart("第 ${s.i + 1} 段 SHA-256 不符（${h.take(12)}…，应为 ${s.oid.take(12)}…）") }
                }
                s.markOk()
                log("$tag：第 ${s.i + 1}/$n 段完成（${s.file.length()} 字节${if (attempt > 0) "，重试 $attempt 次后成功" else ""}${if (s.oid != null) "，SHA-256 已核" else ""}）")
                return
            } catch (e: Throwable) {
                if (!retryable(e) || Thread.currentThread().isInterrupted) throw e
                if (attempt >= RETRIES) {
                    log("$tag：第 ${s.i + 1}/$n 段重试 $RETRIES 次仍失败（${e.javaClass.simpleName}：${e.message}），已有 ${if (s.file.isFile) s.file.length() else 0} 字节留着下次续传")
                    throw e
                }
                attempt++
                val wait = BACKOFF_MS[(attempt - 1).coerceAtMost(BACKOFF_MS.size - 1)]
                val have = if (s.file.isFile) s.file.length() else 0L
                log("$tag：第 ${s.i + 1}/$n 段第 $attempt/$RETRIES 次重试（${e.javaClass.simpleName}：${e.message}；已有 $have 字节，${wait}ms 后从断点续传）")
                sleep(wait)
            }
        }
    }

    /** 下一次：已有 [have] 字节时带 Range；206 追加，200 从头写 */
    private fun once(s: Seg, have: Long, progress: (Long) -> Unit) {
        http.open(s.url, have).use { r ->
            val append = have > 0 && r.code == 206
            RandomAccessFile(s.file, "rw").use { out ->
                if (append) out.seek(have) else { out.setLength(0); out.seek(0) }
                val start = out.filePointer
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val k = r.body.read(buf)
                    if (k < 0) break
                    out.write(buf, 0, k)
                    onBytes(k.toLong())
                    progress(out.filePointer)
                }
                if (r.length >= 0 && out.filePointer - start != r.length)
                    throw java.io.EOFException("第 ${s.i + 1} 段提前结束（这次收到 ${out.filePointer - start} / ${r.length} 字节）")
                if (out.filePointer == 0L) throw java.io.EOFException("第 ${s.i + 1} 段是空的")
            }
        }
    }

    companion object {
        const val RETRIES = 3
        val BACKOFF_MS = longArrayOf(1000, 3000, 8000)
        private val OID = Regex("/lfs/([0-9a-fA-F]{64})(?:[/?#]|$)")
        /** 地址里的 LFS oid（= 内容 SHA-256） */
        fun oid(url: String): String? = OID.find(url)?.groupValues?.get(1)?.lowercase()
        fun key(url: String): String = oid(url) ?: MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
        /** 可以重试：网络类错误（[DownloadNetRules.isNetwork]）和单段校验不对；取消、中断、其它不重试 */
        fun retryable(e: Throwable): Boolean {
            if (e is InterruptedException || e is java.util.concurrent.CancellationException) return false
            if (e is BadPart) return true
            return e is java.io.IOException && DownloadNetRules.isNetwork(e)
        }
        private fun sha(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { ins -> val b = ByteArray(1 shl 16); while (true) { val n = ins.read(b); if (n < 0) break; md.update(b, 0, n) } }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
