package com.taocrypt.micmask

import java.io.File

/**
 * 阶段 B12：文件变声结果区的几条输出（合并结果和另存的三条）。纯逻辑，单测见 ResultTracksTest。
 *  - 名字后缀：_mix 合并结果（打开分离时的主结果）、_vocal 变声人声、_vocal_orig 原人声（分离出的原样）、_inst 伴奏（分离出的原样）；
 *    test4 起后两条再带分离档 _std / _hq（[Tier]）；
 *  - 结果区只画一条波形：点哪一条的「试听」就切到哪一条（[shown]），峰值从 [WavePeaks] 缓存读，不整文件解码。
 */
object ResultTracks {
    enum class Kind { MAIN, MIX, VOCAL, VOCAL_ORIG, INST }

    /**
     * test4（用户 12-28）：分离出的原样两条（伴奏 _inst、原人声 _vocal_orig）在名字里标明来自哪一档分离：
     * 标准 nvs-m-v1 → _inst_std / _vocal_orig_std，高质量 nvs-p-v5 → _inst_hq / _vocal_orig_hq。
     * 按实际用的档（缓存按缓存所属档，高质量回落时是标准），见 VocalSepRun.mix。test4 以前的文件没有档后缀（[tier] 为 null）。
     */
    enum class Tier(val tag: String) { STD("std"), HQ("hq") }

    fun tierOf(hq: Boolean): Tier = if (hq) Tier.HQ else Tier.STD

    /** 另存文件名的后缀（不含扩展名）：伴奏 / 原人声带档，其余不带 */
    fun suffix(kind: Kind, tier: Tier): String = when (kind) {
        Kind.INST -> "_inst_${tier.tag}"
        Kind.VOCAL_ORIG -> "_vocal_orig_${tier.tag}"
        Kind.VOCAL -> "_vocal"
        Kind.MIX -> "_mix"
        Kind.MAIN -> ""
    }

    private fun stripTier(b: String): Pair<String, Tier?> {
        for (t in Tier.values()) if (b.endsWith("_" + t.tag)) {
            val r = b.removeSuffix("_" + t.tag)
            if (r.endsWith("_inst") || r.endsWith("_vocal_orig")) return r to t
        }
        return b to null
    }

    /** 按文件名后缀分类（不看扩展名）；没有这几个后缀的是普通主结果 */
    fun kind(name: String): Kind {
        val b = stripTier(name.substringBeforeLast('.')).first
        return when {
            b.endsWith("_vocal_orig") -> Kind.VOCAL_ORIG
            b.endsWith("_vocal") -> Kind.VOCAL
            b.endsWith("_inst") -> Kind.INST
            b.endsWith("_mix") -> Kind.MIX
            else -> Kind.MAIN
        }
    }

    /** 伴奏 / 原人声来自哪一档分离（test4 以前的文件、其它几条为 null） */
    fun tier(name: String): Tier? = stripTier(name.substringBeforeLast('.')).second

    /**
     * 结果区标签：[base] 是不带档的名字（「伴奏」「原人声」，已经 tr 过）。[tier] 为 null 时原样（test4 以前的文件），
     * 否则交给 [std] / [hq] 套上档名（界面传 tr("{0}（标准）") / tr("{0}（高质量）")，英文是 "{0} (standard)" 之类）。
     */
    fun label(base: String, tier: Tier?, std: (String) -> String, hq: (String) -> String): String = when (tier) {
        null -> base
        Tier.STD -> std(base)
        Tier.HQ -> hq(base)
    }

    /** 结果区波形该画哪一条：选中的还在（主结果或另存的之一）就用它，否则回到主结果 */
    fun shown(main: File, extras: List<File>, sel: File?): File = sel?.takeIf { it == main || it in extras } ?: main
}

/**
 * 阶段 B12：文件变声页灰掉的开关被点时为什么不能改（用户 12-22 21:49：点灰开关弹 Toast 说明原因）。
 * 纯逻辑，界面按 [Why] 取文案（文案在 ui2/FilePage 的 greyText 里，便于 i18n 检查）。
 * 顺序：先说长期原因（没模型、本机不支持、当前设置用不了），最后才是「转换进行中」。
 */
object GreyTip {
    /**
     * 阶段 B14：去掉 F0_VOICEPRINT（选声纹音色时「音高用 NPU」直接不显示，用户 12-23 17:14）；
     * 加 NPU_NO_PACK（骁龙还没下载 NPU 组件时「NPU 加速」「音高用 NPU」置灰，点了提示「先下载 NPU 组件」，用户 12-23 17:11）。
     */
    enum class Why {
        NO_SEP_MODEL, SEP_OFF, NPU_UNSUPPORTED, NPU_NO_PACK, BUSY,
        /** 音高算法选了 AstraF0：只走 CPU，「音高用 NPU」置灰 */
        F0_ASTRA_CPU,
        /** 分离质量：本机总内存不足 8 GB，高质量档不可用；选了高质量档时「分离用 NPU」不可用 */
        SEP_HQ_MEM, SEP_HQ_NO_NPU,
        /** 阶段 B15：「开始变声」置灰的原因（RVC / 声纹音色 / SVC：这一类一个都没有、有但没选中），文案见 [fileStartText] */
        RVC_NONE, RVC_NOT_SELECTED, MV2_NONE, MV2_NOT_SELECTED, SVC_NONE, SVC_NOT_SELECTED,
    }

    /**
     * 阶段 B15（用户 12-23 17:54）：「开始变声」因为没选到可用的音色 / 模型而置灰的原因（null = 选得出来）。
     * RVC 音色、声纹音色看 [voiceMissing]（[micmask.core.FileVcPick.missing]，即 FileVcPick.voice 为 null 时的原因）；
     * SVC 看 [svcMissing]（[micmask.core.FileVcPick.svcMissing]）。没选输入文件、正在转换不在这里（按钮照原来的处理）。
     */
    fun start(engine: String, voiceMissing: micmask.core.FileVcPick.Missing?, svcMissing: micmask.core.FileVcPick.Missing?): Why? {
        return when (engine) {
            micmask.core.FileVcPick.SVC -> when (svcMissing) { micmask.core.FileVcPick.Missing.NONE_OF_KIND -> Why.SVC_NONE; micmask.core.FileVcPick.Missing.NOT_SELECTED -> Why.SVC_NOT_SELECTED; null -> null }
            micmask.core.FileVcPick.VOICEPRINT -> when (voiceMissing) { micmask.core.FileVcPick.Missing.NONE_OF_KIND -> Why.MV2_NONE; micmask.core.FileVcPick.Missing.NOT_SELECTED -> Why.MV2_NOT_SELECTED; null -> null }
            else -> when (voiceMissing) { micmask.core.FileVcPick.Missing.NONE_OF_KIND -> Why.RVC_NONE; micmask.core.FileVcPick.Missing.NOT_SELECTED -> Why.RVC_NOT_SELECTED; null -> null }
        }
    }

    /** 「分离人声和伴奏」 */
    fun sep(ready: Boolean, busy: Boolean): Why? = when { !ready -> Why.NO_SEP_MODEL; busy -> Why.BUSY; else -> null }

    /** 「另存人声和伴奏」：还要主开关开着 */
    fun keep(ready: Boolean, sepOn: Boolean, busy: Boolean): Why? = when {
        !ready -> Why.NO_SEP_MODEL; !sepOn -> Why.SEP_OFF; busy -> Why.BUSY; else -> null
    }

    /** SVC「NPU 加速」：[pack] = 天玑，或骁龙且 NPU 组件已下载（阶段 B14：骁龙没下载时置灰） */
    fun svcNpu(supported: Boolean, pack: Boolean, busy: Boolean): Why? = when {
        !supported -> Why.NPU_UNSUPPORTED; !pack -> Why.NPU_NO_PACK; busy -> Why.BUSY; else -> null
    }

    /**
     * 「音高用 NPU」：[f0] = 当前设置下能不能用（MainViewModel.fileNpuF0Why 给出原因，null = 能用）
     */
    fun f0(f0: Why?, busy: Boolean, astra: Boolean = false): Why? = f0 ?: if (astra) Why.F0_ASTRA_CPU else if (busy) Why.BUSY else null

    /**
     * 「分离用 NPU」：[why] = MainViewModel.fileSepNpuWhy（判定同 [f0Why]），忙时也置灰。
     * 选了高质量档（[hq]，nvs-p-v5 只有 ExecuTorch CPU）时一律灰掉，原因写「高质量档暂不支持 NPU」，优先于芯片原因。
     */
    fun sepNpu(why: Why?, busy: Boolean, hq: Boolean = false): Why? = if (hq) Why.SEP_HQ_NO_NPU else why ?: if (busy) Why.BUSY else null

    /** 「分离质量」：本机内存不够高质量档时整行灰掉（点了提示原因），忙时也灰 */
    fun sepQuality(memOk: Boolean, busy: Boolean): Why? = when { !memOk -> Why.SEP_HQ_MEM; busy -> Why.BUSY; else -> null }

    /**
     * 「音高用 NPU」为什么用不了（null = 能用）。和 MainViewModel.fileNpuF0Usable 同一套判定：
     * 天玑能用（不需要下载组件，逻辑不变）；骁龙要先下载 NPU 组件（[qnnPack]，阶段 B14）；其它机型不支持。
     * 声纹音色自带音高，开关直接不显示（阶段 B14，FilePage 里判断），不在这里。
     */
    fun f0Why(mtk: Boolean, qnn: Boolean, qnnPack: Boolean): Why? = when {
        mtk -> null
        qnn -> if (qnnPack) null else Why.NPU_NO_PACK
        else -> Why.NPU_UNSUPPORTED
    }
}

/**
 * 阶段 B15：「开始变声」置灰原因的文案。按钮的 Toast、点开始时的提示（MainViewModel.convert）和 FileVcRunner 运行时兜底共用，三处说法一致。
 * 其它原因（灰开关）的文案在 ui2/FilePage 的 greyText 里。
 */
fun fileStartText(w: GreyTip.Why): String? = when (w) {
    GreyTip.Why.RVC_NONE -> tr("还没有 RVC 音色，先在变声页下载或导入音色")
    GreyTip.Why.RVC_NOT_SELECTED -> tr("未选择音色，在上面选一个 RVC 音色")
    GreyTip.Why.MV2_NONE -> tr("还没有声纹音色，先在「提取音色」页提取一个")
    GreyTip.Why.MV2_NOT_SELECTED -> tr("未选择音色，在上面选一个声纹音色")
    GreyTip.Why.SVC_NONE -> tr("还没有 SVC 模型，先在上方「导入模型」")
    GreyTip.Why.SVC_NOT_SELECTED -> tr("未选择 SVC 模型")
    else -> null
}
