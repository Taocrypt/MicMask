package com.taocrypt.micmask

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.io.File

private fun jsonString(value: String): String = buildString {
    append('"')
    value.forEach { c ->
        when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c.code < 32) append("\\u" + c.code.toString(16).padStart(4, '0')) else append(c)
        }
    }
    append('"')
}

/** Bounded host execution of the actual App qualification/ownership code, never an Android claim. */
fun main(args: Array<String>) {
    require(args.size in 2..3)
    val fallbackOnly = args.size == 3
    if (fallbackOnly) require(args[2] == "source-fallback-only")
    val sample = args[1]; require(sample in setOf("family40", "native48"))
    val source = RvcPolyphaseSource.read(File(args[0]))
    val graphs = if (fallbackOnly) null else RvcPolyphaseGraphs(source.bytes)
    val env = OrtEnvironment.getEnvironment()
    fun options() = OrtSession.SessionOptions().apply {
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        setIntraOpNumThreads(2); setInterOpNumThreads(1)
    }
    var creates = 0; var fallbacks = 0; var normal = 0
    val runtime = RvcPolyphaseSession(env, { println("TRACE $sample $it") }, { bytes, o ->
        creates++; check(creates <= 5); env.createSession(bytes, o)
    })
    var selected = "not_started"
    try {
        options().use { originalOptions ->
            env.createSession(source.bytes, originalOptions).use { original ->
                val shape = (original.inputInfo.getValue("phone").info as ai.onnxruntime.TensorInfo).shape
                require(shape.size == 3 && shape[0] == 1L && shape[1] == 100L && shape[2] in listOf(256L, 768L))
                val input = RvcPolyphaseSession.Inputs(FloatArray(100 * shape[2].toInt()), LongArray(100) { 1 }, FloatArray(100))
                if (fallbackOnly) {
                    // Separate bounded follow-up: one fresh source session, no rewrite/qualification/benchmark.
                    // This does not retroactively prove a post-rejection call on the earlier closed source.
                    val y = runtime.infer(original, input)
                    check(y.size == 26400 && y.all(Float::isFinite)); normal++
                    println("RESULT {\"sample\":${jsonString(sample)},\"ort\":${jsonString(env.version)},\"scope\":\"fresh_source_fallback_only\",\"sourceSessions\":1,\"sourceCalls\":1,\"runtimeSessionsOpened\":0,\"qualified\":false,\"shapeFinite\":true}")
                    return
                }
                // An original-path failure must propagate, without trying the source a second time.
                val marker = IllegalStateException("original_error_marker")
                try { runtime.infer(original, input) { fallbacks++; throw marker }; error("missing_original_error") }
                catch (e: IllegalStateException) { check(e === marker && fallbacks == 1) }
                val diagnostic = checkNotNull(graphs)
                runtime.prepare(original, diagnostic.formal, diagnostic, shape[2].toInt(), ::options, source.stamp::current) {}
                selected = runtime.status
                if (selected.startsWith("optimized:")) {
                    val y = runtime.infer(original, input) { error("unexpected_source_fallback") }
                    check(y.size == 26400 && y.all(Float::isFinite)); normal++
                }
                runtime.close()
                check(runtime.resourceCounts.first == runtime.resourceCounts.second)
                println("RESULT {\"sample\":${jsonString(sample)},\"ort\":${jsonString(env.version)},\"selection\":${jsonString(selected)},\"runtimeSessionsOpened\":${runtime.resourceCounts.first},\"runtimeSessionCloseAttempts\":${runtime.resourceCounts.second},\"sourceSessions\":1,\"postQualificationCalls\":$normal,\"originalExceptionCalls\":$fallbacks,\"javaHeapPoolPeakSumBytes\":${ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.HEAP }.sumOf { it.peakUsage.used }}}")
            }
        }
    } finally { runtime.close(); env.close() }
}
