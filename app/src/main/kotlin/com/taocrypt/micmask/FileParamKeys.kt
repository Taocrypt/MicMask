package com.taocrypt.micmask

/**
 * 文件变声页「参数」卡片（含高级参数）里每一项能调的参数：界面调用的 MainViewModel setter → 存的 SharedPreferences key。
 * 「恢复默认参数」按 [KEYS] 逐个删掉再重读默认值（阶段 B7：以前只清了一部分，SVC 噪声比例、聚类 / 检索占比等不生效）。
 * 新加参数时在这里登记；单测 FileParamKeysTest 扫 FilePage.kt 里的 vm.setXxx 调用，没登记（也不在 [NOT_PARAMS]）就失败。
 */
internal object FileParamKeys {
    val SETTERS: Map<String, String> = linkedMapOf(
        "setPitch" to "pitch",
        "setUseIndex" to "useIndex",
        "setIndexRate" to "indexRate",
        "setProtect" to "protect",
        "setThreads" to "threads",
        "setFileMaxSec" to "file_max_sec",
        "setFileOverlap" to "file_overlap",
        "setFileFp32" to FileVcModels.PREF_FP32,
        "setFileNpuF0" to FileVcModels.PREF_NPU_F0,
        "setFileF0" to FileVcModels.PREF_F0,
        "setFileSepNpu" to FileVcModels.PREF_NPU_SEP,
        "setSvcSpk" to SvcModels.PREF_SPK,
        "setSvcNoise" to SvcModels.PREF_NOISE,
        "setSvcMix" to SvcModels.PREF_MIX,
        "setSvcMixMode" to SvcModels.PREF_MIX_MODE,
        "setSvcNpu" to SvcModels.PREF_NPU,
        "setSvcThreads" to SvcModels.PREF_THREADS,
        "setFileSep" to MainViewModel.PREF_SEP,
        "setFileSepKeep" to MainViewModel.PREF_SEP_KEEP,
        "setFileSepVolV" to MainViewModel.PREF_SEP_VOL_V,
        "setFileSepVolA" to MainViewModel.PREF_SEP_VOL_A,
        "setFileSepQuality" to VocalSepTier.PREF,
    )

    /** 文件页上不算「参数」的 setter：引擎、所选音色 / 模型，恢复默认不动 */
    val NOT_PARAMS = setOf("setFileEngine", "selectFileVoice", "selectSvc")

    /** 恢复默认不碰的 key（引擎选择、选中的 RVC 音色 / 声纹音色 / SVC 模型） */
    val KEEP = setOf(micmask.core.FileVcPick.PREF_ENGINE, micmask.core.FileVcPick.PREF_RVC_VOICE, micmask.core.FileVcPick.PREF_MV2_VOICE, SvcModels.PREF_SEL)

    val KEYS: Set<String> = SETTERS.values.toSet()
}
