package micmask.core

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * NPU 首次准备（骁龙 QNN 编译上下文 / 天玑 LiteRT 编译）的防卡死保护，纯逻辑（不依赖 Android，JVM 单测 NpuPrepGuardTest）。
 *
 * 起因（test3 真机 vivo V2329A / SM8650 / QNN 2.42.0，12-28 08:51）：人声分离「分离用 NPU」首次生成 QNN 上下文时，
 * ORT createSession 进了原生代码后 41 s、54 s 都没有任何日志，用户点「取消转换」也没用（取消只在两窗之间检查，原生调用里收不到）。
 * 原生编译无法中途打断，所以：
 *  - [await]：把准备放到单独的守护线程，调用方每 [POLL_MS] 看一次 超时 / 取消 / 跳过，到了就**放弃等待**立即返回（线程留在后台跑完，
 *    跑完后由 onLate 收尾：关会话、留下已生成的缓存）；
 *  - 结论 kind = [KIND_TIMEOUT] / [KIND_SKIP] / [KIND_CANCEL]，带 App versionCode；同一版本不再自动尝试，
 *    除非被放弃的线程后来把缓存生成好了（[retry] 的 ctxReady），或用户在开关下点「重试」（清结论）。
 */
object NpuPrepGuard {
    /** 首次准备最多等多久（ms）。真机 SVC / HuBERT 等其它图首次编译都在几十秒内，这里给 2 分钟 */
    const val TIMEOUT_MS = 120_000L
    /** 等待时多久看一次取消 / 跳过 / 超时、刷新一次界面的已等待秒数 */
    const val POLL_MS = 250L

    const val KIND_TIMEOUT = "prep_timeout"
    const val KIND_SKIP = "prep_skip"
    const val KIND_CANCEL = "prep_cancel"

    fun isPrepFail(kind: String?): Boolean = kind == KIND_TIMEOUT || kind == KIND_SKIP || kind == KIND_CANCEL

    /**
     * 「准备超时 / 被跳过 / 被取消」的结论能不能作废、自动再试：App 版本变了（旧结论没记版本 = -1 也算变了），
     * 或者被放弃的准备线程后来把缓存生成好了（再试就是从缓存加载，不会再卡）。其它结论（SNR 不过、试跑失败等）不归这里管。
     */
    fun retry(kind: String?, storedVer: Long, curVer: Long, ctxReady: Boolean): Boolean =
        isPrepFail(kind) && (storedVer != curVer || ctxReady)

    /** 结论里的原因文字（日志 / 结论文件用，中文固定，不走 tr） */
    fun why(kind: String, waitedMs: Long): String = when (kind) {
        KIND_TIMEOUT -> "准备超时（等了 ${waitedMs / 1000} 秒，上限 ${TIMEOUT_MS / 1000} 秒）"
        KIND_SKIP -> "准备被跳过（用户点了「跳过，用 CPU」，已等 ${waitedMs / 1000} 秒）"
        else -> "准备被取消（用户取消转换，已等 ${waitedMs / 1000} 秒）"
    }

    sealed class Outcome<out T> {
        abstract val waitedMs: Long
        data class Done<T>(val value: T, override val waitedMs: Long) : Outcome<T>()
        data class Failed(val error: Throwable, override val waitedMs: Long) : Outcome<Nothing>()
        /** 放弃等待：[kind] = [KIND_TIMEOUT] / [KIND_SKIP] / [KIND_CANCEL]；准备线程仍在后台 */
        data class Abandoned(val kind: String, override val waitedMs: Long) : Outcome<Nothing>()
    }

    private const val RUNNING = 0
    private const val DONE = 1
    private const val ABANDONED = 2

    /**
     * 在名为 [name] 的守护线程里跑 [block]，最多等 [timeoutMs]。每 [pollMs] 调一次 [onTick]（已等待 ms），
     * [cancelled] / [skip] 为 true 或超时就放弃等待返回 [Outcome.Abandoned]（优先级：取消 > 跳过 > 超时）。
     * 放弃以后 [block] 才结束的，结果交给 [onLate]（在准备线程上调用，参数：结果、从开始算的总耗时）——用来关掉晚到的会话、记日志。
     * 「已完成」和「放弃」之间用一个原子状态决出先后，不会两边都拿到结果，也不会都拿不到。
     */
    fun <T> await(
        name: String,
        timeoutMs: Long = TIMEOUT_MS,
        pollMs: Long = POLL_MS,
        cancelled: () -> Boolean = { false },
        skip: () -> Boolean = { false },
        onTick: (Long) -> Unit = {},
        now: () -> Long = System::currentTimeMillis,
        onLate: (Result<T>, Long) -> Unit = { _, _ -> },
        block: () -> T,
    ): Outcome<T> {
        val state = AtomicInteger(RUNNING)
        val latch = CountDownLatch(1)
        val result = java.util.concurrent.atomic.AtomicReference<Result<T>?>(null)
        val t0 = now()
        val th = Thread({
            val r = runCatching(block)
            if (state.compareAndSet(RUNNING, DONE)) { result.set(r); latch.countDown() }
            else runCatching { onLate(r, now() - t0) }
        }, name)
        th.isDaemon = true
        th.start()
        while (true) {
            val waited = now() - t0
            val kind = when {
                cancelled() -> KIND_CANCEL
                skip() -> KIND_SKIP
                waited >= timeoutMs -> KIND_TIMEOUT
                else -> null
            }
            if (kind != null && state.compareAndSet(RUNNING, ABANDONED)) return Outcome.Abandoned(kind, waited)
            if (state.get() == DONE) {
                latch.await()
                val r = result.get()!!
                val w = now() - t0
                return r.fold({ Outcome.Done(it, w) }, { Outcome.Failed(it, w) })
            }
            onTick(waited)
            latch.await(pollMs, TimeUnit.MILLISECONDS)
        }
    }
}
