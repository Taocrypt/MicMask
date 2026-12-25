package com.taocrypt.micmask.ui2

import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 阶段 B8：文件变声输入 / 结果的试听进度条，从 Slider 改成可拖动的波形条。
 * App 里现成的只有文件页输入卡片的波形缩略图（WaveThumb：160 根峰值柱，主题色），画的是波形不是频谱，所以沿用它的样式：
 * 同样的峰值柱，已播部分主题色、未播部分主题色半透明，再画一条播放位置竖线。
 * 点击或拖动跳转；拖动时不跟随播放进度刷新，松手后跳到新位置（没在播就从那里开始播）；下方显示已播 / 总长。
 * 峰值包络（[peaks]）由调用方在后台线程算好：输入用解码时顺带算的，结果文件用 [rememberWavPeaks]（流式读 wav、按 [WAVE_BINS] 列取峰值，按文件缓存）。
 */
@Composable
internal fun WaveSeekBar(clip: ClipPlayer, key: String, src: Uri, totalMs: Int, peaks: FloatArray?, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val playing = clip.isPlaying(key)
    var drag by remember(key, src) { mutableStateOf<Float?>(null) }   // 拖动中的位置（0..1）
    var pos by remember(key, src) { mutableStateOf(0) }
    LaunchedEffect(playing, key, src) {
        if (!playing) { if (drag == null) pos = 0; return@LaunchedEffect }
        while (true) {
            if (drag == null) pos = clip.positionMs()
            kotlinx.coroutines.delay(100)
        }
    }
    val dur = (if (playing) clip.durationMs() else 0).takeIf { it > 0 } ?: totalMs.coerceAtLeast(0)
    val top = dur.coerceAtLeast(1)
    val frac = (drag ?: (pos.toFloat() / top)).coerceIn(0f, 1f)
    val durNow by rememberUpdatedState(top)
    fun seek(f: Float) {
        val t = (f.coerceIn(0f, 1f) * durNow).roundToInt()
        pos = t; drag = null
        if (clip.isPlaying(key)) clip.seekTo(t) else clip.play(ctx, key, src, t)
    }
    val on = MiuixTheme.colorScheme.primary
    val off = on.copy(alpha = 0.3f)
    val bars = peaks?.takeIf { it.isNotEmpty() }
    Column(modifier) {
        Canvas(Modifier.fillMaxWidth().height(44.dp)
            .pointerInput(src, key) { detectTapGestures { o -> seek(o.x / size.width) } }
            .pointerInput(src, key) {
                detectHorizontalDragGestures(
                    onDragStart = { o -> drag = (o.x / size.width).coerceIn(0f, 1f) },
                    onDragEnd = { drag?.let { seek(it) } },
                    onDragCancel = { drag = null },
                ) { ch, dx -> ch.consume(); drag = ((drag ?: 0f) + dx / size.width).coerceIn(0f, 1f) }
            }) {
            val mid = size.height / 2
            val px = frac * size.width
            if (bars == null) {
                // 包络还没算好：画一条细线
                drawRect(off, Offset(0f, mid - 1.5f), Size(size.width, 3f))
                drawRect(on, Offset(0f, mid - 1.5f), Size(px, 3f))
            } else {
                val n = bars.size; val bw = size.width / n
                for (i in 0 until n) {
                    val h = maxOf(2f, bars[i] * size.height * 0.95f)
                    val x = i * bw
                    drawRect(if (x + bw / 2 <= px) on else off, Offset(x + bw * 0.15f, mid - h / 2), Size(bw * 0.7f, h))
                }
            }
            drawRect(on, Offset((px - 1.5f).coerceIn(0f, size.width - 3f), 0f), Size(3f, size.height))
        }
        Row(Modifier.fillMaxWidth().padding(top = 2.dp)) {
            Text(fmtClock((frac * top).roundToInt()), fontSize = 12.sp, color = Dim)
            Spacer(Modifier.weight(1f))
            Text(fmtClock(dur), fontSize = 12.sp, color = Dim)
        }
    }
}

/** 波形条的列数（和输入卡片原来的缩略图一样 160 根） */
internal const val WAVE_BINS = com.taocrypt.micmask.WavePeaks.BINS

/** wav 文件的峰值包络（[com.taocrypt.micmask.WavePeaks]：写结果时已算好的直接取；没有才后台扫文件）；算好前为 null */
@Composable
internal fun rememberWavPeaks(f: File): FloatArray? {
    val k = com.taocrypt.micmask.WavePeaks.key(f)
    return produceState(com.taocrypt.micmask.WavePeaks.get(f), k) {
        if (value != null) return@produceState
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.taocrypt.micmask.WavePeaks.load(f) }
    }.value
}

/** 流式读 wav 的峰值包络（同 [com.taocrypt.micmask.WavePeaks.compute]） */
internal fun wavPeaks(f: File, bins: Int): FloatArray? = com.taocrypt.micmask.WavePeaks.compute(f, bins)
