package com.taocrypt.micmask.kx

import com.taocrypt.micmask.kx.KxConst.ACC3
import com.taocrypt.micmask.kx.KxConst.C_0
import com.taocrypt.micmask.kx.KxConst.C_1
import com.taocrypt.micmask.kx.KxConst.C_7FFFFFFF
import com.taocrypt.micmask.kx.KxConst.GPR_CONTROL
import com.taocrypt.micmask.kx.KxConst.GPR_INPUT
import com.taocrypt.micmask.kx.KxConst.GPR_OUTPUT
import com.taocrypt.micmask.kx.KxConst.GPR_STATIC
import com.taocrypt.micmask.kx.KxConst.GPR_TEMP
import com.taocrypt.micmask.kx.KxConst.INTERP
import com.taocrypt.micmask.kx.KxConst.LIMIT
import com.taocrypt.micmask.kx.KxConst.LIMIT1
import com.taocrypt.micmask.kx.KxConst.MACINTS
import com.taocrypt.micmask.kx.KxConst.MACS
import com.taocrypt.micmask.kx.KxConst.MACS1
import com.taocrypt.micmask.kx.KxConst.TSTNEG
import kotlin.math.ceil
import kotlin.math.roundToLong

/**
 * batch37：NoiseGateST（ProFx，闭源）专用门限微码，在 Kotlin 里生成（不取 ProFx 的任何东西，也不再借 Noise Gate 2Ts）。
 * 生成的是 kX 寄存器编号的普通微码，照常经 [KxCompiler.compile] 分配槽位，所以 5 个参数运行时改动照常以 SETREG 下发、即时生效
 * （batch35 hwCode 是槽位空间的固定指令，没有可调寄存器，不适合要可调的插件）。
 *
 * 算法（立体声联动，48 kHz，每样本）：
 * 1. 检测电平 lvl = max(|L|, |R|)（瞬时峰值）。
 * 2. 门开时比较「阈值 + Delta」（关门阈值），门关时比较「阈值」（开门阈值）——迟滞。
 * 3. lvl ≥ 比较值：保持计数 cnt 重装为 Hold·48 + 1；否则 cnt 每样本减 1（到 0 为止）。cnt ≥ 1 即门开：最后一个过阈值的样本之后再开 Hold 毫秒。
 * 4. 包络 env 线性走：门开时每样本 +1/(Attack·48)，Attack 毫秒从 0 走到满；门关时每样本 −1/(Release·48)，Release 毫秒从满走到 0；0 ms = 一步到位。
 * 5. 输出 = 输入 × env（左右同一个 env）。
 * 「近似」：原插件算法不公开，以上检测方式（峰值、联动）、包络形状（线性）与参数单位（阈值 / Delta 为 0.1 dB，其余为毫秒）都是推断。
 */
object KxGate {
    const val SR = 48000
    // 寄存器（kX 编号）
    const val IN_L = 0x4000; const val IN_R = 0x4001; const val OUT_L = 0x8000; const val OUT_R = 0x8001
    const val THUP = 0x8002; const val THDN = 0x8003; const val HOLD = 0x8004; const val UP = 0x8005; const val NDN = 0x8006
    const val CNT = 0x8007; const val ONF = 0x8008; const val ENV = 0x8009
    private const val A = 0x800a; private const val B = 0x800b; private const val LVL = 0x800c; private const val THR = 0x800d; private const val HIT = 0x800e
    private const val C_FFFFFFFF = 0x2050

    const val SOURCE = "MicMask 生成（batch37 NoiseGateST 近似）"

    fun microcode(guid: String, name: String): KxMicrocode {
        val regs = listOf(
            KxReg("inL", IN_L, GPR_INPUT, 0), KxReg("inR", IN_R, GPR_INPUT, 0), KxReg("outL", OUT_L, GPR_OUTPUT, 0), KxReg("outR", OUT_R, GPR_OUTPUT, 0),
            KxReg("thup", THUP, GPR_CONTROL, level(-42.0)), KxReg("thdn", THDN, GPR_CONTROL, level(-46.0)), KxReg("hold", HOLD, GPR_CONTROL, holdCount(300)),
            KxReg("up", UP, GPR_CONTROL, up(100)), KxReg("ndn", NDN, GPR_CONTROL, -up(100)),
            KxReg("cnt", CNT, GPR_STATIC, 0), KxReg("onf", ONF, GPR_STATIC, 0), KxReg("env", ENV, GPR_STATIC, 0),
            KxReg("a", A, GPR_TEMP, 0), KxReg("b", B, GPR_TEMP, 0), KxReg("lvl", LVL, GPR_TEMP, 0), KxReg("thr", THR, GPR_TEMP, 0), KxReg("hit", HIT, GPR_TEMP, 0))
        val code = listOf(
            intArrayOf(TSTNEG, A, IN_L, IN_L, C_0),              // a = |L|（负数取反码，差 1 LSB）
            intArrayOf(TSTNEG, B, IN_R, IN_R, C_0),              // b = |R|
            intArrayOf(LIMIT, LVL, A, A, B),                     // lvl = max(a, b)
            intArrayOf(INTERP, THR, THUP, ONF, THDN),            // thr = 门开 ? 关门阈值 : 开门阈值
            intArrayOf(MACS1, A, LVL, THR, C_7FFFFFFF),          // a = lvl − thr
            intArrayOf(LIMIT, HIT, A, C_1, C_0),                 // hit = lvl ≥ thr ? 1 : 0
            intArrayOf(MACINTS, HIT, C_0, HIT, HOLD),            // hit = hit × (Hold 样本数 + 1)
            intArrayOf(ACC3, A, CNT, C_FFFFFFFF, C_0),           // a = cnt − 1
            intArrayOf(LIMIT, A, A, A, C_0),                     // a = max(a, 0)
            intArrayOf(LIMIT, CNT, A, A, HIT),                   // cnt = max(a, hit)
            intArrayOf(LIMIT1, A, CNT, C_0, C_1),                // a = cnt < 1 ? 0 : 1
            intArrayOf(MACINTS, ONF, C_0, A, C_7FFFFFFF),        // onf = 门开 ? 满 : 0
            intArrayOf(INTERP, A, NDN, ONF, UP),                 // a = 门开 ? +up : −dn
            intArrayOf(ACC3, ENV, ENV, A, C_0),                  // env += a（上限饱和在满）
            intArrayOf(LIMIT, ENV, ENV, ENV, C_0),               // env = max(env, 0)
            intArrayOf(MACS, OUT_L, C_0, IN_L, ENV),
            intArrayOf(MACS, OUT_R, C_0, IN_R, ENV))
        return KxMicrocode(guid, name, 0, 0, SOURCE, "MicMask (GPL-3.0)", regs, code)
    }

    /** dBFS → 门限电平（满幅 0x7fffffff） */
    fun level(db: Double): Int = (0x7fffffff * KxConst.dBtoG(db)).toLong().toInt()
    /** Hold 毫秒 → 计数重装值（样本数 + 1） */
    fun holdCount(ms: Int): Int = (ms.coerceAtLeast(0) * SR / 1000.0).roundToLong().toInt() + 1
    /**
     * 启动 / 释放毫秒 → 每样本包络步长：[ms] 毫秒 = N 个样本从 0 走到满。INTERP 选步长时会少 1 LSB，所以多给 1；0 ms = 满幅一步到位。
     */
    fun up(ms: Int): Int {
        val n = ms.coerceAtLeast(0) * SR / 1000.0
        if (n < 1) return 0x7fffffff
        return (ceil(0x7fffffff / n).toLong() + 1).coerceAtMost(0x7fffffffL).toInt()
    }
}
