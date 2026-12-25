package com.taocrypt.micmask

import android.content.Context
import android.os.Process
import micmask.core.CpuPolicy
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Local debug executable, not an exported component or Binder command. Fixed materials and four arms only. */
object PolyphaseReviewMain {
    @JvmStatic fun main(args: Array<String>) {
        check(BuildConfig.DEBUG && Process.myUid() == 2000) { "debug_shell_only" }
        require(args.size == 1 && args[0] in setOf("01-off", "02-on", "03-on", "04-off"))
        // Same package-classloader/native-library setup as ShellMain, without creating InjectorService or a microphone.
        android.os.Looper.prepareMainLooper()
        val at = Class.forName("android.app.ActivityThread")
        val thread = at.getMethod("systemMain").invoke(null)
        val sys = at.getMethod("getSystemContext").invoke(thread) as Context
        val ctx = sys.createPackageContext(BuildConfig.APPLICATION_ID, Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY)
        ctx.classLoader.loadClass("com.taocrypt.micmask.PolyphaseReviewWorker")
            .getMethod("runArm", String::class.java).invoke(null, args[0])
    }
}

object PolyphaseReviewWorker {
    @JvmStatic fun runArm(arm: String) {
        check(BuildConfig.DEBUG && Process.myUid() == 2000)
        require(arm in setOf("01-off", "02-on", "03-on", "04-off"))
        val root = File("/data/local/tmp/micmask-polyphase-review").canonicalFile
        check(root.path == "/data/local/tmp/micmask-polyphase-review") { "review_root" }
        // A distinct output generation preserves every original 256 MiB fixture result.
        val literalOutputRoot = File(root, "prodheap-v1")
        val outputRoot = literalOutputRoot.canonicalFile
        check(outputRoot.path == literalOutputRoot.absolutePath && outputRoot.parentFile == root &&
            (outputRoot.isDirectory || outputRoot.mkdir())) { "production_heap_output_root" }
        val out = File(outputRoot, arm)
        check(!out.exists() && out.mkdir()) { "arm_already_exists_or_unwritable" }
        val started = System.nanoTime()
        val log = File(out, "events.txt")
        fun event(text: String) { synchronized(log) { val line = "${System.nanoTime() - started} $text"; log.appendText("$line\n"); println(line) } }
        val runtime = Runtime.getRuntime()
        val beforeMax = runtime.maxMemory()
        // Mirror existing InjectorService.hiddenApiOnce + liftHeapLimit; do not set Xmx
        // or construct InjectorService (which would register an injector and guard).
        val exemptions = runCatching {
            val vm = Class.forName("dalvik.system.VMRuntime")
            val rt = vm.getMethod("getRuntime").invoke(null)
            vm.getMethod("setHiddenApiExemptions", Array<String>::class.java).invoke(rt, arrayOf("L"))
        }
        val heapInit = runCatching {
            val vm = Class.forName("dalvik.system.VMRuntime")
            val rt = vm.getMethod("getRuntime").invoke(null)
            vm.getMethod("clearGrowthLimit").invoke(rt)
        }
        event("stage=production_heap_init beforeMaxBytes=$beforeMax afterMaxBytes=${runtime.maxMemory()} exemptionsSucceeded=${exemptions.isSuccess} clearGrowthLimitSucceeded=${heapInit.isSuccess}")
        exemptions.exceptionOrNull()?.let { event("heap_exemptions_error=${it.javaClass.name}:${it.message}") }
        heapInit.exceptionOrNull()?.let {
            File(out, "heap-init-failure.txt").writeText(it.stackTraceToString())
            throw IllegalStateException("production_heap_initialization_failed", it)
        }
        val models = mapOf(ModelStore.HUBERT to "hubert_dyn8.onnx", ModelStore.RMVPE to "rmvpe_q8.onnx",
            "micmask_stream_b50_qdq.onnx" to "source.onnx").mapValues { (_, name) ->
            File(root, "models/$name").canonicalFile.also {
                check(it.parentFile == File(root, "models") && it.isFile && it.length() > 0) { "review_model_missing" }
                event("material=${it.name} bytes=${it.length()} modified=${it.lastModified()}")
            }
        }
        val pcm = File(root, "dim48.pcm").canonicalFile
        check(pcm.parentFile == root && pcm.length() == 1152000L) { "public_dim48_complete_required" }
        val raw = pcm.readBytes()
        val shorts = ShortArray(raw.size / 2)
        ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
        val enabled = arm.endsWith("-on")
        event("identity pid=${Process.myPid()} uid=${Process.myUid()} startStat=${File("/proc/self/stat").readText()} build=${BuildConfig.BUILD_STAMP} ort=${ai.onnxruntime.OrtEnvironment.getEnvironment().version} request=$enabled")
        val previousSink = L.sink
        L.sink = { level, text -> event("$level $text") }
        val engine = LiveRvc { models[it] }
        var producedSamples = 0L; var pushes = 0
        val output = File(out, "produced.pcm").outputStream().buffered()
        try {
            engine.synthesisReviewTrace { event(it) }
            engine.configureTrial(RvcProfile("micmask_stream_b50_qdq.onnx", 500, "ORT", 3, 4, false, CpuPolicy.SYSTEM))
            engine.requestSynthesisOptimization(enabled)
            event("stage=load_begin inputSamples=${shorts.size} backend=ORT blockMs=500 featThreads=3 synThreads=4 placement=SYSTEM")
            engine.load({ event("load=$it") })
            event("stage=load_end status=${engine.synthesisStatus} resources=${engine.synthesisReviewResources()}")
            val result = engine.replaySpeech(shorts, 1, "public-dim48-complete", produced = { block ->
                if (pushes == 0) event("stage=first_push")
                val bytes = ByteArray(block.size * 2)
                ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(block)
                output.write(bytes); producedSamples += block.size; pushes++
            })
            event("stage=replay_end result=$result pushes=$pushes producedSamples=$producedSamples status=${engine.synthesisStatus}")
        } catch (t: Throwable) {
            event("stage=failed type=${t.javaClass.name} message=${t.message}")
            File(out, "failure.txt").writeText(t.stackTraceToString())
            throw t
        } finally {
            try { engine.release(); event("stage=released resources=${engine.synthesisReviewResources()}") }
            finally {
                try {
                    output.close()
                    val status = runCatching {
                        File("/proc/self/status").readLines().filter {
                            it.startsWith("VmHWM:") || it.startsWith("VmRSS:")
                        }.joinToString(";")
                    }.getOrElse { "UNKNOWN:${it.javaClass.simpleName}" }
                    event("stage=terminal_memory javaUsedBytes=${runtime.totalMemory() - runtime.freeMemory()} javaMaxBytes=${runtime.maxMemory()} kernelStatus=$status")
                } finally { L.sink = previousSink }
            }
        }
        File(out, "completed.txt").writeText("one arm; no retries; request=$enabled producedSamples=$producedSamples pushes=$pushes\n")
    }
}
