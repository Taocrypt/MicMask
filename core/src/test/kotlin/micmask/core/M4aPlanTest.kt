package micmask.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 阶段 B13（用户 12-23 16:20：导出的 M4A 放不了）：导出 M4A 里不依赖 MediaCodec 的部分 */
class M4aPlanTest {
    private fun wav(f: File, rate: Int, ch: Int, frames: Int, extraChunk: Boolean = false) {
        val data = frames * ch * 2
        val extra = if (extraChunk) 8 + 10 else 0
        val b = ByteBuffer.allocate(44 + extra + data).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()); b.putInt(36 + extra + data); b.put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()); b.putInt(16); b.putShort(1); b.putShort(ch.toShort()); b.putInt(rate); b.putInt(rate * 2 * ch)
        b.putShort((2 * ch).toShort()); b.putShort(16)
        if (extraChunk) { b.put("LIST".toByteArray()); b.putInt(10); b.put(ByteArray(10)) }
        b.put("data".toByteArray()); b.putInt(data)
        f.writeBytes(b.array())
    }

    @Test fun keepRateAndChannels() {
        // 文件变声的输出：_mix / _inst / _vocal_orig 44.1 kHz 立体声，_vocal 44.1 kHz 单声道，RVC 48 kHz 单声道，SVC 多为 44.1 kHz
        assertEquals(44100, M4aPlan.outRate(44100)); assertEquals(48000, M4aPlan.outRate(48000))
        assertEquals(48000, M4aPlan.outRate(40000))   // RVC 40k 模型：AAC 不支持，重采样
        assertEquals(32000, M4aPlan.outRate(32000))
        assertEquals(2, M4aPlan.outChannels(2)); assertEquals(1, M4aPlan.outChannels(1)); assertEquals(2, M4aPlan.outChannels(6))
        assertEquals(128_000, M4aPlan.bitRate(2))
    }

    @Test fun timestampsBySampleCount() {
        // 每块 1024 帧，时间戳按累计帧数算、严格递增，最后一帧落在时长上
        val rate = 44100; var fed = 0L; var last = -1L
        repeat(431) { val p = M4aPlan.ptsUs(fed, rate); assertTrue(p > last); last = p; fed += 1024 }
        assertEquals(10_000_000L, M4aPlan.ptsUs(441_000L, 44100))
        assertEquals(1_000_000L, M4aPlan.ptsUs(48_000L, 48000))
        // 长音频不溢出（10 分钟 48 kHz）
        assertEquals(600_000_000L, M4aPlan.ptsUs(28_800_000L, 48000))
        // 输入缓冲区按声道算帧数
        assertEquals(4096, M4aPlan.framesPerBuffer(16384, 2)); assertEquals(8192, M4aPlan.framesPerBuffer(16384, 1))
    }

    @Test fun headerAndDuration() {
        val f = File.createTempFile("m4aplan", ".wav")
        try {
            wav(f, 44100, 2, 44100 * 3, extraChunk = true)
            val h = M4aPlan.header(f)
            assertEquals(44100, h.rate); assertEquals(2, h.channels); assertTrue(h.pcm16)
            assertEquals(44100L * 3, h.frames); assertEquals(3000L, h.durationMs)
            assertEquals(44L + 18, h.dataOffset)
        } finally { f.delete() }
        // 导出后时长核对：AAC 前后多 ~20–50 ms 正常；差一倍（B12 立体声按单声道算会这样）或读不出算失败
        assertTrue(M4aPlan.durationOk(226_827, 226_850))
        assertTrue(M4aPlan.durationOk(2_000, 2_250))
        assertFalse(M4aPlan.durationOk(226_827, 113_413))
        assertFalse(M4aPlan.durationOk(5_000, -1))
        assertFalse(M4aPlan.durationOk(5_000, 0))
    }
}
