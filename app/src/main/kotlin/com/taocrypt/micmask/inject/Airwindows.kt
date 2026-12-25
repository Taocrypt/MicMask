package com.taocrypt.micmask.inject

/**
 * 可选 airwindows 效果（Chris Johnson，MIT；取自 baconpaul/airwin2rack 的 AirwinConsolidated 改写版，MIT；源码与许可见 app/src/main/cpp/airwindows/）。
 * 原生库是单独的 libmicmask_aw.so；加载失败时 [available] = false，声卡其余部分照常、界面隐藏该分组。
 * 单声道进：L=R 送入，输出取 (L+R)/2。参数统一 0..1，名称 / 显示文本取插件自带。
 * 线程：构造 / [release] 会分配 / 释放内存，只在非音频线程调；[process] / [set] 在音频线程调，不分配。
 */
class Airwindows(val name: String, sr: Int, block: Int = 480) {
    companion object {
        val available: Boolean by lazy { runCatching { System.loadLibrary("micmask_aw"); true }.getOrDefault(false) }
        /** 库里实际编进去的效果名（加载失败为空） */
        val builtIn: Set<String> by lazy { if (available) runCatching { nNames().toSet() }.getOrDefault(emptySet()) else emptySet() }
        @JvmStatic private external fun nNames(): Array<String>
        @JvmStatic private external fun nCreate(name: String, sr: Int, block: Int): Long
        @JvmStatic private external fun nFree(h: Long)
        @JvmStatic private external fun nNumParams(h: Long): Int
        @JvmStatic private external fun nGetParam(h: Long, i: Int): Float
        @JvmStatic private external fun nSetParam(h: Long, i: Int, v: Float)
        @JvmStatic private external fun nParamName(h: Long, i: Int): String
        @JvmStatic private external fun nParamDisplay(h: Long, i: Int): String
        @JvmStatic private external fun nParamLabel(h: Long, i: Int): String
        @JvmStatic private external fun nProcess(h: Long, buf: FloatArray, n: Int): Int
    }
    private var h = if (available && name in builtIn) runCatching { nCreate(name, sr, block) }.getOrDefault(0L) else 0L
    val ok get() = h != 0L
    val numParams: Int = if (h != 0L) nNumParams(h) else 0
    fun get(i: Int): Float = if (h != 0L) nGetParam(h, i) else 0f
    fun set(i: Int, v: Float) { if (h != 0L) nSetParam(h, i, v) }
    fun paramName(i: Int): String = if (h != 0L) nParamName(h, i).trim() else ""
    fun paramDisplay(i: Int): String = if (h != 0L) nParamDisplay(h, i).trim() else ""
    fun paramLabel(i: Int): String = if (h != 0L) nParamLabel(h, i).trim() else ""
    /** 插件默认参数（新建实例时的值） */
    fun defaults(): FloatArray = FloatArray(numParams) { get(it) }
    /** 原地处理；返回被置零的非法样本数（NaN / Inf） */
    fun process(x: FloatArray, n: Int): Int = if (h != 0L) nProcess(h, x, n) else 0
    fun release() { if (h != 0L) { nFree(h); h = 0L } }
}

/**
 * 内置 airwindows 效果目录（界面用）：[name] 原名（= 原生类名，预设里存的就是它）、[cat] 分类、[zh] 中文名、[desc] 一句中文说明。
 * 中文名 / 说明在界面里经 tr() 显示（tools/i18n_check.py 按 AwFx( 收集）；分类名见 ui2/AwUi.kt 的 awCatLabel。
 */
data class AwFx(val name: String, val cat: Int, val zh: String, val desc: String)

object AwCatalog {
    const val CAT_TAPE = 0
    const val CAT_CONSOLE = 1
    const val CAT_WARM = 2
    const val CAT_COMP = 3
    const val CAT_BRIGHT = 4
    const val CAT_SPACE = 5
    const val CAT_FIX = 6
    const val CAT_FUN = 7
    /** 分类显示顺序 */
    val CATS = intArrayOf(CAT_TAPE, CAT_CONSOLE, CAT_WARM, CAT_COMP, CAT_BRIGHT, CAT_SPACE, CAT_FIX, CAT_FUN)
    val ALL = listOf(
        AwFx("ToTape9", CAT_TAPE, "磁带 9", "airwindows 的磁带模拟：磁带饱和与亮度压缩，可调抖动（Flutter）、偏磁与磁头低频凸起。"),
        AwFx("TapeHack2", CAT_TAPE, "磁带 Hack 2", "简化的磁带声：只有输入、输出与干湿三个旋钮，输入推得越大，磁带饱和与压缩感越明显。"),
        AwFx("ConsoleMCChannel", CAT_CONSOLE, "MCI 调音台通道", "MCI 调音台通道条（偏明亮）：高频、可调中频与低频均衡，带调音台的饱和质感。"),
        AwFx("ConsoleLAChannel", CAT_CONSOLE, "Quad Eight 调音台通道", "Quad Eight 调音台通道条：高、中、低三段均衡，带调音台的饱和质感。"),
        AwFx("PurestWarm3", CAT_WARM, "纯暖 3", "很轻微的音色修饰与暖化，只有一个「不对称」旋钮。"),
        AwFx("Sweeten", CAT_WARM, "甜化", "非常干净的二次谐波，让人声更甜、更暖；旋钮越大越明显。"),
        AwFx("Inflamer", CAT_WARM, "膨胀器", "仿 Oxford Inflator 的波形整形：让人声听起来更响、更饱满。"),
        AwFx("SingleEndedTriode", CAT_WARM, "单端三极管", "单端三极管与甲乙类、乙类放大的模拟失真；默认全为 0（不起作用），需要调高。"),
        AwFx("Tube2", CAT_WARM, "电子管 2", "电子管饱和，带输入微调，处理比初代 Tube 更细致。"),
        AwFx("Pyewacket", CAT_COMP, "Pyewacket 压缩", "老式压缩器，突出瞬态：不加厚度，只加冲劲。"),
        AwFx("BeziComp", CAT_COMP, "贝塞尔压缩", "风格激进的压缩器，算法上消除了混叠。"),
        AwFx("Air4", CAT_BRIGHT, "空气感 4", "空气感高频增强，可控制高频限制，提亮的同时压住刺耳的高频。"),
        AwFx("DeBess", CAT_BRIGHT, "去齿音 DeBess", "改进的去齿音，只处理齿音、不动其他声音；Sense 调过一半会变成只听齿音的监听模式。"),
        AwFx("kPlate140", CAT_SPACE, "板式混响 140", "新一代 airwindows 板式混响。"),
        AwFx("VerbTiny", CAT_SPACE, "小混响", "经典的人工混响，可改变混响的形态；默认全湿，用在人声上通常要把 Dry/Wet 调低。"),
        AwFx("ClearCoat", CAT_SPACE, "清亮氛围", "一组明亮的氛围混响，用 Select 在 17 种空间之间切换。"),
        AwFx("kStation", CAT_SPACE, "录音间", "逼真的小房间混响，以 David Bowie 的人声混响为原型。"),
        AwFx("Distance3", CAT_SPACE, "距离感 3", "让声音像从远处传来（模拟空气对高频的衰减），合并了 Distance 与 Discontinuity 的长处。"),
        AwFx("AQuickVoiceClip", CAT_FIX, "削波修复", "让耳机麦克风录音时被严重硬削波（破音）的声音变柔和。"),
        AwFx("TakeCare", CAT_FUN, "合唱团", "丰满的合唱 / 合奏效果；默认全湿。"),
        AwFx("GlitchShifter", CAT_FUN, "故障变调", "粗糙、带故障感的变调器，按半音变调，可加反馈。"),
        AwFx("Pockey2", CAT_FUN, "低保真 2", "lo-fi 嘻哈风的降采样与降位深，更省电、效果更强。"),
        AwFx("XBandpass", CAT_FUN, "失真带通", "带失真的数字带通均衡，灵感来自复古采样器的 DSP，可做电话 / 对讲机音色。"),
    )
    private val byName = ALL.associateBy { it.name }
    fun find(name: String): AwFx? = byName[name]
}

/** 一个插槽：[fx] 效果原名（空 = 未选），[on] 开关，[p] 参数（0..1，空或项数不对时缺的按插件默认值） */
data class AwSlot(val fx: String = "", val on: Boolean = false, val p: List<Float> = emptyList()) {
    val active get() = on && fx.isNotEmpty()
}

/**
 * 声卡 airwindows 插槽设置（3 个，按顺序串联）。存 Prefs aw_card、预设 card.aw（JSON 见 [toJson]）、
 * 经 TX_LIVE_FX 在 JamesDSP 设置之后追加（魔数开头，旧注入进程不读、旧 App 不带 = 注入进程保持关闭）。
 */
data class AwCfg(val slots: List<AwSlot> = List(SLOTS) { AwSlot() }) {
    val anyOn get() = slots.any { it.active }
    fun slot(i: Int): AwSlot = slots.getOrElse(i) { AwSlot() }
    fun with(i: Int, s: AwSlot): AwCfg = AwCfg(List(SLOTS) { if (it == i) s else slot(it) })

    /** 紧凑 JSON（纯 Kotlin，JVM 单测可跑）：{"v":1,"slots":[{"fx":"ToTape9","on":true,"p":[0.5,…]},…]} */
    fun toMap(): LinkedHashMap<String, Any?> = linkedMapOf<String, Any?>("v" to 1, "slots" to slots.map { s -> linkedMapOf<String, Any?>("fx" to s.fx, "on" to s.on, "p" to s.p.map { it.toDouble() }) })
    fun toJson(): String = com.taocrypt.micmask.Jc.str(toMap())

    fun write(d: android.os.Parcel) {
        d.writeInt(MAGIC); d.writeInt(SLOTS)
        for (i in 0 until SLOTS) {
            val s = slot(i)
            d.writeString(s.fx); d.writeInt(if (s.on) 1 else 0)
            val n = s.p.size.coerceAtMost(MAX_PARAMS); d.writeInt(n); for (k in 0 until n) d.writeFloat(s.p[k])
        }
    }

    companion object {
        const val SLOTS = 3
        const val MAX_PARAMS = 32
        const val MAGIC = 0x41575831   // "AWX1"
        /** 旧预设 / 没设置过 = 全部关闭 */
        val OFF = AwCfg()
        fun fromJson(s: String?): AwCfg = runCatching { fromMap(com.taocrypt.micmask.skin.J.obj(com.taocrypt.micmask.skin.SkinJson.parse(s ?: return OFF, 8, 64 shl 10))) }.getOrDefault(OFF)
        fun fromMap(o: Map<String, Any?>?): AwCfg {
            val a = o?.get("slots") as? List<*> ?: return OFF
            return AwCfg(List(SLOTS) { i ->
                val e = com.taocrypt.micmask.skin.J.obj(a.getOrNull(i)) ?: return@List AwSlot()
                val fx = (e["fx"] as? String).orEmpty().takeIf { it.length <= 40 && it.all { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' } }.orEmpty()
                val p = (e["p"] as? List<*>).orEmpty().take(MAX_PARAMS).map { v -> ((v as? Number)?.toFloat() ?: 0.5f).let { f -> if (f.isNaN()) 0.5f else f.coerceIn(0f, 1f) } }
                AwSlot(fx, e["on"] == true && fx.isNotEmpty(), p)
            })
        }
    }
}

/** TX_LIVE_FX 末尾的 airwindows 段；没有（旧 App）返回 null */
fun readAwCfg(d: android.os.Parcel): AwCfg? {
    if (d.dataAvail() < 8) return null
    val pos = d.dataPosition()
    if (d.readInt() != AwCfg.MAGIC) { d.setDataPosition(pos); return null }
    return runCatching {
        val n = d.readInt().coerceIn(0, 8)
        val l = List(n) {
            val fx = d.readString().orEmpty().take(40)
            val on = d.readInt() != 0
            val np = d.readInt().coerceIn(0, AwCfg.MAX_PARAMS)
            AwSlot(fx, on && fx.isNotEmpty(), List(np) { d.readFloat().let { v -> if (v.isNaN()) 0.5f else v.coerceIn(0f, 1f) } })
        }
        AwCfg(List(AwCfg.SLOTS) { l.getOrElse(it) { AwSlot() } })
    }.getOrNull()
}

/**
 * 注入线程上的 airwindows 三插槽（结构同 [JdspStage]）。
 *
 * - 设置：Binder 线程 [set] 换算成音频线程用的快照（FloatArray，分配在这里），放进原子引用；音频线程下一块开头取走（最新覆盖旧值）。
 * - 参数：音频线程每块开头（控制速率，10 ms）对比快照与已下发的值，只对变了的项 nSetParam（不分配）。airwindows 的效果大多自带参数平滑。
 * - 换效果 / 打开：后台线程「aw-build」新建实例、下发全部参数后放进 [ready]；音频线程下一块开头原子换上，旧实例与新实例交叉淡化一块后交回后台线程释放。
 *   从无到有时与原声交叉淡化一块；插槽关掉时湿声淡出一块后释放。音频线程从不创建 / 释放实例。
 * - 位置：InjectorService 里接在 JamesDSP 之后（内置链、kX、JamesDSP 都处理完），其后再过一次与 FxChain 同款的输出限幅
 *   （FxChain 的限幅在它自己的末尾，插槽里的饱和 / 混响可能再推高峰值）；三个插槽都没开时整段直接返回，现有声音逐样本不变。
 * - 超时自动旁路：处理计时，连续超预算 → 跳过（[guard]），用户在界面重新打开任一插槽时清零恢复。
 */
class AwStage(private val sr: Int, private val block: Int = 480) {
    private class Snap(val fx: Array<String>, val active: BooleanArray, val p: Array<FloatArray>)
    private class Built(val slot: Int, val inst: Airwindows?, val fx: String)
    private val snapBox = java.util.concurrent.atomic.AtomicReference<Snap?>(null)
    private val ready = java.util.concurrent.atomic.AtomicReferenceArray<Built?>(AwCfg.SLOTS)
    private val buildReq = java.util.concurrent.atomic.AtomicReference<Snap?>(null)
    /** 最新一份快照（后台线程建实例时以它为准：含最新参数） */
    @Volatile private var latest: Snap? = null
    /** 音频线程因插槽关掉而淡出释放了实例 → 置 1，后台线程据此忘掉「已交付」记录，按最新快照决定是否重建（防止关了又马上开时插槽没声） */
    private val dropped = java.util.concurrent.atomic.AtomicIntegerArray(AwCfg.SLOTS)
    private val retire = java.util.concurrent.atomic.AtomicReferenceArray<Airwindows?>(8)
    @Volatile private var worker: Thread? = null
    // 写方（set，已互斥）
    private var lastSet: AwCfg? = null
    // 后台线程：最近交给音频线程的各插槽效果名（"" = 无）
    private val builtFx = Array(AwCfg.SLOTS) { "" }
    // 音频线程
    private var cur: Snap? = null
    private val inst = arrayOfNulls<Airwindows>(AwCfg.SLOTS)
    private val applied = Array(AwCfg.SLOTS) { FloatArray(AwCfg.MAX_PARAMS) }
    private val appliedN = IntArray(AwCfg.SLOTS)
    private val fading = arrayOfNulls<Airwindows>(AwCfg.SLOTS)
    /** 本块要从原声淡入（新开的插槽） */
    private val fadeIn = BooleanArray(AwCfg.SLOTS)
    private var retireLater: Airwindows? = null
    private var fadeBuf = FloatArray(block)
    private var dryBuf = FloatArray(block)
    private var wasOn = false
    /** 超时自动旁路看门狗 */
    val guard = OverrunGuard.card("airwindows")
    /** 累计置零的非法样本数（日志用） */
    @Volatile var badSamples = 0L; private set

    @Synchronized fun set(c: AwCfg) {
        val last = lastSet
        if (c.anyOn && (last == null || (0 until AwCfg.SLOTS).any { c.slot(it).active && !last.slot(it).active })) guard.rearm()
        val s = Snap(Array(AwCfg.SLOTS) { c.slot(it).fx }, BooleanArray(AwCfg.SLOTS) { c.slot(it).active },
            Array(AwCfg.SLOTS) { i -> c.slot(i).p.toFloatArray().copyOf(c.slot(i).p.size.coerceAtMost(AwCfg.MAX_PARAMS)) })
        latest = s
        snapBox.set(s)
        val heavy = last == null || (0 until AwCfg.SLOTS).any { i -> c.slot(i).active != last.slot(i).active || (c.slot(i).active && c.slot(i).fx != last.slot(i).fx) }
        if (heavy) { buildReq.set(s); wake() }
        lastSet = c
    }

    private fun wake() {
        val w = worker ?: synchronized(this) {
            worker ?: Thread({ workLoop() }, "aw-build").also { it.isDaemon = true; worker = it; it.start() }
        }
        java.util.concurrent.locks.LockSupport.unpark(w)
    }

    private fun workLoop() {
        while (true) {
            for (i in 0 until retire.length()) retire.getAndSet(i, null)?.let { runCatching { it.release() } }
            var trig = buildReq.getAndSet(null) != null
            for (i in 0 until AwCfg.SLOTS) if (dropped.getAndSet(i, 0) != 0) { builtFx[i] = ""; trig = true }
            val s = latest
            if (!trig || s == null) { java.util.concurrent.locks.LockSupport.parkNanos(200_000_000L); continue }
            for (i in 0 until AwCfg.SLOTS) {
                val want = if (s.active[i]) s.fx[i] else ""
                if (want == builtFx[i]) continue
                builtFx[i] = want
                if (want.isEmpty()) continue   // 关掉：音频线程自己淡出后交回释放
                val a = if (Airwindows.available) runCatching { Airwindows(want, sr, block) }.getOrNull()?.takeIf { it.ok } else null
                if (a != null) { val p = s.p[i]; for (k in 0 until minOf(p.size, a.numParams)) a.set(k, p[k]) }
                ready.getAndSet(i, Built(i, a, want))?.inst?.let { runCatching { it.release() } }   // 上一份音频线程还没取走，直接丢
            }
        }
    }

    private fun toRetire(a: Airwindows) {
        for (i in 0 until retire.length()) if (retire.compareAndSet(i, null, a)) { worker?.let { java.util.concurrent.locks.LockSupport.unpark(it) }; return }
        retireLater = a   // 槽满（极少）：下一块再交
    }

    /** 音频线程：原地处理一块；[ceil] = 输出限幅天花板（线性，取 FxChain 当前的限幅阈值） */
    fun process(x: FloatArray, n: Int, ceil: Float) {
        retireLater?.let { retireLater = null; toRetire(it) }
        guard.rearmIfAsked()
        snapBox.getAndSet(null)?.let { cur = it }
        val s = cur ?: return
        for (i in 0 until AwCfg.SLOTS) ready.getAndSet(i, null)?.let { b ->
            val old = inst[i]
            inst[i] = b.inst
            appliedN[i] = 0
            b.inst?.let { a -> val p = s.p[i]; val m = minOf(p.size, a.numParams); System.arraycopy(p, 0, applied[i], 0, m); appliedN[i] = m }
            if (old != null) { if (b.inst != null && fading[i] == null) fading[i] = old else toRetire(old) }
            else if (b.inst != null) fadeIn[i] = true
        }
        var any = false
        for (i in 0 until AwCfg.SLOTS) {
            val a = inst[i] ?: continue
            if (s.fx[i] == a.name) {
                // 控制速率：只下发变了的参数（不分配）；换效果还没建好时旧实例不吃新效果的参数
                val p = s.p[i]; val m = minOf(p.size, a.numParams); val ap = applied[i]
                for (k in 0 until m) if (k >= appliedN[i] || ap[k] != p[k]) { a.set(k, p[k]); ap[k] = p[k] }
                if (m > appliedN[i]) appliedN[i] = m
            }
            any = true
        }
        if (!any || guard.bypassed) {
            for (i in 0 until AwCfg.SLOTS) fading[i]?.let { fading[i] = null; toRetire(it) }
            wasOn = false
            return
        }
        val t0 = System.nanoTime()
        if (fadeBuf.size < n) { fadeBuf = FloatArray(n); dryBuf = FloatArray(n) }
        for (i in 0 until AwCfg.SLOTS) {
            val a = inst[i] ?: continue
            val f = fading[i]
            if (!s.active[i] && f == null) {
                // 插槽关掉：湿声淡出一块，然后交回释放
                System.arraycopy(x, 0, dryBuf, 0, n)
                badSamples += a.process(x, n)
                for (k in 0 until n) { val w = (k + 0.5f) / n; x[k] = x[k] * (1f - w) + dryBuf[k] * w }
                inst[i] = null; fadeIn[i] = false; dropped.set(i, 1); toRetire(a)
                continue
            }
            if (f != null) {
                fading[i] = null
                System.arraycopy(x, 0, fadeBuf, 0, n)
                badSamples += f.process(fadeBuf, n) + a.process(x, n)
                for (k in 0 until n) { val w = (k + 0.5f) / n; x[k] = fadeBuf[k] * (1f - w) + x[k] * w }
                toRetire(f)
            } else if (fadeIn[i]) {
                fadeIn[i] = false
                System.arraycopy(x, 0, dryBuf, 0, n)
                badSamples += a.process(x, n)
                for (k in 0 until n) { val w = (k + 0.5f) / n; x[k] = dryBuf[k] * (1f - w) + x[k] * w }
            } else badSamples += a.process(x, n)
        }
        limit(x, n, ceil)
        wasOn = true
        guard.feed(System.nanoTime() - t0, n * 1_000_000_000L / sr)
    }

    // ---- 插槽之后的输出限幅（与 FxChain 末尾同款：约 0.5 ms 起音 / 80 ms 释放的峰值限幅 + 0.8 以上的平滑软限幅） ----
    private var limEnv = 0f; private var limG = 1f
    private val limAtk = kotlin.math.exp(-1f / (0.0005f * sr))
    private val limRel = kotlin.math.exp(-1f / (0.08f * sr))
    private fun limit(x: FloatArray, n: Int, ceil: Float) {
        val c = if (ceil > 0f && ceil <= 1f) ceil else 0.9f
        if (!wasOn) { limEnv = 0f; limG = 1f }
        for (i in 0 until n) {
            val s = x[i]; val a = kotlin.math.abs(s)
            limEnv = if (a > limEnv) a + (limEnv - a) * limAtk else a + (limEnv - a) * limRel
            val tg = if (limEnv > c) c / limEnv else 1f
            limG = if (tg < limG) tg + (limG - tg) * limAtk else tg + (limG - tg) * limRel
            val y = s * limG; val ay = kotlin.math.abs(y)
            x[i] = if (ay <= 0.8f) y else { val v = 0.8f + 0.2f * kotlin.math.tanh((ay - 0.8f) / 0.2f); if (y < 0f) -v else v }
        }
    }

    /** 当前被自动旁路的位 */
    fun autoOffBits(): Int = if (guard.bypassed) OverrunGuard.BIT_AW else 0

    /** 全部关掉（实例由音频线程淡出后在后台释放） */
    fun release() = set(AwCfg.OFF)
}
