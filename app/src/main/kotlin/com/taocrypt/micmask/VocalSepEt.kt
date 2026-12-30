package com.taocrypt.micmask

import micmask.core.VocalSep
import org.pytorch.executorch.EValue
import org.pytorch.executorch.Module
import org.pytorch.executorch.Tensor
import java.io.File
import java.nio.FloatBuffer

/**
 * 高质量档人声分离（nvs-p-v5）的 ExecuTorch 推理封装。
 *
 * 直接跑 NeriPlayer 发布页的原版 .pte（ExecuTorch + XNNPACK 单委托，8 位动态量化），不转换、不生成任何权重；
 * 运行时是 Maven Central 的 org.pytorch:executorch-android:1.5.1（BSD-3-Clause，随 APK，arm64-v8a），
 * 和上游 NeriPlayer CPU 运行时（nvs-runtime-executorch-1.5.1）、评估用的 Python executorch 1.5.1 是同一版本（.pte 头 ET12）。
 * 与 ONNX Runtime 同进程：两者各自一个 .so（libexecutorch.so / libonnxruntime.so），各带自己静态链接的 XNNPACK，互不依赖（共存未经真机验证）。
 *
 * 用法：[open] 一次（mmap 加载、加载 forward 方法，记加载耗时），逐窗 [run]，用完 [close]。不是线程安全的。
 */
internal class VocalSepEt private constructor(private val module: Module, val model: VocalSep.Model, val threads: Int, val loadMs: Long,
                                              val backends: String) : AutoCloseable {
    private val inBuf: FloatBuffer = Tensor.allocateFloatBuffer(model.spec)
    private val inT: Tensor = Tensor.fromBlob(inBuf, model.shape)
    private val out = FloatArray(model.spec)

    /** 一窗：spec（[VocalSep.Model.spec] 个 float，[1,4,bins,frames]）→ 模型输出（同形状；返回内部缓冲，下一窗会被覆盖） */
    fun run(spec: FloatArray): FloatArray {
        require(spec.size == model.spec) { "输入长度 ${spec.size} ≠ ${model.spec}" }
        inBuf.clear(); inBuf.put(spec); inBuf.rewind()
        val r = module.forward(EValue.from(inT))
        require(r.isNotEmpty() && r[0].isTensor) { "模型没有输出张量" }
        val t = r[0].toTensor()
        val sh = t.shape()
        require(sh.contentEquals(model.shape)) { "输出形状 ${sh.joinToString("x")} ≠ ${model.shape.joinToString("x")}" }
        t.copyDataInto(FloatBuffer.wrap(out))
        return out
    }

    override fun close() { runCatching { module.destroy() } }

    companion object {
        /** 打开 [file]（已校验的原版 .pte）。加载失败（库加载不了、.pte 版本不符、内存不够）抛异常，调用方回落标准档 */
        fun open(file: File, model: VocalSep.Model, threads: Int): VocalSepEt {
            require(model.runtime == VocalSep.Runtime.EXECUTORCH) { "${model.id} 不是 ExecuTorch 模型" }
            val t0 = System.currentTimeMillis()
            val m = Module.load(file.absolutePath, Module.LOAD_MODE_MMAP, threads.coerceIn(1, 8))
            try {
                m.loadMethod("forward")
                val be = runCatching { m.getMethodMetadata("forward").backends.joinToString("+") }.getOrDefault("?")
                return VocalSepEt(m, model, threads, System.currentTimeMillis() - t0, be)
            } catch (t: Throwable) { runCatching { m.destroy() }; throw t }
        }
    }
}
