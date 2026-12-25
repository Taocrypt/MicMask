package com.taocrypt.micmask

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.CancellationException

/** Only the synthesis owner calls prepare/run/close. Cancellation never closes a running native call. */
internal class RvcPolyphaseSession(private val env: OrtEnvironment, private val report: (String) -> Unit,
    private val create: (ByteArray, OrtSession.SessionOptions) -> OrtSession = { bytes, options -> env.createSession(bytes, options) },
    private val production: ((OrtSession, Inputs, (OrtSession.Result) -> FloatArray) -> FloatArray)? = null,
    private val productionOriginal: ((OrtSession, Inputs) -> FloatArray)? = null,
    private val createFormal: ((ByteArray, OrtSession.SessionOptions) -> OrtSession)? = null) : AutoCloseable {
    interface Diagnostics {
        val validationVersion: String
        val frames: Int
        val outputSamples: Int
        val capture: ByteArray
        val randomNames: List<String>
        fun replay(shapes: Map<String, LongArray>): Pair<ByteArray, ByteArray>
    }
    private class Owned(val session: OrtSession, val options: OrtSession.SessionOptions, val closed: () -> Unit) : AutoCloseable {
        var watch: RvcPolyphaseWatch? = null
        var samples = RvcPolyphasePolicy.SAMPLES
        override fun close() { try { session.close() } finally { try { options.close() } finally { closed() } } }
    }
    data class Inputs(val phone: FloatArray, val pitch: LongArray, val pitchf: FloatArray)
    private data class Capture(val audio: FloatArray, val values: Map<String, FloatArray>, val shapes: Map<String, LongArray>)
    var closeFailures = 0; private set
    private val owned = RvcPolyphaseOwner<Owned> { closeFailures++; report("close_failed:${it.javaClass.simpleName}") }
    private var opened = 0
    private var closed = 0
    val resourceCounts get() = opened to closed
    /** Internal debug observer only; no arrays or model data leave the owner. */
    var trace: ((String) -> Unit)? = null
    @Volatile var status = "original:off"; private set
    fun cancel() { owned.cancel() }
    private fun state(reason: String) { status = reason; report(reason) }

    private fun open(bytes: ByteArray, options: () -> OrtSession.SessionOptions, formal: Boolean = false): Owned {
        val o = options()
        try {
            val session = if (formal && createFormal != null) createFormal.invoke(bytes, o) else create(bytes, o)
            opened++
            return Owned(session, o) { closed++ }
        } catch (t: Throwable) { try { o.close() } catch (closing: Throwable) { t.addSuppressed(closing) }; throw t }
    }

    /** Values are copied while their native Result is alive. Never flatten an unchecked audio tensor. */
    private fun audio(result: OrtSession.Result, samples: Int): FloatArray {
        val tensor = result.get("audio").orElseThrow { IllegalStateException("missing_audio") } as? OnnxTensor
            ?: error("audio_not_tensor")
        val info = tensor.info as TensorInfo
        val data = tensor.floatBuffer
        RvcPolyphasePolicy.audio(info.shape, info.type == OnnxJavaType.FLOAT, data.remaining(), samples) {
            val scan = data.asReadOnlyBuffer(); var finite = true
            while (scan.hasRemaining()) if (!scan.get().isFinite()) finite = false
            finite
        }
        return FloatArray(data.remaining()).also { data.get(it) }
    }

    private inline fun <T> run(session: OrtSession, input: Inputs, noise: Map<String, FloatArray> = emptyMap(),
                               shapes: Map<String, LongArray> = emptyMap(), read: (OrtSession.Result) -> T): T {
        val tensors = linkedMapOf<String, OnnxTensor>()
        try {
            require(input.phone.size % 100 == 0 && input.pitch.size == 100 && input.pitchf.size == 100)
            tensors["phone"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(input.phone), longArrayOf(1, 100, (input.phone.size / 100).toLong()))
            tensors["pitch"] = OnnxTensor.createTensor(env, LongBuffer.wrap(input.pitch), longArrayOf(1, 100))
            tensors["pitchf"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(input.pitchf), longArrayOf(1, 100))
            for ((name, values) in noise) tensors[name] = OnnxTensor.createTensor(env, FloatBuffer.wrap(values), checkNotNull(shapes[name]))
            return session.run(tensors).use(read)
        } finally { tensors.values.forEach { it.close() } }
    }

    private fun formalAudio(session: OrtSession, input: Inputs, samples: Int): FloatArray =
        production?.invoke(session, input) { audio(it, samples) } ?: run(session, input) { audio(it, samples) }

    @Synchronized fun prepare(source: OrtSession, formal: ByteArray, diagnostics: Diagnostics,
                             width: Int, options: () -> OrtSession.SessionOptions, valid: () -> Boolean,
                             checkpoint: () -> Unit) {
        closeActive(); val generation = owned.ticket
        fun alive() {
            checkpoint()
            if (owned.ticket != generation || !valid() || Thread.currentThread().isInterrupted) throw CancellationException("polyphase_stale")
        }
        var candidate: Owned? = null
        try {
            alive(); state("original:qualifying")
            val samples = diagnostics.outputSamples
            require(diagnostics.frames in setOf(35, 55) && samples == diagnostics.frames * 480) { "diagnostic_frame_contract" }
            report("validation=${diagnostics.validationVersion} official_checker=false runtime=pending")
            val random = java.util.Random(29)
            val inputs = listOf(
                Inputs(FloatArray(100 * width), LongArray(100) { 1 }, FloatArray(100)),
                Inputs(FloatArray(100 * width) { random.nextFloat() - .5f }, LongArray(100) { 100 }, FloatArray(100) { 180f })
            )
            val captures = open(diagnostics.capture, options).use { cap -> inputs.map { input ->
                alive()
                run(cap.session, input) { result ->
                    val a = audio(result, samples); val values = linkedMapOf<String, FloatArray>(); val shapes = linkedMapOf<String, LongArray>()
                    for (name in diagnostics.randomNames) {
                        val tensor = result.get(name).orElseThrow { IllegalStateException("missing_random") } as OnnxTensor
                        val info = tensor.info as TensorInfo; val b = tensor.floatBuffer
                        require(info.type == OnnxJavaType.FLOAT && info.shape.all { it > 0 } && b.remaining() in 1..4_000_000) { "random_shape" }
                        val count = info.shape.fold(1L) { n, d -> Math.multiplyExact(n, d) }
                        require(count == b.remaining().toLong()) { "random_length" }
                        values[name] = FloatArray(b.remaining()).also { b.get(it); require(it.all(Float::isFinite)) { "random_nonfinite" } }
                        shapes[name] = info.shape.copyOf()
                    }
                    Capture(a, values, shapes)
                }
            } }
            require(captures[0].shapes.keys == captures[1].shapes.keys && captures[0].shapes.all { (k, v) -> v.contentEquals(captures[1].shapes[k]) }) { "random_shape_changed" }
            alive()
            val (sourceReplay, candidateReplay) = diagnostics.replay(captures[0].shapes)
            open(sourceReplay, options).use { replay -> inputs.forEachIndexed { i, input ->
                alive(); val c = captures[i]
                val y = run(replay.session, input, c.values, c.shapes) { audio(it, samples) }
                require(rawEqual(y, c.audio)) { mismatch("capture_replay", y, c.audio) }
            } }
            open(candidateReplay, options).use { replay -> inputs.forEachIndexed { i, input ->
                alive(); val c = captures[i]
                val y = run(replay.session, input, c.values, c.shapes) { audio(it, samples) }
                require(rawEqual(y, c.audio)) { mismatch("candidate_numeric", y, c.audio) }
            } }
            report("numeric_pass cases=2 comparison=rawbits random_producers=${diagnostics.randomNames.size}")
            alive(); candidate = open(formal, options, formal = true)
            candidate.samples = samples
            val selected = candidate.session
            // The actual production graph retains all original Random nodes and attributes.
            inputs.forEach { input -> alive(); formalAudio(selected, input, samples) }
            report("formal_unseeded_pass calls=2 shape=1x1x$samples type=FLOAT fullfinite=true")
            val a = LongArray(9); val b = LongArray(9)
            fun measure(s: OrtSession): Long {
                val start = System.nanoTime()
                if (s === source && productionOriginal != null) productionOriginal.invoke(s, inputs[1]) else formalAudio(s, inputs[1], samples)
                return System.nanoTime() - start
            }
            val wa = LongArray(2); val wb = LongArray(2)
            repeat(2) { alive(); wa[it] = measure(source); wb[it] = measure(selected) }
            repeat(9) { i ->
                alive()
                if (i % 2 == 0) { a[i] = measure(source); b[i] = measure(selected) }
                else { b[i] = measure(selected); a[i] = measure(source) }
            }
            report("qualification_ns warmup_source=${wa.joinToString(",")} warmup_candidate=${wb.joinToString(",")} source=${a.joinToString(",")} candidate=${b.joinToString(",")} measured_pairs=9")
            if (!RvcPolyphasePolicy.benefit(a, b)) { state("original:no_benefit"); return }
            candidate.watch = RvcPolyphaseWatch(a.sorted()[4])
            alive(); val accepted = owned.publish(generation, source, candidate, valid); candidate = null
            state(if (accepted) "optimized:runtime_qualified" else "original:cancelled")
        } catch (t: Throwable) {
            val cancelled = generateSequence(t) { it.cause }.any { it is CancellationException || it is InterruptedException } || owned.ticket != generation
            state(if (cancelled) "original:cancelled" else "original:qualification_${t.javaClass.simpleName}:${t.message.orEmpty().take(120)}")
            RvcPolyphaseFailure.rethrowCancellationOrFatal(t)
            if (cancelled) throw CancellationException("polyphase_stale").also { it.initCause(t) }
        } finally {
            // Cleanup must not mask a cancellation or native failure already in flight.
            candidate?.let { runCatching { it.close() }.onFailure { closeFailures++; report("close_failed:${it.javaClass.simpleName}") } }
        }
    }

    @Synchronized fun infer(source: OrtSession, input: Inputs, fallback: () -> FloatArray = { formalAudio(source, input, RvcPolyphasePolicy.SAMPLES) }): FloatArray {
        return RvcPolyphaseFailure.infer(
            {
                val result = owned.borrow(source) { selected ->
                    val start = System.nanoTime()
                    val wave = formalAudio(selected.session, input, selected.samples)
                    val ns = (System.nanoTime() - start).coerceAtLeast(1)
                    trace?.invoke("route=candidate ns=$ns samples=${wave.size}")
                    wave to (selected.watch?.observe(ns) == true)
                }
                if (result?.second == true) { closeActive(); state("original:sustained_cost_alarm") }
                result?.first // Valid alarm-triggering block is delivered once; next call uses original.
            },
            { t -> closeActive(); state(if (RvcPolyphaseFailure.cancellation(t) != null || Thread.currentThread().isInterrupted)
                "original:cancelled" else "original:retired_${t.javaClass.simpleName}") },
            {
                if (status.startsWith("optimized:")) state("original:context_changed")
                val observer = trace
                if (observer == null) fallback() else {
                    val start = System.nanoTime(); val wave = fallback()
                    observer("route=source ns=${System.nanoTime() - start} samples=${wave.size}"); wave
                }
            }
        )
    }
    private fun closeActive() { owned.retire() }
    @Synchronized fun bypass(reason: String) { cancel(); closeActive(); state("original:$reason") }
    @Synchronized override fun close() { cancel(); closeActive(); state("original:closed") }
    companion object {
        internal fun rawEqual(a: FloatArray, b: FloatArray): Boolean = a.size == b.size && a.indices.all { a[it].toRawBits() == b[it].toRawBits() }
        private fun mismatch(stage: String, a: FloatArray, b: FloatArray): String {
            val first = (0 until minOf(a.size, b.size)).firstOrNull { a[it].toRawBits() != b[it].toRawBits() }
            return "${stage}_mismatch:first=$first lengths=${a.size}/${b.size}"
        }
    }
}
