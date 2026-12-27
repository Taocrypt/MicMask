package com.taocrypt.micmask.inject

import com.taocrypt.micmask.kx.KxStage

/**
 * batch34：声卡效果链 + 调音台每块的编排（从 InjectorService.chainAndMix0 抽出，纯 Kotlin，JVM 单测直接跑）。
 * 调用前 InjectorService 已 [ConsoleMix.accPrepare]（本块伴奏）并读好音效。
 *
 * 效果来源（kX 卡「效果来源」，ConsoleMix.P_FX_SRC）只在 kX 在跑（总开关开、机架已载入、未被超时旁路 = [KxStage.running]）时起作用：
 * - 选 kX 机架：App 效果器一个都不处理（FxChain 整条含降噪 / 去嗡 / 噪声门 / 低切 / AGC / 输出增益与限幅，回荡四个位置，JamesDSP，airwindows），
 *   只跑 kX 机架自己的微码，之后接不显示的输出过载保护 [KxOutGuard]（−0.3 dBFS 以下逐位直通）。
 * - 选 App 效果（或 kX 没在跑）：kX 不处理，伴奏不进 FX 总线、在发送里直接混入；App 效果照常：
 *   人声 → FxChain → 回荡（效果链后）→ 回荡（kX 后）→ JamesDSP → airwindows → 回荡（JamesDSP 后）→ 调音台（回荡「混音后」在调音台里）。
 *
 * batch34 第三条：App 效果「作用范围」（ConsoleMix.P_FX_SCOPE，只在上面「App 效果」这一支起作用）：
 * - 只人声（默认，老用户 / 旧预设）：同上，逐样本与以前相同。
 * - 总线：人声先过清理类（[FxChain.processClean]：降噪 / 去嗡 / 噪声门 / 低切 / AGC，只处理人声、在混音前）→ 调音台混成发送 / 耳返两条总线；
 *   发送总线（人声 + 伴奏 + 音效）上：音色与空间类（[FxChain.processBus]：三段 / 15 段均衡、去齿音、激励、压缩、合唱、回声、混响、电子管、动态低音、低音炮、全损、爆音）
 *   → 回荡（效果链后 / kX 后位置）→ JamesDSP → airwindows → 回荡（JamesDSP 后）→ 回荡「混音后」→ 输出增益 / 软削波 / 限幅（[FxChain.processOut]，永远最后）→ 总线静音。
 *   耳返总线：第二份 FxChain（[fxMon]，不建 RNNoise）做同样的音色与空间类 + 回荡 + 输出级；JamesDSP / airwindows 是原生单份，
 *   耳返再跑一份等于这两项 CPU 翻倍，所以耳返总线不过 JamesDSP / airwindows（取舍见 work/batch34-notes.md）。
 *   伴奏对齐延迟（调音台延迟线，只看人声到混音点的链路）、说话闪避（按清理后的人声电平）、伴奏去重（kX 没在处理时不涉及）都不受影响。
 */
class FxPipe(private val fx: FxChain, private val console: ConsoleMix, private val kx: KxStage, private val st: Stages,
             /** batch34：作用范围「总线」时处理耳返总线的第二份 FxChain（null = 耳返总线不加 App 音色 / 空间类，单测用） */
             private val fxMon: FxChain? = null) {
    /** 原生效果级（JamesDSP / airwindows），单测换成假实现 */
    interface Stages {
        fun jdsp(x: FloatArray, n: Int)
        fun aw(x: FloatArray, n: Int, ceil: Float)
    }

    /** 最近一块是否由 kX 接管全部效果（诊断 / 测试） */
    @Volatile var kxOwnsNow = false; private set
    /** 最近一块 App 效果是否作用在总线上（诊断 / 测试） */
    @Volatile var busNow = false; private set
    private var lastBus = false

    init { fxMon?.eqLink = fx }

    /** 作用范围「总线」的总线处理（音频线程，在 ConsoleMix.mix 里两条总线求和之后调） */
    private val busFx = object : ConsoleMix.BusFx {
        override fun pre(send: FloatArray, mon: FloatArray, n: Int) {
            // 耳返那份先处理：它的 15 段 EQ 耗时记到发送那份的看门狗上，发送那份随后一起计
            fxMon?.processBus(mon, n)
            fx.processBus(send, n)
            console.echoStage(EchoRack.POS_FX, send, n)
            console.echoStage(EchoRack.POS_KX, send, n)
            st.jdsp(send, n)
            st.aw(send, n, fx.outCeil)
            console.echoStage(EchoRack.POS_JDSP, send, n)
        }
        override fun post(send: FloatArray, mon: FloatArray, n: Int) {
            fx.processOut(send, n)
            fxMon?.processOut(mon, n)
        }
    }

    /** [buf] 进 = 人声（效果链之前），出 = 发送总线；[mon] 出 = 耳返总线；[sfx] / [sfxOn] 本块音效 */
    fun run(buf: FloatArray, n: Int, sfx: FloatArray, sfxOn: Boolean, mon: FloatArray) {
        val kxOn = kx.running
        val own = kxOn && !console.fxSrcApp
        kxOwnsNow = own
        fx.kxOwns = own
        if (own) {
            fx.process(buf, n)   // kxOwns：原样返回（只记下切换，切回时从干净状态起）
            kx.process(buf, n, if (console.kxAcc && console.accSendLive) console.accSend else null)
            KxOutGuard.process(buf, n)
            console.mix(buf, sfx, sfxOn, mon, n, kxTookAux = kx.tookAux, echoOff = true)
            return
        }
        val bus = console.fxBus
        busNow = bus
        if (bus != lastBus) {
            // 作用范围切换：信号换了一条（人声 ↔ 总线），清滤波器 / 包络 / 限幅状态，免得带着旧状态出声
            lastBus = bus; fx.resetState(); fxMon?.resetState()
        }
        fxMon?.kxOwns = false
        if (bus) {
            fx.processClean(buf, n)
            if (!kxOn) kx.process(buf, n, null)
            console.mix(buf, sfx, sfxOn, mon, n, kxTookAux = false, echoOff = false, bus = busFx)
            return
        }
        fx.process(buf, n)
        console.echoStage(EchoRack.POS_FX, buf, n)
        // kX 没在跑（关 / 没机架 / 超时旁路）时照旧调一次：不改声音，只做空转计数与解绑；效果来源选 App 且 kX 在跑时不调（kX 不处理、伴奏不进 FX 总线）
        if (!kxOn) kx.process(buf, n, null)
        console.echoStage(EchoRack.POS_KX, buf, n)
        st.jdsp(buf, n)
        st.aw(buf, n, fx.outCeil)
        console.echoStage(EchoRack.POS_JDSP, buf, n)
        console.mix(buf, sfx, sfxOn, mon, n, kxTookAux = false, echoOff = false)
    }
}
