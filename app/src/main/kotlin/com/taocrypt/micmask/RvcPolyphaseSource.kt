package com.taocrypt.micmask

import java.io.File
import java.security.MessageDigest

/** Detach once: failed native close can never be made safe by a later null/new-source close. */
internal class RvcPolyphaseFileLease<T : Any> {
    private var current: T? = null
    fun getOrCreate(create: () -> T): T = current ?: create().also { current = it }
    fun detach(sourceClosed: Boolean, alternativeClosed: Boolean): T? {
        val old = current; current = null
        return old?.takeIf { sourceClosed && alternativeClosed }
    }
}

/** Exact source bytes used to create the original session, not a filename recipe or old cache verdict. */
internal data class RvcPolyphaseSource(val bytes: ByteArray, val stamp: Stamp) {
    data class Stamp(val path: String, val length: Long, val modified: Long, val sha256: String, val entryPath: String = path) {
        fun current(): Boolean = File(path).let {
            File(entryPath).canonicalPath == path && it.isFile && it.canonicalPath == path && it.length() == length && it.lastModified() == modified
        }
    }
    companion object {
        /** Separate immutable ONNX snapshot, never an old .ort or a persisted runtime verdict. */
        fun materialize(directory: File, bytes: ByteArray): File {
            check(directory.mkdirs() || directory.isDirectory) { "snapshot_directory" }
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
            val target = File(directory, "$digest.onnx")
            if (target.isFile && target.length() == bytes.size.toLong()) {
                // A filename alone is not a content receipt; check all bytes without another model-sized array.
                val equal = target.inputStream().buffered().use { input ->
                    val buffer = ByteArray(32768); var offset = 0; var same = true
                    while (offset < bytes.size) {
                        val n = input.read(buffer, 0, minOf(buffer.size, bytes.size - offset))
                        if (n <= 0) { same = false; break }
                        for (i in 0 until n) if (buffer[i] != bytes[offset + i]) same = false
                        offset += n
                    }
                    same && input.read() == -1
                }
                if (equal) return target
                error("snapshot_content_changed") // Do not overwrite an unexpected file or live mapping.
            }
            check(!target.exists()) { "snapshot_length_changed" }
            val temp = File.createTempFile("pending-", ".onnx", directory)
            try {
                temp.outputStream().use { it.write(bytes) }
                check(temp.renameTo(target)) { "snapshot_publish" }
                return target
            } finally { if (temp.exists()) temp.delete() }
        }
        fun read(file: File): RvcPolyphaseSource {
            fun checkpoint() { if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException("source_read_cancelled") }
            checkpoint()
            val canonical = file.canonicalFile
            val size = canonical.length(); val mtime = canonical.lastModified()
            require(canonical.isFile && size in 1..(192L * 1024 * 1024)) { "source_size" }
            val bytes = canonical.inputStream().use { input ->
                val data = ByteArray(size.toInt()); var n = 0
                while (n < data.size) { checkpoint(); val count = input.read(data, n, data.size - n); check(count > 0) { "source_truncated" }; n += count }
                check(input.read() == -1) { "source_grew" }; data
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
            val stamp = Stamp(canonical.path, size, mtime, digest, file.absolutePath)
            checkpoint()
            check(stamp.current()) { "source_changed_during_read" }
            return RvcPolyphaseSource(bytes, stamp)
        }
    }
}
