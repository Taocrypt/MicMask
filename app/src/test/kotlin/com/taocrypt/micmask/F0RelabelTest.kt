package com.taocrypt.micmask

import org.junit.Assert.assertEquals
import org.junit.Test

/** 音高热切换后档位说明改写（12-28 用户反馈：切换后一直显示「音高 AstraF0」） */
class F0RelabelTest {
    private val astra = "高级档：每步 250ms · 特征 35ms · 合成 66ms · 初筛估算负载 26% · 音高 AstraF0 · NPU 声码器 · HuBERT 骁龙 NPU 23ms"

    @Test fun toRmvpeDropsLabelAndUpdatesLoad() {
        assertEquals("高级档：每步 250ms · 特征 85ms · 合成 66ms · 初筛估算负载 34% · NPU 声码器 · HuBERT 骁龙 NPU 23ms",
            LiveRvc.relabelF0(astra, LiveRvc.F0_RMVPE, 85, 250, false))
    }

    @Test fun toFcpeReplacesLabel() {
        assertEquals("高级档：每步 250ms · 特征 48ms · 合成 66ms · 初筛估算负载 26% · 音高 FCPE · NPU 声码器 · HuBERT 骁龙 NPU 23ms",
            LiveRvc.relabelF0(astra, LiveRvc.F0_FCPE, 48, 250, false))
    }

    @Test fun fromRmvpeInsertsAfterSerial() {
        val r = "标准档：每步 300ms · 特征 80ms · 合成 120ms · 初筛估算负载 67% · 串行 · 声码器准备中"
        assertEquals("标准档：每步 300ms · 特征 30ms · 合成 120ms · 初筛估算负载 50% · 串行 · 音高 AstraF0 · 声码器准备中",
            LiveRvc.relabelF0(r, LiveRvc.F0_ASTRA, 30, 300, true))
    }

    @Test fun unknownFeatKeepsNumbers() {
        assertEquals(astra.replace(" · 音高 AstraF0", ""), LiveRvc.relabelF0(astra, LiveRvc.F0_RMVPE, 0, 250, false))
        assertEquals("省电档(自动)：每步 500ms", LiveRvc.relabelF0("省电档(自动)：每步 500ms", LiveRvc.F0_ASTRA, 20, 500, false))
    }
}
