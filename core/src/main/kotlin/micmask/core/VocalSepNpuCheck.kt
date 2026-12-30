package micmask.core

import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 人声分离上 NPU（骁龙 QNN / 天玑 LiteRT）首次校验用的纯逻辑（不依赖 Android，JVM 单测）：
 *  - [sampleWindow] / [sampleSpec]：固定种子合成的一窗立体声（带颤音的「人声」谐波 + 低音 + 鼓点式噪声脉冲 + 底噪，按 RMS 归一到 0.1，
 *    和真实分离时 [VocalSep.Separator] 每窗做的一样），再走同一套 STFT（[VocalSep.Codec]）得到模型输入 [1,4,2048,256]；
 *  - [snrDb]：NPU 输出对 ORT CPU fp32 输出的 SNR（整窗谱，dB）；
 *  - [verdict]：和实时 RVC / 文件 SVC 的 NPU 判定同一套滞回（≥ [ON_DB] 启用，< [OFF_DB] 禁用，中间沿用上次结论、没有上次按不启用）。
 */
object VocalSepNpuCheck {
    const val ON_DB = 20.0
    const val OFF_DB = 15.0
    /** 判定规则版本（写进结论文件；规则变了旧结论按灰区重判） */
    const val RULE = 1
    /** 校验用的种子（固定，两组） */
    val SEEDS = longArrayOf(11L, 23L)

    fun verdict(snr: Double, prev: Boolean?): Boolean = when {
        snr.isNaN() -> false
        snr >= ON_DB -> true
        snr < OFF_DB -> false
        else -> prev ?: false
    }

    /**
     * test5：已有「校验不通过」结论（SNR 低于启用线，含灰区 15–20 dB 而没有上次通过结论的）时下次怎么办。
     * true = 沿用，直接用 CPU（不再编译、试跑、校验、等待）；false = 作废，重新校验。
     * 作废的情况：App versionCode 变了、模板标签变了（结论里没记模板的也算变了）、判定规则升级且旧 SNR 在灰区（≥ [OFF_DB]）。
     * 不会因为「灰区」本身每次重试：同版本同模板灰区不通过就一直用 CPU，要重试得换版本 / 模板（或删结论文件）。
     */
    fun reuseFail(snr: Double?, rule: Int, ver: Long, tpl: String?, curVer: Long, curTpl: String?): Boolean = when {
        ver != curVer -> false
        curTpl != null && tpl != curTpl -> false
        rule < RULE && snr != null && snr >= OFF_DB -> false
        else -> true
    }

    fun snrDb(ref: FloatArray, got: FloatArray): Double {
        require(ref.size == got.size) { "长度不同：${ref.size} / ${got.size}" }
        var s = 0.0; var e = 0.0
        for (i in ref.indices) {
            val r = ref[i].toDouble(); val d = got[i].toDouble() - r
            if (d.isNaN()) return Double.NaN
            s += r * r; e += d * d
        }
        if (s <= 0.0) return if (e <= 0.0) 200.0 else -200.0
        return 10 * log10(s / maxOf(e, 1e-30))
    }

    /** 一窗交错立体声（L R L R…），长 2 · [VocalSep.WIN] */
    fun sampleWindow(seed: Long, win: Int = VocalSep.WIN, sr: Int = VocalSep.SR): FloatArray {
        val r = java.util.Random(seed)
        val f0 = 180.0 + 80.0 * r.nextDouble()
        val out = FloatArray(2 * win)
        var ph = 0.0; var phB = 0.0
        val bass = f0 / 4
        var pulse = 0.0
        for (i in 0 until win) {
            val t = i / sr.toDouble()
            // 「人声」：带 5.5 Hz 颤音的谐波，每 0.6 s 换一个音，元音式的包络
            val note = (t / 0.6).toInt()
            val f = f0 * (1.0 + 0.12 * ((note * 7 + seed.toInt()) % 5)) * (1.0 + 0.01 * sin(2 * PI * 5.5 * t))
            ph += 2 * PI * f / sr
            var v = 0.0
            for (k in 1..8) v += sin(k * ph) / (k * k * 0.5 + 1)
            v *= 0.5 + 0.5 * sin(PI * ((t % 0.6) / 0.6))
            // 低音 + 每 0.25 s 一下衰减噪声（鼓点）
            phB += 2 * PI * bass / sr
            if (i % (sr / 4) == 0) pulse = 1.0
            pulse *= 0.9995
            val acc = 0.6 * sin(phB) + 0.8 * pulse * (r.nextDouble() * 2 - 1)
            val n = 0.02 * (r.nextDouble() * 2 - 1)
            out[2 * i] = (0.8 * v + acc + n).toFloat()
            out[2 * i + 1] = (0.7 * v + 0.9 * acc + n).toFloat()
        }
        var s = 0.0
        for (x in out) s += x.toDouble() * x
        val g = (0.1 / sqrt(s / out.size)).toFloat()
        for (i in out.indices) out[i] *= g
        return out
    }

    /** 模型输入谱（[VocalSep.SPEC] 个 float，平面顺序 左实 右实 左虚 右虚） */
    fun sampleSpec(seed: Long, codec: VocalSep.Codec = VocalSep.Codec()): FloatArray {
        val x = sampleWindow(seed, codec.win)
        val spec = FloatArray(4 * codec.bins * codec.frames)
        codec.analyze(x, VocalSep.gain(x, codec.win), spec)
        return spec
    }
}
