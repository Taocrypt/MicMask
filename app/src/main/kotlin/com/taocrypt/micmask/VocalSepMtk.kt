package com.taocrypt.micmask

import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import java.io.File

/**
 * 人声分离上天玑 NPU（LiteRT CompiledModel + 联发科编译插件，fp16），由 [VocalSepNpu.open] 调用。**未经天玑真机验证。**
 *
 * 在手机上把折叠后的图写成 sep.vsnpu_mtk_<LiteRT 版本>.tflite（[VocalSepTflite]），编译缓存放旁边的 .cache/（[MtkVocoder.cacheGuard]
 * 检查完整性），之后约 0.1 s 加载（推断，同声码器）。输入 / 输出都是 [1,4,2048,256]，和 ORT 同布局，不用在 CPU 重排。
 * 推理走 FileVcRunner 的 NPU 锁 + 天玑进程内读写闸（[MtkVocoder.infer]）；编译 / 试跑前写「进行中」标记（崩溃两次不再试），
 * 首次与 ORT CPU 比 SNR，结论写 .json（试跑失败的结论带 versionCode，版本变了再试一次，[NpuTrialVerdict]）。
 * test4：首次编译（没有编译缓存时的 CompiledModel.create）同骁龙一样放进 [VocalSepNpu.guarded]（独立线程、120 s 超时、可跳过 / 取消）；
 * 从缓存加载不套（约 0.1 s，且要在当前线程拿 / 放 [MtkVocoder.loadGate]）。
 */
internal object VocalSepMtk {
    /**
     * test9：结论 / .tflite / 编译缓存的文件名前缀：LiteRT 版本 + 模板标签 + 图变体（[VocalSepNpu.MTK_VARIANT]，默认 as）。
     * test8 及以前的 .tflite（内置 GELU、名字不带变体）不再被读到，重新写图、编译、校验。
     */
    private fun base(dir: File) = File(dir, "sep.vsnpu_mtk_${MtkVocoder.VERSION}_t${VocalSepNpu.tplTagNow()}_${VocalSepNpu.MTK_VARIANT.tag}")
    /** test9：当前图变体的结论文件（诊断入口判定用） */
    fun metaFile(dir: File): File = File(base(dir).path + ".json")

    /** 精度说明（日志）：LiteRT 2.4.2 的 Kotlin 接口没有联发科 NPU 的精度选项，由编译插件决定 */
    const val PRECISION_NOTE = "精度由联发科编译插件决定（LiteRT 2.4.2 Kotlin 接口没有 NPU 精度选项，inferred fp16）"

    /** 可用加速器（日志用），读不到为 ? */
    fun accels(env: Environment): String = runCatching { env.getAvailableAccelerators().joinToString("/") }.getOrDefault("?")

    internal class Be(private val env: Environment, private val m: CompiledModel, private val gate: Any,
                     override var desc: String, override var prepMs: Long) : VocalSepNpu.Backend {
        override val kind = "天玑 LiteRT"
        private val ins = m.createInputBuffers()
        private val outs = m.createOutputBuffers()
        init { require(ins.size == 1 && outs.size == 1) { "LiteRT 输入 ${ins.size} 个、输出 ${outs.size} 个，应各 1 个" } }
        override fun run(spec: FloatArray): FloatArray = synchronized(gate) {
            ins[0].writeFloat(spec); MtkVocoder.infer { m.run(ins, outs) }; outs[0].readFloat()
        }
        override fun close() {
            ins.forEach { runCatching { it.close() } }; outs.forEach { runCatching { it.close() } }
            runCatching { m.close() }; runCatching { env.close() }
        }
    }

    fun open(dir: File, folded: File, cpu: (FloatArray) -> FloatArray, gate: Any, onStage: (String) -> Unit, t0: Long,
             cancelled: () -> Boolean = { false }): VocalSepNpu.Backend {
        if (!MtkVocoder.supported) throw VocalSepNpu.Unavailable(tr("本机不是支持的天玑芯片"))
        val lib = MtkVocoder.libDir() ?: throw VocalSepNpu.Unavailable(tr("找不到 LiteRT 联发科库"))
        val base = base(dir)
        val meta = File(base.path + ".json")
        val what = "人声分离 天玑 NPU"
        val prev = VocalSepNpu.prior(meta, what) { File(base.path + ".cache.ok").isFile }
        if (!MtkVocoder.crashEnter(base, meta, what)) throw VocalSepNpu.Unavailable(tr("这台手机之前准备 NPU 时进程退出，直接用 CPU"))
        var handed = false
        try { return body(lib, base, meta, folded, cpu, gate, onStage, t0, prev, what, cancelled) }
        catch (e: VocalSepNpu.PrepAbandoned) { handed = true; throw e }
        finally { if (!handed) MtkVocoder.crashExit(base) }
    }

    private fun body(lib: String, base: File, meta: File, folded: File, cpu: (FloatArray) -> FloatArray, gate: Any,
                     onStage: (String) -> Unit, t0: Long, prev: Boolean?, what: String, cancelled: () -> Boolean): VocalSepNpu.Backend {
        val soc = MtkVocoder.soc()
        val tfl = File(base.path + ".tflite"); val cache = File(base.path + ".cache")
        fun bad(why: String, e: Throwable? = null, kind: String? = null): Nothing {
            val detail = e?.let { LiteRtDiag.chain(it) }
            if (e != null) L.e("$what：$why", e) else L.w("$what：$why")
            if (e != null) MtkVocoder.nativeLogTail().takeIf { it.isNotEmpty() }?.let { L.w("$what：LiteRT 原生日志：$it") }
            VocalSepNpu.writeMeta(meta, false, why + (detail?.take(200)?.let { "：$it" } ?: ""), kind = kind, extra = mapOf("soc" to soc))
            throw VocalSepNpu.Unavailable(why)
        }
        var writeMs = 0L
        if (!tfl.isFile || tfl.length() == 0L) {
            onStage(tr("正在为 NPU 准备人声分离（只需一次）"))
            val tw = System.currentTimeMillis()
            // test9：先按图变体改写 GELU（同骁龙，VocalSepNpuGraph），再写 .tflite；原生变体直接用折叠图（内置 GELU）
            val (src, vdesc) = try { VocalSepNpu.npuGraph(folded, VocalSepNpu.MTK_VARIANT) } catch (e: VocalSepNpu.Unavailable) { bad(e.message ?: "NPU 图改写失败") } catch (e: Throwable) {
                bad("NPU 图改写失败", e)
            }
            val st = try { VocalSepTflite.write(src, tfl) } catch (e: Throwable) { tfl.delete(); bad("写图失败", e) }
            writeMs = System.currentTimeMillis() - tw
            L.i("$what：用 $vdesc；已写出 ${tfl.name}（${tfl.length() shr 20} MB，${with(VocalSepTflite) { st.line() }}，${writeMs}ms）")
            cache.deleteRecursively()
        }
        MtkVocoder.cacheGuard(cache, what)
        cache.mkdirs()
        val fresh = cache.listFiles().isNullOrEmpty()
        if (fresh) onStage(tr("正在为 NPU 准备人声分离（只需一次）")) else onStage(tr("准备 NPU"))
        runCatching { android.system.Os.setenv("TMPDIR", File(cache.parentFile, ".npu_tmp").apply { mkdirs() }.absolutePath, true) }
        val tl = System.currentTimeMillis()
        val build = {
            val held = MtkVocoder.loadGate(fresh, what)
            val opts = mapOf(Environment.Option.DispatchLibraryDir to lib, Environment.Option.CompilerPluginLibraryDir to lib)
            val env = try { Environment.create(MtkVocoder.CacheCtx(cache), opts, true) } catch (e: Throwable) {
                MtkVocoder.unloadGate(held); L.e("$what：LiteRT 环境创建失败", e); throw VocalSepNpu.Unavailable(tr("LiteRT 环境创建失败"))
            }
            L.i("$what：LiteRT 可用加速器 ${accels(env)}；编译 ${tfl.name}，加速器 NPU（LiteRT 默认：NPU 不支持的算子回 CPU），$PRECISION_NOTE；" +
                "模板 ${VocalSepNpu.tplTagNow()} 图 g${VocalSepNpu.GRAPH} 变体 ${VocalSepNpu.MTK_VARIANT.tag}（${VocalSepNpu.MTK_VARIANT.label}），${if (fresh) "首次编译" else "从编译缓存加载"}")
            val m = try { CompiledModel.create(tfl.path, CompiledModel.Options(Accelerator.NPU), env) } catch (e: Throwable) {
                MtkVocoder.unloadGate(held); runCatching { env.close() }; cache.deleteRecursively(); bad("建模型失败（$soc）", e)
            }
            MtkVocoder.unloadGate(held)
            env to m
        }
        val (env, m) = if (!fresh) build() else VocalSepNpu.guarded(what, meta, soc, cancelled, onStage, onLate = { r, ms ->
            MtkVocoder.crashExit(base)
            r.fold({ (e2, m2) ->
                runCatching { m2.close() }; runCatching { e2.close() }; MtkVocoder.cacheOk(cache)
                L.i("$what：被放弃的 LiteRT 编译在开始后 ${ms / 1000} 秒完成，编译缓存已留下（未校验），下次直接从缓存加载再校验")
            }, { e -> L.w("$what：被放弃的 LiteRT 编译在开始后 ${ms / 1000} 秒以失败结束：${e.message?.take(160)}") })
        }, block = build)
        val loadMs = System.currentTimeMillis() - tl
        if (fresh) L.i("$what：编译完成 ${loadMs}ms，开始试跑") else L.i("$what：从编译缓存加载 ${loadMs}ms，开始试跑")
        MtkVocoder.nativeLogTail().takeIf { it.isNotEmpty() }?.let { L.i("$what：LiteRT 原生日志（编译后）：$it") }
        val cacheMb = cache.walkTopDown().filter { it.isFile }.sumOf { it.length() } shr 20
        val be0 = try { Be(env, m, gate, "", 0) } catch (e: Throwable) { runCatching { m.close() }; runCatching { env.close() }; bad("建输入输出缓冲失败", e) }
        val runMs = try {
            val x = micmask.core.VocalSepNpuCheck.sampleSpec(micmask.core.VocalSepNpuCheck.SEEDS[0])
            be0.run(x)
            List(2) { val a = System.nanoTime(); be0.run(x); (System.nanoTime() - a) / 1_000_000 }.minOrNull() ?: 0
        } catch (e: Throwable) { be0.close(); cache.deleteRecursively(); bad("试跑失败（$soc）", e, NpuTrialVerdict.KIND_TRIAL) }
        var snrDesc = ""
        if (prev != true) {
            onStage(tr("校验 NPU 结果"))
            L.i("$what：试跑单窗 ${runMs}ms（LiteRT 原生 ${m.lastNativeInferenceDurationNanoseconds / 1_000_000}ms），开始校验 SNR")
            val (ok, why, snr) = try { VocalSepNpu.check({ be0.run(it) }, cpu, prev) } catch (e: Throwable) { be0.close(); bad("校验出错", e) }
            L.i("$what 校验：$why → ${if (ok) "通过" else "不通过"}（未经天玑真机验证的路径）")
            VocalSepNpu.writeMeta(meta, ok, why, snr, extra = mapOf("soc" to soc, "runMs" to runMs, "variant" to VocalSepNpu.MTK_VARIANT.tag))
            if (!ok) { be0.close(); cache.deleteRecursively(); tfl.delete(); L.w("$what：校验不通过，这次和以后（同版本同模板同变体）用 CPU"); throw VocalSepNpu.Unavailable(tr("NPU 精度不够（SNR {0} dB）", "%.1f".format(snr))) }
            snrDesc = " · SNR %.1f dB".format(snr)
        } else VocalSepNpu.readMeta(meta)?.snr?.let { snrDesc = " · SNR %.1f dB（上次校验）".format(it) }
        MtkVocoder.cacheOk(cache)
        be0.prepMs = System.currentTimeMillis() - t0
        be0.desc = "天玑 NPU（LiteRT ${MtkVocoder.VERSION.substringAfter('-')}，加速器 NPU，不支持的算子回 CPU）fp16（inferred）· 图变体 ${VocalSepNpu.MTK_VARIANT.tag} · $soc · " +
            (if (fresh) "首次编译 ${loadMs}ms" else "从缓存加载 ${loadMs}ms") + " · 缓存 $cacheMb MB · 试跑单窗 ${runMs}ms" +
            (if (writeMs > 0) " · 写图 ${writeMs}ms" else "") + snrDesc + "（未经天玑真机验证）"
        return be0
    }
}
