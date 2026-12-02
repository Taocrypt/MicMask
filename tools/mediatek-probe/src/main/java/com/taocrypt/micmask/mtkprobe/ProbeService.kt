package com.taocrypt.micmask.mtkprobe

import android.app.Service
import android.content.Intent
import android.net.Uri
import android.os.*
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Log
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.BuiltinNpuAcceleratorProvider
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.NpuCompatibilityChecker
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.Tensor
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil

/** Only this private process loads the optional driver. A driver crash leaves the verified CPU file intact. */
class ProbeService : Service() {
    companion object {
        const val CPU_READY = 1
        const val COMPLETE = 2
        private const val MAX_FLOATS = 2_000_000

        /** Messenger uses a framework class loader for its Bundle. Send only the callback's binder proxy. */
        fun callbackProxy(receiver: ResultReceiver): ResultReceiver {
            val parcel = Parcel.obtain()
            try {
                receiver.writeToParcel(parcel, 0)
                parcel.setDataPosition(0)
                return ResultReceiver.CREATOR.createFromParcel(parcel)
            } finally { parcel.recycle() }
        }
    }
    private val busy = AtomicBoolean()
    private val messenger by lazy {
        Messenger(Handler(Looper.getMainLooper()) { request ->
            val data = request.data
            @Suppress("DEPRECATION") val receiver = data.getParcelable<ResultReceiver>("receiver")
            if (receiver != null) {
                val post = { code: Int, text: String ->
                    Log.i("RVC-MTK-PROBE", text)
                    receiver.send(code, Bundle().apply { putString("line", text) })
                }
                if (!busy.compareAndSet(false, true)) post(COMPLETE, "实验进程正在运行另一项测试")
                else Thread({
                    try {
                        val inputs = fixtureFiles(Uri.parse(requireNotNull(data.getString("tree"))))
                        execute(inputs, data.getLong("id"), post)
                    } catch (e: Exception) {
                        post(COMPLETE, "selected=NONE CPU/输入失败 ${e.javaClass.simpleName}: ${e.message}")
                    } catch (e: LinkageError) {
                        post(COMPLETE, "selected=NONE LiteRT 加载失败 ${e.message}")
                    } finally { busy.set(false) }
                }, "rvc-litert-probe").start()
            }
            true
        })
    }
    override fun onBind(intent: Intent) = messenger.binder

    private fun execute(inputs: Map<String, Uri>, id: Long, post: (Int, String) -> Unit) {
        require(id > 0)
        val log = { msg: String -> post(0, msg) }
        val libDir = File(applicationInfo.nativeLibraryDir)
        log("run=$id soc=${Build.SOC_MANUFACTURER}/${Build.SOC_MODEL} model=${Build.MODEL} os=${Build.FINGERPRINT} " +
            "abi=${Build.SUPPORTED_ABIS.joinToString()} uid=${Process.myUid()} pid=${Process.myPid()} LiteRT=2.3.0")
        log("nativeLibraryDir=$libDir apkLibraries=${libDir.list().orEmpty().sorted()}")
        val model = File(cacheDir, "probe-stage.tflite")
        copyModel(inputs.getValue("stage.tflite"), model)
        try {
            val shape = Interpreter(model, Interpreter.Options().setNumThreads(1)).use { metadata ->
                require(metadata.inputTensorCount == 1 && metadata.outputTensorCount == 1) { "需要单输入、单输出的固定形状阶段" }
                fun elements(t: Tensor): Int {
                    val dims = t.shape()
                    require(t.dataType() == DataType.FLOAT32 && dims.isNotEmpty() &&
                        dims.all { it > 0 } && t.shapeSignature().all { it > 0 }) { "需要固定形状 FLOAT32 张量" }
                    val count = dims.fold(1) { total, dim -> Math.multiplyExact(total, dim) }
                    require(count in 1..MAX_FLOATS)
                    log("tensor=${t.name()} type=FLOAT32 shape=${dims.contentToString()} elements=$count")
                    return count
                }
                elements(metadata.getInputTensor(0)) to elements(metadata.getOutputTensor(0))
            }
            val input = readVector(inputs.getValue("input.f32"), shape.first)
            val reference = readVector(inputs.getValue("expected.f32"), shape.second)
            val cpu = Environment.create().use { runModel(it, Accelerator.CPU, model, input, reference, log) }
            val cpuFile = File(filesDir, "cpu-$id.f32")
            val bytes = ByteBuffer.allocate(cpu.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            bytes.asFloatBuffer().put(cpu)
            val pending = File(filesDir, "cpu-$id.tmp")
            pending.writeBytes(bytes.array())
            check(pending.renameTo(cpuFile)) { "无法保存 CPU 对照输出" }
            post(CPU_READY, "cpuVerified=true reference=desktop-ORT cpuOutput=${cpuFile.name}")
            try {
                val provider = BuiltinNpuAcceleratorProvider(this, NpuCompatibilityChecker.Mediatek)
                check(provider.isDeviceSupported()) { "LiteRT 未识别可用的 MediaTek 设备" }
                Environment.create(provider).use { env ->
                    val accel = env.getAvailableAccelerators()
                    log("providerDir=${provider.getLibraryDir()} available=$accel")
                    check(Accelerator.NPU in accel) { "环境没有报告 NPU" }
                    val output = runModel(env, Accelerator.NPU, model, input, cpu, log, reference)
                    val diff = difference(output, reference)
                    log("NPU-request vs desktop-ORT $diff")
                    check(diff.outside == 0) { "候选输出超出参考误差" }
                    log("nativeMappings=${mappings()}")
                }
                post(COMPLETE, "NPU 请求已实际调用且输出通过数值检查。delegatedNodes=unknown partitions=unknown " +
                    "CPU 参考保存在 ${cpuFile.name}，实际分区需另测。")
            } catch (e: Exception) {
                post(COMPLETE, "selected=CPU cpuOutput=${cpuFile.name} NPU 请求失败 ${e.javaClass.simpleName}: ${e.message}")
            } catch (e: LinkageError) {
                post(COMPLETE, "selected=CPU cpuOutput=${cpuFile.name} 驱动或适配库不可用 ${e.message}")
            }
        } finally { model.delete() }
    }

    private fun runModel(env: Environment, accelerator: Accelerator, file: File, input: FloatArray,
                         expected: FloatArray, log: (String) -> Unit, desktop: FloatArray? = null): FloatArray {
        val start = System.nanoTime()
        CompiledModel.create(file.absolutePath, CompiledModel.Options(accelerator), env).use { model ->
            log("requested=$accelerator createUs=${(System.nanoTime() - start) / 1000}")
            val ins = model.createInputBuffers()
            try {
                val outs = model.createOutputBuffers()
                try {
                    require(ins.size == 1 && outs.size == 1)
                    val invoke = mutableListOf<Long>()
                    val write = mutableListOf<Long>()
                    val read = mutableListOf<Long>()
                    val outside = IntArray(11)
                    var output = FloatArray(0)
                    repeat(outside.size) { i ->
                        val t0 = System.nanoTime()
                        ins.single().writeFloat(input)
                        val t1 = System.nanoTime()
                        model.run(ins, outs)
                        val t2 = System.nanoTime()
                        output = outs.single().readFloat()
                        val t3 = System.nanoTime()
                        val diff = difference(output, expected)
                        outside[i] = maxOf(diff.outside, desktop?.let { difference(output, it).outside } ?: 0)
                        if (i == 0) log("requested=$accelerator run=$i invokeUs=${(t2 - t1) / 1000} $diff")
                        if (accelerator == Accelerator.CPU && outside[i] != 0)
                            error("LiteRT CPU 与桌面参考超差 $diff")
                        if (i > 0) {
                            write.add((t1 - t0) / 1000); invoke.add((t2 - t1) / 1000); read.add((t3 - t2) / 1000)
                        }
                    }
                    fun p50p95(v: List<Long>) = v.sorted().let {
                        "${it[ceil(it.size * 0.5).toInt() - 1]}/${it[ceil(it.size * 0.95).toInt() - 1]}"
                    }
                    log("requested=$accelerator runs=${invoke.size} inputCopyUsP50/P95=${p50p95(write)} " +
                        "invokeUsP50/P95=${p50p95(invoke)} outputReadUsP50/P95=${p50p95(read)} " +
                        "verifiedRuns=${outside.count { it == 0 }}/${outside.size} worstOutside=${outside.max()}")
                    // A finite mismatch can be timed, but its tensor must never enter the selected path.
                    requireAccurateRuns(outside)
                    return output
                } finally { outs.forEach { it.close() } }
            } finally { ins.forEach { it.close() } }
        }
    }

    private fun fixtureFiles(tree: Uri): Map<String, Uri> {
        val names = setOf("stage.tflite", "input.f32", "expected.f32")
        val uris = mutableMapOf<String, Uri>()
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        contentResolver.query(children, arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(1)
                if (name in names) {
                    check(name !in uris) { "重复文件名 $name" }
                    uris[name] = DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
                }
            }
        }
        require(uris.keys == names) { "缺少文件 ${names - uris.keys}" }
        return uris
    }

    private fun copyModel(uri: Uri, file: File) {
        requireNotNull(contentResolver.openInputStream(uri)).use { src ->
            file.outputStream().use { dst ->
                val bytes = ByteArray(64 * 1024)
                var size = 0L
                while (true) {
                    val n = src.read(bytes)
                    if (n < 0) break
                    size += n
                    require(size <= 256L * 1024 * 1024) { "实验阶段模型超过 256 MiB" }
                    dst.write(bytes, 0, n)
                }
                require(size > 0)
            }
        }
    }

    private fun readVector(uri: Uri, elements: Int): FloatArray {
        val bytes = ByteArray(elements * 4)
        DataInputStream(requireNotNull(contentResolver.openInputStream(uri))).use {
            it.readFully(bytes); require(it.read() == -1) { "参考数据长度不匹配" }
        }
        return FloatArray(elements).also {
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(it)
            require(it.all(Float::isFinite)) { "参考数据包含非有限值" }
        }
    }

    private fun mappings(): String = runCatching {
        File("/proc/self/maps").useLines { lines ->
            lines.map { it.substringAfterLast(' ') }.filter { it.contains('/') && (
                it.contains("litert", true) || it.contains("neuron", true) || it.contains("neuropilot", true))
            }.distinct().toList().joinToString(",").ifEmpty { "unknown" }
        }
    }.getOrDefault("unknown")
}
