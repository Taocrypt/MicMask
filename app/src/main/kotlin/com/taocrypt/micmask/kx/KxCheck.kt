package com.taocrypt.micmask.kx

import com.taocrypt.micmask.kx.KxCompiler.HDR
import com.taocrypt.micmask.kx.KxCompiler.MAX_BP
import com.taocrypt.micmask.kx.KxCompiler.PROG_INTS
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * batch32 C / D（fb-1415）：kX 机架载入时的静态检查与逐插件日志。纯逻辑，JVM 单测 KxCheckTest。
 *
 * C 按编译好的 Image 查（和原生 / 参考引擎看到的一样，插件的输入连线已解析成槽位）：
 * - 读话筒：运行中的插件有指令读 KX_IN(0/1) 的槽位，或旁路的插件把它直通出去；静音的插件另计（[Static.mutedMicReaders]）；
 * - 写输出：运行中的插件有指令写所选输出对（Image 头 8/9），或旁路的插件直通到它；静音插件只会把输出清零，不算；
 * - 通路（只进日志，静态估计）：从话筒槽位沿指令 / 旁路直通 / 延迟线（TRAM）往下标记，能不能到所选输出。只会多算不会少算，所以「不通」才有参考价值。
 */
object KxCheck {
    /**
     * [auxReach]（batch33 B）：伴奏从 FX 总线 KX_FX(0/1) 能到所选输出（静态估计，同 [reach] 的标记法，乘以恒为 0 的常量 / 控制寄存器不算通）。
     * 不通且是被关掉的插件挡住时，[auxBlock] = 挡住的那个插件在 Image 里的程序号（-1 = 不是被关掉的插件挡住，例如根本没有插件读 FX 总线），[auxBlockMode] 为它的运行方式（1 旁路 / 2 静音）。
     */
    class Static(val micReaders: Int, val mutedMicReaders: Int, val outWritten: Boolean, val outName: String, val reach: Boolean,
                 val auxReach: Boolean = false, val auxBlock: Int = -1, val auxBlockMode: Int = 0) {
        val noMic get() = micReaders == 0
        val noOut get() = !outWritten
        val problem get() = noMic || noOut
    }

    private class Prog(val start: Int, val len: Int, val mode: Int, val ins: IntArray, val outs: IntArray, val shadow: Boolean)

    private val MUL_OPS = intArrayOf(KxConst.MACS, KxConst.MACS1, KxConst.MACW, KxConst.MACW1, KxConst.MACINTS, KxConst.MACINTW)

    /** Image 无效返回 null */
    fun static(img: IntArray, outName: String): Static? {
        if (img.size < HDR || img[0] != KxCompiler.MAGIC) return null
        val nreg = img[1]; val ncode = img[2]; val nprog = img[3]; val ntram = img[4]; val nacc = img[5]
        if (nreg < 0 || ncode < 0 || nprog < 0 || ntram < 0 || nacc < 0) return null
        val codeAt = HDR + nreg; val progAt = codeAt + ncode * 5
        val tramAt = progAt + nprog * PROG_INTS; val accAt = tramAt + ntram
        if (accAt.toLong() + nacc * 4L > img.size) return null
        val micL = img[6]; val micR = img[7]; val outL = img[8]; val outR = img[9]; val auxL = img[10]; val auxR = img[11]
        val progs = (0 until nprog).map { p ->
            val b = progAt + p * PROG_INTS
            val nbp = img[b + 3].coerceIn(0, MAX_BP)
            Prog(img[b], img[b + 1], img[b + 2], IntArray(nbp) { img[b + 4 + it] }, IntArray(nbp) { img[b + 4 + MAX_BP + it] }, nbp == 0 && img[b + 4] == KxBp.MARK)
        }
        fun codeRange(p: Prog) = maxOf(0, p.start) until minOf(p.start + maxOf(0, p.len), ncode)
        fun reads(p: Prog, a: Int, b: Int): Boolean {
            for (k in codeRange(p)) { val o = codeAt + k * 5; for (j in 2..4) if (img[o + j] == a || img[o + j] == b) return true }
            return false
        }
        var mic = 0; var micMuted = 0; var wrote = false
        for (p in progs) when (p.mode) {
            0 -> {
                if (!p.shadow && reads(p, micL, micR)) mic++
                for (k in codeRange(p)) { val r = img[codeAt + k * 5 + 1]; if (r == outL || r == outR) wrote = true }
            }
            1 -> {
                if (p.ins.any { it == micL || it == micR }) mic++
                for (j in p.outs.indices) if (p.outs[j] == outL || p.outs[j] == outR) wrote = true
            }
            else -> if (!p.shadow && (reads(p, micL, micR) || p.ins.any { it == micL || it == micR })) micMuted++
        }
        // 恒为 0 的槽位：S_ZERO，或从不被任何指令 / 旁路 / 延迟线写入、初值为 0、又不是话筒 / 伴奏输入的寄存器（常量 0、推子为 0 的控制寄存器、没人写的物理寄存器）
        val written = BooleanArray(maxOf(nreg, 8))
        for (k in 0 until ncode) { val r = img[codeAt + k * 5 + 1]; if (r in written.indices) written[r] = true }
        for (p in progs) for (o in p.outs) if (o in written.indices) written[o] = true
        for (i in 0 until nacc) { val d = img[accAt + i * 4]; if (d in written.indices) written[d] = true }
        fun zero(s: Int): Boolean = s == KxCompiler.S_ZERO || (s >= KxCompiler.S_FIRST && s < nreg && !written[s] && img[HDR + s] == 0 &&
            s != micL && s != micR && s != auxL && s != auxR)
        // 通路：污点标记到不动点（反馈 / 延迟线需要多轮）；[force] = 假设「透明」的那个被关掉的程序号（找挡路插件用）
        fun reach(seedA: Int, seedB: Int, force: Int = -1): Boolean {
            val t = BooleanArray(maxOf(nreg, 8))
            fun mark(i: Int): Boolean = if (i in t.indices && !t[i]) { t[i] = true; true } else false
            fun hot(i: Int) = i in t.indices && t[i]
            mark(seedA); mark(seedB)
            val tramHot = BooleanArray(ntram)
            var changed = true; var pass = 0
            while (changed && pass++ < 64) {
                changed = false
                for ((pi, p) in progs.withIndex()) if (pi == force) {
                    // 假设这个被关掉的插件「透明」：任一输入（旁路输入或指令读到的槽位）带伴奏，它的所有输出（旁路输出与指令写的槽位）都带
                    var h = p.ins.any { hot(it) }
                    if (!h) for (k in codeRange(p)) { val o = codeAt + k * 5; for (j in 2..4) if (hot(img[o + j])) h = true }
                    if (h) {
                        for (o in p.outs) if (mark(o)) changed = true
                        for (k in codeRange(p)) { val r = img[codeAt + k * 5 + 1]; if (r >= KxCompiler.S_FIRST && mark(r)) changed = true }
                    }
                } else when (p.mode) {
                    0 -> {
                        var acc = false
                        for (k in codeRange(p)) {
                            val o = codeAt + k * 5
                            val op = img[o] and 0xf
                            fun h(s: Int) = if (s == KxCompiler.S_ACCUM) acc else hot(s)
                            val a = img[o + 2]; val x = img[o + 3]; val y = img[o + 4]
                            val hv = if (op in MUL_OPS) h(a) || ((h(x) || h(y)) && !zero(x) && !zero(y))
                                else if (op == KxConst.MACMV) h(a) || acc || ((h(x) || h(y)) && !zero(x) && !zero(y))
                                else h(a) || h(x) || h(y)
                            acc = hv
                            val r = img[o + 1]
                            if (hv && r >= KxCompiler.S_FIRST && mark(r)) changed = true
                        }
                    }
                    1 -> for (j in p.ins.indices) if (hot(p.ins[j]) && mark(p.outs[j])) changed = true
                    else -> {}
                }
                for (i in 0 until nacc) { val b = accAt + i * 4; val tr = img[b + 2]; if (img[b + 3] != 0 && hot(img[b]) && tr in tramHot.indices && !tramHot[tr]) { tramHot[tr] = true; changed = true } }
                for (i in 0 until nacc) { val b = accAt + i * 4; val tr = img[b + 2]; if (img[b + 3] == 0 && tr in tramHot.indices && tramHot[tr] && mark(img[b])) changed = true }
            }
            return hot(outL) || hot(outR)
        }
        val auxOk = reach(auxL, auxR)
        var block = -1; var blockMode = 0
        if (!auxOk) for ((pi, p) in progs.withIndex()) {
            if (p.mode == 0 || p.shadow) continue
            if (reach(auxL, auxR, pi)) { block = pi; blockMode = p.mode; break }
        }
        return Static(mic, micMuted, wrote, outName, reach(micL, micR), auxOk, block, blockMode)
    }

    // ———— D：逐插件日志 ————

    private val FADER = Regex("(?i)推子|音量|电平|增益|level|volume|gain")
    /** 推子 / 音量 / 电平 / 增益类参数里取值为 0（线性）或 −∞ dB 的参数名 */
    fun zeroFaders(s: KxSlot): List<String> {
        if (s.status == KxRack.SKIP) return emptyList()
        val out = ArrayList<String>()
        s.paramDefs.forEachIndexed { i, p ->
            if (i >= s.params.size || !FADER.containsMatchIn(p.name) || KxUi.isSwitch(p)) return@forEachIndexed
            val v = s.params[i]
            val zero = when (p.unit) { "lvl", "x4", "%" -> v == 0; "ddB" -> v <= -480; else -> false }
            if (zero) out += p.name
        }
        return out
    }

    /** 物理寄存器名（kX 编号）：IN0、OUTa、FX0、FX2_1；不是物理寄存器返回 null */
    fun phys(n: Int): String? = when (n) {
        in 0x2200..0x220f -> "IN" + Integer.toHexString(n - 0x2200)
        in 0x2300..0x233f -> "OUT" + Integer.toHexString(n - 0x2300)
        in 0x2400..0x243f -> "FX" + Integer.toHexString(n - 0x2400)
        in 0x2500..0x253f -> "FX2_" + Integer.toHexString(n - 0x2500)
        else -> null
    }

    /** batch33：「伴奏到输出：不通」的原因（挡住的插件名与旁路 / 静音）；通或找不到挡路插件返回空 */
    fun auxWhy(st: Static, rack: KxRack?, progToSlot: ((Int) -> Int)? = null): String {
        if (st.auxReach || st.auxBlock < 0) return ""
        val si = progToSlot?.invoke(st.auxBlock) ?: -1
        val name = rack?.slots?.getOrNull(si)?.label ?: return "（第 ${st.auxBlock + 1} 个程序${if (st.auxBlockMode == 1) "旁路" else "静音"}挡住）"
        return "（「$name」${if (st.auxBlockMode == 1) "旁路" else "静音"}挡住）"
    }

    const val MAX_LINES = 40
    const val MAX_LINE = 220

    /**
     * 载入日志：第一行总览（插件数、输出取自、读话筒 / 写输出 / 通路），之后每个插件一行
     * （序号、名称、已支持 / 近似 / 跳过、运行 / 旁路 / 静音、推子为 0、读哪些输入、写哪些输出）。最多 [MAX_LINES] 个插件，每行最多 [MAX_LINE] 字。
     */
    fun describe(rack: KxRack, outName: String, st: Static?, progToSlot: ((Int) -> Int)? = null): List<String> {
        val idx = HashMap<Int, Int>(); rack.slots.forEachIndexed { i, s -> idx[s.pgm] = i + 1 }
        val users = HashMap<Int, MutableSet<Int>>()
        rack.slots.forEachIndexed { i, s -> for (src in s.conns.values) if (src.pgm >= 0) users.getOrPut(src.pgm) { sortedSetOf() } += i + 1 }
        val n = rack.slots.size
        val head = "kX 载入明细：$n 个插件，输出取自 $outName（${if (rack.outSel == 0) "自动" else "机架指定"}）" +
            (if (st == null) "，静态检查失败（Image 无效）" else
                "，读话筒的插件 ${st.micReaders} 个" + (if (st.mutedMicReaders > 0) "（另有 ${st.mutedMicReaders} 个处于静音）" else "") +
                "，所选输出${if (st.outWritten) "有" else "没有"}插件写入，话筒到输出${if (st.reach) "通" else "不通"}（静态估计）" +
                "，伴奏到输出${if (st.auxReach) "通" else "不通"}" + auxWhy(st, rack, progToSlot))
        val lines = arrayListOf(head)
        rack.slots.forEachIndexed { i, s ->
            if (i >= MAX_LINES) return@forEachIndexed
            val inst = runCatching { s.state() }.getOrNull()
            val reads = LinkedHashSet<String>()
            for (k in s.conns.keys.sorted()) { val src = s.conns[k]!!; reads += if (src.pgm < 0) phys(src.num) ?: "0x" + Integer.toHexString(src.num) else idx[src.pgm]?.let { "#$it" } ?: "?" }
            val writes = LinkedHashSet<String>()
            if (s.hw) when (KxHw.kind(s.guid)) {
                // batch35 / 36：按直通后的实际读写记（k1lt 只写所选输出、只算路由过去的输入对；Src 只在选 FX 总线时读；AC97 读话筒）
                KxHw.K1LT -> if (inst != null) { val (pr, pairs) = KxHw.k1ltPlan(inst, rack.outSel)
                    writes += phys(pr).orEmpty() + "/" + phys(pr + 1).orEmpty(); writes += "取输入对 " + pairs.joinToString("、") { "${it * 2 + 1}/${it * 2 + 2}" }.ifEmpty { "无" } }
                KxHw.SRC -> { val x = inst?.code?.getOrNull(0)?.get(3) ?: 0; if (KxBp.isFxPhys(x)) reads += phys(x)!! else writes += "0（源手机上没有）" }
                KxHw.AC97 -> { reads += "IN0"; reads += "IN1" }
                else -> {}
            } else if (inst != null) for (c in inst.code) {
                for (j in 2..4) phys(c[j])?.let { reads += it }
                phys(c[1])?.let { writes += it }
            }
            users[s.pgm]?.forEach { writes += "#$it" }
            val zf = zeroFaders(s)
            val stat = if (s.hw) (if (KxHw.isMixer(s.guid)) "调音台变体求和" else "硬件直通") else when (s.status) { KxRack.OK -> "已支持"; KxRack.APPROX -> "近似"; else -> "跳过" } +
                // batch37：调音台变体按每路规律推出的布局
                KxMixVariant.layoutOf(s.def)?.let { "（变体，按 ${it}推断）" }.orEmpty()
            // batch35：硬件插件手机上固定直通；batch36：调音台固定运行。导入时的旁路 / 静音被忽略（日志里标出来，便于对照）
            val ign = if (s.mode != 0) "（导入为${if (s.mode == 1) "旁路" else "静音"}，已忽略）" else ""
            val mode = if (s.hw) "直通$ign" else if (s.fixedRun) "运行$ign" else when (s.mode) { 1 -> "旁路"; 2 -> "静音"; else -> "运行" }
            // batch36：名称 = 用户在 .kx 里起的名字，类型名括注
            val nm = s.label.take(32) + s.typeTag.takeIf { it.isNotEmpty() }?.let { "（${it.take(16)}）" }.orEmpty()
            val l = "kX 插件 ${i + 1}/$n「$nm」$stat $mode 静音=${if (s.mode == 2 && !s.hw && !s.fixedRun) "是" else "否"} 推子为0=${if (zf.isEmpty()) "否" else zf.take(3).joinToString("、")}" +
                " 读 ${reads.joinToString(",").ifEmpty { "无" }} 写 ${writes.joinToString(",").ifEmpty { "无" }}"
            lines += if (l.length > MAX_LINE) l.take(MAX_LINE - 1) + "…" else l
        }
        if (n > MAX_LINES) lines += "kX 插件：其余 ${n - MAX_LINES} 个省略"
        return lines
    }
}

/**
 * batch32 B / C：当前机架的载入检查结果（App 进程，静态 StateFlow；按规则不往 UiState 构造里加字段）。
 * MainViewModel 算增益估计时一并算 [KxCheck.static]，kX 卡按 [id] 与当前机架对上才显示。
 */
object KxLoadCheck {
    /** [auxName]（batch33）：挡住伴奏的插件名，[auxMode] 1 旁路 / 2 静音（没有 = 空 / 0） */
    data class R(val id: String = "", val st: KxCheck.Static? = null, val auxName: String = "", val auxMode: Int = 0)
    private val _s = MutableStateFlow(R())
    val state: StateFlow<R> = _s.asStateFlow()
    fun set(r: R) { _s.value = r }
}
