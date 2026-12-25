package micmask.core

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 文件变声的声纹音色（MeanVC2，阶段 B5）：把实时的流式推理离线跑完一段，以及多段并发、按顺序交付（纯逻辑，不碰 ORT / Android）。
 *
 * 为什么不能「大块推理」：MeanVC2 的每一步都由流式结构定死了形状——ASR 编码器每次 19 帧窗口、步长 16 帧，带注意力 / 卷积缓存；
 * 编码输出按「这一块正好一个窗口」插值到 16 帧；DiT 每步 12 帧 + 4 帧前瞻，带 KV 缓存。一次喂多于 160 ms 会在一次调用里出两个窗口，
 * 插值把时间压扁（见 app 的 MeanVc2Stream.encodeChunk），所以每次最多喂 [CHUNK]（160 ms）。
 * 离线比实时快靠的是：不按实时节拍等输入（算完一步立刻下一步）、末尾冲出在途块后立刻停，以及几段同时跑（每段各自一份流式状态，共用模型会话）。
 */
object Mv2File {
    const val SR = 16000
    /** 每次喂 160 ms（与实时一致，也是一次调用最多一个 ASR 窗口的上限） */
    const val CHUNK = 2560
    /** 末尾补静音把在途的块冲出来，最多这么长（够了就提前停） */
    const val FLUSH = SR

    /**
     * 一段：[reset] 清流式状态 → 每 160 ms 喂一次 [feed] → 末尾补静音直到输出凑够输入长度。
     * 流式输出与输入按样本对齐（实时热切换、录播转换都以此为前提），所以直接截到输入长度。
     */
    fun convert(x: FloatArray, reset: () -> Unit, feed: (FloatArray) -> FloatArray,
                progress: (Float) -> Unit = {}, cancelled: () -> Boolean = { false }): FloatArray {
        reset()
        val out = FloatArray(x.size)
        var w = 0; var pos = 0
        val total = x.size + FLUSH
        while (pos < total && w < x.size) {
            if (cancelled()) throw InterruptedException("cancelled")
            val n = minOf(CHUNK, total - pos)
            val c = FloatArray(n) { i -> val j = pos + i; if (j < x.size) x[j] else 0f }
            pos += n
            val y = feed(c)
            val k = minOf(y.size, x.size - w)
            if (k > 0) { System.arraycopy(y, 0, out, w, k); w += k }
            progress((pos.toFloat() / x.size).coerceAtMost(1f))
        }
        return out
    }

    /** 最多同时跑几段 */
    const val MAX_WORKERS = 4

    /**
     * 并发方案：返回（同时跑几段, 每段的推理线程数）。
     * 沙箱实测（2 核 ARM，61 s 语音）：一段 2 线程 RTF 0.21、一段 1 线程 0.18、两段各 1 线程 0.10——MeanVC2 每步的图很小（16 帧），
     * 单个会话多给线程几乎没收益，多份流式状态并行才能把核用满。所以：
     *  - 自动（[threads] = 0）：4 核以上同时跑 核数 / 2 段（最多 [MAX_WORKERS]），不到 4 核跑 核数 段，每段 1 线程；
     *  - 手动设了「推理线程」：同时跑 min(线程数, [MAX_WORKERS]) 段，线程平分。
     * 都不超过段数 [segments]。
     */
    fun plan(cores: Int, threads: Int, segments: Int): Pair<Int, Int> {
        val c = cores.coerceAtLeast(1)
        val want = if (threads > 0) threads else if (c >= 4) c / 2 else c
        val w = want.coerceIn(1, MAX_WORKERS).coerceAtMost(segments.coerceAtLeast(1))
        val per = if (threads > 0) (threads / w).coerceAtLeast(1) else 1
        return w to per
    }

    /**
     * 并发时的分段长度上限：把整段平分给 [workers] 个工作线程（多留 1 s），不长于用户设的 [userMax]，不短于 [FileSegments.MAX_SEC_MIN]。
     * 声纹音色占内存很少（沙箱整段原生堆增量约 110–140 MB），段切短一点没有内存压力，只多算段间重叠。
     */
    fun maxSec(userMax: Float, durSec: Float, workers: Int): Float {
        val u = FileSegments.clampMaxSec(userMax)
        if (workers <= 1) return u
        return minOf(u, maxOf(FileSegments.MAX_SEC_MIN, kotlin.math.ceil(durSec / workers) + 1f))
    }

    /**
     * [n] 个任务用 [workers] 个线程并发算，结果按下标顺序交给 [deliver]（在调用线程里调，顺序 0, 1, 2…）。
     * 同时在算或等交付的任务最多 workers + 1 个，内存里最多留这么多段结果。
     * [work] 的第二个参数是工作线程编号（0 until workers），调用方按它取各自的流式状态。
     * 任何一个任务抛异常：不再开新任务，等在算的结束后把第一个异常抛出（取消也是这样，由 [work] 自己检查后抛）。
     */
    fun <T> ordered(n: Int, workers: Int, work: (index: Int, worker: Int) -> T, deliver: (index: Int, result: T) -> Unit) {
        if (n <= 0) return
        val w = workers.coerceIn(1, n)
        if (w == 1) { for (i in 0 until n) deliver(i, work(i, 0)); return }
        val next = AtomicInteger(0)
        val done = ConcurrentHashMap<Int, Any?>()
        val err = AtomicReference<Throwable?>(null)
        val slots = Semaphore(w + 1)
        val lock = Object()
        val ths = (0 until w).map { k ->
            Thread({
                while (err.get() == null) {
                    try { slots.acquire() } catch (_: InterruptedException) { break }
                    val i = next.getAndIncrement()
                    if (i >= n || err.get() != null) { slots.release(); break }
                    try {
                        val r = work(i, k)
                        done[i] = Box(r)
                    } catch (t: Throwable) {
                        err.compareAndSet(null, t); slots.release()
                    }
                    synchronized(lock) { lock.notifyAll() }
                }
                synchronized(lock) { lock.notifyAll() }
            }, "filevc-mv2-$k").also { it.isDaemon = true; it.start() }
        }
        try {
            var i = 0
            while (i < n) {
                var r: Any?
                synchronized(lock) {
                    while (true) {
                        r = done.remove(i)
                        if (r != null || err.get() != null || ths.none { it.isAlive }) break
                        lock.wait(200)
                    }
                }
                if (r == null) break
                @Suppress("UNCHECKED_CAST")
                deliver(i, (r as Box<T>).v)
                slots.release()
                i++
            }
            if (i < n && err.get() == null) err.compareAndSet(null, IllegalStateException("并发转换意外结束（第 ${i + 1}/$n 段没有结果）"))
        } catch (t: Throwable) {
            err.compareAndSet(null, t)
        } finally {
            if (err.get() != null) ths.forEach { it.interrupt() }
            ths.forEach { runCatching { it.join() } }
        }
        err.get()?.let { throw it }
    }

    private class Box<T>(val v: T)
}
