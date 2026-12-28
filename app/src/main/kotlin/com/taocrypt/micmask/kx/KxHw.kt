package com.taocrypt.micmask.kx

/**
 * 硬件类 kX 插件在手机上的处理（batch35 起，batch36 按反馈「聊天效果①.kx 自激」修订，用户 12-28 定）。
 *
 * 这些插件在电脑上对应声卡硬件（ADC 采集、物理输出路由、WASAPI 端点源），手机上没有对应的东西；
 * 保留机架连线，编译期（[KxCompiler.compile]）把它们编成固定的直通指令，原生 / 参考引擎不变（不改 C++）：
 * - **AC97**（ADC 采集）：照原微码把话筒（KX_IN 0/1，左右）按 kX 的 ADC 电平约定（×0.25）送到 AC97_Left/Right（UDA 两路照原样读 KX_IN 0xa/0xb，手机上为 0）。
 * - **Src**（源选择）：导入时选的是 FX 总线（KX_FX）就按原样 ×1.0 读 FX 总线那一对；其余（AC97 / 其他 ADC 输入）手机上没有，输出 0（= 3.0.2-alpha.1 的行为，不读话筒）。
 * - **k1lt**（物理输出路由）：只取路由参数指向「所选输出」那一对的输入，左右分别求和 ×4（kX 的输出电平约定，与 AC97 的 ×0.25 对应）写到所选输出；
 *   一对都没路由过去时，才把全部输入相加。所选输出 = 机架指定的「输出取自」；自动时按 [KxCompiler.OUT_CHOICES] 顺序取第一个有输入路由过去的，都没有就是前置。
 * 同一个来源寄存器接到同一侧多个输入时只算一次。这些插件的运行方式与参数一律忽略：Image 里固定为运行、nbp = 0，运行时不下发命令；界面标 [HW_NOTE]。
 *
 * **调音台（MX6、Mixer 6）不是硬件直通**（batch36）：跑真实微码、按导入参数，推子 / 静音 / 发送都生效、可调；运行方式固定为「运行」（导入时旁路 / 静音也按运行），
 * 不再生成 batch33 的旁路求和影子。输入数与库里 MX6 不符的变体：batch37 起先按已知调音台的每路规律推到实际路数（[KxMixVariant]，跑推出来的微码、可调）；
 * 推不出唯一可信布局时才编成「各路输入相加送主输出和录音，发送 A / B 输出 0」——发送为 0 避免发送、效果、回流组成的闭环自激。
 */
object KxHw {
    const val NONE = 0; const val AC97 = 1; const val K1LT = 2; const val MIXER = 3; const val SRC = 4
    const val K1LT_GUID = "fc2acf07-5b4b-4c80-a157-1e6fd59909b6"
    const val SRC_GUID = "6e302861-0df9-4b21-b91a-6631220da97d"
    /** 界面 / 日志用说明 */
    const val HW_NOTE = "硬件插件，手机上直通"
    /** 输入数不符的调音台变体（编成求和，不可调） */
    const val MIX_VARIANT_NOTE = "该调音台与已知版本的输入不符，参数布局无法确认：各路输入相加送主输出和录音，发送不出声，不可调"

    /** 按 GUID 的硬件插件（AC97 / k1lt / Src）；调音台不在其中（见 [kindOf]） */
    fun kind(guid: String): Int = when (guid.lowercase()) {
        KxBp.AC97_GUID -> AC97; K1LT_GUID -> K1LT; SRC_GUID -> SRC; else -> NONE
    }
    fun isHw(guid: String) = kind(guid) != NONE
    /** 多输入调音台（MX6、按 MX6 推断的 Mixer 6）：手机上固定运行 */
    fun isMixer(guid: String) = guid.lowercase().let { it == KxBp.MX6 || it == KxBp.MIXER6 }
    /** 调音台连了微码里没有的输入（输入数不符、且 [KxMixVariant] 推不出布局的变体；推出来的变体用的是推到实际路数的微码，这里为 false） */
    fun mixerVariant(guid: String, mc: KxMicrocode, connKeys: Collection<Int>): Boolean =
        isMixer(guid) && connKeys.any { k -> k in 0x4000..0x7fff && mc.inputs.none { it.num == k } }
    /** 编译用：硬件插件种类，调音台变体记 [MIXER]，其余调音台照常跑微码（[NONE]） */
    fun kindOf(inst: KxInst): Int = kind(inst.mc.guid).takeIf { it != NONE } ?: if (mixerVariant(inst.mc.guid, inst.mc, inst.conns.keys)) MIXER else NONE
    fun name(kind: Int) = when (kind) { AC97 -> "AC97"; K1LT -> "k1lt"; MIXER -> "调音台"; SRC -> "Src"; else -> "" }

    /** k1lt 每对输入（n = 0..6，输入寄存器 0x4000+2n / +1）写入的物理输出对：读插件换算后的指令 R 字段（[KxPlugins.k1lt]，0x8000 = 经内部寄存器到 KX_OUT(8/9)） */
    fun k1ltTargets(inst: KxInst): IntArray = IntArray(7) { n -> val r = inst.code.getOrNull(n * 2)?.get(1) ?: -1; if (r == 0x8000) KxConst.KX_OUT(8) else r }
    /**
     * k1lt 直通的写入目标与参与求和的输入对：目标 = 机架指定的「输出取自」，自动时按 [KxCompiler.OUT_CHOICES] 顺序取第一个有（接了线的）输入对路由过去的，都没有就是前置；
     * 求和 = 路由到目标的那几对；一对都没有时才用全部接了线的输入对。
     */
    fun k1ltPlan(inst: KxInst, outSel: Int): Pair<Int, List<Int>> {
        val t = k1ltTargets(inst)
        val wired = (0 until 7).filter { n -> inst.conns.containsKey(0x4000 + 2 * n) || inst.conns.containsKey(0x4001 + 2 * n) }
        val target = if (outSel in 1..KxCompiler.OUT_CHOICES.size) KxCompiler.OUT_CHOICES[outSel - 1].first
            else KxCompiler.OUT_CHOICES.map { it.first }.firstOrNull { o -> wired.any { t[it] == o } } ?: KxConst.KX_OUT(0)
        val routed = wired.filter { t[it] == target }
        return target to routed.ifEmpty { wired }
    }
}
