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
 */
class FxPipe(private val fx: FxChain, private val console: ConsoleMix, private val kx: KxStage, private val st: Stages) {
    /** 原生效果级（JamesDSP / airwindows），单测换成假实现 */
    interface Stages {
        fun jdsp(x: FloatArray, n: Int)
        fun aw(x: FloatArray, n: Int, ceil: Float)
    }

    /** 最近一块是否由 kX 接管全部效果（诊断 / 测试） */
    @Volatile var kxOwnsNow = false; private set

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
