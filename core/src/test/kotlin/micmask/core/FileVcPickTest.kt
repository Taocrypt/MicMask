package micmask.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import micmask.core.FileVcPick as P

/** 阶段 B13（用户 12-23 16:23）：「跟随当前音色」在当前音色不属于这一类时不再偷偷换成列表第一个 */
class FileVcPickTest {
    private val rvc = listOf("atri48", "yueyue")
    private val mv2 = listOf("mv2a", "mv2b")

    @Test fun followCurrentOnlyWhenSameKind() {
        // RVC 引擎：当前音色是声纹音色 → 未选择
        assertNull(P.voice(null, "mv2a", rvc))
        assertEquals(P.Missing.NOT_SELECTED, P.missing(null, "mv2a", rvc))
        // 声纹音色引擎：当前音色是 RVC → 未选择
        assertNull(P.voice(null, "atri48", mv2))
        assertEquals(P.Missing.NOT_SELECTED, P.missing(null, "atri48", mv2))
        // 没有当前音色也算未选择
        assertEquals(P.Missing.NOT_SELECTED, P.missing(null, null, rvc))
        // 当前音色属于这一类：照旧跟随
        assertEquals("yueyue", P.voice(null, "yueyue", rvc)); assertNull(P.missing(null, "yueyue", rvc))
        assertEquals("mv2b", P.voice(null, "mv2b", mv2))
    }

    @Test fun explicitSelectionAndEmpty() {
        assertEquals("yueyue", P.voice("yueyue", "mv2a", rvc)); assertNull(P.missing("yueyue", "mv2a", rvc))   // 单独选了就用它
        assertNull(P.voice("deleted", "mv2a", rvc))                                                             // 选的被删、当前又不是这一类
        assertEquals(P.Missing.NOT_SELECTED, P.missing("deleted", "mv2a", rvc))
        // 这一类一个都没有：保留「先下载 / 提取」的提示
        assertEquals(P.Missing.NONE_OF_KIND, P.missing(null, "atri48", emptyList()))
        assertEquals(P.Missing.NONE_OF_KIND, P.missing(null, null, emptyList()))
    }

    /** 阶段 B15：SVC 没选模型 / 选中的已不在 → NOT_SELECTED；一个模型都没有 → NONE_OF_KIND */
    @Test fun svcMissing() {
        val ms = listOf("Tim_Cook", "yueyue")
        assertNull(P.svcMissing("Tim_Cook", ms))
        assertEquals(P.Missing.NOT_SELECTED, P.svcMissing(null, ms))
        assertEquals(P.Missing.NOT_SELECTED, P.svcMissing("deleted", ms))
        assertEquals(P.Missing.NONE_OF_KIND, P.svcMissing(null, emptyList()))
        assertEquals(P.Missing.NONE_OF_KIND, P.svcMissing("deleted", emptyList()))
    }
}

/** 12-31：文件变声的基础模型前置检查（SVC 导入后、开始变声前），AstraF0 时不要 RMVPE，声纹音色都不要 */
class FileVcBaseMissingTest {
    private val H = P.Base.HUBERT
    private val R = P.Base.RMVPE

    @Test fun svcRmvpeNeedsBoth() {
        assertEquals(listOf(H, R), P.baseMissing(P.SVC, "rmvpe", hasHubert = false, hasRmvpe = false))
        assertEquals(listOf(R), P.baseMissing(P.SVC, "rmvpe", hasHubert = true, hasRmvpe = false))
        assertEquals(listOf(H), P.baseMissing(P.SVC, "rmvpe", hasHubert = false, hasRmvpe = true))
        assertEquals(emptyList<P.Base>(), P.baseMissing(P.SVC, "rmvpe", hasHubert = true, hasRmvpe = true))
    }

    @Test fun astraF0SkipsRmvpe() {
        assertEquals(emptyList<P.Base>(), P.baseMissing(P.SVC, "astraf0", hasHubert = true, hasRmvpe = false))
        assertEquals(listOf(H), P.baseMissing(P.SVC, "astraf0", hasHubert = false, hasRmvpe = false))
        assertEquals(emptyList<P.Base>(), P.baseMissing(P.RVC, "astraf0", hasHubert = true, hasRmvpe = false))
    }

    @Test fun rvcSameRule() {
        assertEquals(listOf(H, R), P.baseMissing(P.RVC, "rmvpe", hasHubert = false, hasRmvpe = false))
        assertEquals(listOf(R), P.baseMissing(P.RVC, "rmvpe", hasHubert = true, hasRmvpe = false))
    }

    @Test fun voiceprintNeverMissing() {
        assertEquals(emptyList<P.Base>(), P.baseMissing(P.VOICEPRINT, "rmvpe", hasHubert = false, hasRmvpe = false))
        assertEquals(emptyList<P.Base>(), P.baseMissing("bogus", "rmvpe", hasHubert = false, hasRmvpe = false))
    }
}
