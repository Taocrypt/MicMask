package micmask.core

/**
 * 长停顿保留上文（「停顿后保留上文」，计划书阶段 3 第 9 条）：句间安静时把 HuBERT 输入窗远端冻结成停顿前的说话内容，
 * 让停顿后第一个字有上下文，而不是前面一整窗静音（静音上下文下 HuBERT 对首字的判断偏弱，首字容易含糊）。
 *
 * 只改送进 HuBERT 的输入副本，音高、门限、响度跟随仍用原始输入；近端（本块输出对应的部分 + 余量）永远是真实输入，
 * 所以不会把旧内容唱出来。状态机（特征线程独占）：
 * - 说话块（[speech]）：记下送进 HuBERT 的窗口末尾 [maxFar] 个样本（最近的说话）
 * - 安静块（[quiet]）：累计停顿时长；停顿 ≥ [minPause] 就以最近的说话为上文进入冻结，超过 [maxPause] 视为新的一段话，丢掉上文；
 *   开口不久又停顿 ≥ [minPause] 时以新的最近说话重新冻结
 * - 冻结后的说话块：累计停顿后的新输入长度 since；窗口里 [0, W − since) 是停顿前的部分，
 *   其中远端 L = min(W − since, far) 个样本换成上文的末尾 L 个（交接处 [XFADE] 样本淡化），far = min(maxFar, W − keepNear)；
 *   since ≥ W（整窗都是停顿后的新输入）时解除冻结
 */
class PauseContext(
    /** 冻结的最长远端（16 kHz 样本），默认 0.8 s */
    val maxFar: Int = 12800,
    /** 停顿多长算句间安静（样本），默认 0.5 s */
    val minPause: Int = 8000,
    /** 停顿超过这么长就不再沿用上文（样本），默认 8 s */
    val maxPause: Int = 128000,
) {
    /** 冻结中使用的上文（以停顿开始处为末尾） */
    private val ctx = FloatArray(maxFar)
    /** 最近一个说话块送进 HuBERT 的窗口末尾（下一次进入冻结时成为上文） */
    private val recent = FloatArray(maxFar)
    private var recentValid = false
    private var pause = 0L
    private var since = 0L
    /** 冻结后已经开口（since 开始累计） */
    private var resumed = false
    /** 正在用上文替换远端 */
    var frozen = false; private set
    /** 最近一次 [speech] 替换的样本数（0 = 没换），日志用 */
    var lastReplaced = 0; private set

    fun reset() { recentValid = false; pause = 0; since = 0; resumed = false; frozen = false; lastReplaced = 0 }

    /** 安静块（不跑 HuBERT 或输出静音）：[adv] = 本块推进的 16 kHz 样本数 */
    fun quiet(adv: Int) {
        val a = adv.coerceAtLeast(0)
        pause += a
        // 开口之后又安静：这段安静也是窗口里的真实输入，继续推进 since
        if (frozen && resumed) since += a
        if (pause > maxPause) { recentValid = false; frozen = false; resumed = false; return }
        // 新的一次句间安静（第一次，或开口不久又停顿）：以最近说话的窗口末尾为上文重新冻结
        if (recentValid && pause >= minPause && (!frozen || resumed)) {
            System.arraycopy(recent, 0, ctx, 0, maxFar)
            frozen = true; resumed = false; since = 0
        }
    }

    /**
     * 说话块：[x] = 本块 16 kHz 窗口（原样，不改），[adv] = 本块推进的样本数，[keepNear] = 近端必须保持真实的样本数。
     * 冻结时返回远端换成上文的副本，否则返回 [x] 本身。
     */
    fun speech(x: FloatArray, adv: Int, keepNear: Int): FloatArray {
        val w = x.size
        lastReplaced = 0
        var out = x
        if (frozen) {
            resumed = true
            since += adv.coerceAtLeast(0)
            if (since >= w) frozen = false
            else {
                val far = minOf(maxFar, w - keepNear.coerceAtLeast(0))
                val l = minOf((w - since).toInt(), far)
                if (l > 0) {
                    out = x.copyOf()
                    System.arraycopy(ctx, maxFar - l, out, 0, l)
                    // 交接处：上文末尾淡出、真实输入淡入，避免硬切出一个咔哒（HuBERT 会把它当成辅音）
                    val xf = minOf(XFADE, l, w - l)
                    for (i in 0 until xf) {
                        val a = (i + 0.5f) / xf
                        val j = l - xf + i
                        out[j] = ctx[maxFar - xf + i] * (1f - a) + x[j] * a
                    }
                    lastReplaced = l
                }
            }
        }
        // 记最近说话：送进 HuBERT 的窗口末尾 maxFar 个（窗口比 maxFar 短时右对齐、前面补 0）
        val n = minOf(maxFar, w)
        java.util.Arrays.fill(recent, 0, maxFar - n, 0f)
        System.arraycopy(out, w - n, recent, maxFar - n, n)
        recentValid = true
        pause = 0
        return out
    }

    companion object {
        /** 交接淡化 10 ms */
        const val XFADE = 160
    }
}
