package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Test

/** test4：人声分离模型下载来源顺序——已启用仓库在前，高质量档最后才试上游 GitHub；没有仓库时两档都不下载（不直连 GitHub） */
class VocalSepSourcesTest {
    private val cnb = "https://cnb.cool/x/models.json"
    private val ms = "https://modelscope.ai/models/x/resolve/master/models.json"

    @Test fun hqReposFirstGithubLast() {
        assertEquals(listOf(cnb, ms, VocalSepSources.GITHUB), VocalSepSources.order(listOf(cnb, ms), hq = true))
    }

    @Test fun hqNoRepoNoGithub() {
        assertEquals(emptyList<String>(), VocalSepSources.order(emptyList(), hq = true))
    }

    @Test fun stdOnlyRepos() {
        assertEquals(listOf(ms, cnb), VocalSepSources.order(listOf(ms, cnb), hq = false))
        assertEquals(emptyList<String>(), VocalSepSources.order(emptyList(), hq = false))
    }
}
