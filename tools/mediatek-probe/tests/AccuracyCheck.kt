package com.taocrypt.micmask.mtkprobe

fun main() {
    check(difference(floatArrayOf(0f, 10.001f), floatArrayOf(0f, 10f)).outside == 0)
    val d = difference(floatArrayOf(0.00011f, -8f), floatArrayOf(0f, -10f))
    check(d.outside == 2 && d.total == 2 && d.maxAbs == 2.0 && d.rms in 1.41..1.42)
    for (bad in listOf(FloatArray(0), floatArrayOf(Float.NaN), floatArrayOf(Float.POSITIVE_INFINITY), FloatArray(2))) {
        check(runCatching { difference(bad, floatArrayOf(1f)) }.isFailure)
    }
    requireAccurateRuns(intArrayOf(0, 0, 0))
    for (outside in listOf(intArrayOf(1, 0, 0), intArrayOf(0, 1, 0), intArrayOf(0, 0, 2), intArrayOf())) {
        check(runCatching { requireAccurateRuns(outside) }.isFailure)
    }
    println("LiteRT probe numerical gate: finite values, absolute/relative tolerance, near-zero and shape checks passed")
}
