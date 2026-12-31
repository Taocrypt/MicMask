package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-12-31：m5/hashes.json 的 parts（CNB 4 MiB 分片）→ 每个文件的来源列表 */
class M5RepoSourcesTest {
    private val hu = "https://cnb.cool/taocrypt/MicMask/-/git/raw/main/m5/hashes.json"
    private val want = (M5AssetStore.MODELS + M5AssetStore.LEGAL + M5AssetStore.CLONE).associateBy { it.file }
    private fun spec(n: String) = want.getValue(n.substringAfterLast('/'))
    private fun e(n: String, url: String, parts: List<String> = emptyList(), size: Long = spec(n).size, sha: String = spec(n).sha256) =
        M5AssetStore.RepoEntry(n, url, sha, size, parts)

    @Test fun relativeSingleUrl() {
        val m = M5AssetStore.repoSources(hu, listOf(e("manifest.json", "manifest.json")), want)
        assertEquals(listOf(listOf("https://cnb.cool/taocrypt/MicMask/-/git/raw/main/m5/manifest.json")), m["manifest.json"])
    }

    @Test fun partsResolvedAgainstSite() {
        val p = listOf("/taocrypt/MicMask/-/lfs/aa?name=m5__backbone.onnx.p00", "/taocrypt/MicMask/-/lfs/bb?name=m5__backbone.onnx.p01")
        val m = M5AssetStore.repoSources(hu, listOf(e("backbone.onnx", p[0], parts = p)), want)
        assertEquals(listOf(listOf("https://cnb.cool/taocrypt/MicMask/-/lfs/aa?name=m5__backbone.onnx.p00",
            "https://cnb.cool/taocrypt/MicMask/-/lfs/bb?name=m5__backbone.onnx.p01")), m["backbone.onnx"])
    }

    @Test fun absoluteUrlKeptAndPathPrefixStripped() {
        val m = M5AssetStore.repoSources(hu, listOf(e("m5/NOTICE", "https://example.com/NOTICE")), want)
        assertEquals(listOf(listOf("https://example.com/NOTICE")), m["NOTICE"])
    }

    @Test fun mismatchedOrUnknownDropped() {
        val m = M5AssetStore.repoSources(hu, listOf(
            e("backbone.onnx", "a", size = 1),
            e("depth_frame.onnx", "b", sha = "0".repeat(64)),
            M5AssetStore.RepoEntry("evil.so", "c", "0".repeat(64), 1),
            e("tokenizer.bin", ""),
        ), want)
        assertTrue(m.isEmpty())
    }

    @Test fun shaCaseInsensitive() {
        val m = M5AssetStore.repoSources(hu, listOf(e("LICENSE", "LICENSE", sha = spec("LICENSE").sha256.uppercase())), want)
        assertEquals(1, m["LICENSE"]?.size)
    }

    @Test fun mergeKeepsRepoOrderAndDedups() {
        val a = mapOf("backbone.onnx" to listOf(listOf("https://a/p0", "https://a/p1")))
        val b = mapOf("backbone.onnx" to listOf(listOf("https://b/backbone.onnx"), listOf("https://a/p0", "https://a/p1")),
            "LICENSE" to listOf(listOf("https://b/LICENSE")))
        val m = M5AssetStore.mergeSources(listOf(a, b))
        assertEquals(listOf(listOf("https://a/p0", "https://a/p1"), listOf("https://b/backbone.onnx")), m["backbone.onnx"])
        assertEquals(listOf(listOf("https://b/LICENSE")), m["LICENSE"])
    }
}
