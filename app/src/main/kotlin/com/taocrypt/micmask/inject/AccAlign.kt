package com.taocrypt.micmask.inject

/**
 * 伴奏延迟对齐的目标计算（伴奏对齐控制线程每 100 ms 调一次 [step]；纯逻辑，JVM 单测直接跑）。
 *
 * 人声链路延迟分两类：
 * - 结构项 [step] 的 stepS：采集块 + AI 块（块长 + 交叉淡化）+ 采集硬件，只在退档 / 恢复、AI 开始 / 结束时整段变化；
 * - 波动项 noisyS：麦克风积压 + 输出缓冲（AI 整块推进，锯齿约一块）+ 导入文件时的耳返排队。
 * 平时和以前一样：近 1 s（10 次）滑动平均 + 微调，变化 ≥ 5 ms 才更新目标。
 * 大跳变（结构项一次变化超过 [JUMP_MS]，或输出缓冲 / 麦克风积压两次调用之间被裁掉超过 [JUMP_MS]）时，把窗口里的旧样本整体平移同样的量，
 * 目标一次切到新值（ConsoleMix 在一块 10 ms 内交叉淡化换读点），不再在 1 s 平均里每 100 ms 跳一小步。
 * 只用固定数组，不分配。
 */
class AccAlign(private val sr: Int = 48000) {
    companion object {
        const val JUMP_MS = 40
        const val WIN = 10
        const val R_NONE = 0
        /** 结构项（AI 块延迟）变化 */
        const val R_STEP = 1
        /** 输出缓冲或麦克风积压被裁掉 */
        const val R_CUT = 2
    }

    private val win = IntArray(WIN)
    private var wn = 0
    private var wi = 0
    private var lastStep = Int.MIN_VALUE
    private var lastCut = -1L

    /** 本次 [step] 是否一次切换：原因位（R_STEP / R_CUT，可同时） */
    var jumpReason = R_NONE; private set
    /** 本次结构项从多少变到多少（样本；只在 R_STEP 时有意义） */
    var stepFrom = 0; private set
    var stepTo = 0; private set
    /** 本次裁掉的输出缓冲（样本；只在 R_CUT 时有意义） */
    var cutS = 0L; private set

    private val jumpS get() = sr * JUMP_MS / 1000

    /**
     * [stepS] 结构项（样本），[noisyS] 波动项（样本），[cutTotal] 输出缓冲累计裁掉的样本数（重置会变小，视为重新计数），
     * [trim] 手动微调（样本），[cur] 当前目标。返回新目标（样本），不需要改时返回 -1。
     */
    fun step(stepS: Int, noisyS: Int, cutTotal: Long, trim: Int, cur: Int): Int {
        jumpReason = R_NONE
        var jump = 0
        if (lastStep != Int.MIN_VALUE && kotlin.math.abs(stepS - lastStep) > jumpS) {
            jump += stepS - lastStep; jumpReason = jumpReason or R_STEP; stepFrom = lastStep; stepTo = stepS
        }
        lastStep = stepS
        var d = if (lastCut < 0 || cutTotal < lastCut) 0L else cutTotal - lastCut
        lastCut = cutTotal
        if (d > jumpS) { jump -= d.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(); jumpReason = jumpReason or R_CUT; cutS = d } else d = 0
        if (jump != 0) for (k in 0 until wn) win[k] = maxOf(0, win[k] + jump)
        win[wi] = stepS + noisyS; wi = (wi + 1) % WIN; if (wn < WIN) wn++
        var sum = 0L; for (k in 0 until wn) sum += win[k]
        val t = maxOf(0, (sum / wn).toInt() + trim)
        if (jumpReason != R_NONE) return if (t != cur) t else -1
        return if (kotlin.math.abs(t - cur) >= sr / 200) t else -1
    }
}

/**
 * AI 块延迟项：引擎在「运行」时用当前值并记住；引擎重载、冷启动等非运行态沿用上次的值（不掉成 -1，免得伴奏先提前再拉回），
 * 直到 AI 恢复运行（换成新值）或离开 AI 模式（清掉）。
 */
class AiLatHold {
    @Volatile var held = -1; private set
    fun value(aiMode: Boolean, running: Boolean, cur: Int): Int {
        if (!aiMode) { held = -1; return -1 }
        if (running && cur > 0) { held = cur; return cur }
        return held
    }
}
