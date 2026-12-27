package com.taocrypt.micmask.kx

/**
 * batch35（用户 12-27 21:47 定，方案一）：硬件类 kX 插件在手机上一律自动直通、不可调。
 *
 * 这些插件在电脑上对应声卡硬件（ADC 采集、物理输出路由、硬件调音台、WASAPI 端点源），手机上没有对应的东西；
 * 保留机架连线，编译期（[KxCompiler.compile]）把它们编成固定的直通指令，原生 / 参考引擎不变（不改 C++）：
 * - **AC97**（ADC 采集）：照原微码把话筒（KX_IN 0/1，左右）按 kX 的 ADC 电平约定（×0.25）送到 AC97_Left/Right（UDA 两路照原样读 KX_IN 0xa/0xb，手机上为 0）。
 * - **Src**（源选择，WASAPI 端点用）：导入时选的是 FX 总线（KX_FX）就按原样 ×1.0 读 FX 总线那一对；其余（AC97 / 其他 ADC 输入，手机上只有话筒）一律读话筒 KX_IN(0/1)，×0.25。
 * - **MX6 / Mixer 6**（含输入数不符的 MX6 变体、按 MX6 推断的第三方 6 路调音台）：所有输入按左右声道（寄存器号偶 = 左、奇 = 右）求和，
 *   主输出、录音输出、发送 A（Send1）、发送 B（Send2）都 = 求和值（发送固定满量，推子 / 静音 / 通道开关 / 主输出与录音开关全部忽略）。
 * - **k1lt**（物理输出路由）：所有输入按左右求和后 ×4（kX 的输出电平约定，与 AC97 的 ×0.25 对应）写到主输出：机架指定了「输出取自」时写那一对，自动时写前置输出 KX_OUT(0/1)。
 * 同一个来源寄存器接到同一侧多个输入时只算一次（避免同一路信号接了几对输出而叠加 +6 dB）。
 * 这些插件的运行方式（运行 / 旁路 / 静音）与参数一律忽略：Image 里固定为运行、nbp = 0，运行时不下发 MODE / SETREG / PATCH；界面标 [NOTE]，参数不显示、运行开关不显示。
 * 其余效果插件（混响、压缩、EQ…）微码照常运行。FX 总线仍只接收调音台送来的伴奏（插件写 KX_FX 一律丢弃，见 [KxCompiler.operand]）。
 */
object KxHw {
    const val NONE = 0; const val AC97 = 1; const val K1LT = 2; const val MIXER = 3; const val SRC = 4
    const val K1LT_GUID = "fc2acf07-5b4b-4c80-a157-1e6fd59909b6"
    const val SRC_GUID = "6e302861-0df9-4b21-b91a-6631220da97d"
    /** 界面 / 日志用说明 */
    const val NOTE = "硬件插件，手机上直通"

    fun kind(guid: String): Int = when (guid.lowercase()) {
        KxBp.AC97_GUID -> AC97; K1LT_GUID -> K1LT; KxBp.MX6, KxBp.MIXER6 -> MIXER; SRC_GUID -> SRC; else -> NONE
    }
    fun isHw(guid: String) = kind(guid) != NONE
    fun name(kind: Int) = when (kind) { AC97 -> "AC97"; K1LT -> "k1lt"; MIXER -> "调音台"; SRC -> "Src"; else -> "" }
}
