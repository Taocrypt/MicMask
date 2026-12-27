package com.taocrypt.micmask.inject

import kotlin.math.abs
import kotlin.math.pow

/**
 * test13：轻量三通道调音台（注入线程，声卡链 / AI 链之后）。
 *
 * 通道：0 人声（处理后的麦克风）、1 音效包 / TTS、2 伴奏。每路：推子（dB）、静音、送「发送」总线的电平、送「耳返」总线的电平。
 * 总线：发送（写进注入通道，对方听到）、耳返（本机耳机）各一个总推子与静音（[P_SEND_MUTE] / [P_MON_MUTE]）。
 *
 * 伴奏对齐：耳返总线用不延迟的伴奏（用户跟着它唱），发送总线的伴奏过一条延迟线，延后 [targetDelay] 样本
 * （= 人声从麦克风到混音点的链路延迟 + 伴奏在本机出声的延迟 + 手动微调，由 Binder 侧的控制线程算好写进来）。
 * 延迟变化时在一块内交叉淡化（旧读点 → 新读点），不咔哒。延迟线是样本级的，对齐误差只来自延迟估计本身。
 *
 * 用法（音频线程，每块）：[accPrepare] 先算出本块「发送用（已延后）」与「耳返用（未延后）」的伴奏（kX 机架要用 FX 总线时在它之前取），
 * 然后人声走完效果链，再 [mix]。参数经 [set]（Binder 线程）走三缓冲。音频线程不分配、不加锁。
 * 默认参数（人声 0 dB 送两条总线、伴奏关）下发送与 test12 逐样本相同：发送 = 人声 + 音效（软限幅同旧 mixSfx）；
 * test20 起音效默认也送耳返（0 dB），耳返 = 发送（test13–19 耳返 = 人声）。
 * 纯 Kotlin，JVM 单测直接跑。
 */
class ConsoleMix(private val sr: Int = 48000, maxDelayMs: Int = 2000, private val maxBlock: Int = 4800) {
    companion object {
        const val CH_VOICE = 0; const val CH_SFX = 1; const val CH_ACC = 2
        const val CHN = 3
        /** 每通道 4 项：推子 dB、静音(0/1)、送发送 dB、送耳返 dB */
        const val O_FADER = 0; const val O_MUTE = 1; const val O_SEND = 2; const val O_MON = 3
        fun idx(ch: Int, o: Int) = ch * 4 + o
        const val P_SEND_MASTER = 12   // 发送总线总推子 dB
        const val P_MON_MASTER = 13    // 耳返总线总推子 dB
        const val P_ACC_TRIM = 14      // 伴奏对齐微调 ms（-200..+200，正 = 发送里的伴奏再晚一点）
        const val P_CAP_MON = 15       // 抓取的伴奏也混进耳返（0/1；默认 0：用户听到的是原 App 的播放）
        const val P_KX_ACC = 16        // 伴奏送入 kX 机架 FX 总线（0/1）
        const val P_DUCK = 17          // test17：说话闪避（0/1，默认 0）：说话时压低伴奏（发送与耳返两条总线里的伴奏）
        const val P_DUCK_DB = 18       // test17：闪避压低量 dB（Ducker.DEPTH_MIN..DEPTH_MAX，默认 -12）
        // test20：回荡（独立回声单元 EchoRack，见 EchoUnit.kt）：开关、程度 0..1、位置（EchoRack.POS_*）、混音后位置时耳返也加（0/1，默认 1）
        const val P_ECHO_ON = 19
        const val P_ECHO_AMT = 20
        const val P_ECHO_POS = 21
        const val P_ECHO_MON = 22
        val ECHO_KEYS = intArrayOf(P_ECHO_ON, P_ECHO_AMT, P_ECHO_POS, P_ECHO_MON)
        /**
         * 总线静音（0/1，默认 0；追加在末尾，不动已有下标）。发送静音：注入照常进行，只是写进注入通道的是静音（目标 App 不会退回真麦）；
         * 耳返静音：只静耳返输出。都作用在总线最末（回荡之后），推子电平不变，取消静音恢复原电平；切换时在一块内线性淡入 / 淡出。
         * 旧注入进程：TX_MIX op 1 收到 25 项时 [pad] 只取前 23 项，这两项被忽略（无害，只是不静音）。
         */
        const val P_SEND_MUTE = 23
        const val P_MON_MUTE = 24
        /**
         * batch33 A / batch34：效果来源（0 = kX 机架，默认；1 = App 效果）。只在 kX 总开关开、机架已载入、未被超时旁路（注入进程 kX 在跑）时起作用：
         * 选 kX 时 App 效果器一个都不处理（FxChain 整条、回荡四处、JamesDSP、airwindows），只跑 kX 微码 + 不显示的输出过载保护（KxOutGuard）；
         * 选 App 时 kX 不处理、伴奏不进 FX 总线（发送里直接混入）。编排见 FxPipe。
         * 随预设的 kX 段保存（套用预设的调音台参数时保留当前值，见 [keepEcho]）。
         */
        const val P_FX_SRC = 25
        /** batch33 B：伴奏进 kX 后的走法（0 = 按机架连线，默认；1 = 直通：关掉的调音台 / AC97 / FXBus 不挡伴奏，编译期生成，见 kx/KxBp） */
        const val P_ACC_ROUTE = 26
        /**
         * batch33 B：App 按当前机架静态检查算出的「伴奏能从 KX_FX 到所选输出」（0/1），机架载入 / 改参数 / 改运行方式 / 改伴奏走法后更新。
         * 为 1 且本块伴奏确实送进了在跑的 kX 时，发送总线不再直接混伴奏（避免两份）；耳返照旧。不随预设（[keepEcho] 保留当前值）。
         */
        const val P_KX_AUXOK = 27
        /**
         * batch34：App 效果的作用范围（0 = 只人声，默认 = 以前的样子；1 = 总线）。选「总线」时音色与空间类（均衡、去齿音、压缩、音色卡、空间卡、回荡、JamesDSP、airwindows）
         * 改为作用在混音后的发送总线（人声 + 伴奏 + 音效），清理类（降噪 / 去嗡 / 噪声门 / 低切 / AGC）仍只处理人声、在混音前，输出增益与限幅在总线最后（编排见 FxPipe）。
         * 只在 App 效果生效时（效果来源不是 kX 接管）起作用。随声卡预设的 card.fxScope 保存（套用预设的调音台参数时保留当前值，由 card 决定，旧预设 = 只人声）。
         */
        const val P_FX_SCOPE = 28
        const val N = 29
        /** 套用预设 / 恢复默认时保留当前值的项（效果来源由预设的 kX 段决定；伴奏可达是算出来的；作用范围由预设的 card.fxScope 决定） */
        val KEEP_KEYS = intArrayOf(P_FX_SRC, P_KX_AUXOK, P_FX_SCOPE)
        /** 本块发送里不再直接混伴奏：伴奏这块确实送进了在跑的 kX，且静态检查判定伴奏能到 kX 输出 */
        fun accViaKx(kxTookAux: Boolean, auxOk: Boolean) = kxTookAux && auxOk
        /** 推子下限：≤ 这个值 = 无声 */
        const val OFF_DB = -60f
        const val MAX_DB = 12f
        const val TRIM_MS = 200

        /** test20：音效送耳返默认 0 dB（以前 -60 = 关）：变声中本机听音效统一走调音台耳返总线，默认就听得到 */
        fun defaults(): FloatArray = FloatArray(N).also { it[P_DUCK_DB] = Ducker.DEPTH_DEFAULT
            it[P_ECHO_AMT] = com.taocrypt.micmask.ConsoleEcho.DEFAULT; it[P_ECHO_POS] = EchoRack.POS_DEFAULT.toFloat(); it[P_ECHO_MON] = 1f }
        /** test20：回荡四项是调音台自己的设置：套用预设 / 恢复默认时保留当前值（[next] 里这四项换成 [cur] 的） */
        fun keepEcho(next: FloatArray, cur: FloatArray): FloatArray { val q = pad(next); val c = pad(cur); for (i in ECHO_KEYS) q[i] = c[i]; for (i in KEEP_KEYS) q[i] = c[i]; return q }
        fun pad(a: FloatArray?): FloatArray { val d = defaults(); if (a != null) System.arraycopy(a, 0, d, 0, minOf(a.size, N)); return d }
        /** 诊断：调音台里与耳返 / 伴奏 / kX 有关的参数一行（注入进程收到 TX_MIX 时比对、变了才记） */
        fun diag(a: FloatArray?): String {
            val q = pad(a)
            fun b(i: Int) = if (q[i] > 0.5f) "开" else "关"
            fun d(i: Int) = if (q[i] <= OFF_DB) "关" else "%.1f".format(q[i])
            return "耳返混入抓取=${b(P_CAP_MON)} 伴奏进kX=${b(P_KX_ACC)} 发送M=${b(P_SEND_MUTE)} 耳返M=${b(P_MON_MUTE)} " +
                "伴奏推子=${d(idx(CH_ACC, O_FADER))}dB 伴奏M=${b(idx(CH_ACC, O_MUTE))} 送发送=${d(idx(CH_ACC, O_SEND))}dB 送耳返=${d(idx(CH_ACC, O_MON))}dB " +
                "发送总推子=${d(P_SEND_MASTER)}dB 耳返总推子=${d(P_MON_MASTER)}dB " +
                "效果来源=${if (q[P_FX_SRC] > 0.5f) "App" else "kX"} 伴奏走法=${if (q[P_ACC_ROUTE] > 0.5f) "直通" else "按机架连线"} 伴奏到kX输出=${if (q[P_KX_AUXOK] > 0.5f) "通" else "不通"} 作用范围=${if (q[P_FX_SCOPE] > 0.5f) "总线" else "只人声"}"
        }
        fun isDefault(a: FloatArray): Boolean { val d = defaults(); val q = pad(a); for (i in 0 until N) if (abs(q[i] - d[i]) > 1e-4f) return false; return true }
        fun gain(db: Float): Float = if (db <= OFF_DB) 0f else if (db == 0f) 1f else 10f.pow(db.coerceAtMost(MAX_DB) / 20f)

        /** 与 test12 的 mixSfx 相同的软限幅（±0.95 以上压缩） */
        @JvmStatic fun soft(y: Float): Float =
            if (y > 0.95f) 0.95f + (y - 0.95f) / (1f + (y - 0.95f) * 20f) else if (y < -0.95f) -0.95f + (y + 0.95f) / (1f - (y + 0.95f) * 20f) else y
    }

    /**
     * test20：音效通道在耳返里的增益（线性）= 静音 ? 0 : 音效推子 × 音效送耳返 × 耳返总推子。
     * App 侧「送麦时外放」（耳返关时 SpeakerSfx 本机外放）乘这个，耳返推子 / 音效送耳返拉到底或静音 = 不外放。
     */
    object SfxMon {
        @JvmStatic fun gain(m: FloatArray): Float { val q = pad(m)
            return if (q[idx(CH_SFX, O_MUTE)] > 0.5f || q[P_MON_MUTE] > 0.5f) 0f else gain(q[idx(CH_SFX, O_FADER)]) * gain(q[idx(CH_SFX, O_MON)]) * gain(q[P_MON_MASTER]) }
    }

    private val box = ParamTripleBuffer(N)
    private val pIn = FloatArray(N)
    private val p = defaults()
    fun set(a: FloatArray) = box.publish(pad(a))

    /** 抓取退回只 LOOP_BACK（本机原声被接走）时强制把抓到的伴奏混进耳返 */
    @Volatile var capMonForce = false
    /** 发送总线伴奏延迟（样本），控制线程写；音频线程每块读一次 */
    @Volatile var targetDelay = 0
    /** 当前实际用的延迟（样本，诊断 / 界面显示） */
    @Volatile var appliedDelay = 0; private set
    private val dlen = sr * maxDelayMs / 1000 + maxBlock
    private val dl = FloatArray(dlen)
    private var dw = 0
    private var curD = 0
    /** 伴奏停了以后延迟线里还剩多少样本要放完 */
    private var tail = 0

    /** 本块伴奏：发送用（延后）、耳返用（未延后） */
    val accSend = FloatArray(maxBlock)
    val accMon = FloatArray(maxBlock)
    private var accLive = false   // 本块发送伴奏非零可能
    private var accMonLive = false
    private var accFromCap = false

    // 电平（音频线程写，峰值保持后约 300 ms 衰减；界面读）：人声、音效、伴奏（推子后）、发送、耳返
    val meters = FloatArray(5)
    private val decay: Float = 0.5f.pow(1f / (0.3f * sr / 480f))

    // 平滑后的有效增益（每块从旧值线性走到新值）
    private val gS = FloatArray(CHN); private val gM = FloatArray(CHN)
    private val tS = FloatArray(CHN); private val tM = FloatArray(CHN)
    private var first = true
    /** 总线静音的当前增益（1 = 不静音，0 = 静音；每块从旧值线性走到新值） */
    private var gSendMute = 1f; private var gMonMute = 1f
    /** test17：说话闪避（侧链 = 推子后人声峰值） */
    private val duck = Ducker(sr)
    /** 当前闪避增益（线性，1 = 未压低；诊断 / 测试用） */
    val duckGain: Float get() = duck.gain

    private fun pollParams() { if (box.poll(pIn)) System.arraycopy(pIn, 0, p, 0, N); syncEcho() }

    /** test20：回荡单元（四个位置）；参数跟调音台参数走 */
    val echo = EchoRack(sr, maxBlock)
    private fun syncEcho() = echo.set(p[P_ECHO_ON] > 0.5f, p[P_ECHO_AMT], EchoRack.pos(p[P_ECHO_POS]), p[P_ECHO_MON] > 0.5f, p[P_FX_SCOPE] > 0.5f)
    /** 人声链上的回荡位置（EchoRack.POS_FX / POS_KX / POS_JDSP）：音频线程在对应处理之后调 */
    fun echoStage(pos: Int, buf: FloatArray, n: Int) { pollParams(); echo.stage(pos, buf, n) }

    /** 本块 [accSend] 有效（伴奏在放或延迟线尾巴没放完） */
    val accSendLive: Boolean get() = accLive
    /** 伴奏进 kX 机架（FX 总线）开着没 */
    val kxAcc: Boolean get() = p[P_KX_ACC] > 0.5f
    /** batch33：效果来源选了 App 效果 */
    val fxSrcApp: Boolean get() = p[P_FX_SRC] > 0.5f
    val kxAuxOk: Boolean get() = p[P_KX_AUXOK] > 0.5f
    /** batch34：App 效果作用范围选了「总线」 */
    val fxBus: Boolean get() = p[P_FX_SCOPE] > 0.5f

    /**
     * batch34：作用范围「总线」时的总线效果（FxPipe 实现，音频线程）：[pre] 在发送 / 耳返两条总线求和之后、回荡「混音后」之前；
     * [post] 在回荡「混音后」之后、总线静音之前（输出增益与限幅放这里，保证在最后）。
     */
    interface BusFx {
        fun pre(send: FloatArray, mon: FloatArray, n: Int)
        fun post(send: FloatArray, mon: FloatArray, n: Int)
    }
    /** 最近一块发送里伴奏是否改由 kX 送出（诊断） */
    @Volatile var accViaKxNow = false; private set
    /** 诊断：音频线程当前用的参数（跨线程读，偶尔读到半新值无妨） */
    fun cur(i: Int): Float = p.getOrElse(i) { 0f }
    /** 当前参数里的微调（样本） */
    fun trimSamples(): Int = (p[P_ACC_TRIM].coerceIn(-TRIM_MS.toFloat(), TRIM_MS.toFloat()) * sr / 1000f).toInt()

    /** test15：悬浮窗录音混入伴奏用的伴奏增益 = 伴奏通道推子 / 静音 × 伴奏送发送电平（不含总线推子）；音频线程调用 */
    fun accRecGain(): Float = chGain(CH_ACC) * gain(p[idx(CH_ACC, O_SEND)])

    private fun chGain(ch: Int): Float = if (p[idx(ch, O_MUTE)] > 0.5f) 0f else gain(p[idx(ch, O_FADER)])

    /**
     * 音频线程，每块先调：[acc] 本块伴奏原样（未延后）、[accOn] 本块有没有伴奏、[fromCapture] 来自抓取（耳返默认不混）。
     * 结果在 [accSend] / [accMon]（已乘伴奏通道推子 / 静音，未乘总线电平），供 kX FX 总线与 [mix] 使用。
     */
    fun accPrepare(acc: FloatArray?, accOn: Boolean, fromCapture: Boolean, n: Int) {
        pollParams()
        accFromCap = fromCapture
        val g = chGain(CH_ACC)
        val td = (targetDelay).coerceIn(0, dlen - maxBlock - 1)
        val active = accOn && acc != null
        if (!active && tail <= 0) {
            accLive = false; accMonLive = false
            if (curD != td) curD = td
            appliedDelay = curD
            return
        }
        // 写延迟线（伴奏停了写 0，让尾巴放完）
        var w = dw
        for (i in 0 until n) { dl[w] = if (active) acc!![i] else 0f; w++; if (w == dlen) w = 0 }
        // 读：读点 = 写点 − 延迟（本块第 i 个样本对应写入位置 dw + i）
        val d0 = curD; val d1 = td
        if (d0 == d1) {
            var r = dw - d0; if (r < 0) r += dlen
            for (i in 0 until n) { accSend[i] = dl[r] * g; r++; if (r == dlen) r = 0 }
        } else {
            var r0 = dw - d0; if (r0 < 0) r0 += dlen
            var r1 = dw - d1; if (r1 < 0) r1 += dlen
            val inv = 1f / n
            for (i in 0 until n) {
                val a = (i + 1) * inv
                accSend[i] = (dl[r0] * (1f - a) + dl[r1] * a) * g
                r0++; if (r0 == dlen) r0 = 0; r1++; if (r1 == dlen) r1 = 0
            }
            curD = d1
        }
        dw = w
        appliedDelay = curD
        if (active) { for (i in 0 until n) accMon[i] = acc!![i] * g; tail = curD + n } else { java.util.Arrays.fill(accMon, 0, n, 0f); tail -= n }
        accLive = true; accMonLive = active
    }

    /**
     * 音频线程：[voice] 进 = 处理后人声，出 = 发送总线；[mon] 出 = 耳返总线；[sfx] 本块音效（[sfxOn] = 有）。
     */
    fun mix(voice: FloatArray, sfx: FloatArray, sfxOn: Boolean, mon: FloatArray, n: Int, kxTookAux: Boolean = false, echoOff: Boolean = false, bus: BusFx? = null) {
        pollParams()
        val viaKx = accViaKx(kxTookAux, kxAuxOk); accViaKxNow = viaKx
        val gv = chGain(CH_VOICE); val gs = chGain(CH_SFX)
        val sm = gain(p[P_SEND_MASTER]); val mm = gain(p[P_MON_MASTER])
        tS[CH_VOICE] = gv * gain(p[idx(CH_VOICE, O_SEND)]) * sm
        tM[CH_VOICE] = gv * gain(p[idx(CH_VOICE, O_MON)]) * mm
        tS[CH_SFX] = gs * gain(p[idx(CH_SFX, O_SEND)]) * sm
        tM[CH_SFX] = gs * gain(p[idx(CH_SFX, O_MON)]) * mm
        // 伴奏通道推子已在 accPrepare 里乘过；batch33：伴奏已经由 kX 送到输出时发送里不再直接混（平滑淡出，耳返照旧）
        tS[CH_ACC] = if (viaKx) 0f else gain(p[idx(CH_ACC, O_SEND)]) * sm
        tM[CH_ACC] = if (accFromCap && p[P_CAP_MON] <= 0.5f && !capMonForce) 0f else gain(p[idx(CH_ACC, O_MON)]) * mm
        if (first) { first = false; for (c in 0 until CHN) { gS[c] = tS[c]; gM[c] = tM[c] } }

        // 电平（推子后、总线前）
        var pv = 0f; for (i in 0 until n) { val a = abs(voice[i]); if (a > pv) pv = a }
        meter(0, pv * gv)
        // test17：说话闪避：块内从上一块的闪避增益线性过渡到本块的（只作用于伴奏）
        val dk0 = duck.gain
        val dk1 = duck.step(pv * gv, n, p[P_DUCK] > 0.5f, p[P_DUCK_DB])
        val ducking = dk0 < 1f || dk1 < 1f
        var ps = 0f; if (sfxOn) for (i in 0 until n) { val a = abs(sfx[i]); if (a > ps) ps = a }
        meter(1, ps * gs)
        var pa = 0f; if (accLive) for (i in 0 until n) { val a = abs(if (accMonLive) accMon[i] else accSend[i]); if (a > pa) pa = a }
        meter(2, pa)

        val inv = 1f / n
        // ---- 耳返 ----
        val mv0 = gM[CH_VOICE]; val mv1 = tM[CH_VOICE]
        val ms0 = gM[CH_SFX]; val ms1 = tM[CH_SFX]
        val ma0 = gM[CH_ACC]; val ma1 = tM[CH_ACC]
        val monS = sfxOn && (ms0 > 0f || ms1 > 0f)
        val monA = accMonLive && (ma0 > 0f || ma1 > 0f)
        if (mv0 == 1f && mv1 == 1f && !monS && !monA) System.arraycopy(voice, 0, mon, 0, n)
        else {
            for (i in 0 until n) {
                val a = (i + 1) * inv
                var y = voice[i] * (mv0 + (mv1 - mv0) * a)
                if (monS) y += sfx[i] * (ms0 + (ms1 - ms0) * a)
                if (monA) y += accMon[i] * (ma0 + (ma1 - ma0) * a) * (if (ducking) dk0 + (dk1 - dk0) * a else 1f)
                mon[i] = if (monS || monA) soft(y) else y
            }
        }
        // ---- 发送 ----
        val sv0 = gS[CH_VOICE]; val sv1 = tS[CH_VOICE]
        val ss0 = gS[CH_SFX]; val ss1 = tS[CH_SFX]
        val sa0 = gS[CH_ACC]; val sa1 = tS[CH_ACC]
        val sndS = sfxOn && (ss0 > 0f || ss1 > 0f)
        val sndA = accLive && (sa0 > 0f || sa1 > 0f)
        val vUnity = sv0 == 1f && sv1 == 1f
        if (!(vUnity && !sndS && !sndA)) {
            for (i in 0 until n) {
                val a = (i + 1) * inv
                var y = if (vUnity) voice[i] else voice[i] * (sv0 + (sv1 - sv0) * a)
                if (sndS) y += sfx[i] * (if (ss0 == ss1) ss1 else ss0 + (ss1 - ss0) * a)
                if (sndA) y += accSend[i] * (if (sa0 == sa1) sa1 else sa0 + (sa1 - sa0) * a) * (if (ducking) dk0 + (dk1 - dk0) * a else 1f)
                voice[i] = if (sndS || sndA) soft(y) else y
            }
        }
        for (c in 0 until CHN) { gS[c] = tS[c]; gM[c] = tM[c] }
        // batch34：作用范围「总线」——音色与空间类作用在两条总线上（发送：FxChain 音色段 + 回荡三处 + JamesDSP + airwindows；耳返：第二份 FxChain 音色段）
        bus?.pre(voice, mon, n)
        // test20：回荡在「混音之后」：发送总线（含伴奏 / 音效）与耳返总线（耳返也加回荡开着才加），电平算在回荡之后
        if (!echoOff) echo.bus(voice, mon, n)
        // batch34：总线最后：输出增益、软削波、限幅
        bus?.post(voice, mon, n)
        // 总线静音（回荡之后，连回荡尾巴一起静）：一块内线性淡入淡出，防咔哒
        val tsm = if (p[P_SEND_MUTE] > 0.5f) 0f else 1f
        val tmm = if (p[P_MON_MUTE] > 0.5f) 0f else 1f
        busMute(voice, n, gSendMute, tsm); gSendMute = tsm
        busMute(mon, n, gMonMute, tmm); gMonMute = tmm
        var pso = 0f; for (i in 0 until n) { val a = abs(voice[i]); if (a > pso) pso = a }
        meter(3, pso)
        var pmo = 0f; for (i in 0 until n) { val a = abs(mon[i]); if (a > pmo) pmo = a }
        meter(4, pmo)
    }

    private fun busMute(b: FloatArray, n: Int, g0: Float, g1: Float) {
        if (g0 == 1f && g1 == 1f) return
        if (g0 == 0f && g1 == 0f) { java.util.Arrays.fill(b, 0, n, 0f); return }
        val inv = 1f / n
        for (i in 0 until n) b[i] *= g0 + (g1 - g0) * (i + 1) * inv
    }

    /** 诊断：伴奏进耳返总线的目标增益（0 = 不进耳返；抓取且没开「耳返也混入」且原声保留时为 0） */
    fun accMonGain(): Float = tM[CH_ACC]
    private fun meter(i: Int, v: Float) { val m = meters[i] * decay; meters[i] = if (v > m) v else m }

    /** 清空延迟线（换伴奏源 / 重新开始时，Binder 侧在音频线程停着时调用；音频线程跑着时不调） */
    fun reset() { java.util.Arrays.fill(dl, 0f); dw = 0; tail = 0; accLive = false; accMonLive = false; meters.fill(0f); duck.reset(); echo.reset() }
}

/** 调音台电平与伴奏状态（TX_MIX op 2 的应答）：peaks = 人声 / 音效 / 伴奏 / 发送 / 耳返（线性峰值），delayMs = 发送伴奏当前延后 */
class MixMeter(val peaks: FloatArray, val delayMs: Int, val src: Int, val playing: Boolean, val posMs: Int, val lenMs: Int, val looping: Boolean,
               val capStatus: Int, val renderKept: Boolean, val capNote: String, val monQueueMs: Int,
               /** test14：当前在跑的抓取路径（AccCapPath）与注入进程收到的方式（AccCapMode）；旧注入进程 = NONE / AUTO */
               val capPath: Int = AccCapPath.NONE, val capMode: Int = AccCapMode.AUTO)
