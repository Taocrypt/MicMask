package com.taocrypt.micmask

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import micmask.core.matchingInteriorFrames
import kotlin.math.PI

/** Feature graphs run synchronously, one at a time on each calling thread, including during model probes. */
internal object RvcFeatureInput {
    private val local = ThreadLocal<FloatBuffer>()

    fun fill(samples: FloatArray): FloatBuffer {
        val buffer = local.get()?.takeIf { it.capacity() >= samples.size }
            ?: ByteBuffer.allocateDirect(Math.multiplyExact(samples.size, Float.SIZE_BYTES))
                .order(ByteOrder.nativeOrder()).asFloatBuffer().also { local.set(it) }
        buffer.clear()
        buffer.put(samples)
        buffer.flip()
        return buffer
    }
}

/** ORT getFloatBuffer() returns a detached copy. Reuse its array only when it spans the entire result. */
internal fun FloatBuffer.takeCopiedFloats(): FloatArray {
    if (hasArray() && arrayOffset() == 0 && position() == 0 && remaining() == array().size) return array()
    return FloatArray(remaining()).also { get(it) }
}

/** Nearest-neighbour 2x, then the same trailing-window alignment and channel padding as the synth input. */
internal fun packHubertPhone(flat: FloatArray, channels: Int, frames: Int, width: Int,
                             retrieved: Array<FloatArray>? = null): FloatArray {
    require(channels > 0 && flat.isNotEmpty() && flat.size % channels == 0)
    val rows = flat.size / channels
    require(retrieved == null || retrieved.size == rows)
    val phone = FloatArray(frames * width)
    val start = maxOf(0, 2 * rows - frames)
    for (i in 0 until frames) {
        val row = minOf((start + i) / 2, rows - 1)
        if (retrieved == null) {
            System.arraycopy(flat, row * channels, phone, i * width, minOf(channels, width))
        } else {
            val mixed = retrieved[row]
            System.arraycopy(mixed, 0, phone, i * width, minOf(mixed.size, width))
        }
    }
    return phone
}

/** The 48 kHz input window advances by a fraction of its length; FIR edge samples must be recomputed. */
internal class LiveDecimator {
    private val kernel: FloatArray = run {
        val half = 48
        val fc = 1.0 / 3 * 0.95
        val beta = 8.0
        fun i0(x: Double): Double {
            var sum = 1.0
            var term = 1.0
            for (k in 1..40) { term *= (x / (2 * k)) * (x / (2 * k)); sum += term }
            return sum
        }
        val weights = DoubleArray(2 * half + 1) { j ->
            val n = (j - half).toDouble()
            val sinc = if (n == 0.0) 1.0 else kotlin.math.sin(PI * fc * n) / (PI * fc * n)
            val r = n / half
            fc * sinc * i0(beta * kotlin.math.sqrt(maxOf(0.0, 1 - r * r))) / i0(beta)
        }
        val sum = weights.sum()
        FloatArray(weights.size) { (weights[it] / sum).toFloat() }
    }
    private var previousInput = FloatArray(0)
    private var previousOutput = FloatArray(0)

    /** A zero advance performs an independent full window (e.g. isolated calibration on another thread). */
    fun process(x: FloatArray, advance: Int = 0): FloatArray {
        val half = kernel.size / 2
        val shared = if (advance > 0) matchingInteriorFrames(previousInput, x, advance, 3, half, half) else IntRange.EMPTY
        val y = FloatArray(x.size / 3)
        if (!shared.isEmpty()) {
            val shift = advance / 3
            previousOutput.copyInto(y, shared.first, shared.first + shift, shared.last + shift + 1)
        }
        for (i in y.indices) {
            if (i in shared) continue
            val center = i * 3
            var acc = 0f
            val first = maxOf(0, center - half)
            val last = minOf(x.size - 1, center + half)
            for (j in first..last) acc += x[j] * kernel[j - center + half]
            y[i] = acc
        }
        if (advance > 0) {
            if (previousInput.size != x.size) previousInput = FloatArray(x.size)
            x.copyInto(previousInput)
            previousOutput = y
        }
        return y
    }
}
