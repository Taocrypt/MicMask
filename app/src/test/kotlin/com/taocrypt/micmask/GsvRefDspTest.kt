package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * GSV 建音色前处理与上游对拍（夹具由 /workspace/work/gsvref/fixtures.py 生成：
 * 上游 GPT_SoVITS/module/mel_processing.spectrogram_torch 与 eres2net/kaldi.fbank）。
 */
class GsvRefDspTest {
    private fun f32(name: String): FloatArray {
        val b = javaClass.getResourceAsStream("/gsvref/$name")!!.use { it.readBytes() }
        val fb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(fb.remaining()).also { fb.get(it) }
    }

    @Test fun spectrogramMatchesUpstream() {
        val x = f32("spec_in.f32")
        val want = f32("spec_out.f32")
        val t = GsvRefDsp.frames(x.size)
        assertEquals(15, t)
        val got = GsvRefDsp.spectrogram(x)
        assertEquals(want.size, got.size)
        var maxRel = 0.0
        for (i in want.indices) {
            val d = Math.abs(got[i] - want[i]).toDouble() / (Math.abs(want[i]) + 1e-2)
            if (d > maxRel) maxRel = d
        }
        assertTrue("最大相对误差 $maxRel", maxRel < 1e-3)
    }

    @Test fun fbankNoCmnMatchesKaldi() {
        val x = f32("fbank_in.f32")
        val want = f32("fbank_out.f32")
        val got = SpeakerFbank.compute(x, cmn = false)
        assertEquals(want.size, got.size)
        var maxAbs = 0.0
        for (i in want.indices) maxAbs = maxOf(maxAbs, Math.abs(got[i] - want[i]).toDouble())
        assertTrue("最大绝对误差 $maxAbs", maxAbs < 2e-3)
    }

    @Test fun trimAndNormalize() {
        val sr = 16000
        val x = FloatArray(sr * 4)
        // 1 s 静音 + 2 s 小声正弦 + 1 s 静音
        for (i in sr until sr * 3) x[i] = (0.01 * Math.sin(2 * Math.PI * 220 * i / sr)).toFloat()
        val t = GsvRefDsp.trim(x, sr)
        val sec = t.size.toFloat() / sr
        assertTrue("裁后 $sec 秒", sec in 2.0f..2.4f)
        val n = GsvRefDsp.normalize(t, sr)
        val peak = n.maxOf { Math.abs(it) }
        assertTrue("峰值 $peak", peak in 0.1f..0.95f)
    }
}
