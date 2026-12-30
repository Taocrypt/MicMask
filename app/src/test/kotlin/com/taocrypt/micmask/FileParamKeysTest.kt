package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 阶段 B7：文件页「恢复默认参数」要覆盖页面上能调的每一项参数。
 * 扫 FilePage.kt 里所有 vm.setXxx / vm.selectXxx 调用：要么在 [FileParamKeys.SETTERS] 登记了 key，要么在 [FileParamKeys.NOT_PARAMS]；
 * 再核对 MainViewModel 里每个 setter 写的就是登记的 key，resetFileParams 按 [FileParamKeys.KEYS] 清、按 fileParamsFromPrefs 重读。
 */
class FileParamKeysTest {
    private fun src(rel: String): String =
        listOf(File(rel), File("app", rel)).firstOrNull { it.isFile }?.readText() ?: error("找不到 $rel（工作目录 ${File(".").absolutePath}）")

    private val page by lazy { src("src/main/kotlin/com/taocrypt/micmask/ui2/FilePage.kt") }
    private val vm by lazy { src("src/main/kotlin/com/taocrypt/micmask/MainViewModel.kt") }

    /** MainViewModel 里 fun name(...) 的函数体（到下一个同缩进的 fun 为止） */
    private fun body(name: String): String {
        val i = vm.indexOf("    fun $name(")
        assertTrue("MainViewModel 里没有 fun $name", i >= 0)
        val j = Regex("\\n    (private |internal )?fun ").find(vm, i + 10)?.range?.first ?: vm.length
        return vm.substring(i, j)
    }

    @Test fun everySetterOnPageIsRegistered() {
        val called = Regex("vm\\.((set|select)[A-Za-z0-9]+)\\(").findAll(page).map { it.groupValues[1] }.toSortedSet()
        assertTrue("FilePage 里应能扫到 setter", called.size >= 10)
        val missing = called.filter { it !in FileParamKeys.SETTERS && it !in FileParamKeys.NOT_PARAMS }
        assertEquals("FilePage 上这些 setter 没在 FileParamKeys 登记（是参数就加进 SETTERS，否则加进 NOT_PARAMS）", emptyList<String>(), missing)
        // 登记了但页面上已经没有的，也提醒删掉
        val stale = FileParamKeys.SETTERS.keys.filter { it !in called }
        assertEquals("FileParamKeys.SETTERS 里这些 setter 页面上已经不用", emptyList<String>(), stale)
    }

    @Test fun setterWritesRegisteredKey() {
        val consts = mapOf(
            FileVcModels.PREF_FP32 to "FileVcModels.PREF_FP32", FileVcModels.PREF_NPU_F0 to "FileVcModels.PREF_NPU_F0", FileVcModels.PREF_F0 to "FileVcModels.PREF_F0", FileVcModels.PREF_NPU_SEP to "FileVcModels.PREF_NPU_SEP",
            SvcModels.PREF_SPK to "SvcModels.PREF_SPK", SvcModels.PREF_NOISE to "SvcModels.PREF_NOISE", SvcModels.PREF_MIX to "SvcModels.PREF_MIX",
            SvcModels.PREF_MIX_MODE to "SvcModels.PREF_MIX_MODE", SvcModels.PREF_NPU to "SvcModels.PREF_NPU", SvcModels.PREF_THREADS to "SvcModels.PREF_THREADS",
            MainViewModel.PREF_SEP to "PREF_SEP", MainViewModel.PREF_SEP_KEEP to "PREF_SEP_KEEP",
            MainViewModel.PREF_SEP_VOL_V to "PREF_SEP_VOL_V", MainViewModel.PREF_SEP_VOL_A to "PREF_SEP_VOL_A",
            VocalSepTier.PREF to "VocalSepTier.PREF")
        for ((setter, key) in FileParamKeys.SETTERS) {
            val b = body(setter)
            val ref = consts[key]
            assertTrue("$setter 应写 key $key", b.contains("\"$key\"") || (ref != null && b.contains(ref)))
        }
    }

    @Test fun resetClearsAllKeysAndKeepsSelections() {
        val r = body("resetFileParams")
        assertTrue("resetFileParams 应按 FileParamKeys.KEYS 清", r.contains("FileParamKeys.KEYS.forEach"))
        assertTrue("resetFileParams 应按 fileParamsFromPrefs 重读默认值", r.contains("fileParamsFromPrefs("))
        val read = vm.substring(vm.indexOf("private fun fileParamsFromPrefs("), vm.indexOf("fun resetFileParams("))
        val stateFields = listOf("pitchShift", "useIndex", "indexRate", "protect", "threads", "fileMaxSec", "fileOverlap", "fileFp32", "fileNpuF0", "fileF0",
            "fileSvcSpk", "fileSvcNoise", "fileSvcMix", "fileSvcMixMode", "fileSvcNpu", "fileSvcThreads",
            "fileSep", "fileSepKeep", "fileSepVolV", "fileSepVolA", "fileSepNpu", "fileSepHq")
        assertEquals(FileParamKeys.SETTERS.size, stateFields.size)
        for (f in stateFields) assertTrue("fileParamsFromPrefs 应重读 $f", Regex("\\b$f = ").containsMatchIn(read))
        for (k in FileParamKeys.KEEP) assertTrue("恢复默认不应清 $k", k !in FileParamKeys.KEYS)
        for (f in listOf("fileEngine", "fileRvcSel", "fileMv2Sel", "fileSvcSel")) assertTrue("恢复默认不应改 $f", !Regex("\\b$f = ").containsMatchIn(read))
    }

    /** 阶段 B14（用户 12-23 17:06）：「音高用 NPU」默认关；启动、恢复默认、UiState 初值共用一个默认值；存过的保持原值 */
    @Test fun npuF0DefaultsOffAndKeepsSaved() {
        assertEquals(false, FileVcModels.NPU_F0_DEFAULT)
        assertTrue(FileVcModels.PREF_NPU_F0 in FileParamKeys.KEYS)
        val read = vm.substring(vm.indexOf("private fun fileParamsFromPrefs("), vm.indexOf("fun resetFileParams("))
        assertTrue("fileParamsFromPrefs 应按 NPU_F0_DEFAULT 读", read.contains("fileNpuF0 = prefs.getBoolean(FileVcModels.PREF_NPU_F0, FileVcModels.NPU_F0_DEFAULT)"))
        assertTrue("UiState 初值应是 NPU_F0_DEFAULT", vm.contains("val fileNpuF0: Boolean = FileVcModels.NPU_F0_DEFAULT"))
        // 存过的不动：除了开关的 setter，只有「骁龙 NPU 组件不在时改成关」（syncNpuNoPack，用户 12-23 17:11）会写这个 key，没有升级时统一改成新默认这种
        val writes = Regex("put(Boolean|String|Int)\\(FileVcModels\\.PREF_NPU_F0").findAll(vm).count()
        assertEquals("只有 setFileNpuF0 和 syncNpuNoPack 写 PREF_NPU_F0", 2, writes)
        assertTrue(body("setFileNpuF0").contains("putBoolean(FileVcModels.PREF_NPU_F0, v)"))
        assertTrue(body("syncNpuNoPack").contains("putBoolean(FileVcModels.PREF_NPU_F0, false)"))
        assertTrue("其它源码不应写 PREF_NPU_F0", !vm.contains("remove(FileVcModels.PREF_NPU_F0)"))
    }

    /** 音高算法（RMVPE / AstraF0）：默认 RMVPE，恢复默认回 RMVPE */
    @Test fun f0DefaultsRmvpe() {
        assertEquals("rmvpe", FileVcModels.F0_DEFAULT)
        assertTrue(FileVcModels.PREF_F0 in FileParamKeys.KEYS)
        assertEquals("astraf0", FileVcModels.f0Of("astraf0")); assertEquals("rmvpe", FileVcModels.f0Of("fcpe")); assertEquals("rmvpe", FileVcModels.f0Of(null))
        assertTrue(vm.contains("val fileF0: String = FileVcModels.F0_DEFAULT"))
    }

    @Test fun includesTheOnesUsersHit() {
        // 12-22 真机：噪声比例 1.00、聚类 / 检索占比 0.57 恢复默认后不变
        for (k in listOf(SvcModels.PREF_NOISE, SvcModels.PREF_MIX, SvcModels.PREF_MIX_MODE, SvcModels.PREF_NPU, SvcModels.PREF_SPK, "pitch"))
            assertTrue("$k 应在恢复默认里", k in FileParamKeys.KEYS)
    }
}
