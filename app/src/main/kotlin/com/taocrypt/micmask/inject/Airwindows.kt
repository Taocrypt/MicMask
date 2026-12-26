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
 * 内置 airwindows 效果目录（界面用）：[name] 原名（= 原生类名，预设里存的就是它）、[cat] 分类、[zh] 中文名、[desc] 一句中文说明、
 * [cpu] 算力档（[AwCatalog.CPU_LIGHT] / [AwCatalog.CPU_MID] / [AwCatalog.CPU_HEAVY]，按沙箱实测：默认参数与随机参数下每 10 ms 音频耗时的较大值，
 * < 40 µs 轻、40–120 µs 中、≥ 120 µs 重；沙箱是服务器核，手机中小核约慢 2–3 倍【推断】）。
 * 中文名 / 说明在界面里经 tr() 显示（tools/i18n_check.py 按 AwFx( 收集）；分类名见 ui2/AwUi.kt 的 awCatLabel。
 */
data class AwFx(val name: String, val cat: Int, val zh: String, val desc: String, val cpu: Int = AwCatalog.CPU_LIGHT)

object AwCatalog {
    const val CAT_TAPE = 0
    const val CAT_CONSOLE = 1
    const val CAT_WARM = 2
    const val CAT_COMP = 3
    const val CAT_BRIGHT = 4
    const val CAT_SPACE = 5
    const val CAT_FIX = 6
    const val CAT_FUN = 7
    // 第二、三批新增分类（编号只追加，不进预设，只决定界面分组）
    const val CAT_EQ = 8
    const val CAT_DELAY = 9
    const val CAT_MOD = 10
    const val CAT_AMP = 11
    const val CAT_WEIRD = 12
    /** 分类显示顺序 */
    /** 选择弹窗里分类的显示顺序（只管显示；分类 ID 不变，已存 JSON / 预设按效果名保存，不受影响）：修复排第一、明亮 / 去齿音排最后 */
    val CATS = intArrayOf(CAT_FIX, CAT_TAPE, CAT_CONSOLE, CAT_WARM, CAT_COMP, CAT_EQ, CAT_SPACE, CAT_DELAY, CAT_MOD, CAT_AMP, CAT_WEIRD, CAT_FUN, CAT_BRIGHT)
    const val CPU_LIGHT = 0
    const val CPU_MID = 1
    const val CPU_HEAVY = 2
    val ALL = listOf(
        AwFx("ToTape9", CAT_TAPE, "磁带 9", "airwindows 的磁带模拟：磁带饱和与亮度压缩，可调抖动（Flutter）、偏磁与磁头低频凸起。", CPU_HEAVY),
        AwFx("TapeHack2", CAT_TAPE, "磁带 Hack 2", "简化的磁带声：只有输入、输出与干湿三个旋钮，输入推得越大，磁带饱和与压缩感越明显。"),
        AwFx("ConsoleMCChannel", CAT_CONSOLE, "MCI 调音台通道", "MCI 调音台通道条（偏明亮）：高频、可调中频与低频均衡，带调音台的饱和质感。", CPU_MID),
        AwFx("ConsoleLAChannel", CAT_CONSOLE, "Quad Eight 调音台通道", "Quad Eight 调音台通道条：高、中、低三段均衡，带调音台的饱和质感。", CPU_MID),
        AwFx("PurestWarm3", CAT_WARM, "纯暖 3", "很轻微的音色修饰与暖化，只有一个「不对称」旋钮。"),
        AwFx("Sweeten", CAT_WARM, "甜化", "非常干净的二次谐波，让人声更甜、更暖；旋钮越大越明显。"),
        AwFx("Inflamer", CAT_WARM, "膨胀器", "仿 Oxford Inflator 的波形整形：让人声听起来更响、更饱满。"),
        AwFx("SingleEndedTriode", CAT_WARM, "单端三极管", "单端三极管与甲乙类、乙类放大的模拟失真；默认全为 0（不起作用），需要调高。"),
        AwFx("Tube2", CAT_WARM, "电子管 2", "电子管饱和，带输入微调，处理比初代 Tube 更细致。"),
        AwFx("Pyewacket", CAT_COMP, "Pyewacket 压缩", "老式压缩器，突出瞬态：不加厚度，只加冲劲。"),
        AwFx("BeziComp", CAT_COMP, "贝塞尔压缩", "风格激进的压缩器，算法上消除了混叠。"),
        AwFx("Air4", CAT_BRIGHT, "空气感 4", "空气感高频增强，可控制高频限制，提亮的同时压住刺耳的高频。"),
        AwFx("DeBess", CAT_BRIGHT, "去齿音 DeBess", "改进的去齿音，只处理齿音、不动其他声音；Sense 调过一半会变成只听齿音的监听模式。", CPU_MID),
        AwFx("kPlate140", CAT_SPACE, "板式混响 140", "新一代 airwindows 板式混响。", CPU_MID),
        AwFx("VerbTiny", CAT_SPACE, "小混响", "经典的人工混响，可改变混响的形态；默认全湿，用在人声上通常要把 Dry/Wet 调低。"),
        AwFx("ClearCoat", CAT_SPACE, "清亮氛围", "一组明亮的氛围混响，用 Select 在 17 种空间之间切换。", CPU_MID),
        AwFx("kStation", CAT_SPACE, "录音间", "逼真的小房间混响，以 David Bowie 的人声混响为原型。"),
        AwFx("Distance3", CAT_SPACE, "距离感 3", "让声音像从远处传来（模拟空气对高频的衰减），合并了 Distance 与 Discontinuity 的长处。", CPU_MID),
        AwFx("AQuickVoiceClip", CAT_FIX, "削波修复", "让耳机麦克风录音时被严重硬削波（破音）的声音变柔和。"),
        AwFx("TakeCare", CAT_FUN, "合唱团", "丰满的合唱 / 合奏效果；默认全湿。", CPU_MID),
        AwFx("GlitchShifter", CAT_FUN, "故障变调", "粗糙、带故障感的变调器，按半音变调，可加反馈。"),
        AwFx("Pockey2", CAT_FUN, "低保真 2", "lo-fi 嘻哈风的降采样与降位深，更省电、效果更强。", CPU_MID),
        AwFx("XBandpass", CAT_FUN, "失真带通", "带失真的数字带通均衡，灵感来自复古采样器的 DSP，可做电话 / 对讲机音色。"),
        // 第二、三批（2026-12-26，airwin2rack 3117e4a；Creature 未纳入，见 README.micmask）
        AwFx("Podcast", CAT_COMP, "播客压缩", "一组曲线式压缩器叠加，末端硬削波，让说话声更稳、更靠前；Boost 越大压得越狠。", CPU_MID),
        AwFx("PodcastDeluxe", CAT_COMP, "播客压缩豪华版", "更多级的曲线式压缩器加相位旋转，比「播客压缩」更细腻；只有一个 Boost 旋钮。", CPU_MID),
        AwFx("ButterComp2", CAT_COMP, "黄油压缩 2", "柔和顺滑的压缩器，带输出与干湿控制；默认 Compress = 0（几乎不压），需要调高。", CPU_MID),
        AwFx("VariMu", CAT_COMP, "Vari-Mu 压缩", "模仿电子管变 μ 压缩器的自然压缩；默认 Intensity = 0（不起作用），需要调高。", CPU_MID),
        AwFx("Pop2", CAT_COMP, "Pop 压缩 2", "快速有冲劲的压缩，可调压缩量、起音、释放与推动，让人声更有力度。"),
        AwFx("Swell", CAT_COMP, "渐强", "声音超过门限后音量才慢慢升起，像侧链 / 拉弦渐强；门限是相对满幅的电平，默认较高，人声偏小时可能一直很轻，需把 Thresh 调低。"),
        AwFx("Point", CAT_COMP, "瞬态塑形", "瞬态设计器：Point 偏离中间可加强或削弱起音（字头的冲劲），Reaction Speed 调反应快慢；加强时峰值可能很大。"),
        AwFx("Compresaturator", CAT_COMP, "压缩饱和器", "在压缩与软削波之间连续过渡：Clamp 决定偏向压缩还是削波，Expand 调整作用的长短。", CPU_MID),
        AwFx("BlockParty", CAT_COMP, "饱和限幅", "像适度饱和的模拟限幅器；默认 Pound = 0（不起作用），需要调高。"),
        AwFx("DigitalBlack", CAT_COMP, "快速噪声门", "快速、利落的噪声门，把门限以下的底噪切掉；默认 Thresh = 0（不起作用），需要调高。"),
        AwFx("ToneSlant", CAT_EQ, "倾斜均衡", "非常透明的倾斜均衡：Highs 在 0.5 时平直（读码），往右提亮、往左压暗；Voicing 决定拐点（tap 越多越低）。默认 Highs = 0 为最大压暗。", CPU_MID),
        AwFx("Isolator3", CAT_EQ, "频段隔离 3", "一个滑块选出要保留的频段（其余被高低切掉），Q 让频段更窄；可做收音机 / 电话般的窄带音色。"),
        AwFx("Baxandall2", CAT_EQ, "Baxandall 高低音 2", "经典 Baxandall 高音 / 低音搁架均衡，范围更大。"),
        AwFx("SmoothEQ3", CAT_EQ, "顺滑三段均衡 3", "最容易上手的高 / 中 / 低三段均衡，0.5 为不改变（读码推断）。"),
        AwFx("Hull2", CAT_EQ, "清晰三段均衡", "非常清晰的高 / 中 / 低三段均衡，0.5 为不改变（读码推断）。"),
        AwFx("ResEQ2", CAT_EQ, "共鸣峰均衡", "单个尖锐、有共鸣感的中频峰：MSweep 选频率，MBoost 调提升量；默认 MBoost = 0（不起作用）。"),
        AwFx("Aura", CAT_EQ, "共振低通", "一种新的共振式低通均衡，Voicing 调音色。"),
        AwFx("YBandpass", CAT_EQ, "Y 带通滤波", "从柔和到尖锐、质感可变的带通滤波，可调频率、共振与增益。", CPU_MID),
        AwFx("ZRegion2", CAT_EQ, "Z 区域滤波 2", "仿 E-mu e6400 采样器的区域滤波（First / Last 设起止频率），带推动失真，参数变化有平滑。", CPU_MID),
        AwFx("Chamber", CAT_SPACE, "回声室", "以黄金分割比构建的前馈混响，模拟回声室；可调大小、长度、明暗与湿度。"),
        AwFx("Verbity", CAT_SPACE, "Verbity 混响", "双单声道前馈结构的混响，可调大小、长度、暗度与湿度。"),
        AwFx("Ultralight2", CAT_SPACE, "超轻混响 2", "尽量省算力的矩阵混响，带预延迟与距离控制；默认半干半湿。", CPU_MID),
        AwFx("PocketVerbs", CAT_SPACE, "口袋混响", "airwindows 经典特效混响合集：Type 在 Chamber、Spring、Tiled、Room、Stretch、Zarathustra 之间切换，可加门限效果；较耗算力。", CPU_HEAVY),
        AwFx("MV2", CAT_SPACE, "MV2 混响", "以老式 MIDIVerb 为原型的双单声道混响，带 lo-fi 质感；可调深度、亮度与反馈。", CPU_MID),
        AwFx("Infinity2", CAT_SPACE, "无限混响 2", "可无限延音的混响：默认 Feedback = 1（声音会一直叠加不消失）、全湿；人声使用请先调低 Feedback 和 Dry/Wet。", CPU_MID),
        AwFx("TapeDelay2", CAT_DELAY, "磁带回声 2", "灵活的磁带回声：可调延迟时间、反馈、反馈滤波与抖动；默认全湿、反馈 0（只有一次回声）。反馈调高会越来越响。", CPU_MID),
        AwFx("PitchDelay", CAT_DELAY, "变调回声", "磁带回声 2 的变体，每次回声变调（Pitch）而不是抖动；默认全湿。反馈调高会越来越响。", CPU_MID),
        AwFx("PurestEcho", CAT_DELAY, "纯净回声", "四个等间距回声抽头：Time 设总长，Tap 1–4 分别调各次回声的音量。"),
        AwFx("ADT", CAT_MOD, "自动双轨", "两路很短的延迟叠加并带饱和，模拟双轨录音的加厚感；默认两路电平都在中间（0，不起作用），需往两边调。", CPU_MID),
        AwFx("Vibrato", CAT_MOD, "颤音", "颤音 / 合唱 / 镶边以及古怪的 FM 声；默认 Depth = 0（不起作用），需要调高。"),
        AwFx("ChorusEnsemble", CAT_MOD, "合唱合奏", "多抽头的单声道合唱，比普通合唱更厚、更复杂。", CPU_MID),
        AwFx("Melt", CAT_MOD, "融化", "摇晃、像合唱又发散的怪异效果。", CPU_MID),
        AwFx("Ensemble", CAT_MOD, "合奏", "带镶边感的多声部调制小效果，Ensemble 调声部数；较耗算力。", CPU_HEAVY),
        AwFx("Hombre", CAT_MOD, "氛围质感", "用非常短的延迟增加空气感和质感。"),
        AwFx("Tremolo", CAT_MOD, "电子管颤音", "饱和曲线随周期起伏的电子管味颤音（音量忽大忽小）。", CPU_MID),
        AwFx("TremoSquare", CAT_MOD, "方波颤音", "方波颤音：声音按节奏开 / 关，只在过零点切换，不会咔哒。"),
        AwFx("Tube", CAT_WARM, "电子管", "电子管风格的润色；默认 TUBE = 0（不起作用），需要调高。"),
        AwFx("PurestDrive", CAT_WARM, "纯净驱动", "非常细微的饱和，法式 House 风格的音色；默认 Drive = 0（不起作用），需要调高。"),
        AwFx("Spiral2", CAT_WARM, "螺旋饱和 2", "平滑的饱和，带高通与临场感（Presence）控制。"),
        AwFx("Density3", CAT_WARM, "密度 3", "密度式饱和 / 失真；Density 调到中间以上才变厚，默认 0 时反而让声音明显变小（沙箱实测约 -22 dB）。"),
        AwFx("Mojo", CAT_WARM, "Mojo 饱和", "让声音更大、更饱满的饱和，也可当响度增强用；Input 调推动量。"),
        AwFx("Focus", CAT_WARM, "聚焦", "通过失真让声音更清楚、更突出，可从细微到激进；Mode 切换失真类型。"),
        AwFx("Coils2", CAT_WARM, "线圈 2", "变压器过载模拟；默认全为 0（不起作用），需要调高。"),
        AwFx("Interstage", CAT_WARM, "级间变压器", "细微而讲究的模拟味润色，没有可调参数。"),
        AwFx("Channel9", CAT_CONSOLE, "调音台通道 9", "调音台通道质感，Console Type 在 Neve、API、SSL、Teac、Mackie 之间切换；默认 Drive = 0（很轻）。"),
        AwFx("Desk4", CAT_CONSOLE, "调音台 4", "独特的模拟调音台染色，可调过载、高频收窄、电源下垂与频率。", CPU_MID),
        AwFx("TubeDesk", CAT_CONSOLE, "电子管调音台", "电子管录音调音台式的音色染色，没有可调参数。", CPU_MID),
        AwFx("Dubly3", CAT_TAPE, "杜比味 3", "模仿老式降噪编码（Dolby 类）带来的独特质感，可调输入、倾斜与形态。", CPU_MID),
        AwFx("DeHiss", CAT_FIX, "去嘶声", "压低背景嘶嘶声，像只针对嘶声的门；默认 Thresh = 0（不起作用），需要调高。"),
        AwFx("Cabs2", CAT_AMP, "音箱模拟 2", "用相位感很强的滤波模拟音箱箱体，可调低通与高通。", CPU_MID),
        AwFx("LeadAmp", CAT_AMP, "主音音箱", "清亮、穿透力强的主音音箱模拟（失真）；较耗算力。", CPU_HEAVY),
        AwFx("Wolfbot", CAT_AMP, "狼机器人", "激进的卡尔曼带通，声音尖刻；没有可调参数。"),
        AwFx("PitchNasty", CAT_WEIRD, "粗糙变调", "原始的变调器，带明显的拉伸瑕疵；Note 按半音（-12 到 +12，默认 -12 降一个八度），可加反馈与 Grind。"),
        AwFx("Silhouette", CAT_WEIRD, "剪影噪声", "把声音换成按原声动态塑形的纯噪声（像耳语）；默认 Dry/Wet = 0（不起作用），需要调高。"),
        AwFx("Gringer", CAT_WEIRD, "全波整流", "全波整流效果，像 Green Ringer 吉他效果器，加出高八度的金属感；没有可调参数。"),
        AwFx("Nikola", CAT_WEIRD, "特斯拉线圈", "「音频特斯拉线圈」：声音变成刺耳的电弧嗡鸣（上游原话：并不好听）；默认 Voltage = 0。"),
        AwFx("Fracture2", CAT_WEIRD, "波形折叠 2", "波形折叠失真，可做到很极端的破碎音色。"),
        AwFx("Disintegrate", CAT_WEIRD, "瓦解", "强化版的不连续效果（Discontinuity）：声音大到一定程度后逐层崩坏。", CPU_MID),
        AwFx("DeRez4", CAT_FUN, "降分辨率 4", "复古数字声：降采样率与位深，Bright / Bassis 调音色。"),
        AwFx("DeRez5", CAT_FUN, "降分辨率 5", "在降分辨率 4 基础上加了新的降质方式（如方波化）。"),
        AwFx("BitGlitter", CAT_FUN, "比特闪烁", "老采样器风格的数字 lo-fi，Glitter 加闪烁的数字毛刺。", CPU_HEAVY),
    )
    private val byName = ALL.associateBy { it.name }
    fun find(name: String): AwFx? = byName[name]
}

/**
 * 一个插槽：[fx] 效果原名（空 = 未选），[on] 开关，[p] 参数（0..1，空或项数不对时缺的按插件默认值），
 * [id] 插槽在本设置内的唯一编号（≥ 1；界面拖动排序的键，注入进程按它认实例，排序 / 删别的插槽时不重建）。
 */
data class AwSlot(val fx: String = "", val on: Boolean = false, val p: List<Float> = emptyList(), val id: Int = 0) {
    val active get() = on && fx.isNotEmpty()
}

/**
 * 声卡 airwindows 插槽设置：0–[MAX_SLOTS] 个插槽，按列表顺序串联（= 处理顺序，界面可拖动排序）。
 * 存 Prefs aw_card、预设 card.aw、分享码（JSON 见 [toJson]，v2）；经 TX_LIVE_FX 在 JamesDSP 设置之后追加（见 [write]）。
 *
 * 兼容：
 * - JSON v1（旧版固定 3 个插槽，含空插槽）：读入时丢掉没选效果的插槽，其余按原顺序，编号 1、2、3…；v2 写出时带 id，旧版 App 读 v2 只认前 3 项（多出的忽略）。
 * - Binder：先写旧格式 AWX1 段（只含前 3 个插槽，不足补空，给没重启的旧注入进程用：它只处理前 3 个插槽），紧接着写新格式 AWX2 段
 *   （带版本号与全部插槽）；新注入进程读到 AWX2 就以它为准。
 */
data class AwCfg(val slots: List<AwSlot> = emptyList()) {
    val anyOn get() = slots.any { it.active }
    val size get() = slots.size
    fun slot(i: Int): AwSlot = slots.getOrElse(i) { AwSlot() }
    fun indexOfId(id: Int): Int = slots.indexOfFirst { it.id == id }
    /** 替换第 [i] 个插槽（保留原 id）；越界不变 */
    fun with(i: Int, s: AwSlot): AwCfg = if (i !in slots.indices) this else AwCfg(slots.mapIndexed { j, x -> if (j == i) s.copy(id = x.id) else x })
    /** 按 id 改一个插槽；找不到不变 */
    fun withId(id: Int, f: (AwSlot) -> AwSlot): AwCfg = indexOfId(id).let { i -> if (i < 0) this else with(i, f(slots[i])) }
    fun nextId(): Int = (slots.maxOfOrNull { it.id } ?: 0) + 1
    /** 末尾加一个插槽（分配新 id）；满 [MAX_SLOTS] 个时不变 */
    fun add(s: AwSlot): AwCfg = if (slots.size >= MAX_SLOTS) this else AwCfg(slots + s.copy(id = nextId()))
    fun removeId(id: Int): AwCfg = AwCfg(slots.filter { it.id != id })
    /** 第 [from] 个移到第 [to] 个（拖动排序） */
    fun move(from: Int, to: Int): AwCfg {
        if (from !in slots.indices || to !in slots.indices || from == to) return this
        val m = slots.toMutableList(); val x = m.removeAt(from); m.add(to, x); return AwCfg(m)
    }

    /** 紧凑 JSON（纯 Kotlin，JVM 单测可跑）：{"v":2,"slots":[{"id":1,"fx":"ToTape9","on":true,"p":[0.5,…]},…]} */
    fun toMap(): LinkedHashMap<String, Any?> = linkedMapOf<String, Any?>("v" to VERSION, "slots" to slots.map { s -> linkedMapOf<String, Any?>("id" to s.id, "fx" to s.fx, "on" to s.on, "p" to s.p.map { it.toDouble() }) })
    fun toJson(): String = com.taocrypt.micmask.Jc.str(toMap())

    fun write(d: android.os.Parcel) = writeTo(AwWire.of(d))
    /** Binder 段（与 Parcel 无关的写法，JVM 单测可跑） */
    fun writeTo(d: AwWire.Out) {
        // 旧格式（给旧注入进程）：固定 3 个插槽（不足补空插槽；超过 3 个时旧注入进程只拿到前 3 个）
        d.int(MAGIC); d.int(LEGACY_SLOTS)
        for (i in 0 until LEGACY_SLOTS) writeSlot(d, slot(i))
        // 新格式：魔数 + 版本 + 插槽数 + 各插槽（id 在前）
        d.int(MAGIC2); d.int(VERSION); d.int(slots.size.coerceAtMost(MAX_SLOTS))
        for (s in slots.take(MAX_SLOTS)) { d.int(s.id); writeSlot(d, s) }
    }
    private fun writeSlot(d: AwWire.Out, s: AwSlot) {
        d.str(s.fx); d.int(if (s.on) 1 else 0)
        val n = s.p.size.coerceAtMost(MAX_PARAMS); d.int(n); for (k in 0 until n) d.flt(s.p[k])
    }

    companion object {
        /** 最多插槽数 */
        const val MAX_SLOTS = 8
        /** 旧版固定插槽数（JSON v1 / Binder AWX1） */
        const val LEGACY_SLOTS = 3
        const val MAX_PARAMS = 32
        const val MAGIC = 0x41575831   // "AWX1"（旧格式）
        const val MAGIC2 = 0x41575832  // "AWX2"（新格式，带版本号）
        const val VERSION = 2
        /** 旧预设 / 没设置过 = 没有插槽 */
        val OFF = AwCfg()
        fun fromJson(s: String?): AwCfg = runCatching { fromMap(com.taocrypt.micmask.skin.J.obj(com.taocrypt.micmask.skin.SkinJson.parse(s ?: return OFF, 8, 64 shl 10))) }.getOrDefault(OFF)
        private fun validFx(v: Any?): String = (v as? String).orEmpty().takeIf { it.length <= 40 && it.all { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' } }.orEmpty()
        private fun clampP(v: Float): Float = if (v.isNaN()) 0.5f else v.coerceIn(0f, 1f)
        fun fromMap(o: Map<String, Any?>?): AwCfg {
            val a = o?.get("slots") as? List<*> ?: return OFF
            val v = (o["v"] as? Number)?.toInt() ?: 1
            val raw = a.mapNotNull { com.taocrypt.micmask.skin.J.obj(it) }.map { e ->
                val fx = validFx(e["fx"])
                val p = (e["p"] as? List<*>).orEmpty().take(MAX_PARAMS).map { x -> clampP((x as? Number)?.toFloat() ?: 0.5f) }
                AwSlot(fx, e["on"] == true && fx.isNotEmpty(), p, (e["id"] as? Number)?.toInt() ?: 0)
            }
            // v1：固定 3 个插槽（空插槽也占位）→ 只取前 3 个里选了效果的；v2 起：按原样，最多 8 个
            val l = if (v < 2) raw.take(LEGACY_SLOTS).filter { it.fx.isNotEmpty() } else raw.take(MAX_SLOTS)
            return normalized(l)
        }
        /** 给缺 id（≤ 0）或重复 id 的插槽补上唯一编号，其余保持 */
        fun normalized(l: List<AwSlot>): AwCfg {
            val used = HashSet<Int>()
            var next = (l.maxOfOrNull { it.id } ?: 0).coerceAtLeast(0) + 1
            return AwCfg(l.map { s -> if (s.id > 0 && used.add(s.id)) s else s.copy(id = next++).also { used.add(it.id) } })
        }
    }
}

/** airwindows Binder 段的读写抽象：真机用 Parcel，JVM 单测用内存列表（[AwCfgTest]） */
object AwWire {
    interface Out { fun int(v: Int); fun str(v: String?); fun flt(v: Float) }
    interface In { fun avail(): Int; fun pos(): Int; fun seek(p: Int); fun int(): Int; fun str(): String?; fun flt(): Float }
    fun of(d: android.os.Parcel): Out = object : Out {
        override fun int(v: Int) = d.writeInt(v)
        override fun str(v: String?) = d.writeString(v)
        override fun flt(v: Float) = d.writeFloat(v)
    }
    fun from(d: android.os.Parcel): In = object : In {
        override fun avail() = d.dataAvail()
        override fun pos() = d.dataPosition()
        override fun seek(p: Int) = d.setDataPosition(p)
        override fun int() = d.readInt()
        override fun str(): String? = d.readString()
        override fun flt() = d.readFloat()
    }
}

/**
 * TX_LIVE_FX 末尾的 airwindows 段；没有（旧 App）返回 null。
 * 新 App 先写旧格式 AWX1（前 3 个插槽）再写新格式 AWX2：读到 AWX2 以它为准；只有 AWX1（旧 App）按旧格式（空插槽丢掉）。
 */
fun readAwCfg(d: android.os.Parcel): AwCfg? = readAwCfg(AwWire.from(d))

fun readAwCfg(d: AwWire.In): AwCfg? {
    if (d.avail() < 8) return null
    val pos = d.pos()
    val magic = d.int()
    if (magic != AwCfg.MAGIC && magic != AwCfg.MAGIC2) { d.seek(pos); return null }
    return runCatching {
        fun slot(id: Int): AwSlot {
            val fx = d.str().orEmpty().take(40)
            val on = d.int() != 0
            val np = d.int().coerceIn(0, AwCfg.MAX_PARAMS)
            return AwSlot(fx, on && fx.isNotEmpty(), List(np) { d.flt().let { v -> if (v.isNaN()) 0.5f else v.coerceIn(0f, 1f) } }, id)
        }
        fun v2(): AwCfg {
            d.int()   // 版本号（目前 2；以后的版本只在各段末尾追加字段，这里按 2 的布局读）
            val n = d.int().coerceIn(0, AwCfg.MAX_SLOTS)
            return AwCfg.normalized(List(n) { val id = d.int(); slot(id) })
        }
        if (magic == AwCfg.MAGIC2) return@runCatching v2()
        val n = d.int().coerceIn(0, 8)
        val legacy = AwCfg.normalized(List(n) { slot(it + 1) }.filter { it.fx.isNotEmpty() })
        if (d.avail() >= 8) {
            val p2 = d.pos()
            if (d.int() == AwCfg.MAGIC2) return@runCatching v2()
            d.seek(p2)
        }
        legacy
    }.getOrNull()
}

/**
 * 注入进程 → App：被超时自动暂停的插槽（status 的 awoff= 字段；多项用逗号分隔，每项「插槽id:效果名:本槽µs:合计µs:预算µs」，
 * 耗时都是每 10 ms 音频块的处理耗时）。只在注入进程还认为该插槽开着时报；App 把该插槽开关关掉（或用户重新打开 / 换效果 / 删掉）后不再报。
 */
data class AwAutoOff(val id: Int, val fx: String, val slotUs: Int, val totalUs: Int, val budgetUs: Int) {
    fun encode() = "$id:$fx:$slotUs:$totalUs:$budgetUs"
    companion object {
        fun parse(s: String?): List<AwAutoOff> = s.orEmpty().split(',').mapNotNull { e ->
            val p = e.split(':')
            if (p.size < 5) return@mapNotNull null
            val id = p[0].toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            AwAutoOff(id, p[1].take(40).filter { it.isLetterOrDigit() }, p[2].toIntOrNull() ?: 0, p[3].toIntOrNull() ?: 0, p[4].toIntOrNull() ?: 0)
        }
    }
}

/**
 * 注入线程上的 airwindows 插槽（0–8 个，结构同 [JdspStage]）。
 *
 * - 通道（lane）：固定 [LANES] = 16 个，每个插槽 id 占一个通道，实例按通道存；排序 / 删别的插槽时通道不变、实例不重建。
 *   [set]（Binder 线程，互斥）给新出现的 id 分配空通道（不复用本次刚空出来的通道，16 = 2 × 8 保证总有），消失的 id 释放通道（实例由音频线程淡出后释放）。
 * - 设置：[set] 换算成音频线程用的快照（按通道的数组 + 处理顺序，分配在这里），放进原子引用；音频线程下一块开头取走（最新覆盖旧值）。
 * - 参数：音频线程每块开头（控制速率，10 ms）对比快照与已下发的值，只对变了的项 nSetParam（不分配）。airwindows 的效果大多自带参数平滑。
 * - 换效果 / 打开：后台线程「aw-build」新建实例、下发全部参数后放进 [ready]；音频线程下一块开头原子换上，旧实例与新实例交叉淡化一块后交回后台线程释放。
 *   从无到有时与原声交叉淡化一块；插槽关掉 / 删掉时湿声淡出一块后释放（删掉的插槽排在最后淡出）。音频线程从不创建 / 释放实例。交叉淡化只占一块，之后不再同时跑两个实例。
 * - 位置：InjectorService 里接在 JamesDSP 之后（内置链、kX、JamesDSP 都处理完），按插槽顺序串联，其后再过一次与 FxChain 同款的输出限幅
 *   （FxChain 的限幅在它自己的末尾，插槽里的饱和 / 混响可能再推高峰值）；没有开着的插槽时整段直接返回，现有声音逐样本不变。
 * - 超时自动暂停（只停一个插槽，不整组旁路）：整段处理计时进 [guard]（预算 = 块时长 35%，连续 20 块超预算触发）。触发时只暂停
 *   「最后开启」的那个插槽（每次插槽从关到开、或开着时换效果，记一个递增序号 seq，取 seq 最大的；同时打开的按插槽顺序，后面的算后开），
 *   湿声淡出一块后跳过，其余插槽照常；看门狗重新预热 1 s 后若仍超时再暂停下一个。被暂停的插槽经 status 的 awoff= 报给 App（按插槽 id），
 *   App 把该插槽开关显示为关并提示；App 发来该插槽关 / 删掉 → 释放实例；用户重新打开该插槽（seq 变了）→ 清零恢复。
 * - 每槽单独计时：live/s 行里输出每槽每块平均 / 最大耗时（[diag]）。
 * - 音频线程全程不分配、不加锁（暂停状态用原子数组回传，status / 日志字符串在 Binder / 日志线程拼）。
 */
class AwStage(private val sr: Int, private val block: Int = 480) {
    companion object { const val LANES = 16 }
    /** 快照：按通道的数组（不在本设置里的通道 active = false、id = 0）；[order] = 处理顺序里的通道（前 [n] 个是插槽顺序，其后是其余通道） */
    private class Snap(val fx: Array<String>, val active: BooleanArray, val p: Array<FloatArray>, val seq: LongArray, val id: IntArray, val order: IntArray, val n: Int)
    private class Built(val lane: Int, val inst: Airwindows?, val fx: String)
    private val snapBox = java.util.concurrent.atomic.AtomicReference<Snap?>(null)
    private val ready = java.util.concurrent.atomic.AtomicReferenceArray<Built?>(LANES)
    private val buildReq = java.util.concurrent.atomic.AtomicReference<Snap?>(null)
    /** 最新一份快照（后台线程建实例时以它为准：含最新参数） */
    @Volatile private var latest: Snap? = null
    /** 音频线程因插槽关掉而淡出释放了实例 → 置 1，后台线程据此忘掉「已交付」记录，按最新快照决定是否重建（防止关了又马上开时插槽没声） */
    private val dropped = java.util.concurrent.atomic.AtomicIntegerArray(LANES)
    private val retire = java.util.concurrent.atomic.AtomicReferenceArray<Airwindows?>(LANES)
    @Volatile private var worker: Thread? = null
    // 写方（set，已互斥）
    private val laneIdW = IntArray(LANES)          // 通道当前归属的插槽 id（0 = 空）
    private val laneFxW = Array(LANES) { "" }       // 上次设置里该通道的效果名 / 开关（判断「从关到开 / 换效果」）
    private val laneOnW = BooleanArray(LANES)
    /** 各通道最近一次「开启」（从关到开，或开着时换效果）的序号；越大越晚开 */
    private val seqW = LongArray(LANES)
    private var seqN = 0L
    private var setOnce = false
    // 后台线程：最近交给音频线程的各通道效果名（"" = 无）
    private val builtFx = Array(LANES) { "" }
    // 音频线程
    private var cur: Snap? = null
    private val inst = arrayOfNulls<Airwindows>(LANES)
    private val applied = Array(LANES) { FloatArray(AwCfg.MAX_PARAMS) }
    private val appliedN = IntArray(LANES)
    private val fading = arrayOfNulls<Airwindows>(LANES)
    /** 本块要从原声淡入（新开的插槽） */
    private val fadeIn = BooleanArray(LANES)
    /** 被超时自动暂停时该通道的 seq（0 = 没暂停）；快照里的 seq 变了（用户重新打开 / 换效果）即失效 */
    private val aoSeq = LongArray(LANES)
    /** 刚被暂停：下一块把湿声淡出（再跑这一块），之后跳过 */
    private val aoFadeOut = BooleanArray(LANES)
    /** 每通道每块耗时的平滑值（ns），触发时报给 App */
    private val slotEma = FloatArray(LANES)
    private var retireLater: Airwindows? = null
    private var fadeBuf = FloatArray(block)
    private var dryBuf = FloatArray(block)
    private var wasOn = false
    /** 超时看门狗（整段 airwindows 计时；触发后由本类只暂停一个插槽并 [OverrunGuard.clearTripLocal]） */
    val guard = OverrunGuard.card("airwindows")
    /** 累计置零的非法样本数（日志用） */
    @Volatile var badSamples = 0L; private set
    // 回传给 Binder / 日志线程（音频线程只写原子量，不拼字符串）
    /** 1 = 该通道的插槽被自动暂停且 App 还没把它关掉 */
    private val aoFlag = java.util.concurrent.atomic.AtomicIntegerArray(LANES)
    /** 每通道 4 项：插槽 id、触发时本槽 µs、整段 µs、预算 µs */
    private val aoInfo = java.util.concurrent.atomic.AtomicIntegerArray(LANES * 4)
    private val aoFx = arrayOfNulls<String>(LANES)   // 触发时的效果名（引用快照里已有的字符串，不分配）
    private val tripGen = java.util.concurrent.atomic.AtomicInteger(0)
    private val tripLane = java.util.concurrent.atomic.AtomicInteger(-1)
    private var tripReported = 0
    // 每秒诊断（live/s 行）：每通道 / 整段的耗时累计
    private val dSum = LongArray(LANES); private val dMax = LongArray(LANES); private val dN = IntArray(LANES)
    private var tSum = 0L; private var tMax = 0L; private var tN = 0

    @Synchronized fun set(c: AwCfg) {
        val slots = c.slots.take(AwCfg.MAX_SLOTS)
        val ids = HashSet<Int>(); for (sl in slots) ids.add(sl.id)
        // 消失的 id → 通道空出来（本次不复用）
        val freedNow = BooleanArray(LANES)
        for (l in 0 until LANES) if (laneIdW[l] != 0 && laneIdW[l] !in ids) { laneIdW[l] = 0; freedNow[l] = true }
        val order = IntArray(LANES)
        val inOrder = BooleanArray(LANES)
        var n = 0
        for (sl in slots) {
            var l = (0 until LANES).firstOrNull { laneIdW[it] == sl.id } ?: -1
            if (l < 0) l = (0 until LANES).firstOrNull { laneIdW[it] == 0 && !freedNow[it] && !inOrder[it] } ?: -1
            if (l < 0 || inOrder[l]) continue   // 不会发生（16 通道 ≥ 8 + 8）
            laneIdW[l] = sl.id; order[n++] = l; inOrder[l] = true
        }
        var k = n
        for (l in 0 until LANES) if (!inOrder[l]) order[k++] = l
        val fx = Array(LANES) { "" }; val act = BooleanArray(LANES); val pp = Array(LANES) { FloatArray(0) }; val id = IntArray(LANES)
        for (j in 0 until n) {
            val l = order[j]; val sl = slots[j]
            fx[l] = sl.fx; act[l] = sl.active; id[l] = sl.id
            pp[l] = sl.p.toFloatArray().copyOf(sl.p.size.coerceAtMost(AwCfg.MAX_PARAMS))
        }
        var newlyOn = false; var heavy = !setOnce
        for (l in 0 until LANES) {
            if (act[l] && (!laneOnW[l] || laneFxW[l] != fx[l])) { seqW[l] = ++seqN; newlyOn = true }
            if (act[l] != laneOnW[l] || (act[l] && laneFxW[l] != fx[l])) heavy = true
            laneOnW[l] = act[l]; laneFxW[l] = fx[l]
        }
        if (newlyOn) guard.rearm()
        val s = Snap(fx, act, pp, seqW.copyOf(), id, order, n)
        latest = s
        snapBox.set(s)
        if (heavy) { buildReq.set(s); wake() }
        setOnce = true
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
            for (l in 0 until LANES) if (dropped.getAndSet(l, 0) != 0) { builtFx[l] = ""; trig = true }
            val s = latest
            if (!trig || s == null) { java.util.concurrent.locks.LockSupport.parkNanos(200_000_000L); continue }
            for (l in 0 until LANES) {
                val want = if (s.active[l]) s.fx[l] else ""
                if (want == builtFx[l]) continue
                builtFx[l] = want
                if (want.isEmpty()) continue   // 关掉：音频线程自己淡出后交回释放
                val a = if (Airwindows.available) runCatching { Airwindows(want, sr, block) }.getOrNull()?.takeIf { it.ok } else null
                if (a != null) { val p = s.p[l]; for (k in 0 until minOf(p.size, a.numParams)) a.set(k, p[k]) }
                ready.getAndSet(l, Built(l, a, want))?.inst?.let { runCatching { it.release() } }   // 上一份音频线程还没取走，直接丢
            }
        }
    }

    private fun toRetire(a: Airwindows) {
        for (i in 0 until retire.length()) if (retire.compareAndSet(i, null, a)) { worker?.let { java.util.concurrent.locks.LockSupport.unpark(it) }; return }
        retireLater = a   // 槽满（极少）：下一块再交
    }

    private fun clearAo(l: Int) { aoSeq[l] = 0L; aoFadeOut[l] = false; aoFlag.set(l, 0) }

    /** 记一通道本块耗时（每秒诊断 + 平滑值） */
    private fun noteSlot(l: Int, dt: Long) {
        dSum[l] += dt; dN[l]++; if (dt > dMax[l]) dMax[l] = dt
        slotEma[l] = if (slotEma[l] <= 0f) dt.toFloat() else slotEma[l] * 0.8f + dt * 0.2f
    }

    /** 音频线程：原地处理一块；[ceil] = 输出限幅天花板（线性，取 FxChain 当前的限幅阈值） */
    fun process(x: FloatArray, n: Int, ceil: Float) {
        retireLater?.let { retireLater = null; toRetire(it) }
        guard.rearmIfAsked()
        snapBox.getAndSet(null)?.let { cur = it }
        val s = cur ?: return
        // 自动暂停的收尾：App 把插槽关了 / 删了 → 直接释放（湿声早已淡出，不再跑一块）；用户重新打开 / 换了效果（seq 变了）→ 恢复，从原声淡入
        for (l in 0 until LANES) if (aoSeq[l] != 0L && (!s.active[l] || aoSeq[l] != s.seq[l])) {
            if (!s.active[l]) {
                inst[l]?.let { inst[l] = null; fadeIn[l] = false; dropped.set(l, 1); toRetire(it) }
                fading[l]?.let { fading[l] = null; toRetire(it) }
            } else fadeIn[l] = true
            clearAo(l)
        }
        for (l in 0 until LANES) ready.getAndSet(l, null)?.let { b ->
            val old = inst[l]
            inst[l] = b.inst
            appliedN[l] = 0
            b.inst?.let { a -> val p = s.p[l]; val m = minOf(p.size, a.numParams); System.arraycopy(p, 0, applied[l], 0, m); appliedN[l] = m }
            if (old != null) { if (b.inst != null && fading[l] == null) fading[l] = old else toRetire(old) }
            else if (b.inst != null) fadeIn[l] = true
        }
        var any = false
        for (l in 0 until LANES) {
            val a = inst[l] ?: continue
            if (s.fx[l] == a.name) {
                // 控制速率：只下发变了的参数（不分配）；换效果还没建好时旧实例不吃新效果的参数
                val p = s.p[l]; val m = minOf(p.size, a.numParams); val ap = applied[l]
                for (k in 0 until m) if (k >= appliedN[l] || ap[k] != p[k]) { a.set(k, p[k]); ap[k] = p[k] }
                if (m > appliedN[l]) appliedN[l] = m
            }
            if (aoSeq[l] == 0L || aoFadeOut[l]) any = true
        }
        if (!any) {
            for (l in 0 until LANES) if (aoSeq[l] == 0L) fading[l]?.let { fading[l] = null; toRetire(it) }
            wasOn = false
            return
        }
        val t0 = System.nanoTime()
        if (fadeBuf.size < n) { fadeBuf = FloatArray(n); dryBuf = FloatArray(n) }
        // 按插槽顺序处理（order 前 n 个），之后是不在设置里的通道（删掉的插槽：淡出一块后释放）
        for (j in 0 until LANES) {
            val l = s.order[j]
            val a = inst[l] ?: continue
            val ts = System.nanoTime()
            if (aoSeq[l] != 0L) {
                if (!aoFadeOut[l]) continue   // 已暂停：跳过（实例留着，等 App 关掉后释放 / 用户重新打开后恢复）
                // 刚暂停：湿声淡出一块（与关掉插槽同样的过渡）
                aoFadeOut[l] = false
                fading[l]?.let { fading[l] = null; toRetire(it) }
                System.arraycopy(x, 0, dryBuf, 0, n)
                badSamples += a.process(x, n)
                for (k in 0 until n) { val w = (k + 0.5f) / n; x[k] = x[k] * (1f - w) + dryBuf[k] * w }
                noteSlot(l, System.nanoTime() - ts)
                continue
            }
            val f = fading[l]
            if (!s.active[l] && f == null) {
                // 插槽关掉 / 删掉：湿声淡出一块，然后交回释放
                System.arraycopy(x, 0, dryBuf, 0, n)
                badSamples += a.process(x, n)
                for (k in 0 until n) { val w = (k + 0.5f) / n; x[k] = x[k] * (1f - w) + dryBuf[k] * w }
                inst[l] = null; fadeIn[l] = false; dropped.set(l, 1); toRetire(a)
                noteSlot(l, System.nanoTime() - ts)
                continue
            }
            if (f != null) {
                fading[l] = null
                System.arraycopy(x, 0, fadeBuf, 0, n)
                badSamples += f.process(fadeBuf, n) + a.process(x, n)
                for (k in 0 until n) { val w = (k + 0.5f) / n; x[k] = fadeBuf[k] * (1f - w) + x[k] * w }
                toRetire(f)
            } else if (fadeIn[l]) {
                fadeIn[l] = false
                System.arraycopy(x, 0, dryBuf, 0, n)
                badSamples += a.process(x, n)
                for (k in 0 until n) { val w = (k + 0.5f) / n; x[k] = dryBuf[k] * (1f - w) + x[k] * w }
            } else badSamples += a.process(x, n)
            noteSlot(l, System.nanoTime() - ts)
        }
        limit(x, n, ceil)
        wasOn = true
        val el = System.nanoTime() - t0
        tSum += el; tN++; if (el > tMax) tMax = el
        if (guard.feed(el, n * 1_000_000_000L / sr)) {
            // 只暂停最后开启的那个插槽（seq 最大、开着、还没被暂停的）；其余继续。看门狗重新预热后若仍超时再停下一个
            var v = -1
            for (l in 0 until LANES) if (inst[l] != null && s.active[l] && aoSeq[l] == 0L && (v < 0 || s.seq[l] > s.seq[v])) v = l
            if (v >= 0) {
                aoSeq[v] = s.seq[v]; aoFadeOut[v] = true; fadeIn[v] = false
                aoFx[v] = s.fx[v]
                aoInfo.set(v * 4, s.id[v])
                aoInfo.set(v * 4 + 1, (slotEma[v] / 1000f).toInt())
                aoInfo.set(v * 4 + 2, (guard.tripElapsedNs / 1000L).toInt())
                aoInfo.set(v * 4 + 3, (guard.tripBudgetNs / 1000L).toInt())
                aoFlag.set(v, 1)
                tripLane.set(v); tripGen.incrementAndGet()
            }
            guard.clearTripLocal()
        }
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

    /** 整组旁路位：新注入进程不再整组旁路（超时只暂停一个插槽，经 [autoOffStatus] 报），恒为 0 */
    fun autoOffBits(): Int = 0

    /** Binder 线程：status 的 awoff= 值（见 [AwAutoOff]）；没有被暂停的插槽时为空 */
    fun autoOffStatus(): String {
        var sb: StringBuilder? = null
        for (l in 0 until LANES) if (aoFlag.get(l) == 1) {
            val b = sb ?: StringBuilder().also { sb = it }
            if (b.isNotEmpty()) b.append(',')
            b.append(AwAutoOff(aoInfo.get(l * 4), aoFx[l].orEmpty(), aoInfo.get(l * 4 + 1), aoInfo.get(l * 4 + 2), aoInfo.get(l * 4 + 3)).encode())
        }
        return sb?.toString().orEmpty()
    }

    /** 通道 [l] 在最新设置里的位置（1 起；不在设置里 = 0） */
    private fun posOf(l: Int): Int { val s = latest ?: return 0; for (j in 0 until s.n) if (s.order[j] == l) return j + 1; return 0 }

    /** 日志线程：有一次还没写过日志的自动暂停就返回日志文本（每次触发只返回一次） */
    @Synchronized fun takeTripLog(): String? {
        val g = tripGen.get()
        if (g == tripReported) return null
        tripReported = g
        val v = tripLane.get().takeIf { it in 0 until LANES } ?: return null
        return "超时自动暂停：airwindows 插槽${posOf(v)}（id=${aoInfo.get(v * 4)} ${aoFx[v].orEmpty()}）本槽约 ${"%.2f".format(aoInfo.get(v * 4 + 1) / 1000.0)}ms，" +
            "airwindows 合计 ${"%.2f".format(aoInfo.get(v * 4 + 2) / 1000.0)}ms/10ms 预算=${"%.2f".format(aoInfo.get(v * 4 + 3) / 1000.0)}ms" +
            "（${(guard.budgetFrac * 100).toInt()}%）连续 ${guard.limit} 窗超时；只停这一个插槽（最后开启的），其余继续，界面重新打开该插槽可恢复"
    }

    /** live/s 行：每槽（按当前插槽顺序编号）每块平均 / 最大耗时（ms）与整段合计，读完清零；本秒没处理过时为空 */
    fun diag(): String {
        val n = tN
        val paused = (0 until LANES).filter { aoFlag.get(it) == 1 }
        if (n == 0 && paused.isEmpty()) return ""
        val sb = StringBuilder(" | airwindows 耗时(平均/最大)")
        val s = latest
        val lanes = (s?.order?.take(s.n).orEmpty()) + (0 until LANES).filter { l -> s == null || (0 until s.n).none { s.order[it] == l } }
        for (l in lanes) {
            val c = dN[l]; val sum = dSum[l]; val mx = dMax[l]
            dN[l] = 0; dSum[l] = 0L; dMax[l] = 0L
            if (c > 0) {
                val pos = posOf(l)
                sb.append(if (pos > 0) " 槽$pos" else " 已删").append('=').append("%.2f".format(sum / c / 1e6)).append('/').append("%.2f".format(mx / 1e6)).append("ms")
            }
        }
        val ts = tSum; val tm = tMax
        tN = 0; tSum = 0L; tMax = 0L
        if (n > 0) sb.append(" 合计=").append("%.2f".format(ts / n / 1e6)).append('/').append("%.2f".format(tm / 1e6)).append("ms")
        if (paused.isNotEmpty()) sb.append(" 已暂停=").append(paused.joinToString(",") { "槽${posOf(it)}" })
        return sb.toString()
    }

    /** 全部关掉（实例由音频线程淡出后在后台释放） */
    fun release() = set(AwCfg.OFF)
}
