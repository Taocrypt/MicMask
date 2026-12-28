package com.taocrypt.micmask.kx

import com.taocrypt.micmask.kx.KxConst.GPR_INPUT
import com.taocrypt.micmask.kx.KxConst.GPR_ITRAM
import com.taocrypt.micmask.kx.KxConst.GPR_TRAMA
import com.taocrypt.micmask.kx.KxConst.GPR_XTRAM

/** 输入寄存器的来源：pgm = 来源插件编号，num = 其寄存器号；pgm = -1 为物理寄存器（KX_IN / KX_FX …，num 为 kX 编号） */
data class KxSrc(val pgm: Int, val num: Int)

/**
 * 一个插件实例的可变状态：指令（op r a x y，kX 寄存器号）、寄存器值、TRAM 地址（样本）、运行方式。
 * 插件换算（[KxPlugins]）在它上面执行 set_param 等价逻辑。
 */
class KxInst(val pgm: Int, val mc: KxMicrocode) {
    val code: Array<IntArray> = Array(mc.code.size) { mc.code[it].clone() }
    val regVal = HashMap<Int, Int>()
    val tramAddr = HashMap<Int, Int>()
    /** 0 运行、1 旁路（输入直通输出）、2 静音 */
    var mode = 0
    val conns = HashMap<Int, KxSrc>()

    init { for (r in mc.regs) if (r.kind != GPR_INPUT && r.kind != GPR_TRAMA) { if (r.kind == GPR_ITRAM || r.kind == GPR_XTRAM) tramAddr[r.num] = r.p else regVal[r.num] = r.p } }

    fun copyState(): KxInst = KxInst(pgm, mc).also { o ->
        for (i in code.indices) code[i].copyInto(o.code[i]); o.regVal.clear(); o.regVal.putAll(regVal)
        o.tramAddr.clear(); o.tramAddr.putAll(tramAddr); o.mode = mode; o.conns.putAll(conns)
    }
    // —— set_param 用到的 kX 接口 ——
    fun setReg(num: Int, v: Int) { if (regVal.containsKey(num)) regVal[num] = v }
    fun getReg(num: Int): Int = regVal[num] ?: 0
    fun instrOp(i: Int, op: Int) { if (i in code.indices) code[i][0] = op }
    fun instrR(i: Int, num: Int) { if (i in code.indices) code[i][1] = num }
    fun instrA(i: Int, num: Int) { if (i in code.indices) code[i][2] = num }
    fun instrX(i: Int, num: Int) { if (i in code.indices) code[i][3] = num }
    fun instrY(i: Int, num: Int) { if (i in code.indices) code[i][4] = num }
    fun setTram(dataNum: Int, samples: Int) { if (tramAddr.containsKey(dataNum)) tramAddr[dataNum] = samples }
    /** 按名字找寄存器号（kX 的 get_dsp_register("name")） */
    fun num(name: String): Int = mc.regs.firstOrNull { it.name == name }?.num ?: -1
}

/**
 * batch33 B：编译期生成的「影子」程序（排在所属插件之后、nbp = 0、mode 0 运行 / 1 不做事）。
 * [kind] = [KxBp.ALL]（多输入调音台旁路：各输入按左右求和到主输出）或 [KxBp.FX]（直通：只把来自 FX 总线的输入求和到主输出；FXBus 为把 KX_FX 拷到各输出）。
 */
class KxShadow(val img: Int, val kind: Int, val bpKind: Int, val len: Int)

/** 编译结果：Image（交给原生 / 参考引擎）+ 槽位布局（运行时把参数变化翻成命令） */
class KxCompiled(val image: IntArray, private val insts: List<KxInst>, private val slotOf: List<Map<Int, Int>>, private val codeStart: IntArray,
                 private val glob: Map<Int, Int>, val outPair: Pair<Int, Int>, val outName: String,
                 /** batch33：每个插件在 Image 里的程序号（影子程序插在中间，不再等于插件下标） */
                 private val progPos: IntArray = IntArray(insts.size) { it },
                 private val shadows: List<List<KxShadow>> = insts.map { emptyList() },
                 /** 编译时的伴奏方式：true = 直通（[KxBp]） */
                 val accDirect: Boolean = false,
                 /** batch35：硬件插件（[KxHw]）编成的直通指令条数；-1 = 不是硬件插件 */
                 private val hwLen: IntArray = IntArray(insts.size) { -1 }) {
    /** batch35：第 [pi] 个插件是硬件插件（手机上直通，运行方式与参数忽略） */
    fun isHw(pi: Int) = hwLen.getOrElse(pi) { -1 } >= 0
    val progCount get() = insts.size
    fun progIndex(pgm: Int) = insts.indexOfFirst { it.pgm == pgm }
    fun slot(pi: Int, num: Int, isR: Boolean): Int = KxCompiler.operand(num, slotOf[pi], glob, isR)
    /** batch36：调音台（MX6 / Mixer 6）固定运行，运行方式一律按 0 */
    private fun modeOf(pi: Int) = if (KxHw.isMixer(insts[pi].mc.guid)) 0 else insts[pi].mode
    fun instrCount(): Int = insts.indices.sumOf { pi -> (if (hwLen[pi] >= 0) hwLen[pi] else if (modeOf(pi) == 0) insts[pi].code.size else 0) +
        shadows[pi].sumOf { if (KxBp.active(it.kind, it.bpKind, insts[pi].mode, accDirect)) it.len else 0 } }
    /** Image 程序号 → 插件下标（影子程序归到所属插件）；越界 -1 */
    fun instOfProg(img: Int): Int {
        for (pi in insts.indices) { if (progPos[pi] == img) return pi; if (shadows[pi].any { it.img == img }) return pi }
        return -1
    }
    /** 影子程序（诊断 / 单测） */
    fun shadowsOf(pi: Int): List<KxShadow> = shadows.getOrElse(pi) { emptyList() }

    /** old → new 的差异命令（四元组），new 必须与 old 同一插件 */
    fun diff(pi: Int, old: KxInst, new: KxInst): IntArray {
        // batch35：硬件插件编译期固定为直通，参数 / 运行方式变化一律不下发
        if (isHw(pi)) return IntArray(0)
        val out = ArrayList<Int>()
        val sm = slotOf[pi]
        for ((num, v) in new.regVal) if (old.regVal[num] != v) sm[num]?.let { out += listOf(KxEngineCmd.SETREG, it, v, 0) }
        for ((num, v) in new.tramAddr) if (old.tramAddr[num] != v) {
            val ai = new.mc.regs.indexOfFirst { it.num == num } + 1
            val an = new.mc.regs.getOrNull(ai)?.num ?: continue
            sm[an]?.let { out += listOf(KxEngineCmd.SETREG, it, v shl 11, 0) }
        }
        for (i in new.code.indices) for (f in 0..4) if (old.code[i][f] != new.code[i][f]) {
            val v = if (f == 0) new.code[i][0] and 0xf else slot(pi, new.code[i][f], f == 1)
            out += listOf(KxEngineCmd.PATCH, codeStart[pi] + i, f, v)
        }
        // batch36：调音台固定运行，运行方式变化不下发（参数照常下发）
        if (old.mode != new.mode && !KxHw.isMixer(new.mc.guid)) {
            out += listOf(KxEngineCmd.MODE, progPos[pi], new.mode, 0)
            // batch33：影子程序跟着所属插件的运行方式开关（运行 = 0，不做事 = 1；nbp = 0 所以 1 / 2 都不写任何寄存器）
            for (sh in shadows[pi]) out += listOf(KxEngineCmd.MODE, sh.img, if (KxBp.active(sh.kind, sh.bpKind, new.mode, accDirect)) 0 else 1, 0)
        }
        return out.toIntArray()
    }
}

/**
 * batch33 B：插件关掉（旁路 / 静音）时伴奏与多输入调音台的处理（全在 Kotlin 编译期生成指令，原生代码不变）。
 * - 多输入调音台（MX6、Mixer 6，即按 MX6 推断的第三方调音台；含输入数不符按直通的 MX6 变体）：旁路时各输入按左右声道求和到主输出左右（[ALL]，两种伴奏方式都生效）；
 *   原生的输入 j → 输出 j 逐个拷贝仍在先执行，主输出随后被求和值覆盖，其余输出（录音 / 发送）保持原样。
 * - 伴奏「直通」时（[FX]）：调音台静音、AC97 旁路 / 静音时，把其输入中来自 FX 总线（KX_FX 或 FXBus 插件输出，沿连线追溯）的左右声道分别求和送主输出；
 *   AC97 本身只读物理话筒，关掉只断话筒那一路；FXBus 关掉时照样把 KX_FX 拷到它的输出。
 */
object KxBp {
    const val NONE = 0; const val MIXER = 1; const val AC97 = 2; const val FXBUS = 3
    const val ALL = 1; const val FX = 2
    const val MX6 = "1175058b-a0df-4960-bdfb-0d4d2b3fd750"
    const val MIXER6 = "f02fc662-a8b0-45fa-bde5-459c23549314"
    const val AC97_GUID = "9a35a629-3467-4fbe-bab9-99fa62fc2a73"
    /** Image 程序区里影子程序的标记（放在 bpIn[0]，nbp = 0 时原生 / 参考引擎都不读它） */
    const val MARK = 0x53484457
    fun kind(guid: String): Int = when (guid.lowercase()) { MX6, MIXER6 -> MIXER; AC97_GUID -> AC97; KxPlugins.FXBUS -> FXBUS; else -> NONE }
    /** 影子程序此刻该不该运行 */
    fun active(kind: Int, bpKind: Int, mode: Int, direct: Boolean): Boolean = when (kind) {
        ALL -> bpKind == MIXER && mode == 1
        FX -> direct && when (bpKind) { MIXER -> mode == 2; AC97, FXBUS -> mode == 1 || mode == 2; else -> false }
        else -> false
    }
    fun isFxPhys(n: Int) = n in KxConst.KX_FX(0)..KxConst.KX_FX(0x3f)
    /** 哪些插件的输出带 FX 总线（FXBus 本身，及沿连线下游、有任一输入来自 FX 总线的插件；保守：混了话筒的也算） */
    fun fxCarriers(insts: List<KxInst>): Set<Int> {
        val s = HashSet<Int>(); insts.filter { kind(it.mc.guid) == FXBUS }.forEach { s += it.pgm }
        var ch = true; var pass = 0
        while (ch && pass++ < 300) { ch = false
            for (i in insts) if (i.pgm !in s && i.conns.values.any { c -> (c.pgm < 0 && isFxPhys(c.num)) || c.pgm in s }) { s += i.pgm; ch = true } }
        return s
    }
}

object KxEngineCmd { const val SETREG = 1; const val PATCH = 2; const val MODE = 3; const val CLEAR = 4 }

object KxCompiler {
    const val MAGIC = 0x4B585231
    const val HDR = 16; const val MAX_BP = 16; const val PROG_INTS = 4 + 2 * MAX_BP
    const val S_SINK = 0; const val S_ACCUM = 1; const val S_CCR = 2; const val S_NOISE1 = 3; const val S_NOISE2 = 4; const val S_DBAC = 5; const val S_IRQ = 6; const val S_ZERO = 7; const val S_FIRST = 8

    /** 输出取自：0 自动；1 前置 KX_OUT(0/1)；2 ADC 录音 KX_OUT(0xA/0xB)；3 ASIO 录音 KX_FX2(0/1)；4 耳机 KX_OUT(6/7)；5 后置 KX_OUT(8/9) */
    val OUT_CHOICES = listOf(0x2300 to "前置输出", 0x230a to "录音通道", 0x2500 to "ASIO 录音", 0x2306 to "耳机输出", 0x2308 to "后置输出", 0x2302 to "数字输出")

    /** 诊断：机架 Image 里有指令读伴奏输入 KX_FX(0/1)（头里的 aux 槽）的插件数；Image 无效返回 -1。是 0 时「伴奏送入 kX 机架」开了也没有作用 */
    fun auxReaders(img: IntArray): Int {
        if (img.size < HDR || img[0] != MAGIC) return -1
        val codeN = img[2]; val progN = img[3]; val fx0 = img[10]; val fx1 = img[11]
        val codeAt = HDR + img[1]; val progAt = codeAt + codeN * 5
        if (img[1] < 0 || codeN < 0 || progN < 0 || progAt + progN.toLong() * PROG_INTS > img.size) return -1
        var cnt = 0
        for (p in 0 until progN) {
            val b = progAt + p * PROG_INTS; val cs = img[b]; val cl = img[b + 1]
            if (img[b + 3] == 0 && img[b + 4] == KxBp.MARK) continue   // batch33 影子程序不算插件
            var hit = false
            for (k in cs until minOf(cs + cl, codeN)) { if (k < 0) continue; val o = codeAt + k * 5; for (j in 2..4) if (img[o + j] == fx0 || img[o + j] == fx1) hit = true }
            if (hit) cnt++
        }
        return cnt
    }

    internal fun operand(num: Int, sm: Map<Int, Int>, glob: Map<Int, Int>, isR: Boolean): Int {
        sm[num]?.let { return it }
        val s = when (num) {
            KxConst.ACCUM -> S_ACCUM; KxConst.CCR -> S_CCR; KxConst.NOISE1 -> S_NOISE1; KxConst.NOISE2 -> S_NOISE2
            KxConst.DBAC -> S_DBAC; KxConst.IRQREG -> S_IRQ
            else -> glob[num] ?: S_ZERO
        }
        if (!isR) return s
        // batch34：FX 总线只接收调音台送来的伴奏——物理 KX_FX(0..0x3f) 只由宿主每个样本写入（KX_FX(0/1) = 伴奏发送，没有伴奏时写 0；其余恒 0），
        // 任何插件指令（含运行时 PATCH）写 KX_FX 的结果一律丢弃，断开「插件输出 → FX 总线 → FXBus → …」的内环
        if (KxBp.isFxPhys(num)) return S_SINK
        // 结果写到常量 / 未知 / 累加器 → 丢弃；物理输出、CCR 照写
        return if (s == S_CCR || (s >= S_FIRST && glob[num] != null && !isConstNum(num))) s else S_SINK
    }
    private fun isConstNum(n: Int) = n in KxConst.C_BASE until KxConst.C_BASE + KxConst.CONST_VALUES.size || n == KxConst.C_1F

    /**
     * 把按执行顺序排好的实例编成 Image。物理输入：KX_IN(0/1) = 话筒（左右同），KX_FX(0/1) = 伴奏（aux）。
     * outSel：[OUT_CHOICES] 下标 +1；0 = 自动（按 OUT_CHOICES 顺序取第一个有指令写入的那对）。
     */
    fun compile(insts: List<KxInst>, outSel: Int = 0, accDirect: Boolean = false): KxCompiled {
        val init = ArrayList<Int>(); repeat(S_FIRST) { init += 0 }
        fun alloc(v: Int): Int { init += v; return init.size - 1 }
        val glob = HashMap<Int, Int>()
        KxConst.CONST_VALUES.forEachIndexed { i, v -> glob[KxConst.C_BASE + i] = alloc(v) }
        glob[KxConst.C_1F] = alloc(0x1f)
        for (i in 0 until 16) glob[KxConst.KX_IN(i)] = alloc(0)
        for (i in 0 until 0x40) glob[KxConst.KX_OUT(i)] = alloc(0)
        for (i in 0 until 0x40) glob[KxConst.KX_FX(i)] = alloc(0)
        for (i in 0 until 0x40) glob[KxConst.KX_FX2(i)] = alloc(0)
        val slotOf = insts.map { HashMap<Int, Int>() }
        val trams = ArrayList<Int>(); val accs = ArrayList<IntArray>()
        insts.forEachIndexed { pi, inst ->
            val sm = slotOf[pi]
            val regs = inst.mc.regs
            var it = 0; var ti = -1; var tx = -1
            while (it < regs.size) {
                val r = regs[it]
                when (r.kind) {
                    GPR_INPUT -> {}
                    GPR_ITRAM, GPR_XTRAM -> {
                        val d = alloc(0); sm[r.num] = d
                        val next = regs.getOrNull(it + 1)
                        if (next != null && next.kind == GPR_TRAMA) {
                            val samples = inst.tramAddr[r.num] ?: r.p
                            val a = alloc(samples shl 11); sm[next.num] = a; it++
                            val isI = r.kind == GPR_ITRAM
                            if (isI && ti < 0) { ti = trams.size; trams += maxOf(1, inst.mc.itram) }
                            if (!isI && tx < 0) { tx = trams.size; trams += maxOf(1, inst.mc.xtram) }
                            if (r.tramRead || r.tramWrite) accs += intArrayOf(d, a, if (isI) ti else tx, if (r.tramWrite) 1 else 0)
                        }
                    }
                    GPR_TRAMA -> sm[r.num] = alloc(0)
                    else -> sm[r.num] = alloc(inst.regVal[r.num] ?: r.p)
                }
                it++
            }
        }
        // 输入寄存器：指向来源插件的寄存器槽位（同一个 GPR），未接 = 0
        fun resolve(src: KxSrc?): Int = when {
            src == null -> S_ZERO
            src.pgm < 0 -> glob[src.num] ?: operand(src.num, emptyMap(), glob, false)
            else -> { val si = insts.indexOfFirst { it.pgm == src.pgm }; if (si < 0) S_ZERO else slotOf[si][src.num] ?: S_ZERO }
        }
        insts.forEachIndexed { pi, inst -> for (r in inst.mc.inputs) slotOf[pi][r.num] = resolve(inst.conns[r.num])
            // batch35：硬件插件连了微码里没有的输入（batch36 起只剩输入数不符的调音台变体）也按连线解析，直通时一起求和
            if (KxHw.kindOf(inst) != KxHw.NONE) for (k in inst.conns.keys) if (k in 0x4000..0x7fff && slotOf[pi][k] == null) slotOf[pi][k] = resolve(inst.conns[k]) }
        val code = ArrayList<IntArray>(); val codeStart = IntArray(insts.size); val progs = ArrayList<IntArray>()
        val hwLen = IntArray(insts.size) { -1 }
        insts.forEachIndexed { pi, inst ->
            codeStart[pi] = code.size
            val hk = KxHw.kindOf(inst)
            if (hk != KxHw.NONE) {
                val hc = hwCode(hk, inst, slotOf[pi], glob, outSel, ::alloc)
                code += hc; hwLen[pi] = hc.size
            } else for (c in inst.code) code += intArrayOf(c[0] and 0xf, operand(c[1], slotOf[pi], glob, true), operand(c[2], slotOf[pi], glob, false),
                operand(c[3], slotOf[pi], glob, false), operand(c[4], slotOf[pi], glob, false))
        }
        // batch33 B：影子程序（多输入调音台旁路求和 / 伴奏直通），代码放在所有插件代码之后，程序排在所属插件之后
        val fxc = KxBp.fxCarriers(insts)
        val shCode = ArrayList<IntArray>()
        class ShDraft(val kind: Int, val bpKind: Int, val code: List<IntArray>)
        fun sumTo(list: List<Int>, tmp: Int, out: Int): List<IntArray> {
            val c = ArrayList<IntArray>()
            if (list.size <= 2) { c += intArrayOf(KxConst.ACC3, out, S_ZERO, list.getOrElse(0) { S_ZERO }, list.getOrElse(1) { S_ZERO }); return c }
            var k = 0
            while (k < list.size) { c += intArrayOf(KxConst.ACC3, tmp, if (k == 0) S_ZERO else tmp, list[k], list.getOrElse(k + 1) { S_ZERO }); k += 2 }
            c += intArrayOf(KxConst.ACC3, out, tmp, S_ZERO, S_ZERO)
            return c
        }
        val drafts = insts.mapIndexed { pi, inst ->
            val bk = KxBp.kind(inst.mc.guid)
            val outs = inst.mc.outputs.mapNotNull { slotOf[pi][it.num] }
            val l = ArrayList<ShDraft>()
            // batch35：AC97 是硬件插件，手机上始终直通；batch36：调音台固定运行（导入的旁路 / 静音按运行），batch33 的旁路求和 / 直通影子程序都不再生成
            if (KxHw.isHw(inst.mc.guid) || KxHw.isMixer(inst.mc.guid)) Unit
            else if (bk == KxBp.FXBUS) {
                if (accDirect) {
                    val c = inst.mc.outputs.mapNotNull { r -> val k = r.num - 0x8000; val o = slotOf[pi][r.num]
                        if (k in 0 until 0x40 && o != null) intArrayOf(KxConst.ACC3, o, S_ZERO, glob[KxConst.KX_FX(k)]!!, S_ZERO) else null }
                    if (c.isNotEmpty()) l += ShDraft(KxBp.FX, bk, c)
                }
            } else if (bk != KxBp.NONE && outs.size >= 2) {
                // 输入：微码声明的输入 + 连线里多出来的（输入数不符的变体），按寄存器号排序，偶数位 = 左、奇数位 = 右
                val nums = (inst.mc.inputs.map { it.num } + inst.conns.keys.filter { it in 0x4000..0x7fff }).distinct().sorted()
                fun slotIn(n: Int) = slotOf[pi][n] ?: resolve(inst.conns[n])
                fun isFx(n: Int) = inst.conns[n]?.let { c -> (c.pgm < 0 && KxBp.isFxPhys(c.num)) || c.pgm in fxc } == true
                fun lr(sel: (Int) -> Boolean): Pair<List<Int>, List<Int>> {
                    val ls = ArrayList<Int>(); val rs = ArrayList<Int>()
                    for (n in nums) if (sel(n)) { val s = slotIn(n); if (s == S_ZERO) continue; if ((n - 0x4000) % 2 == 0) ls += s else rs += s }
                    return ls to rs
                }
                fun gen(sel: (Int) -> Boolean): List<IntArray>? {
                    val (ls, rs) = lr(sel); if (ls.isEmpty() && rs.isEmpty()) return null
                    val tL = alloc(0); val tR = alloc(0)
                    return sumTo(ls, tL, outs[0]) + sumTo(rs, tR, outs[1])
                }
                if (bk == KxBp.MIXER) gen { true }?.let { l += ShDraft(KxBp.ALL, bk, it) }
                if (accDirect) gen { isFx(it) }?.let { l += ShDraft(KxBp.FX, bk, it) }
            }
            l
        }
        val progPos = IntArray(insts.size)
        val shadows = ArrayList<List<KxShadow>>()
        val shBase = code.size
        insts.forEachIndexed { pi, inst ->
            val p = IntArray(PROG_INTS)
            val hw = hwLen[pi] >= 0
            p[0] = codeStart[pi]; p[1] = if (hw) hwLen[pi] else inst.code.size; p[2] = if (hw || KxHw.isMixer(inst.mc.guid)) 0 else inst.mode
            val ins = inst.mc.inputs.map { slotOf[pi][it.num] ?: S_ZERO }; val outs = inst.mc.outputs.map { slotOf[pi][it.num]!! }
            // batch35：硬件插件固定运行、不留旁路对（nbp = 0）
            val nbp = if (hw) 0 else minOf(MAX_BP, outs.size)
            p[3] = nbp
            for (j in 0 until nbp) { p[4 + j] = ins.getOrElse(j) { S_ZERO }; p[4 + MAX_BP + j] = outs[j] }
            progPos[pi] = progs.size
            progs += p
            val sl = ArrayList<KxShadow>()
            for (d in drafts[pi]) {
                val q = IntArray(PROG_INTS)
                q[0] = shBase + shCode.size; q[1] = d.code.size; q[2] = if (KxBp.active(d.kind, d.bpKind, inst.mode, accDirect)) 0 else 1; q[3] = 0; q[4] = KxBp.MARK
                shCode += d.code
                sl += KxShadow(progs.size, d.kind, d.bpKind, d.code.size)
                progs += q
            }
            shadows += sl
        }
        code += shCode
        // 输出选择
        val written = HashSet<Int>(); for (c in code) written += c[1]
        val chosen = if (outSel in 1..OUT_CHOICES.size) OUT_CHOICES[outSel - 1]
            else OUT_CHOICES.firstOrNull { (n, _) -> glob[n] in written || glob[n + 1] in written } ?: OUT_CHOICES[0]
        val outL = glob[chosen.first]!!; val outR = glob[chosen.first + 1]!!
        val img = ArrayList<Int>()
        img += listOf(MAGIC, init.size, code.size, progs.size, trams.size, accs.size,
            glob[KxConst.KX_IN(0)]!!, glob[KxConst.KX_IN(1)]!!, outL, outR, glob[KxConst.KX_FX(0)]!!, glob[KxConst.KX_FX(1)]!!, 0, 0, 0, 0)
        img += init
        for (c in code) img += c.toList()
        for (p in progs) img += p.toList()
        img += trams
        for (a in accs) img += a.toList()
        return KxCompiled(img.toIntArray(), insts, slotOf, codeStart, glob, outL to outR, chosen.second, progPos, shadows, accDirect, hwLen)
    }

    /**
     * batch35 / 36：硬件插件（[KxHw]）的直通指令，直接用槽位编号生成（[sm] = 该插件寄存器 → 槽位）。说明见 [KxHw]。
     * 求和用 ACC3（饱和），同一侧重复的来源槽位只算一次；超过两路先累加到临时槽位再写输出（防输入即输出时的反馈）。
     */
    internal fun hwCode(kind: Int, inst: KxInst, sm: Map<Int, Int>, glob: Map<Int, Int>, outSel: Int, alloc: (Int) -> Int): List<IntArray> {
        val c = ArrayList<IntArray>()
        fun g(n: Int) = glob[n] ?: S_ZERO
        fun sum(list: List<Int>, dst: Int) {
            val l = list.distinct().filter { it != S_ZERO }
            if (l.size <= 2) { c += intArrayOf(KxConst.ACC3, dst, S_ZERO, l.getOrElse(0) { S_ZERO }, l.getOrElse(1) { S_ZERO }); return }
            var k = 0
            while (k < l.size) { c += intArrayOf(KxConst.ACC3, dst, if (k == 0) S_ZERO else dst, l[k], l.getOrElse(k + 1) { S_ZERO }); k += 2 }
        }
        fun lr(sel: (Int) -> Boolean = { true }): Pair<List<Int>, List<Int>> {
            val nums = sm.keys.filter { it in 0x4000..0x7fff && sel(it) }.sorted()
            val ls = ArrayList<Int>(); val rs = ArrayList<Int>()
            for (n in nums) { val s = sm[n] ?: continue; if ((n - 0x4000) % 2 == 0) ls += s else rs += s }
            return ls to rs
        }
        when (kind) {
            KxHw.AC97 -> for (x in inst.mc.code) c += intArrayOf(x[0] and 0xf, operand(x[1], sm, glob, true), operand(x[2], sm, glob, false), operand(x[3], sm, glob, false), operand(x[4], sm, glob, false))
            KxHw.SRC -> {
                // batch36：只有选 FX 总线时读伴奏（×1）；其余源手机上没有，输出 0（不读话筒）
                val x0 = inst.code.getOrNull(0)?.get(3) ?: 0
                val fx = KxBp.isFxPhys(x0)
                val outs = inst.mc.outputs.sortedBy { it.num }
                outs.forEachIndexed { k, r -> sm[r.num]?.let { o -> c += if (fx) intArrayOf(KxConst.MACS, o, S_ZERO, g(x0 + (k and 1)), g(KxConst.C_7FFFFFFF)) else intArrayOf(KxConst.ACC3, o, S_ZERO, S_ZERO, S_ZERO) } }
            }
            KxHw.MIXER -> {
                // batch36：只剩输入数不符的调音台变体——主输出 / 录音 = 各输入按左右求和，发送 A / B 输出 0（不形成发送 → 效果 → 回流的闭环）
                val (ls, rs) = lr(); val tL = alloc(0); val tR = alloc(0)
                sum(ls, tL); sum(rs, tR)
                for (r in inst.mc.outputs.sortedBy { it.num }) sm[r.num]?.let { o ->
                    val k = r.num - 0x8000
                    c += if (k in 0..3) intArrayOf(KxConst.ACC3, o, if (k % 2 == 0) tL else tR, S_ZERO, S_ZERO) else intArrayOf(KxConst.ACC3, o, S_ZERO, S_ZERO, S_ZERO)
                }
            }
            KxHw.K1LT -> {
                // batch36：只取路由到所选输出的那几对输入（一对都没有才全部相加），不再把主输出和录音总线叠加
                val (pair, pairs) = KxHw.k1ltPlan(inst, outSel)
                val (ls, rs) = lr { n -> (n - 0x4000) / 2 in pairs }; val tL = alloc(0); val tR = alloc(0)
                sum(ls, tL); sum(rs, tR)
                c += intArrayOf(KxConst.MACINTS, g(pair), S_ZERO, tL, g(KxConst.C_4))
                c += intArrayOf(KxConst.MACINTS, g(pair + 1), S_ZERO, tR, g(KxConst.C_4))
            }
        }
        return c
    }
}
