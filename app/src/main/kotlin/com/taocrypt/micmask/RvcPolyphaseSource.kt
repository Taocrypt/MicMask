package com.taocrypt.micmask

import java.io.File
import java.security.MessageDigest

/** Exact source bytes used to create the original session, not a filename recipe or old cache verdict. */
internal data class RvcPolyphaseSource(val bytes: ByteArray, val stamp: Stamp) {
    data class Stamp(val path: String, val length: Long, val modified: Long, val sha256: String, val entryPath: String = path) {
        fun current(): Boolean = File(path).let {
            File(entryPath).canonicalPath == path && it.isFile && it.canonicalPath == path && it.length() == length && it.lastModified() == modified
        }
    }
    companion object {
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
