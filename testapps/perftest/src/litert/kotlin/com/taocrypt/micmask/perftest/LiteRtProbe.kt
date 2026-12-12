package com.taocrypt.micmask.perftest

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.TensorInfo
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.NpuCompatibilityChecker
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * qnntest-9：天玑 NPU 走 LiteRT CompiledModel + MediaTek NeuroPilot（JIT，设备上编译）。
 *
 * 模型成对放在模型目录：<名>.onnx（ORT 用，也是 SNR 的参照）、<名>.tflite（LiteRT 用，convert/onnx2tflite.py 转的 fp32 图，
 * 输入输出形状与 ONNX 相同）、<名>.onnx.inputs（真实输入，两边共用）。
 *
 * 档位
 *   ort_cpu        ORT CPU 4 线程（.onnx）
 *   lrt_cpu        LiteRT CPU 4 线程（.tflite，XNNPACK）
 *   lrt_npu        LiteRT NPU：Options(NPU)（自动带 CPU 回退），不开编译缓存 → 每次设备上编译；
 *                  MediaTek 编译插件对 fp32 图固定开 relaxComputationFloat32toFloat16，即 NPU 以 fp16 计算（读码 LiteRT v2.4.2 compile_model.cc）
 *   lrt_npu_cache  同上 + 编译缓存：先清空缓存目录生成一次，再用同一目录重新建模型（从缓存加载）后测速
 *
 * NPU 吃下多少：LiteRT 在 logcat（tag litert）打「Partitioned subgraph<i>, selected X ops, from a total of Y ops」，抓出来算比例；
 * 再看 /proc/self/maps 有没有映射 libLiteRtDispatch_MediaTek / libneuron*。
 */
object LiteRtProbe {
    const val AVAILABLE = true
    private const val VER = "2.4.2"
    const val VERSION_NAME = "LiteRT $VER + litert-npu-runtime-mediatek $VER"
    private val ortEnv by lazy { OrtEnvironment.getEnvironment() }
    val NEURON_LIBS = listOf("libneuronusdk_adapter.mtk.so", "libneuronusdk_adapter.9.mtk.so", "libneuron_adapter_mgvi.so", "libneuron_sys_util.mtk.so", "libapuwareutils_v2.mtk.so")

    /** 只覆盖 getCacheDir 的 Context：Environment.create(context, …, enableCompilerCache=true) 只用它取缓存目录（读码 Environment.kt） */
    private class CacheCtx(private val dir: File) : android.content.ContextWrapper(null) {
        override fun getCacheDir(): File = dir
    }

    private fun npuOptions(libDir: String?): Map<Environment.Option, String> =
        if (libDir == null) emptyMap() else mapOf(Environment.Option.DispatchLibraryDir to libDir, Environment.Option.CompilerPluginLibraryDir to libDir)

    fun header(out: (String) -> Unit, libDir: String?) {
        out("LiteRT $VER（com.google.ai.edge.litert:litert + litert-npu-runtime-mediatek）· libDir=$libDir")
        out("  NpuCompatibilityChecker.Mediatek=${runCatching { NpuCompatibilityChecker.Mediatek.isDeviceSupported() }.getOrElse { "异常 $it" }}")
        for (n in listOf("libLiteRt.so", "libLiteRtCompilerPlugin_MediaTek.so", "libLiteRtDispatch_MediaTek.so", "liblitert_jni.so"))
            out("  $n 在 libDir：${libDir?.let { File(it, n).isFile } ?: "?"}")
        for (n in NEURON_LIBS) {
            val onDisk = listOf("/vendor/lib64/$n", "/system/lib64/$n", "/system_ext/lib64/$n").firstOrNull { File(it).exists() }
            val load = try { System.loadLibrary(n.removePrefix("lib").removeSuffix(".so")); "可加载" } catch (t: Throwable) { "加载失败：${t.message?.take(140)}" }
            out("  $n：${onDisk ?: "未找到文件"} · $load")
        }
        runCatching {
            val pub = File("/vendor/etc").listFiles()?.filter { it.name.startsWith("public.libraries") }.orEmpty()
            val hits = pub.flatMap { f -> f.readLines().filter { it.contains("neuron") || it.contains("apuware") }.map { "${f.name}: ${it.trim()}" } }
            out("  vendor public.libraries 中的 neuron/apuware：${if (hits.isEmpty()) "无（或不可读）" else hits.joinToString("；")}")
        }
        runCatching {
            Environment.create(npuOptions(libDir)).use { e -> out("  Environment 可用加速器：${e.getAvailableAccelerators()}") }
        }.onFailure { out("  Environment 创建失败：$it") }
    }

    /** ORT CPU 参照：读 .onnx.inputs（按会话输入顺序，fp32），返回输入数组、输入形状和第一个输出 */
    private class Ref(val ins: List<FloatArray>, val shapes: List<LongArray>, val out: FloatArray?)

    private fun ortRef(onnx: File, out: (String) -> Unit): Ref? {
        val inF = File(onnx.path + ".inputs")
        if (!onnx.isFile) { out("  缺少 ${onnx.name}（SNR 参照与 ORT 档位要用）"); return null }
        if (!inF.isFile) { out("  缺少 ${inF.name}"); return null }
        val opts = ai.onnxruntime.OrtSession.SessionOptions().apply { setIntraOpNumThreads(4); setInterOpNumThreads(1) }
        ortEnv.createSession(onnx.path, opts).use { s ->
            val infos = s.inputNames.map { it to (s.inputInfo[it]!!.info as TensorInfo) }
            if (infos.any { it.second.type != OnnxJavaType.FLOAT }) { out("  有非 float 输入，qnntest-9 不支持"); return null }
            val bb = ByteBuffer.wrap(inF.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            val need = infos.sumOf { it.second.shape.fold(1L) { a, b -> a * b } * 4 }
            if (inF.length() != need) { out("  ${inF.name} 大小 ${inF.length()} ≠ 需要 $need"); return null }
            val arrs = infos.map { (_, ti) -> FloatArray(ti.shape.fold(1L) { a, b -> a * b }.toInt()) { bb.float } }
            val tensors = infos.mapIndexed { i, (n, ti) -> n to OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(arrs[i]), ti.shape) }.toMap()
            try {
                val o = s.run(tensors).use { r -> (r.get(0) as OnnxTensor).floatBuffer.let { fb -> FloatArray(fb.remaining()).also { fb.get(it) } } }
                return Ref(arrs, infos.map { it.second.shape }, o)
            } finally { tensors.values.forEach { it.close() } }
        }
    }

    private fun litertLogs(since: String, out: (String) -> Unit): String {
        var sel = 0L; var tot = 0L; var parts = 0L; var seen = false
        runCatching {
            val p = ProcessBuilder("logcat", "-d", "-v", "tag", "--pid=${android.os.Process.myPid()}", "-T", since).redirectErrorStream(true).start()
            val keys = Regex("(?i)partition|selected|plugin|dispatch|npu|neuron|mediatek|mtk|apu|accelerat|fallback|compil|cache|fail|error|unsupported|not supported")
            val re = Regex("selected (\\d+) ops, from a total of (\\d+) ops\\. resulted in (\\d+) partitions")
            var n = 0
            p.inputStream.bufferedReader().forEachLine { l ->
                re.find(l)?.let { m -> seen = true; sel += m.groupValues[1].toLong(); tot += m.groupValues[2].toLong(); parts += m.groupValues[3].toLong() }
                if (keys.containsMatchIn(l) && n < 50) { out("    log: " + l.take(260)); n++ }
            }
            p.waitFor()
        }
        return if (seen) "NPU ${sel}/${tot} ops(${if (tot > 0) "%.0f".format(100.0 * sel / tot) else "?"}%)·${parts}段" else "未见分区日志"
    }

    private fun mapsNpu(out: (String) -> Unit): Boolean {
        val libs = runCatching {
            File("/proc/self/maps").readLines().mapNotNull { l -> l.substringAfter(" /", "").takeIf { s -> Regex("(?i)LiteRtDispatch|LiteRtCompilerPlugin|neuron|apuware|apusys").containsMatchIn(s) }?.let { "/$it".trim() } }.distinct()
        }.getOrDefault(emptyList())
        out("  已映射的 NPU 相关库：" + (if (libs.isEmpty()) "无" else libs.joinToString("、")))
        return libs.any { it.contains("LiteRtDispatch_MediaTek") }
    }

    private class B(val load: Double, val first: Double, val p50: Double, val p95: Double, val avg: Double, val out: FloatArray?)

    /** 建好模型后：写输入、首轮、3 次预热、20 次计时；输出取元素数与参照相同的那个 */
    private fun benchModel(m: CompiledModel, ref: Ref, load: Double, label: String, out: (String) -> Unit): B? {
        val ins = m.createInputBuffers(); val outs = m.createOutputBuffers()
        try {
            if (ins.size != ref.ins.size) { out("  [$label] 输入个数 ${ins.size} ≠ ONNX ${ref.ins.size}"); return null }
            ins.forEachIndexed { i, b -> b.writeFloat(ref.ins[i]) }
            val a = System.nanoTime(); m.run(ins, outs); val first = (System.nanoTime() - a) / 1e6
            val res = outs.map { it.readFloat() }
            val y = res.firstOrNull { it.size == ref.out?.size } ?: res.firstOrNull()
            repeat(3) { m.run(ins, outs) }
            val ts = DoubleArray(20) { val b = System.nanoTime(); m.run(ins, outs); (System.nanoTime() - b) / 1e6 }
            val s = ts.sorted(); val p50 = s[s.size / 2]; val p95 = s[Math.ceil(0.95 * s.size).toInt() - 1]
            out("  [$label] 首轮 %.1fms · 稳态 p50 %.1fms · p95 %.1fms · 平均 %.1fms（20 次）· 输出 %d 个".format(first, p50, p95, ts.average(), res.size))
            return B(load, first, p50, p95, ts.average(), y)
        } finally { ins.forEach { it.close() }; outs.forEach { it.close() } }
    }

    private fun err(t: Throwable) = "${t.javaClass.simpleName}: ${t.message?.lineSequence()?.take(4)?.joinToString(" | ")}"

    /** 单个模型 × 档位；f 是 .tflite（或 .onnx，ort_cpu 档用） */
    fun runOne9(f: File, tier: String, libDir: String?, cacheRoot: File, out: (String) -> Unit) {
        val base = f.path.removeSuffix(".tflite").removeSuffix(".onnx")
        val onnx = File("$base.onnx"); val tfl = File("$base.tflite"); val name = File(base).name
        val since = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
        runCatching { android.system.Os.setenv("TMPDIR", cacheRoot.absolutePath, true) }
        var b: B? = null; var note = ""; var npu = "-"
        if (tier == "ort_cpu") {
            val r = Probe.bench4(onnx.path, onnx, "ORT CPU 4线程", Probe.cpuOpts(4), out)
            if (r != null) b = B(r.load, r.first, r.p50, r.p95, r.ms, null)
            emit(name, tier, b, note, "-", "-", out); return
        }
        if (!tfl.isFile) { out("  缺少 ${tfl.name}"); emit(name, tier, null, note, "-", "-", out); return }
        val ref = try { ortRef(onnx, out) } catch (t: Throwable) { out("  ORT 参照失败：${err(t)}"); null }
        if (ref == null) { emit(name, tier, null, note, "-", "-", out); return }
        System.gc()
        when (tier) {
            "lrt_cpu" -> try {
                Environment.create().use { env ->
                    val o = CompiledModel.Options(Accelerator.CPU).apply { cpuOptions = CompiledModel.CpuOptions(numThreads = 4) }
                    val t0 = System.nanoTime()
                    CompiledModel.create(tfl.path, o, env).use { m ->
                        val load = (System.nanoTime() - t0) / 1e6; out("  [LiteRT CPU] 建模型 %.0fms".format(load))
                        b = benchModel(m, ref, load, "LiteRT CPU 4线程", out)
                    }
                }
            } catch (t: Throwable) { out("  [LiteRT CPU] 失败：${err(t)}") }
            "lrt_npu" -> try {
                Environment.create(npuOptions(libDir)).use { env ->
                    out("  [LiteRT NPU] Environment 可用加速器：${runCatching { env.getAvailableAccelerators() }.getOrNull()}")
                    val t0 = System.nanoTime()
                    CompiledModel.create(tfl.path, CompiledModel.Options(Accelerator.NPU), env).use { m ->
                        val load = (System.nanoTime() - t0) / 1e6; out("  [LiteRT NPU] 建模型（含设备上编译）%.0fms".format(load)); note = "编译"
                        b = benchModel(m, ref, load, "LiteRT NPU fp16", out)
                        mapsNpu(out)
                    }
                }
            } catch (t: Throwable) { out("  [LiteRT NPU] 失败：${err(t)}") }
            "lrt_npu_cache" -> {
                val dir = File(cacheRoot, "lrtcache/$name"); dir.deleteRecursively(); dir.mkdirs()
                var gen = -1.0
                try {
                    Environment.create(CacheCtx(dir), npuOptions(libDir), true).use { env ->
                        val t0 = System.nanoTime()
                        CompiledModel.create(tfl.path, CompiledModel.Options(Accelerator.NPU), env).use { }
                        gen = (System.nanoTime() - t0) / 1e6
                    }
                    val sz = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                    out("  [NPU+缓存] 生成 %.0fms · 缓存 %d 个文件 %.1f MB（%s）".format(gen, dir.walkTopDown().count { it.isFile }, sz / 1e6, dir.path))
                    if (sz == 0L) out("  [NPU+缓存] 缓存目录为空：编译结果没写出（可能整图回退 CPU，或该版本不缓存）")
                } catch (t: Throwable) { out("  [NPU+缓存] 生成失败：${err(t)}") }
                if (gen >= 0) try {
                    Environment.create(CacheCtx(dir), npuOptions(libDir), true).use { env ->
                        val t0 = System.nanoTime()
                        CompiledModel.create(tfl.path, CompiledModel.Options(Accelerator.NPU), env).use { m ->
                            val load = (System.nanoTime() - t0) / 1e6; out("  [NPU+缓存] 从缓存建模型 %.0fms".format(load)); note = "生成%.0f".format(gen)
                            b = benchModel(m, ref, load, "LiteRT NPU+缓存", out)
                            mapsNpu(out)
                        }
                    }
                } catch (t: Throwable) { out("  [NPU+缓存] 从缓存加载失败：${err(t)}") }
            }
            else -> out("  未知档位 $tier")
        }
        npu = litertLogs(since, out)
        val snr = Probe.snrDb(ref.out, b?.out)
        if (b != null) out("  与 ORT CPU 输出 SNR $snr · 最大相对误差 ${Probe.relErr(ref.out, b?.out)} · $npu")
        emit(name, tier, b, note, snr, npu, out)
    }

    private fun emit(name: String, tier: String, b: B?, note: String, snr: String, npu: String, out: (String) -> Unit) {
        out("RESULT|$name|$tier|${b?.let { "%.1f".format(it.avg) } ?: "FAIL"}")
        out("RESULT9|$name|$tier|" + (b?.let { "%.0f%s|%.1f|%.1f|%.1f|%s|%s".format(it.load, if (note.isEmpty()) "" else "($note)", it.first, it.p50, it.p95, snr, npu) } ?: "FAIL"))
    }
}
