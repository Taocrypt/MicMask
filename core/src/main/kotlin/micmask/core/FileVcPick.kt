package micmask.core

import java.io.File

/**
 * 文件变声的引擎与音色选择（阶段 B5，纯逻辑，单测 FileVcPickTest）。
 *
 * 引擎三种：RVC 音色 / 声纹音色（MeanVC2）/ SVC 模型。原来的「亚托莉句级」已移除，旧设置里选它的迁移到 RVC 音色。
 * RVC 音色和声纹音色都可以在文件变声页单独选一个，只影响文件变声，不改实时音色；没单独选（或选的被删了）就用当前音色。
 * 阶段 B13（用户 12-23 16:23）：当前音色不是这一类时**不再**偷偷用这一类的第一个，算「未选择音色」（[missing]），界面显示「当前未选择音色」，
 * 点开始变声直接提示，不启动转换。
 */
object FileVcPick {
    const val RVC = "rvc"
    const val VOICEPRINT = "voiceprint"
    const val SVC = "svc"
    val ENGINES = listOf(RVC, VOICEPRINT, SVC)

    /** 新设置键（取代旧的 file_use_voice / file_engine_svc 两个布尔值） */
    const val PREF_ENGINE = "file_engine"
    const val PREF_RVC_VOICE = "file_rvc_voice"
    const val PREF_MV2_VOICE = "file_mv2_voice"
    /** 旧设置键（迁移后删掉） */
    const val OLD_USE_VOICE = "file_use_voice"
    const val OLD_SVC = "file_engine_svc"

    fun parse(s: String?): String? = s?.takeIf { it in ENGINES }

    /**
     * 旧设置迁移：[oldSvc]=true → SVC；其余（跟随当前音色，或 [oldUseVoice]=false 即亚托莉句级）→ RVC 音色。
     * 已经有新设置时原样返回。
     */
    fun migrate(engine: String?, oldSvc: Boolean, oldUseVoice: Boolean): String =
        parse(engine) ?: if (oldSvc) SVC else RVC

    /** 选音色：单独选的还在就用它；否则当前音色（是这一类的话）；否则 null（阶段 B13 起不再兜底成这一类的第一个） */
    fun voice(sel: String?, current: String?, candidates: List<String>): String? = when {
        sel != null && sel in candidates -> sel
        current != null && current in candidates -> current
        else -> null
    }

    /** 选不出音色时的原因 */
    enum class Missing { NONE_OF_KIND, NOT_SELECTED }

    /** [voice] 为 null 时为什么：这一类一个都没有（[Missing.NONE_OF_KIND]，提示去下载 / 提取），还是有但没选中（[Missing.NOT_SELECTED]，提示「未选择音色」）；选得出来返回 null */
    fun missing(sel: String?, current: String?, candidates: List<String>): Missing? = when {
        voice(sel, current, candidates) != null -> null
        candidates.isEmpty() -> Missing.NONE_OF_KIND
        else -> Missing.NOT_SELECTED
    }

    /**
     * 阶段 B15：SVC 模型选不出来的原因（null = 选中的还在）：一个模型都没有（[Missing.NONE_OF_KIND]，提示去导入），
     * 有模型但没选、或选中的已经不在了（[Missing.NOT_SELECTED]，提示「未选择 SVC 模型」）。
     */
    fun svcMissing(sel: String?, models: List<String>): Missing? = when {
        sel != null && sel in models -> null
        models.isEmpty() -> Missing.NONE_OF_KIND
        else -> Missing.NOT_SELECTED
    }

    /** 单独选的音色是否已失效（被删了），失效时界面回到「跟随当前音色」 */
    fun stale(sel: String?, candidates: List<String>): Boolean = sel != null && sel !in candidates

    /** 文件变声要的基础模型 */
    enum class Base { HUBERT, RMVPE }

    /**
     * 12-31 用户批准：文件变声开跑 / 导入 SVC 模型后先查基础模型，缺就弹「还缺基础模型」，不等跑起来才报错。
     * [engine] 为 RVC 音色或 SVC 模型时要 HuBERT；音高实际用的算法 [f0] 是 "astraf0" 时不加载 RMVPE（与 FileVcRunner 一致），否则还要 RMVPE。
     * 声纹音色（MeanVC2 自带音高、不用 HuBERT）返回空。[hasHubert] / [hasRmvpe] = 本机有没有该文件。返回缺的，按 HuBERT、RMVPE 顺序。
     */
    fun baseMissing(engine: String, f0: String, hasHubert: Boolean, hasRmvpe: Boolean): List<Base> {
        if (engine != RVC && engine != SVC) return emptyList()
        return buildList {
            if (!hasHubert) add(Base.HUBERT)
            if (f0 != "astraf0" && !hasRmvpe) add(Base.RMVPE)
        }
    }
}

/**
 * 升级后一次性删除已移除的「亚托莉句级」模型（阶段 B5）：atri_net_g_t1024_q8.onnx 与 index_mobile.bin。
 * 读码确认：index_mobile.bin 只有句级引擎（原 VcEngine）用；RVC 音色的检索用各音色自己的 <音色>_stream_index.bin，与它无关。
 * 纯文件操作，调用方负责「只做一次」的标记和删除前释放缓存（[before]）。
 */
object SentenceCleanup {
    const val NET_G = "atri_net_g_t1024_q8.onnx"
    const val INDEX = "index_mobile.bin"
    val FILES = listOf(NET_G, INDEX)
    /** 「已清理」标记的设置键 */
    const val PREF_DONE = "sentence_models_cleaned_b5"

    class Item(val file: File, val bytes: Long, val deleted: Boolean)

    /** 在 [dirs] 里找 [FILES] 并删除；返回找到的每个文件及是否删掉 */
    fun run(dirs: List<File>, before: (File) -> Unit = {}): List<Item> {
        val out = ArrayList<Item>()
        for (d in dirs.distinct()) for (n in FILES) {
            val f = File(d, n)
            if (!f.isFile) continue
            val b = f.length()
            runCatching { before(f) }
            val ok = runCatching { f.delete() }.getOrDefault(false) && !f.exists()
            out += Item(f, b, ok)
        }
        return out
    }

    /** 日志用的一行：删了哪些、各多大、有没有删不掉的 */
    fun describe(items: List<Item>): String =
        if (items.isEmpty()) "没有找到句级模型（${FILES.joinToString("、")}），无需清理"
        else items.joinToString("；") { "${it.file.absolutePath} ${"%.1f".format(it.bytes / 1048576.0)}MB ${if (it.deleted) "已删除" else "删除失败"}" } +
            "；共释放 ${"%.1f".format(items.filter { it.deleted }.sumOf { it.bytes } / 1048576.0)}MB"
}
