package com.taocrypt.micmask

import com.taocrypt.micmask.inject.CapLog
import com.taocrypt.micmask.inject.MediaAction
import com.taocrypt.micmask.inject.MediaCaps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 抓取播放的播放模式能力判断（ph-1049 实测动作值：波点 0x3fb7、酷狗概念版 0x334，都没声明设循环 / 设随机，回读 0 / 0） */
class PlayCapTest {
    @Test fun noCapabilityFromLog() {
        // 波点 / 酷狗概念版：没声明 SET_REPEAT_MODE / SET_SHUFFLE_MODE，回读是 androidx 默认 0 / 0，没有自定义动作 = 不支持
        assertEquals(PlayCap.NONE, PlayCap.kind(0x3fb7L, emptyList(), 0, 0))
        assertEquals(PlayCap.NONE, PlayCap.kind(0x334L, emptyList(), 0, 0))
        assertEquals(PlayCap.NONE, PlayCap.kind(0L, emptyList(), -1, -1))
    }

    @Test fun standard() {
        assertEquals(PlayCap.STD, PlayCap.kind(0x334L or PlayCap.A_SET_REPEAT, emptyList(), 0, 0))
        assertEquals(PlayCap.STD, PlayCap.kind(PlayCap.A_SET_SHUFFLE, emptyList(), -1, -1))
        assertEquals(PlayCap.STD, PlayCap.kind(PlayCap.A_SET_SHUFFLE_OLD, emptyList(), 0, 0))
        // 没声明但回读到非 0：播放器在维护会话里的模式
        assertEquals(PlayCap.STD, PlayCap.kind(0x334L, emptyList(), 2, 0))
        assertEquals(PlayCap.STD, PlayCap.kind(0x334L, emptyList(), 0, 1))
        // 发过没响应：不再按标准方式
        assertEquals(PlayCap.NONE, PlayCap.kind(PlayCap.A_SET_REPEAT, emptyList(), 0, 0, deaf = true))
        // 只声明循环：切换跳过随机
        assertFalse(PlayCap.stdShuffle(PlayCap.A_SET_REPEAT, 0))
        assertTrue(PlayCap.stdShuffle(PlayCap.A_SET_REPEAT or PlayCap.A_SET_SHUFFLE, 0))
        assertTrue(PlayCap.stdShuffle(PlayCap.A_SET_REPEAT, 1))
        assertTrue(PlayCap.stdShuffle(0L, 2))
    }

    @Test fun customAction() {
        val like = MediaAction("com.x.ACTION_LIKE", "收藏")
        val mode = MediaAction("com.x.ACTION_PLAY_MODE", "列表循环")
        val lyric = MediaAction("desk_lyric", "桌面歌词")
        assertEquals(PlayCap.CUSTOM, PlayCap.kind(0x334L, listOf(like, mode), 0, 0))
        assertEquals(mode, PlayCap.modeAction(listOf(like, lyric, mode)))
        assertNull(PlayCap.modeAction(listOf(like, lyric)))
        assertEquals(PlayCap.NONE, PlayCap.kind(0x334L, listOf(like, lyric), 0, 0))
        assertEquals(MediaAction("repeat", ""), PlayCap.modeAction(listOf(MediaAction("repeat", ""))))
        // 声明了标准方式的优先走标准
        assertEquals(PlayCap.STD, PlayCap.kind(PlayCap.A_SET_REPEAT, listOf(mode), 0, 0))
        // 标准方式不响应后，有自定义模式动作的改走自定义
        assertEquals(PlayCap.CUSTOM, PlayCap.kind(PlayCap.A_SET_REPEAT, listOf(mode), 0, 0, deaf = true))
    }

    @Test fun labels() {
        assertEquals(PlayMode.ONE, PlayCap.modeFromLabel("单曲循环"))
        assertEquals(PlayMode.LIST, PlayCap.modeFromLabel("列表循环"))
        assertEquals(PlayMode.SHUFFLE, PlayCap.modeFromLabel("随机播放"))
        assertEquals(PlayMode.SEQ, PlayCap.modeFromLabel("顺序播放"))
        assertEquals(PlayMode.ONE, PlayCap.modeFromLabel("Repeat one"))
        assertEquals(PlayMode.SHUFFLE, PlayCap.modeFromLabel("Shuffle"))
        assertEquals(PlayMode.UNKNOWN, PlayCap.modeFromLabel("播放模式"))
        assertEquals("单曲循环", PlayMode.label(PlayMode.ONE))
    }

    @Test fun capsLine() {
        val s = MediaCaps.describe("cn.wenyu.bodian", 0x3fb7L, emptyList(), -1, -1, 0, 0)
        assertTrue(s, s.contains("动作 0x3fb7"))
        assertTrue(s, s.contains("切队列项"))
        assertTrue(s, s.contains("没声明 设循环、设随机"))
        assertTrue(s, s.contains("自定义动作 0 个：无"))
        assertTrue(s, s.contains("队列 null（播放器没设置队列）"))
        assertTrue(s, s.contains("循环回读 0、随机回读 0"))
        val k = MediaCaps.describe("com.kugou.android.lite", 0x334L or PlayCap.A_SET_REPEAT, listOf("a.MODE" to "单曲循环"), 3, 7, 1, 0)
        assertTrue(k, k.contains("设循环") && k.contains("没声明 设随机") && !k.contains("没声明 设循环"))
        assertTrue(k, k.contains("a.MODE「单曲循环」"))
        assertTrue(k, k.contains("3 项（当前 id 7）"))
        assertTrue(MediaCaps.describe("p", 0, emptyList(), 0, -1, -1, -1).contains("0 项（空队列）"))
        // 签名不含当前 id；队列只分 null / 空 / 非空
        assertEquals(MediaCaps.sig(1, emptyList(), 3, 0, 0), MediaCaps.sig(1, emptyList(), 9, 0, 0))
        assertFalse(MediaCaps.sig(1, emptyList(), -1, 0, 0) == MediaCaps.sig(1, emptyList(), 0, 0, 0))
    }

    @Test fun capLogLimit() {
        val l = CapLog(perPkgMs = 20_000, perMin = 3)
        assertTrue(l.allow("a", "s1", 1000))
        assertFalse(l.allow("a", "s1", 50_000))      // 没变
        assertFalse(l.allow("a", "s2", 10_000))      // 变了但同包名未满 20 s
        assertTrue(l.allow("a", "s2", 30_000))
        assertTrue(l.allow("b", "x", 30_001))
        assertFalse(l.allow("c", "x", 30_002))       // 这一分钟已 3 行
        assertTrue(l.allow("c", "x", 61_001))        // 下一分钟
        val r = CapLog(perMin = 2)
        assertTrue(r.rate(0)); assertTrue(r.rate(1)); assertFalse(r.rate(2)); assertTrue(r.rate(60_000))
    }
}
