package com.taocrypt.micmask

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import java.io.File

/**
 * TTS 上 NPU 的两条会话路线（M5 codec / GSV 声码器 dec 共用，实验，2026-12-31，未真机验证）。
 *
 *  - [QnnCtx]：骁龙。ORT QNN EP（HTP burst、fp16 精度、整图禁 CPU 回退），第一次编译后把 EP 上下文写到 <base>.ctx.onnx，之后从上下文加载。
 *    编译失败或上次编译中途进程没了（<base>.compiling 还在）写 <base>.fail.json（带 versionCode），同一 App 版本不再自动编译。
 *  - [Mtk]：天玑。LiteRT CompiledModel（NPU 加速器，联发科编译插件随 App），编译缓存放 <base>.cache/（[MtkVocoder.cacheGuard] 查完整性），
 *    编译 / 加载前写「进行中」标记（[MtkVocoder.crashEnter]，连续两次进程退出就判本机不可用），从缓存加载拿天玑读写闸写锁。
 *
 * 首次 SNR 校验与结论文件由调用方做（[TtsNpuVerdict]）。
 */
object TtsNpuSessions {

    // ------------------------------------------------------------------ 骁龙 QNN

    object QnnCtx {
        fun ctxFile(base: File) = File(base.path + ".ctx.onnx")
        fun failFile(base: File) = File(base.path + ".fail.json")

        private fun opts(qdir: File, gen: File?): OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(1); setInterOpNumThreads(1)
            addQnn(mapOf(
                "backend_path" to File(qdir, "libQnnHtp.so").absolutePath,
                "htp_performance_mode" to "burst",
                "enable_htp_fp16_precision" to "1",
            ))
            addConfigEntry("session.disable_cpu_ep_fallback", "1")
            if (gen != null) {
                addConfigEntry("ep.context_enable", "1")
                addConfigEntry("ep.context_file_path", gen.absolutePath)
                addConfigEntry("ep.context_embed_mode", "1")
            }
        }

        /** 写结论文件（不可用）：带 App 版本，版本变了自动作废 */
        fun markFail(base: File, why: String, extra: Map<String, Any?> = emptyMap()) = runCatching {
            val j = org.json.JSONObject().put("ok", false).put("why", why).put("ver", BuildConfig.VERSION_CODE.toLong()).put("qnn", QnnPack.VERSION)
            for ((k, v) in extra) j.put(k, v)
            failFile(base).writeText(j.toString())
        }

        /** 本版本之前判定过不可用：返回原因；旧版本的结论删掉返回 null */
        fun priorFail(base: File): String? {
            val f = failFile(base)
            if (!f.isFile) return null
            val j = runCatching { org.json.JSONObject(f.readText()) }.getOrNull()
            if (j != null && j.optLong("ver", -1) == BuildConfig.VERSION_CODE.toLong()) return j.optString("why")
            f.delete(); return null
        }

        /**
         * 建 QNN 会话（加载线程上调用，第一次可能要编译几分钟）。不能用时抛异常（消息进日志）。
         * [what] 日志前缀（如「M5 codec NPU」「GSV dec NPU」）。返回会话与说明（首次编译 / 加载耗时）。
         */
        fun open(ctx: android.content.Context, env: OrtEnvironment, model: File, base: File, what: String): Pair<OrtSession, String> {
            val arch = QnnPack.deviceArch() ?: throw IllegalStateException("本机不是支持的骁龙芯片")
            val qdir = VocalSepNpu.qnnLoad(ctx)
            base.parentFile?.mkdirs()
            val ctxF = ctxFile(base); val mark = File(base.path + ".compiling")
            priorFail(base)?.let { throw IllegalStateException("之前判定不可用：$it（重新打开开关可重试）") }
            var genMs = 0L
            if (ctxF.length() == 0L) {
                if (mark.isFile) {
                    mark.delete(); ctxF.delete()
                    markFail(base, "上次编译 NPU 图时进程中断（崩溃或被系统杀掉）", mapOf("arch" to arch))
                    throw IllegalStateException("上次编译 NPU 图时进程中断，不再自动重试（重新打开开关可重试）")
                }
                ctxF.delete()
                mark.writeText(System.currentTimeMillis().toString())
                val t0 = System.nanoTime()
                L.i("$what：开始编译 QNN 上下文（$arch，QNN ${QnnPack.VERSION}，${model.name} ${model.length() shr 20} MB）rss=${micmask.core.M5Engine.peakRssMiB()}MiB")
                try {
                    QnnShim.locked(null, "$what 编译") { env.createSession(model.absolutePath, opts(qdir, ctxF)).close() }
                } catch (t: Throwable) {
                    ctxF.delete(); mark.delete()
                    markFail(base, "编译失败：${t.message?.take(200)}", mapOf("arch" to arch))
                    throw IllegalStateException("编译 NPU 图失败：${t.message?.take(200)}", t)
                }
                mark.delete()
                genMs = (System.nanoTime() - t0) / 1_000_000
                if (ctxF.length() == 0L) { markFail(base, "编译后没有生成上下文文件", mapOf("arch" to arch)); throw IllegalStateException("编译后没有生成上下文文件") }
                L.i("$what：首次编译 ${genMs}ms，上下文 ${ctxF.name} ${ctxF.length() shr 20} MB rss=${micmask.core.M5Engine.peakRssMiB()}MiB")
            }
            val t1 = System.nanoTime()
            val s = try { QnnShim.locked(null, "$what 加载") { env.createSession(ctxF.absolutePath, opts(qdir, null)) } } catch (t: Throwable) {
                ctxF.delete()
                throw IllegalStateException("从上下文加载 NPU 图失败（已删缓存，下次重新编译）：${t.message?.take(200)}", t)
            }
            val loadMs = (System.nanoTime() - t1) / 1_000_000
            val desc = "QNN $arch · " + (if (genMs > 0) "首次编译 ${genMs}ms + " else "") + "上下文加载 ${loadMs}ms"
            L.i("$what：$desc（QNN ${QnnPack.VERSION}）rss=${micmask.core.M5Engine.peakRssMiB()}MiB")
            return s to desc
        }
    }

    // ------------------------------------------------------------------ 天玑 LiteRT

    /** 天玑 NPU 模型 + 环境；[desc] 编译 / 加载耗时说明 */
    class MtkModel(val env: Environment, val model: CompiledModel, val fresh: Boolean, val loadMs: Long, val desc: String, private val base: File) : AutoCloseable {
        /** 首次试跑 / 校验结束（成功或失败）后调用：删「进行中」标记；[ok] 时写缓存完整标记 */
        fun settled(ok: Boolean) {
            if (ok) MtkVocoder.cacheOk(Mtk.cache(base))
            MtkVocoder.crashExit(base)
        }
        override fun close() { runCatching { model.close() }; runCatching { env.close() } }
    }

    object Mtk {
        fun cache(base: File) = File(base.path + ".cache")
        fun failFile(base: File) = File(base.path + ".fail.json")
        fun okFile(base: File) = File(base.path + ".check.json")

        fun markFail(base: File, why: String, extra: Map<String, Any?> = emptyMap()) = runCatching {
            val j = org.json.JSONObject().put("ok", false).put("why", why).put("appVer", BuildConfig.VERSION_CODE.toLong())
                .put("ver", MtkVocoder.VERSION).put("soc", MtkVocoder.soc())
            for ((k, v) in extra) j.put(k, v)
            failFile(base).writeText(j.toString())
        }

        /** 之前判定不可用（同一 App 版本）：返回原因；版本不同删掉结论再试 */
        fun priorFail(base: File): String? {
            val f = failFile(base)
            if (!f.isFile) return null
            val j = runCatching { org.json.JSONObject(f.readText()) }.getOrNull()
            if (j != null && j.optLong("appVer", -1) == BuildConfig.VERSION_CODE.toLong()) return j.optString("why")
            f.delete(); return null
        }

        /**
         * 打开 .tflite 到天玑 NPU（编译或从缓存加载）。不能用时抛异常并写 .fail.json（崩溃保护判定的除外，它自己写本机崩溃文件）。
         * 成功返回后调用方做完试跑 / 校验必须调 [MtkModel.settled]。
         */
        fun open(tfl: File, base: File, what: String): MtkModel {
            if (!MtkVocoder.supported) throw IllegalStateException("本机不是支持的天玑芯片（Android 12+ 天玑）")
            val lib = MtkVocoder.libDir() ?: throw IllegalStateException("找不到 LiteRT 联发科库（libLiteRtDispatch_MediaTek.so）")
            priorFail(base)?.let { throw IllegalStateException("之前判定不可用：$it（重新打开开关可重试）") }
            base.parentFile?.mkdirs()
            if (!MtkVocoder.crashEnter(base, failFile(base), what)) throw IllegalStateException("这台手机之前编译 / 试跑天玑 NPU 时进程退出，不再尝试")
            var handed = false
            try {
                val cache = cache(base)
                MtkVocoder.cacheGuard(cache, what)
                cache.mkdirs()
                val fresh = cache.listFiles().isNullOrEmpty()
                runCatching { android.system.Os.setenv("TMPDIR", File(cache.parentFile, ".npu_tmp").apply { mkdirs() }.absolutePath, true) }
                val t1 = System.nanoTime()
                if (fresh) L.i("$what：开始为 ${MtkVocoder.soc()} 编译 ${tfl.name}（${tfl.length() shr 20} MB）rss=${micmask.core.M5Engine.peakRssMiB()}MiB")
                val held = MtkVocoder.loadGate(fresh, what)
                val opts = mapOf(Environment.Option.DispatchLibraryDir to lib, Environment.Option.CompilerPluginLibraryDir to lib)
                val env = try { Environment.create(MtkVocoder.CacheCtx(cache), opts, true) } catch (e: Throwable) {
                    MtkVocoder.unloadGate(held)
                    markFail(base, "LiteRT 环境创建失败：${LiteRtDiag.chain(e, max = 2).take(200)}")
                    throw IllegalStateException("LiteRT 环境创建失败：${e.message}", e)
                }
                val acc = runCatching { env.getAvailableAccelerators().toString() }.getOrDefault("?")
                val m = try { CompiledModel.create(tfl.path, CompiledModel.Options(Accelerator.NPU), env) } catch (e: Throwable) {
                    MtkVocoder.unloadGate(held)
                    L.e("$what：建模型失败（${MtkVocoder.soc()}，加速器 $acc）；${LiteRtDiag.chain(e)}；原生日志：${MtkVocoder.nativeLogTail()}", e)
                    runCatching { env.close() }; cache.deleteRecursively()
                    markFail(base, "建模型失败：${LiteRtDiag.chain(e, max = 2).take(200)}")
                    throw IllegalStateException("天玑 NPU 建模型失败：${e.message}", e)
                }
                MtkVocoder.unloadGate(held)
                val loadMs = (System.nanoTime() - t1) / 1_000_000
                val kb = cache.walkTopDown().filter { it.isFile }.sumOf { it.length() } shr 10
                val desc = "天玑 NPU（LiteRT ${MtkVocoder.VERSION.substringAfter('-')}）· ${MtkVocoder.soc()} · " +
                    (if (fresh) "首次编译 ${loadMs}ms" else "从缓存加载 ${loadMs}ms") + " · 缓存 $kb KB"
                L.i("$what：$desc；加速器 $acc rss=${micmask.core.M5Engine.peakRssMiB()}MiB")
                handed = true
                return MtkModel(env, m, fresh, loadMs, desc, base)
            } finally { if (!handed) MtkVocoder.crashExit(base) }
        }

        /** 清掉结论 / 崩溃判定 / 进行中标记（用户重新打开开关时） */
        fun clear(dir: File) {
            dir.listFiles()?.filter { it.name.endsWith(".fail.json") || it.name.endsWith(".running") || it.name.endsWith(".compiling") ||
                it.name.startsWith(".mtk_npu_crash_") }?.forEach { it.delete() }
        }
    }
}

/**
 * 首次 SNR 校验的结论（阈值与滞回同 [QnnVocoder.verdict]：≥20 dB 启用，<15 dB 禁用，中间沿用之前结论、没有按不启用）。
 * 通过写 <base>.check.json（之后不再校验），不通过写 <base>.fail.json（同一 App 版本不再试，重新打开开关清掉）。
 */
object TtsNpuVerdict {
    fun okFile(base: File) = File(base.path + ".check.json")
    fun passed(base: File): Boolean = runCatching { org.json.JSONObject(okFile(base).readText()).optBoolean("ok", false) }.getOrDefault(false)

    /** 记下校验结果，返回是否启用 */
    fun record(base: File, what: String, snr: Double?, detail: String, failFile: File): Boolean {
        val ok = snr != null && !snr.isNaN() && QnnVocoder.verdict(snr, null)
        val j = org.json.JSONObject().put("ok", ok).put("why", detail).put("snr", snr?.takeIf { it.isFinite() } ?: -1.0)
            .put("appVer", BuildConfig.VERSION_CODE.toLong()).put("ver", BuildConfig.VERSION_CODE.toLong()).put("soc", MtkVocoder.soc())
        runCatching { if (ok) okFile(base).writeText(j.toString()) else { okFile(base).delete(); failFile.writeText(j.toString()) } }
        L.i("$what 首次校验：$detail → ${if (ok) "通过" else "不通过，之后用 CPU（重新打开开关可重试）"}")
        return ok
    }
}
