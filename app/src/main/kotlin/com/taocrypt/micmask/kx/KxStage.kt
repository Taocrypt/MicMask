package com.taocrypt.micmask.kx

import kotlin.math.abs
import kotlin.math.log10

/** 原生机架的调用面（便于 JVM 单测换成假实现 / 主机编出的 JNI 库） */
interface KxBackend {
    val available: Boolean
    fun create(img: IntArray): Long
    fun free(h: Long)
    fun process(h: Long, buf: FloatArray, n: Int)
    /** test13：带伴奏（送 FX 总线 KX_FX(0/1)，Image 头里的 aux 槽）；默认实现忽略伴奏 */
    fun processAux(h: Long, buf: FloatArray, aux: FloatArray, n: Int) = process(h, buf, n)
    fun push(h: Long, cmds: IntArray): Int
    fun instr(h: Long): Long
    /** 当前线程所在 CPU（-1 = 不知道）、亲和位图（-1 = 读不到）、设亲和；默认实现给单测假后端用 */
    fun cpu(): Int = -1
    fun affinity(): Long = -1L
    fun setAffinity(bits: Long): Boolean = false
    /** 原生库有带伴奏的处理入口（诊断）；假后端默认 false */
    val auxOk: Boolean get() = false
}

object KxNativeBackend : KxBackend {
    override val available get() = KxNative.available
    override fun create(img: IntArray) = KxNative.nCreate(img)
    override fun free(h: Long) = KxNative.nFree(h)
    override fun process(h: Long, buf: FloatArray, n: Int) = KxNative.nProcess(h, buf, n)
    override fun processAux(h: Long, buf: FloatArray, aux: FloatArray, n: Int) { if (KxNative.auxOk) KxNative.nProcessAux(h, buf, aux, n) else KxNative.nProcess(h, buf, n) }
    override fun push(h: Long, cmds: IntArray) = KxNative.nPush(h, cmds)
    override fun instr(h: Long) = KxNative.nInstr(h)
    override fun cpu() = runCatching { KxNative.nCpu() }.getOrDefault(-1)
    override fun affinity() = runCatching { KxNative.nGetAff() }.getOrDefault(-1L)
    override fun setAffinity(bits: Long) = runCatching { KxNative.nSetAff(bits) }.getOrDefault(false)
    override val auxOk: Boolean get() = KxNative.auxOk
}

/**
 * 注入线程上的「kX 机架」一级（声卡链里 FxChain 之后、JamesDSP 之前；逐样本处理，不增加延迟）。
 * Binder 线程：[load] 在自己线程上建好原生对象放进 pending，[push] 把参数命令放进原生无锁队列；
 * 音频线程：[process] 开头换上 pending，旧对象交回 Binder 线程释放 —— 音频线程不分配、不加锁、不释放。
 *
 * 原生句柄是指针，**不能按正负判断**：arm64 Android 11+ 的堆指针带 TBI 标签（高字节 0xB4），转成 jlong 是负数。
 * test5 及以前用「p > 0 才是句柄、-1 表示卸载」，真机上每个句柄都被当成卸载 → 机架从不运行（听不出区别）。
 * 现在 pending 用专门的哨兵 [UNLOAD] 表示卸载，其余非 0 值一律是句柄。
 */
class KxStage(private val be: KxBackend = KxNativeBackend) {
    companion object {
        /** pending 里的「卸载」哨兵：地址 0 带标签位，不可能是真实句柄 */
        const val UNLOAD = Long.MIN_VALUE
        private fun db(v: Float) = if (v <= 0f) "-inf" else "%.1f".format(20 * log10(v.toDouble()))
    }
    @Volatile private var pending: Long = 0L
    @Volatile private var retired: Long = 0L
    @Volatile private var cur: Long = 0L
    @Volatile var on = false; private set
    /** Binder 侧最新建的那个（命令发给它） */
    private var latest: Long = 0L
    @Volatile var lastNs = 0L; private set
    @Volatile var lastInstr = 0L; private set
    @Volatile var nanGuard = 0; private set
    /** 悬浮调音台电平表：本级最近一块的输入 / 输出峰值（绝对值） */
    @Volatile var peakIn = 0f; private set
    @Volatile var peakOut = 0f; private set
    /** 正在跑的句柄（诊断用；0 = 没有） */
    val current: Long get() = cur
    private val lock = Any()
    /** 超时自动旁路（test10：kX 专用判据 [OverrunGuard.kx]——块时长 75% 预算、超块时长记 2 次、连续 50 次才旁路、回落到 60% 以下才清零；预热 1 s；音频不断）。
     *  音频线程 feed；总开关从关到开 / 重新载入机架时 rearm。被旁路时本级按直通（不改样本） */
    val guard = com.taocrypt.micmask.inject.OverrunGuard.kx()
    /** 采样率（块时长换算用；声卡链 48 kHz） */
    var sampleRate = 48000
    /** 负载窗口（约 1 s，音频线程累加，[takeLoad] 读走清零）：块耗时 / 块时长 的平均与峰值（%） */
    private var lSum = 0.0; private var lN = 0; private var lPeak = 0.0
    @Volatile var loadAvg = 0f; private set
    @Volatile var loadPeak = 0f; private set
    private var lStartNs = 0L

    // —— 诊断窗口（音频线程累加，[diag] 也在音频线程调用后清零）——
    private var wBlocks = 0; private var wIdle = 0; private var wSamples = 0L; private var wNs = 0L; private var wMaxNs = 0L
    private var wPkIn = 0f; private var wPkOut = 0f; private var wNan = 0; private var wInstr = 0L; private var wDiffBlocks = 0
    private var everLoaded = false
    /** 本窗送进 FX 总线（带伴奏）的块数与伴奏峰值 */
    private var wAux = 0; private var wAuxPk = 0f
    /** 本窗各 CPU 上跑的块数（最多 16 核） */
    private val wCpu = IntArray(16)
    /** batch31 D：本窗静音块（输入峰值 −100…−40 dBFS）的块数与输入 / 输出峰值；判定见 [KxNoiseLift] */
    private var wSilN = 0; private var wSilIn = 0f; private var wSilOut = 0f
    private val lift = KxNoiseLift()
    /** batch32 A：本窗有声块（输入峰值 > −60 dBFS）的块数与输入 / 输出峰值；判定见 [KxMute] */
    private var wVoN = 0; private var wVoIn = 0f; private var wVoOut = 0f
    private val mute = KxMute()
    /** 关 kX / 换机架时让音频线程下次诊断先撤掉「压没了」的判定 */
    @Volatile private var muteResetAsk = false
    @Volatile private var muteSt = ""
    /** 「压没了」提示的 status 值（输入/输出整数 dB，例 -14/-122；空 = 不提示）。kX 没在跑时一律空 */
    val muteStatus: String get() = if (on && !guard.bypassed) muteSt else ""
    /** 当前提示的静音段底噪抬高量（dB；0 = 不提示）。诊断（音频线程）写，状态查询读 */
    @Volatile var noiseLiftDb = 0; private set

    /**
     * test10 避开小核：Binder 线程在载入时填非小核列表（InjectorService 用 CpuPin.bigCores()；空 = 不处理）。
     * 音频线程每 5 s 诊断时：本窗超过一半的块跑在小核上、且负载均值 ≥ 25% → 把本线程（注入 pcm 线程，声卡链全在这里）
     * 亲和限制到这些核一次；kX 关掉 / 卸载时恢复原亲和。
     */
    @Volatile var preferCores: IntArray = IntArray(0)
    private var origAff = 0L
    private var pinned = false
    private var pinNote: String? = null

    fun load(img: IntArray?): Boolean = synchronized(lock) {
        freeRetired()
        if (img == null || img.isEmpty()) {
            val old = pending
            if (old != 0L && old != UNLOAD) be.free(old)
            on = false; pending = UNLOAD; latest = 0L; return true
        }
        if (!be.available) return false
        val h = runCatching { be.create(img) }.getOrDefault(0L)
        if (h == 0L || h == UNLOAD) return false
        val old = pending
        if (old != 0L && old != UNLOAD) be.free(old)   // 还没被音频线程取走的旧 pending
        pending = h; latest = h; on = true; everLoaded = true
        muteSt = ""; muteResetAsk = true
        guard.rearm()
        true
    }
    /** 最近载入的句柄（诊断：高字节非 0 即带标签的指针） */
    fun latestHandle(): Long = synchronized(lock) { latest }
    fun push(cmds: IntArray): Int = synchronized(lock) { if (latest != 0L && cmds.isNotEmpty()) be.push(latest, cmds) else 0 }
    fun setOn(v: Boolean) { val was = on; on = v && synchronized(lock) { latest != 0L }; if (on && !was) guard.rearm(); if (on != was) { muteSt = ""; muteResetAsk = true } }
    private fun freeRetired() { val r = retired; if (r != 0L) { retired = 0L; be.free(r) } }

    /** batch33：最近一块伴奏确实送进了在跑的机架（音频线程写读；去重判断用） */
    var tookAux = false; private set
    /**
     * batch33：机架载入了、总开关开着、没被超时旁路（「效果来源」只在这时起作用；被超时旁路时 App 效果恢复，免得两边都没有）。
     * [on] 只有在有句柄时才会是 true（[load] / [setOn]），音频线程读，不加锁。
     */
    val running: Boolean get() = on && !guard.bypassed

    /** [aux]：伴奏（已按链路延迟延后，-1..1），送机架的 FX 总线输入；null = 没有伴奏（FX 总线接 0，与 test12 相同） */
    fun process(x: FloatArray, n: Int, aux: FloatArray? = null) {
        tookAux = false
        val p = pending
        if (p != 0L) {
            pending = 0L
            val old = cur
            cur = if (p == UNLOAD) 0L else p
            if (old != 0L && old != cur) { if (retired == 0L) retired = old }   // 极少见：上一个还没回收 → 泄漏一个也比在音频线程 free 好
        }
        val h = cur
        guard.rearmIfAsked()
        if (h == 0L || !on || guard.bypassed) { if (everLoaded) wIdle++; if (pinned && (h == 0L || !on)) unpin(); return }
        val t0 = System.nanoTime()
        var pi = 0f; for (i in 0 until n) { val a = abs(x[i]); if (a > pi) pi = a }
        val first = x[0]; val mid = x[n / 2]
        if (aux != null) { var pa = wAuxPk; for (i in 0 until n) { val a = abs(aux[i]); if (a > pa) pa = a }; wAuxPk = pa; wAux++; be.processAux(h, x, aux, n); tookAux = be.auxOk } else be.process(h, x, n)
        var bad = false
        for (i in 0 until n) { val v = x[i]; if (v.isNaN() || v.isInfinite()) { x[i] = 0f; bad = true } else if (v > 1f) x[i] = 1f else if (v < -1f) x[i] = -1f }
        if (bad) { nanGuard++; wNan++ }
        var po = 0f; for (i in 0 until n) { val a = abs(x[i]); if (a > po) po = a }
        peakIn = pi; peakOut = po
        val dt = System.nanoTime() - t0
        lastNs = dt
        val audioNs = n * 1_000_000_000L / sampleRate
        guard.feed(dt, audioNs)
        val pct = dt * 100.0 / audioNs
        lSum += pct; lN++; if (pct > lPeak) lPeak = pct
        if (t0 - lStartNs >= 1_000_000_000L) { loadAvg = if (lN > 0) (lSum / lN).toFloat() else 0f; loadPeak = lPeak.toFloat(); lSum = 0.0; lN = 0; lPeak = 0.0; lStartNs = t0 }
        lastInstr = be.instr(h)
        wBlocks++; wSamples += n; wNs += dt; if (dt > wMaxNs) wMaxNs = dt
        val cpu = be.cpu(); if (cpu in wCpu.indices) wCpu[cpu]++
        if (pi > wPkIn) wPkIn = pi; if (po > wPkOut) wPkOut = po
        if (KxNoiseLift.silent(pi)) { wSilN++; if (pi > wSilIn) wSilIn = pi; if (po > wSilOut) wSilOut = po }
        if (KxMute.voiced(pi)) { wVoN++; if (pi > wVoIn) wVoIn = pi; if (po > wVoOut) wVoOut = po }
        wInstr += lastInstr
        if (x[0] != first || x[n / 2] != mid) wDiffBlocks++
    }

    /**
     * 诊断一行（音频线程每 5 s 调一次，读完清零）；从没载入过返回 null。
     * 例：kX 机架 5s：on=1 运行=500 块 空转=0 块 句柄=0xb400…  指令 412/样本 单块 均 0.08ms 最大 0.21ms 峰值 in -28.0dB → out -9.6dB 改动块 500/500 NaN 拦截 0
     */
    fun diag(kxAcc: Boolean? = null): String? {
        if (!everLoaded && wBlocks == 0) return null
        val h = cur
        val s = "kX 机架 5s：on=${if (on) 1 else 0} 运行=${wBlocks} 块 空转=${wIdle} 块 句柄=${if (h == 0L) "无" else "0x" + java.lang.Long.toHexString(h)}" +
            (if (wBlocks > 0) " 指令 ${wInstr / maxOf(1L, wSamples)}/样本 单块 均 ${"%.3f".format(wNs / wBlocks / 1e6)}ms 最大 ${"%.3f".format(wMaxNs / 1e6)}ms" +
                " 峰值 in ${db(wPkIn)}dB → out ${db(wPkOut)}dB 改动块 $wDiffBlocks/$wBlocks" else "") +
            " NaN 拦截 $wNan" + liftDiag() + muteDiag() +
            " | FX总线 开关=${when (kxAcc) { null -> "?"; true -> "开"; false -> "关" }} 送入=$wAux/$wBlocks 块 伴奏峰值=${db(wAuxPk)}dB auxOk=${if (be.auxOk) "是" else "否"}" + cpuDiag()
        wCpu.fill(0)
        wAux = 0; wAuxPk = 0f
        wSilN = 0; wSilIn = 0f; wSilOut = 0f
        wVoN = 0; wVoIn = 0f; wVoOut = 0f
        wBlocks = 0; wIdle = 0; wSamples = 0; wNs = 0; wMaxNs = 0; wPkIn = 0f; wPkOut = 0f; wNan = 0; wInstr = 0; wDiffBlocks = 0
        if (h == 0L && !on) everLoaded = latestHandleUnsafe() != 0L   // 卸载后只再报这一行
        return s
    }
    /** batch31 D：静音段抬高判定（diag 里、清零前调用）；kX 没在跑（关 / 卸载 / 旁路）时撤掉提示 */
    private fun liftDiag(): String {
        if (wBlocks == 0 || !on || cur == 0L || guard.bypassed) { lift.reset(); noiseLiftDb = 0; return "" }
        lift.feed(wSilN, wSilIn, wSilOut)
        noiseLiftDb = lift.hintDb
        val l = lift.lastLift ?: return if (wSilN > 0) " 静音段 $wSilN 块（不足 ${KxNoiseLift.MIN_BLOCKS} 块不判定）" else ""
        return " 静音段 $wSilN 块 in ${db(wSilIn)}dB → out ${db(wSilOut)}dB（${if (l >= 0) "+" else ""}${"%.1f".format(l)} dB${if (noiseLiftDb != 0) "，已在 kX 卡提示抬高 $noiseLiftDb dB" else ""}）"
    }
    /** batch32 A：「压没了」判定（diag 里、清零前调用）；kX 没在跑（关 / 卸载 / 旁路）或刚换机架 / 开关时撤掉 */
    private fun muteDiag(): String {
        if (muteResetAsk) { muteResetAsk = false; mute.reset(); muteSt = ""; return "" }
        if (wBlocks == 0 || !on || cur == 0L || guard.bypassed) { mute.reset(); muteSt = ""; return "" }
        mute.feed(wVoN, wVoIn, wVoOut)
        muteSt = mute.status()
        if (!mute.lastValid) return ""
        return " 有声 $wVoN 块 in ${db(wVoIn)}dB → out ${db(wVoOut)}dB" + (if (mute.on) "（输出低于 -90 dB，已在 kX 卡提示压没了）" else "")
    }
    private fun latestHandleUnsafe() = latest

    private fun bits(cores: IntArray): Long { var b = 0L; for (c in cores) if (c in 0..63) b = b or (1L shl c); return b }
    private fun unpin() { if (origAff > 0L) be.setAffinity(origAff); pinned = false; pinNote = "已恢复原亲和" }
    private fun mhz(c: Int, f: String) = runCatching { java.io.File("/sys/devices/system/cpu/cpu$c/cpufreq/$f").readText().trim().toLong() / 1000 }.getOrNull()

    /** 诊断尾巴：本窗 CPU 分布、亲和、最常驻那颗核的当前 / 最高频率；必要时把线程挪离小核（见 [preferCores]） */
    private fun cpuDiag(): String {
        var tot = 0; var top = -1
        for (i in wCpu.indices) { tot += wCpu[i]; if (top < 0 || wCpu[i] > wCpu[top]) top = i }
        if (tot == 0) return if (pinNote != null) "；" + pinNote.also { pinNote = null } else ""
        val dist = wCpu.indices.filter { wCpu[it] > 0 }.joinToString(" ") { "cpu$it×${wCpu[it]}" }
        val aff = be.affinity()
        val affS = if (aff <= 0L) "?" else (0..63).filter { aff and (1L shl it) != 0L }.joinToString(",")
        val fq = "cpu$top ${mhz(top, "scaling_cur_freq") ?: "?"}/${mhz(top, "cpuinfo_max_freq") ?: "?"}MHz"
        val pref = preferCores
        var note = pinNote; pinNote = null
        if (!pinned && pref.isNotEmpty() && on) {
            val onLittle = wCpu.indices.filter { it !in pref }.sumOf { wCpu[it] }
            if (onLittle * 2 > tot && wBlocks > 0 && wNs / wBlocks * 100 / maxOf(1L, wSamples / wBlocks * 1_000_000_000L / sampleRate) >= 25) {
                val want = bits(pref)
                origAff = if (aff > 0L) aff else 0L
                if (want != 0L && (aff <= 0L || want and aff != 0L)) {
                    val w = if (aff > 0L) want and aff else want
                    pinned = be.setAffinity(w)
                    note = if (pinned) "本线程 ${onLittle * 100 / tot}% 的块在小核上 → 已限制到 cpu${pref.joinToString(",")}" else "想挪离小核但设亲和失败"
                }
            }
        }
        return "；CPU 分布 $dist（亲和 $affS；常驻 $fq）" + (if (note != null) "；$note" else "")
    }

    fun release() = synchronized(lock) {
        freeRetired(); val c = cur; cur = 0L; if (c != 0L) be.free(c)
        val p = pending; pending = 0L; if (p != 0L && p != UNLOAD && p != c) be.free(p); latest = 0L; on = false
    }
}
