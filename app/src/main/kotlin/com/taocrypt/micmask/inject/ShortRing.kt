package com.taocrypt.micmask.inject

/** Pause old readers across clear/re-arm. Bytes already recorded in the new session belong to that session. */
internal inline fun ShortRing.pullForSession(maxSamples: Int, current: () -> Boolean): ShortArray = synchronized(this) {
    if (!current()) return@synchronized ShortArray(0)
    val result = ShortArray(minOf(maxSamples, size()))
    read(result, 0, result.size)
    result
}

/** 简单的线程安全 16bit 环形缓冲（满了丢最旧的）。 */
class ShortRing(cap: Int) {
    init { require(cap > 0) }
    private val buf = ShortArray(cap)
    private var r = 0
    private var n = 0
    val capacity get() = buf.size
    @Volatile var writtenSamples = 0L; private set
    @Volatile var overwrittenSamples = 0L; private set
    @Volatile var trimmedSamples = 0L; private set

    data class Stats(val queued: Int, val written: Long, val overwritten: Long, val trimmed: Long)
    @Synchronized fun stats() = Stats(n, writtenSamples, overwrittenSamples, trimmedSamples)
    @Synchronized fun size() = n
    /** Spend at most one already-captured block of silence pacing. Keep a block of playout and room for the write. */
    @Synchronized fun silencePaceCredit(captured: Int, block: Int, pendingReads: Int = 0): Int {
        val ready = (n - pendingReads).coerceAtLeast(0)
        return if (block <= 0 || captured < block || capacity - n < block) 0
               else (ready - block).coerceIn(0, block)
    }
    @Synchronized fun clear() { r = 0; n = 0; writtenSamples = 0; overwrittenSamples = 0; trimmedSamples = 0 }

    @Synchronized fun write(src: ShortArray, off: Int, len: Int) {
        require(off in 0..src.size && len in 0..src.size - off)
        val count = minOf(len, buf.size)
        val keep = minOf(n, buf.size - count)
        val skip = len - count
        if (keep < n || skip > 0) overwrittenSamples += (n - keep).toLong() + skip
        r = (r + n - keep) % buf.size
        val w = (r + keep) % buf.size
        val first = minOf(count, buf.size - w)
        System.arraycopy(src, off + skip, buf, w, first)
        System.arraycopy(src, off + skip + first, buf, 0, count - first)
        n = keep + count
        writtenSamples += len
    }

    /** 读最多 len 个，返回实际个数 */
    @Synchronized fun read(dst: ShortArray, off: Int, len: Int): Int {
        require(off in 0..dst.size && len in 0..dst.size - off)
        val k = minOf(len, n)
        val first = minOf(k, buf.size - r)
        System.arraycopy(buf, r, dst, off, first)
        System.arraycopy(buf, 0, dst, off + first, k - first)
        r = (r + k) % buf.size
        n -= k
        return k
    }

    /** The already played frame can be silent while the FIFO head contains the start of a word. */
    @Synchronized fun trimSilentPrefix(keep: Int, maxDrop: Int, minDrop: Int = 1, retainZeros: Int = 0): Int {
        require(keep >= 0 && maxDrop >= 0 && minDrop > 0 && retainZeros in 0..keep)
        val limit = (n - keep).coerceIn(0, maxDrop)
        if (limit < minDrop) return 0
        var count = 0
        var pos = r
        while (count < limit + retainZeros && buf[pos] == 0.toShort()) {
            count++
            if (++pos == buf.size) pos = 0
        }
        val discard = count - retainZeros
        return if (discard < minDrop) 0 else trimTo(keep, discard)
    }

    /** Remove at most the excess observed by the consumer. */
    @Synchronized fun trimTo(keep: Int, maxDrop: Int = Int.MAX_VALUE): Int {
        require(keep >= 0 && maxDrop >= 0)
        // A producer can push a whole block between observation and trim. Only consume the measured excess.
        val drop = (n - keep).coerceIn(0, maxDrop)
        r = (r + drop) % buf.size
        n -= drop
        trimmedSamples += drop
        return drop
    }
}
