package com.taocrypt.micmask.mtkprobe

import kotlin.math.abs
import kotlin.math.sqrt

internal data class Difference(val outside: Int, val total: Int, val maxAbs: Double, val rms: Double)

internal fun requireAccurateRuns(outside: IntArray) {
    require(outside.isNotEmpty())
    val failed = outside.count { it != 0 }
    check(failed == 0) { "逐元素误差超过 atol=1e-4、rtol=1e-3，超差轮数 $failed/${outside.size}" }
}

/** The checked fixture supplies a fixed fp32 reference; compare every element, including near zero. */
internal fun difference(actual: FloatArray, expected: FloatArray): Difference {
    require(actual.isNotEmpty() && actual.size == expected.size) { "输出元素数不匹配" }
    var outside = 0
    var maximum = 0.0
    var squares = 0.0
    for (i in actual.indices) {
        require(actual[i].isFinite() && expected[i].isFinite()) { "输出存在非有限值，位置 $i" }
        val delta = abs(actual[i].toDouble() - expected[i])
        if (delta > 1e-4 + 1e-3 * abs(expected[i].toDouble())) outside++
        maximum = maxOf(maximum, delta)
        squares += delta * delta
    }
    return Difference(outside, actual.size, maximum, sqrt(squares / actual.size))
}
