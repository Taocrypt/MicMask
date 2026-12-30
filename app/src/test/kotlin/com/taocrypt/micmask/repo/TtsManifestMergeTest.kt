package com.taocrypt.micmask.repo

import org.junit.Assert.assertEquals
import org.junit.Test

/** 2026-12-31：清单 "tts2" 里的 vits_int8.onnx 顶替 "tts" 的 vits.onnx（旧版 App 只读 "tts"） */
class TtsManifestMergeTest {
    private fun f(p: String, size: Long = 1) = ModelRepo.RTts(p, "tts/$p", "", size)

    @Test fun int8ReplacesFp32() {
        val base = listOf(f("bert.onnx"), f("vits.onnx", 169), f("ref/ref_joy.refbin"))
        val out = ModelRepo.mergeTts(base, listOf(f("vits_int8.onnx", 146) to "vits.onnx"))
        assertEquals(listOf("bert.onnx", "ref/ref_joy.refbin", "vits_int8.onnx"), out.map { it.path })
        assertEquals(1L + 1 + 146, out.sumOf { it.size })
    }

    @Test fun noTts2KeepsAll() {
        val base = listOf(f("bert.onnx"), f("vits.onnx"))
        assertEquals(base, ModelRepo.mergeTts(base, emptyList()))
    }

    @Test fun samePathOverridesWithoutReplaces() {
        val out = ModelRepo.mergeTts(listOf(f("bert.onnx", 1)), listOf(f("bert.onnx", 2) to ""))
        assertEquals(listOf(2L), out.map { it.size })
    }
}
