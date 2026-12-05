package com.taocrypt.micmask

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import kotlin.math.sqrt
import micmask.core.BenchmarkSpeech

/** Raw HuBERT on the separately versioned Qualcomm HTP provider. */
internal object S5Hubert {
    const val libraryName = "libonnxruntime_providers_qnn.so"
    private const val provider = "QNNExecutionProvider"
    private const val samples = 16_320
    private var registered = false

    fun enabled() = dualEnabled()

    fun dualEnabled() = BuildConfig.SNAPDRAGON_DUAL_HTP && dualSocSupported(QnnPack.deviceSoc())

    fun dualSocSupported(soc: String?) = QnnPack.rawHubertCanCompile(soc) &&
        QnnPack.archOf(soc) in setOf("V79", "V81", "V85")

    @Synchronized
    private fun register(env: OrtEnvironment, plugin: File) {
        if (!registered) {
            check(plugin.isFile) { "找不到 S5 QNN EP 插件" }
            env.registerExecutionProviderLibrary(provider, plugin.absolutePath)
            registered = true
        }
    }

    fun attachProvider(env: OrtEnvironment, options: OrtSession.SessionOptions, plugin: File, config: Map<String, String>) {
        register(env, plugin)
        val devices = env.epDevices.filter { it.epName == provider }
        check(devices.isNotEmpty()) { "QNN EP 未注册 HTP 设备" }
        options.addExecutionProvider(devices, config)
    }

    fun open(env: OrtEnvironment, runtime: File, plugin: File, model: File, cpu: OrtSession, activeOutput: String): Pair<OrtSession, Long>? {
        check(enabled())
        fun options(context: File? = null) = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
            setInterOpNumThreads(1)
            setSymbolicDimensionValue("T", samples.toLong())
            addConfigEntry("session.disable_cpu_ep_fallback", "1")
            attachProvider(env, this, plugin, mapOf(
                "backend_path" to File(runtime, "libQnnHtp.so").absolutePath,
                "htp_performance_mode" to "burst",
                "htp_graph_finalization_optimization_mode" to "2",
            ))
            if (context != null) {
                addConfigEntry("ep.context_enable", "1")
                addConfigEntry("ep.context_embed_mode", "1")
                addConfigEntry("ep.context_file_path", context.absolutePath)
            }
        }

        val soc = checkNotNull(QnnPack.deviceSoc()).uppercase()
        val ctx = File(model.parentFile, "hubert-s5-ep2.8-qairt2.52-$soc-${QnnHubert.fingerprint(model)}.ctx.onnx")
        if (!ctx.isFile || ctx.length() == 0L) {
            val staging = File.createTempFile("hubert-s5-", ".ctx.onnx", model.parentFile)
            staging.delete() // ORT expects a new context file.
            try {
                options(staging).use { opt -> env.createSession(model.absolutePath, opt).close() }
                check(staging.length() > 0 && staging.renameTo(ctx)) { "S5 HTP 缓存写入失败" }
                L.i("S5 HuBERT：已生成严格 HTP 缓存 ${ctx.length() shr 20} MiB")
            } finally { staging.delete() }
        }
        val candidate = try {
            options().use { opt -> env.createSession(ctx.absolutePath, opt) }
        } catch (e: Exception) {
            ctx.delete()
            throw e
        }
        var retained = false
        try {
            val wave = BenchmarkSpeech.read48k()
            val downsample = LiveDecimator()
            val outputs = listOf("feat", "feat9")
            check(cpu.outputNames.containsAll(outputs) && candidate.outputNames.containsAll(outputs))
            val cpuTimes = ArrayList<Long>()
            val npuTimes = ArrayList<Long>()
            val similarities = outputs.associateWith { ArrayList<Double>() }
            val warmup = downsample.process(FloatArray(samples * 3) { i -> wave[i] * (1f / 32768) })
            QnnHubert.run(env, cpu, warmup, activeOutput)
            QnnHubert.run(env, candidate, warmup, activeOutput)
            for (offset in listOf(0, 48_000, 96_000, 144_000)) {
                val window = FloatArray(samples * 3) { i -> wave[offset + i] * (1f / 32768) }
                val input = downsample.process(window)
                for (name in outputs) {
                    fun measure(session: OrtSession, times: MutableList<Long>): Array<FloatArray> {
                        val before = System.nanoTime()
                        return QnnHubert.run(env, session, input, name).also {
                            if (name == activeOutput) times.add(System.nanoTime() - before)
                        }
                    }
                    val ref: Array<FloatArray>
                    val got: Array<FloatArray>
                    if ((offset / 48_000) % 2 == 0) {
                        ref = measure(cpu, cpuTimes)
                        got = measure(candidate, npuTimes)
                    } else {
                        got = measure(candidate, npuTimes)
                        ref = measure(cpu, cpuTimes)
                    }
                    val width = if (name == "feat") 768 else 256
                    check(ref.size == 50 && got.size == ref.size)
                    for (i in ref.indices) {
                        check(ref[i].size == width && got[i].size == width)
                        similarities.getValue(name).add(cosine(ref[i], got[i]))
                    }
                }
            }
            val p01 = similarities.mapValues { (_, scores) -> scores.sorted()[scores.size / 100] }
            fun median(times: List<Long>) = times.sorted()[times.size / 2]
            val c = median(cpuTimes)
            val n = median(npuTimes)
            L.i("S5 HuBERT：CPU 中位 ${c / 1e6}ms，HTP 中位 ${n / 1e6}ms，出声模型 $activeOutput，特征余弦 P01=$p01")
            if (p01.values.any { it < QnnHubert.CHECK_COS } || n >= c) return null
            retained = true
            return candidate to (n / 1_000_000)
        } finally {
            if (!retained) candidate.close()
        }
    }

    private fun cosine(a: FloatArray, b: FloatArray): Double {
        var aa = 0.0
        var bb = 0.0
        var ab = 0.0
        for (i in a.indices) {
            val x = a[i].toDouble()
            val y = b[i].toDouble()
            check(x.isFinite() && y.isFinite())
            aa += x * x
            bb += y * y
            ab += x * y
        }
        if (aa == 0.0 || bb == 0.0) return if (aa == bb) 1.0 else 0.0
        return ab / sqrt(aa * bb)
    }
}
