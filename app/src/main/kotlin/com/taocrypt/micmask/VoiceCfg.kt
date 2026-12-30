package com.taocrypt.micmask

/**
 * 音色独立配置（2.1.4-alpha.3 草稿）：每个音色单独记住的那几项「音色参数」。
 * 纯逻辑，无 Android 依赖、不调 tr()，JVM 单测见 app/src/test/.../VoiceCfgTest.kt。
 *
 * 存储（MainViewModel 负责落盘）：主配置 prefs "micmask" 里每音色一个键 [KEY_PREFIX]+音色 id = [encode] 的 JSON；
 * [KEY_ACTIVE] 记「全局 ai_* 当前装的是哪个音色的配置」。全局 ai_* 键仍是运行时读取的那一份（引擎 / shell 传参不变），
 * 切换音色时先把全局值存回旧音色，再把新音色的配置写回全局。
 * 只有这里列出的项按音色存；档位、静音门限、线程、声码器、NPU、降噪、绑核、调度诊断等仍是全局。
 */
data class VoiceTune(
    /** 音高偏移 ai_semis（半音） */
    val semis: Float = 0f,
    /** 共振峰 ai_formant */
    val formant: Float = 0f,
    /** 共振峰算法 ai_formant_algo：0 PSOLA 1 包络（实验） */
    val formantAlgo: Int = 0,
    /** 检索比例 ai_index */
    val index: Float = 0.3f,
    /** 无声段保护 ai_protect（0.5 = 关） */
    val protect: Float = 0.33f,
    /** 响度跟随 ai_rms */
    val rms: Float = 0f,
    /** 输出增益 ai_gain（dB） */
    val gain: Float = 0f,
    /** 音高算法 ai_f0："rmvpe" / "fcpe" / "astraf0" */
    val f0: String = "rmvpe",
    /** 相位锁定 ai_phase_lock */
    val phaseLock: Boolean = false,
) {
    /** 夹到合法范围（导入包 / 旧数据不可信） */
    fun sane(): VoiceTune = copy(
        semis = fin(semis, 0f).coerceIn(-24f, 24f), formant = fin(formant, 0f).coerceIn(-6f, 6f), formantAlgo = formantAlgo.coerceIn(0, 1),
        index = fin(index, 0.3f).coerceIn(0f, 1f), protect = fin(protect, 0.33f).coerceIn(0f, 0.5f), rms = fin(rms, 0f).coerceIn(0f, 1f),
        gain = fin(gain, 0f).coerceIn(-24f, 24f), f0 = f0Of(f0))

    /** 日志用一行 */
    fun logLine(): String = "音高=${semis} 共振峰=${formant} 共振峰算法=${if (formantAlgo == 1) "包络" else "PSOLA"} 检索=$index " +
        "保护=${if (protect >= 0.5f) "关" else protect.toString()} 响度跟随=$rms 增益=${gain}dB 音高算法=${f0Label(f0)} 相位锁定=$phaseLock"

    private fun fin(v: Float, d: Float) = if (v.isNaN() || v.isInfinite()) d else v

    companion object {
        /** 音高算法取值归一：只认 "fcpe" / "astraf0"，其余（含旧数据、null）按 "rmvpe" */
        fun f0Of(v: String?): String = when (v) { "fcpe" -> "fcpe"; "astraf0" -> "astraf0"; else -> "rmvpe" }
        fun f0Label(v: String?): String = when (f0Of(v)) { "fcpe" -> "FCPE"; "astraf0" -> "AstraF0"; else -> "RMVPE" }
    }
}

object VoiceCfg {
    const val KEY_PREFIX = "vcfg:"
    const val KEY_ACTIVE = "vcfg_active"
    /**
     * 总开关（2.1.4-alpha.5 草稿）：主配置 prefs "micmask" 里的布尔键，默认 false（升级用户也是关）。
     * 关：回到音色独立配置之前——所有音色共用全局 ai_* 一套；切换音色不读写每音色配置、不提示；不显示「已配置」；
     * 导出不附带配置；导入包带的配置本机没有时存下但不应用（本机已有就保留本机、不问）。已存的每音色配置保留不删
     * （删音色时仍一并删它的配置）。开：行为同 alpha.3/alpha.4。
     */
    const val KEY_ENABLED = "voice_cfg_enabled"
    const val ENABLED_DEFAULT = false
    /** 出厂值 */
    val FACTORY = VoiceTune()

    fun key(voice: String) = KEY_PREFIX + voice
    /** prefs 键 → 音色 id；不是音色配置键返回 null */
    fun voiceOfKey(k: String): String? = if (k.startsWith(KEY_PREFIX) && k.length > KEY_PREFIX.length) k.substring(KEY_PREFIX.length) else null

    // ---------------------------------------------------------------- 编解码
    fun encode(t: VoiceTune): String = buildString {
        append('{')
        append("\"v\":1,")
        append("\"semis\":").append(num(t.semis)).append(',')
        append("\"formant\":").append(num(t.formant)).append(',')
        append("\"formantAlgo\":").append(t.formantAlgo).append(',')
        append("\"index\":").append(num(t.index)).append(',')
        append("\"protect\":").append(num(t.protect)).append(',')
        append("\"rms\":").append(num(t.rms)).append(',')
        append("\"gain\":").append(num(t.gain)).append(',')
        append("\"f0\":").append(str(t.f0)).append(',')
        append("\"phaseLock\":").append(t.phaseLock)
        append('}')
    }

    /** 解码一个配置对象（JSON 文本）；缺的字段取 [base]，坏数据返回 null */
    fun decode(s: String?, base: VoiceTune = FACTORY): VoiceTune? {
        if (s.isNullOrBlank()) return null
        val m = runCatching { Json.parse(s) }.getOrNull() as? Map<*, *> ?: return null
        return fromMap(m, base)
    }

    /** 合并：缺的字段取 base（部分字段的旧数据 / 新版本加了字段时用） */
    fun fromMap(m: Map<*, *>, base: VoiceTune = FACTORY): VoiceTune {
        fun f(k: String, d: Float) = (m[k] as? Number)?.toFloat() ?: d
        return VoiceTune(
            semis = f("semis", base.semis), formant = f("formant", base.formant),
            formantAlgo = (m["formantAlgo"] as? Number)?.toInt() ?: base.formantAlgo,
            index = f("index", base.index), protect = f("protect", base.protect), rms = f("rms", base.rms), gain = f("gain", base.gain),
            f0 = (m["f0"] as? String) ?: base.f0, phaseLock = (m["phaseLock"] as? Boolean) ?: base.phaseLock,
        ).sane()
    }

    /** 音色导出包说明文件（micmask-voice.json）里的 config 字段；没有或坏了返回 null。旧版导出包没有该字段 */
    fun configFromManifest(manifest: String): VoiceTune? {
        val m = runCatching { Json.parse(manifest) }.getOrNull() as? Map<*, *> ?: return null
        val c = m["config"] as? Map<*, *> ?: return null
        return fromMap(c)
    }

    // ---------------------------------------------------------------- 切换 / 恢复默认 / 清除
    class Switch(
        /** 切换后的全部音色配置 */
        val store: Map<String, VoiceTune>,
        /** 要写回全局并套到引擎的值 */
        val apply: VoiceTune,
        /** true = 目标音色有单独配置并已加载；false = 沿用上一个音色的值（并已存为目标音色的配置） */
        val loaded: Boolean,
    )

    /**
     * 从 [from]（当前全局值 [cur] 属于它；null = 没有 / 已被删除，不存回）切到 [to]：
     * 先把 cur 存回 from；to 有配置就加载，否则复制 cur 存为 to 的配置。
     */
    fun switch(store: Map<String, VoiceTune>, from: String?, cur: VoiceTune, to: String): Switch {
        val s = LinkedHashMap(store)
        if (from != null && from != to) s[from] = cur
        val b = s[to]
        if (from == to) { s[to] = cur; return Switch(s, cur, b != null) }
        return if (b != null) Switch(s, b, true) else { s[to] = cur; Switch(s, cur, false) }
    }

    /** 变调按引擎分开（feat/meanvc2 P3）：RVC 音色最后一次的音高偏移 */
    const val KEY_SEMIS_RVC = "ai_semis_rvc"
    /** 声纹音色（MeanVC2）最后一次的音高偏移：MeanVC2 已映射到目标音域，默认 0 */
    const val KEY_SEMIS_MV2 = "ai_semis_mv2"
    fun semisKey(mv2: Boolean) = if (mv2) KEY_SEMIS_MV2 else KEY_SEMIS_RVC

    /** 跨引擎切换时要做的变调读写：把当前值 [save] 存到 [saveKey]，全局改成 [restore] */
    data class SemisSwitch(val saveKey: String, val save: Float, val restore: Float)

    /**
     * 切换音色时的变调规则：同引擎 → null（不动）；目标音色有自己的独立配置并已加载 → null（以配置为准）；
     * 否则存当前值到来源引擎的键，恢复目标引擎上次的值（没记录：声纹 0，RVC 0）。[stored] 读 prefs（没有返回 null）。
     */
    fun semisSwitch(fromMv2: Boolean, toMv2: Boolean, targetCfgLoaded: Boolean, cur: Float, stored: (String) -> Float?): SemisSwitch? {
        if (fromMv2 == toMv2 || targetCfgLoaded) return null
        val r = stored(semisKey(toMv2))?.takeIf { !it.isNaN() && !it.isInfinite() }?.coerceIn(-24f, 24f) ?: 0f
        return SemisSwitch(semisKey(fromMv2), cur, r)
    }

    /** 恢复默认后的当前音色参数：共振峰+算法、检索、保护、响度、相位锁定、音高算法回出厂值；音高与增益不动 */
    fun reset(cur: VoiceTune): VoiceTune = FACTORY.copy(semis = cur.semis, gain = cur.gain)

    /**
     * 高级页「恢复默认」：当前音色 [voice] 的参数按 [reset] 回出厂值并存回它，其他音色不动；
     * [clearAll] = 同时清除所有音色的单独配置：清空后当前音色立即以同样的恢复默认值（[reset]，音高与增益不动）重新建立单独配置，
     * 「已配置」标签只留当前音色；没有当前音色（[voice] = null）时全部清空。返回 (新配置表, 要写回全局的值)
     */
    fun resetStore(store: Map<String, VoiceTune>, voice: String?, cur: VoiceTune, clearAll: Boolean): Pair<Map<String, VoiceTune>, VoiceTune> {
        val t = reset(cur)
        if (clearAll) return (if (voice != null) mapOf(voice to t) else emptyMap()) to t
        val s = LinkedHashMap(store)
        if (voice != null) s[voice] = t
        return s to t
    }

    // ---------------------------------------------------------------- 总开关（关时一律不读写每音色配置）
    /** 切换音色：关 → null（全局值不动、配置表不读不写、不提示）；开 → 同 [switch] */
    fun switchIf(enabled: Boolean, store: Map<String, VoiceTune>, from: String?, cur: VoiceTune, to: String): Switch? =
        if (enabled) switch(store, from, cur, to) else null

    /** 改了某项音色参数后要同步写回的音色（null = 不写）：关 → 不写；开 → 当前音色已有配置才写 */
    fun touchTarget(enabled: Boolean, active: String?, has: (String) -> Boolean): String? =
        if (enabled && active != null && has(active)) active else null

    /** 导出时附带的配置：关 → 不附带 */
    fun exportCfg(enabled: Boolean, cfg: VoiceTune?): VoiceTune? = if (enabled) cfg else null

    /** 导入包的配置要不要立即套到全局（导入的是正在用的音色）：关 → 不套，只存 */
    fun importApplies(enabled: Boolean, vid: String, active: String?): Boolean = enabled && vid == active

    /** 恢复默认：关 → 只把全局音色参数按 [reset] 回出厂值，配置表原样（不清除、不存回）；开 → 同 [resetStore] */
    fun resetIf(enabled: Boolean, store: Map<String, VoiceTune>, voice: String?, cur: VoiceTune, clearAll: Boolean): Pair<Map<String, VoiceTune>, VoiceTune> =
        if (enabled) resetStore(store, voice, cur, clearAll) else store to reset(cur)

    /** 打开总开关后要做的事 */
    class Enable(
        /** 打开后的配置表（当前音色没有配置时补上一份 = 当前全局值） */
        val store: Map<String, VoiceTune>,
        /** 要写回全局的值；null = 全局不变（当前音色没有配置，以当前全局值为准） */
        val apply: VoiceTune?,
        /** 新的 vcfg_active（全局值属于哪个音色）；null = 没有当前音色 */
        val active: String?,
        /** true = 加载了当前音色已存的配置 */
        val loaded: Boolean,
    )

    /**
     * 打开总开关：当前音色 [voice] 有配置 → 加载它；没有 → 以当前全局值 [cur] 为准并存为它的配置。
     * 关着期间全局值不属于任何音色，所以这里不会把 cur 存回别的音色
     */
    fun enable(store: Map<String, VoiceTune>, voice: String?, cur: VoiceTune): Enable {
        if (voice == null) return Enable(store, null, null, false)
        val b = store[voice]
        return if (b != null) Enable(store, b, voice, true) else Enable(store + (voice to cur), null, voice, false)
    }

    /** 删除音色时去掉它的配置 */
    fun remove(store: Map<String, VoiceTune>, voice: String): Map<String, VoiceTune> = store - voice

    /** 导入包带配置时：本机没有该音色配置 → 直接存；有且不同 → 需要问用户覆盖还是保留；相同 → 不用问 */
    /** KEEP = 总开关关着、本机已有不同配置：保留本机，不问 */
    enum class Import { SAVE, ASK, SAME, KEEP }
    fun importAction(local: VoiceTune?, incoming: VoiceTune, enabled: Boolean = true): Import = when {
        local == null -> Import.SAVE
        local == incoming.sane() -> Import.SAME
        enabled -> Import.ASK
        else -> Import.KEEP
    }

    // ---------------------------------------------------------------- 工具
    private fun num(f: Float): String = if (f.isNaN() || f.isInfinite()) "0" else f.toString()
    private fun str(s: String): String = buildString {
        append('"')
        for (c in s) when (c) {
            '"' -> append("\\\""); '\\' -> append("\\\\"); '\n' -> append("\\n"); '\r' -> append("\\r"); '\t' -> append("\\t")
            else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
        }
        append('"')
    }

    /** 最小 JSON 解析（对象 → Map、数组 → List、数字 → Double、true/false/null、字符串）；只用来读配置与导出包说明文件 */
    internal object Json {
        fun parse(s: String): Any? { val p = P(s); p.ws(); val v = p.value(); p.ws(); require(p.i == s.length) { "trailing" }; return v }
        private class P(val s: String) {
            var i = 0
            fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
            fun value(): Any? {
                ws(); require(i < s.length) { "eof" }
                return when (s[i]) {
                    '{' -> obj(); '[' -> arr(); '"' -> string()
                    't' -> lit("true", true); 'f' -> lit("false", false); 'n' -> lit("null", null)
                    else -> number()
                }
            }
            fun lit(w: String, v: Any?): Any? { require(s.startsWith(w, i)) { "bad literal" }; i += w.length; return v }
            fun obj(): Map<String, Any?> {
                val m = LinkedHashMap<String, Any?>(); i++; ws()
                if (s[i] == '}') { i++; return m }
                while (true) {
                    ws(); require(s[i] == '"') { "key" }; val k = string(); ws(); require(s[i] == ':') { ":" }; i++
                    m[k] = value(); ws()
                    when (s[i]) { ',' -> i++; '}' -> { i++; return m }; else -> throw IllegalArgumentException("obj") }
                }
            }
            fun arr(): List<Any?> {
                val l = ArrayList<Any?>(); i++; ws()
                if (s[i] == ']') { i++; return l }
                while (true) {
                    l += value(); ws()
                    when (s[i]) { ',' -> i++; ']' -> { i++; return l }; else -> throw IllegalArgumentException("arr") }
                }
            }
            fun string(): String {
                val b = StringBuilder(); i++
                while (true) {
                    val c = s[i++]
                    when (c) {
                        '"' -> return b.toString()
                        '\\' -> when (val e = s[i++]) {
                            'n' -> b.append('\n'); 't' -> b.append('\t'); 'r' -> b.append('\r'); 'b' -> b.append('\b'); 'f' -> b.append('\u000c')
                            'u' -> { b.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                            else -> b.append(e)
                        }
                        else -> b.append(c)
                    }
                }
            }
            fun number(): Double {
                val st = i
                while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
                require(i > st) { "value" }
                return s.substring(st, i).toDouble()
            }
        }
    }
}
