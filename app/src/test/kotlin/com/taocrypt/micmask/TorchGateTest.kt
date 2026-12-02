package com.taocrypt.micmask

import micmask.core.BenchmarkSpeech
import kotlin.math.abs

class TorchGateTest {
    @org.junit.Test fun verifiesTorchGate() {
        val pcm = BenchmarkSpeech.read48k()
        val x = FloatArray(16_448) { pcm[it + 13_000] / 32768f }
        val silent = FloatArray(26_400)
        val gate = TorchGate()
        val first = gate.process(x, 2048)
        val copy = first.copyOf()
        check(first.all { it.isFinite() } && first.any { abs(it) > .001f })
        check(gate.process(silent).all { it == 0f })
        gate.process(x, 2048)
        check(first.contentEquals(copy))
        gate.reset()
        check(first.contentEquals(gate.process(x, 2048)))

        // A 0-strength mask reconstructs the original samples including the reflected boundaries.
        val identity = TorchGate(prop = 0f)
        val inplace = TorchGate()
        val reference = TorchGate()
        for (n in listOf(0, 1, 1024, 1025, 14048, 16448, 16800, 26400, 16_448)) {
            val data = FloatArray(n) { pcm[50_000 + it] / 32768f }
            if (n > 0) { data[0] = 1f; data[n - 1] = -1f }
            val actual = identity.process(data, 2048)
            check(actual !== data && actual.size == n)
            check(data.indices.all { abs(data[it] - actual[it]) < 1e-6f })
            val expected = reference.process(data, 2048)
            check(inplace.process(data, 2048, data) === data && data.contentEquals(expected))
        }
        println("TorchGate: finite speech, silence, retained ownership, reset, length changes, boundaries and bit-exact in-place output passed")
    }
}
