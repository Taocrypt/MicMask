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
    /** Until the first read, preserve the player's normal prebuffering. */
    @Synchronized fun queuedAfterRead(): Int? =
        n.takeIf { writtenSamples > overwrittenSamples + trimmedSamples + n }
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

    /**
     * after-211：AI 静音块常输出底噪而不是纯 0，[trimSilentPrefix] 裁不动，积压一直挂 1 s 以上（vivo V2417A 日志「丢掉 0ms」刷屏）。
     * 按 [frame] 个样本一帧从开头数「峰值 ≤ [peakMax]」的安静帧，整帧裁掉，最多 [maxDrop]，裁后至少留 [keep]。返回实际丢掉的样本数
     */
    @Synchronized fun trimQuietPrefix(keep: Int, maxDrop: Int, frame: Int, peakMax: Int): Int {
        require(keep >= 0 && maxDrop >= 0 && frame > 0 && peakMax >= 0)
        val limit = (n - keep).coerceIn(0, maxDrop)
        var count = 0
        var pos = r
        while (count + frame <= limit) {
            var ok = true
            var p = pos
            for (i in 0 until frame) { val v = buf[p].toInt(); if (v > peakMax || v < -peakMax) { ok = false; break }; if (++p == buf.size) p = 0 }
            if (!ok) break
            count += frame; pos = p
        }
        return if (count == 0) 0 else trimTo(keep, count)
    }

    /**
     * 输入排队上限（rt-overload）：保留最前面 [keepHead] 个样本，丢掉其后的 [drop] 个（积压里最旧的一段），
     * 接缝前 [fade] 个样本线性淡出、接缝后 [fade] 个淡入。计入 [trimmedSamples]（录制预览按它对齐）。返回实际丢掉的样本数
     */
    @Synchronized fun spliceOut(keepHead: Int, drop: Int, fade: Int): Int {
        require(keepHead >= 0 && drop >= 0 && fade >= 0)
        if (drop == 0 || n < keepHead + drop + fade || fade > keepHead) return 0
        val cap = buf.size
        for (i in 0 until fade) {
            val outPos = (r + keepHead - fade + i) % cap
            buf[outPos] = (buf[outPos] * (fade - i) / (fade + 1)).toShort()
            val inPos = (r + keepHead + drop + i) % cap
            buf[inPos] = (buf[inPos] * (i + 1) / (fade + 1)).toShort()
        }
        for (i in keepHead - 1 downTo 0) buf[(r + drop + i) % cap] = buf[(r + i) % cap]
        r = (r + drop) % cap
        n -= drop
        trimmedSamples += drop
        return drop
    }

    /**
     * 输入积压处理（alpha.31，[com.taocrypt.micmask.RvcBacklog]）：保留最前面 [keepHead] 个样本，在其后的积压里压缩句间静音，
     * 最多去掉 [want] 个；接缝淡出/淡入 [fade] 个。计入 [trimmedSamples]（录制预览按它对齐）。返回实际去掉的样本数
     */
    @Synchronized fun compressSilence(keepHead: Int, want: Int, frame: Int, thresholdDb: Float, minRun: Int, keep: Int, fade: Int): Int {
        require(keepHead >= 0 && want >= 0 && fade >= 0)
        if (want == 0 || n <= keepHead + minRun) return 0
        val cap = buf.size
        val tmp = ShortArray(n)
        val first = minOf(n, cap - r)
        System.arraycopy(buf, r, tmp, 0, first)
        System.arraycopy(buf, 0, tmp, first, n - first)
        val cuts = com.taocrypt.micmask.RvcBacklog.planSilence(tmp, keepHead, want, frame, thresholdDb, minRun, keep)
        if (cuts.isEmpty()) return 0
        val out = com.taocrypt.micmask.RvcBacklog.applyCuts(tmp, cuts, fade)
        val removed = n - out.size
        val w1 = minOf(out.size, cap - r)
        System.arraycopy(out, 0, buf, r, w1)
        System.arraycopy(out, w1, buf, 0, out.size - w1)
        n = out.size
        trimmedSamples += removed
        return removed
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
