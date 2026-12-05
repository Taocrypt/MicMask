package com.taocrypt.micmask

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.os.IBinder
import com.taocrypt.micmask.OrtLoad.closeOwned
import java.io.Closeable
import java.io.File
import org.json.JSONObject
import kotlin.math.sqrt

internal object HubertHybridPolicy {
    // Reuse the repository's HuBERT match criterion. Dynamic int8 encoders amplify tiny frontend differences.
    fun similarity(reference: FloatArray, candidate: FloatArray, width: Int): Double {
        if (width <= 0 || reference.isEmpty() || reference.size != candidate.size || reference.size % width != 0) return Double.NaN
        var total = 0.0
        for (offset in reference.indices step width) {
            var cross = 0.0
            var aa = 0.0
            var bb = 0.0
            for (j in offset until offset + width) {
                val a = reference[j].toDouble()
                val b = candidate[j].toDouble()
                if (!a.isFinite() || !b.isFinite()) return Double.NaN
                cross += a * b; aa += a * a; bb += b * b
            }
            total += if (aa == 0.0 && bb == 0.0) 1.0 else cross / sqrt(aa * bb + 1e-30)
        }
        return total / (reference.size / width)
    }

    fun timeMajor(front: FloatArray): FloatArray {
        require(front.size == HubertNpu.FRAMES * HubertNpu.WIDTH && front.all(Float::isFinite))
        return FloatArray(front.size) { i -> front[i % HubertNpu.WIDTH * HubertNpu.FRAMES + i / HubertNpu.WIDTH] }
    }

    fun nameFor(dimension: Int): String? = when (dimension) {
        256 -> "feat9"
        768 -> "feat"
        else -> null
    }

    fun faster(cpuP95: Long, candidateP95: Long) = cpuP95 > 0 && candidateP95 in 1..(cpuP95 * 9 / 10)
}

/** Called only by the live feature worker. The original full graph remains resident for fallback. */
internal class HubertHybrid(private val peer: IBinder, private val env: OrtEnvironment, private val tail: OrtSession, private val outputs: Set<String>) : Closeable {
    fun supports(dimension: Int) = HubertHybridPolicy.nameFor(dimension) in outputs

    fun run(wave: FloatArray, dimension: Int): FloatArray {
        val output = checkNotNull(HubertHybridPolicy.nameFor(dimension))
        check(output in outputs)
        val boundary = HubertHybridPolicy.timeMajor(HubertNpu.request(peer, HubertNpu.INFER, wave))
        return OnnxTensor.createTensor(env, RvcFeatureInput.fill(boundary), longArrayOf(1, HubertNpu.FRAMES.toLong(), HubertNpu.WIDTH.toLong())).use { input ->
            tail.run(mapOf(tail.inputNames.single() to input), setOf(output)).use { result ->
                (result.get(0) as OnnxTensor).floatBuffer.takeCopiedFloats().also {
                    check(it.size == HubertNpu.FRAMES * dimension && it.all(Float::isFinite)) { "Invalid hybrid HuBERT features" }
                }
            }
        }
    }

    override fun close() = tail.closeOwned()

    companion object {
        fun open(peer: IBinder, env: OrtEnvironment, source: File, encoder: File, spec: File, dimension: Int, opts: () -> OrtSession.SessionOptions): HubertHybrid {
            val meta = JSONObject(spec.readText())
            check(QnnPack.sha256(source) == meta.getString("sourceSha256") && QnnPack.sha256(encoder) == meta.getString("encoderSha256")) {
                "Hybrid assets do not match the active HuBERT weights"
            }
            val list = meta.getJSONArray("validatedOutputs")
            val outputs = (0 until list.length()).map(list::getString).toSet()
            check(HubertHybridPolicy.nameFor(dimension) in outputs) { "HuBERT v${if (dimension == 256) 1 else 2} did not pass offline validation" }
            HubertNpu.request(peer, HubertNpu.PREPARE)
            val session = OrtLoad.create(env, encoder.absolutePath, opts)
            return try {
                check(session.inputNames.single() == meta.getString("boundary") && session.outputNames.containsAll(outputs))
                HubertHybrid(peer, env, session, outputs)
            } catch (t: Throwable) {
                session.closeOwned()
                throw t
            }
        }
    }
}
