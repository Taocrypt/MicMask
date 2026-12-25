package com.taocrypt.micmask

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import com.taocrypt.micmask.ResultTracks.Kind as K
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 阶段 B12：结果区四条输出的分类、试听切换波形，以及波形从 WavePeaks 缓存读（不整文件解码） */
class ResultTracksTest {

    @Test fun kindBySuffix() {
        assertEquals(K.MIX, ResultTracks.kind("song_micmask_1_mix.wav"))
        assertEquals(K.VOCAL, ResultTracks.kind("song_micmask_1_vocal.wav"))
        assertEquals(K.VOCAL_ORIG, ResultTracks.kind("song_micmask_1_vocal_orig.wav"))   // 不能被当成 _vocal
        assertEquals(K.INST, ResultTracks.kind("song_micmask_1_inst.m4a"))
        assertEquals(K.MAIN, ResultTracks.kind("song_micmask_1.wav"))
        assertEquals(K.MAIN, ResultTracks.kind("vocal_orig_song.wav"))                    // 只看结尾
    }

    /** 阶段 B13（用户 12-23 16:15）：历史结果列表按文件名后缀标类型，_vocal_orig 先于 _vocal */
    @Test fun historyTags() {
        val names = mapOf(
            "心照_micmask_20261223_155300_mix.wav" to K.MIX,
            "心照_micmask_20261223_155300_vocal.wav" to K.VOCAL,
            "心照_micmask_20261223_155300_vocal_orig.wav" to K.VOCAL_ORIG,
            "心照_micmask_20261223_155300_inst.wav" to K.INST,
            "心照_micmask_20261223_155300.wav" to K.MAIN,             // 普通变声（没分离）：历史列表里不加标签
            "my_vocal_orig_take_micmask_1.wav" to K.MAIN,             // 后缀只看结尾
            "a_VOCAL_ORIG.wav" to K.MAIN,                              // 区分大小写（App 写的都是小写）
        )
        for ((n, k) in names) assertEquals(n, k, ResultTracks.kind(n))
        assertEquals(K.VOCAL_ORIG, ResultTracks.kind(File("/m/x_vocal_orig.m4a").name))
    }

    @Test fun listenSwitchesShownTrack() {
        val mix = File("/x/a_mix.wav"); val v = File("/x/a_vocal.wav"); val o = File("/x/a_vocal_orig.wav"); val i = File("/x/a_inst.wav")
        val extras = listOf(v, o, i)
        assertSame(mix, ResultTracks.shown(mix, extras, null))
        for (f in extras + mix) assertEquals(f, ResultTracks.shown(mix, extras, f))       // 点哪条的「试听」就画哪条
        assertSame(mix, ResultTracks.shown(mix, extras, File("/x/old_inst.wav")))          // 换了一次结果：旧的选中回到主结果
        assertSame(mix, ResultTracks.shown(mix, emptyList(), o))
    }

    private fun wav16(f: File, samples: ShortArray, ch: Int = 1) {
        val data = samples.size * 2
        val b = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()); b.putInt(36 + data); b.put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()); b.putInt(16); b.putShort(1); b.putShort(ch.toShort()); b.putInt(44100); b.putInt(44100 * 2 * ch)
        b.putShort((2 * ch).toShort()); b.putShort(16); b.put("data".toByteArray()); b.putInt(data)
        for (s in samples) b.putShort(s)
        f.writeBytes(b.array())
    }

    @Test fun peaksFromCacheWithoutDecoding() {
        val f = File.createTempFile("b12_vocal_orig", ".wav")
        try {
            f.writeBytes(ByteArray(100) { 7 })            // 不是 wav：真去解码只会得到 null
            assertNull(WavePeaks.compute(f, WavePeaks.BINS))
            val p = FloatArray(WavePeaks.BINS) { it / 159f }
            WavePeaks.put(f, p)                             // 写结果时（saveWavStream）放进缓存
            assertSame(p, WavePeaks.get(f))
            assertSame(p, WavePeaks.load(f))                // 切过去时直接取缓存
        } finally { f.delete() }
    }

    @Test fun streamingAccMatchesCompute() {
        val n = 44100
        val s = ShortArray(n) { ((Math.sin(it * 0.01) * (it % 5000)) ).toInt().toShort() }
        val f = File.createTempFile("b12_inst", ".wav")
        try {
            wav16(f, s)
            val acc = WavePeaks.Acc(n.toLong(), WavePeaks.BINS)
            for (x in s) acc.add(x / 32768f)
            val c = WavePeaks.compute(f, WavePeaks.BINS)
            assertNotNull(c)
            assertArrayEquals(c, acc.result(), 1e-6f)       // 写的时候顺手算的和回读文件算的一样
            // 缓存没有时 load 会扫一次文件并放进缓存，之后同一文件直接命中
            val l1 = WavePeaks.load(f)!!
            assertSame(l1, WavePeaks.load(f))
        } finally { f.delete() }
    }
}
