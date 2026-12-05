package com.taocrypt.micmask.mtkprobe

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.BuiltinNpuAcceleratorProvider
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.NpuCompatibilityChecker
import com.taocrypt.micmask.HubertNpu
import com.taocrypt.micmask.QnnPack
import java.util.concurrent.Executors
import org.json.JSONObject

/** Private app process, so vendor native failures cannot kill the mic injector. */
class HubertNpuService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private var frontend: Runner? = null
    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != HubertNpu.PREPARE && code != HubertNpu.INFER) return super.onTransact(code, data, reply, flags)
            val callback = data.readStrongBinder() ?: return false
            val wave = if (code == HubertNpu.INFER) data.createFloatArray() else null
            worker.execute {
                val result = runCatching {
                    if (code == HubertNpu.PREPARE) {
                        if (frontend == null) frontend = loadFrontend()
                        FloatArray(0)
                    } else {
                        check(wave?.size == HubertNpu.WAVE)
                        checkNotNull(frontend).infer(checkNotNull(wave))
                    }
                }
                val message = Parcel.obtain()
                try {
                    message.writeString(result.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message}" }?.take(300))
                    result.getOrNull()?.let { message.writeFloatArray(it) }
                    runCatching { callback.transact(IBinder.FIRST_CALL_TRANSACTION, message, null, IBinder.FLAG_ONEWAY) }
                } finally { message.recycle() }
            }
            return true
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    private fun loadFrontend(): Runner {
        val started = System.nanoTime()
        val provider = BuiltinNpuAcceleratorProvider(this, NpuCompatibilityChecker.Mediatek)
        check(provider.isDeviceSupported()) { "LiteRT MediaTek provider is unavailable" }
        val meta = JSONObject(HubertNpu.manifest(this).readText())
        val file = HubertNpu.frontend(this)
        check(QnnPack.sha256(file) == meta.getString("frontendSha256")) { "Frontend model mismatch" }
        val env = Environment.create(provider)
        try {
            check(Accelerator.NPU in env.getAvailableAccelerators()) { "Environment reports no NPU" }
            val model = CompiledModel.create(file.absolutePath, CompiledModel.Options(Accelerator.NPU), env)
            try {
                val inputs = model.createInputBuffers()
                try {
                    val outputs = model.createOutputBuffers()
                    try {
                        check(inputs.size == 1 && outputs.size == 1)
                        Log.i("RVC-MTK-LIVE", "request=NPU createUs=${(System.nanoTime() - started) / 1000} providerDir=${provider.getLibraryDir()} partitions=unknown")
                        return Runner({ wave ->
                            inputs.single().writeFloat(wave)
                            model.run(inputs, outputs)
                            outputs.single().readFloat()
                        }, {
                            try { outputs.forEach { it.close() }; inputs.forEach { it.close() } }
                            finally { try { model.close() } finally { env.close() } }
                        })
                    } catch (t: Throwable) { outputs.forEach { it.close() }; throw t }
                } catch (t: Throwable) { inputs.forEach { it.close() }; throw t }
            } catch (t: Throwable) { model.close(); throw t }
        } catch (t: Throwable) { env.close(); throw t }
    }

    private class Runner(val infer: (FloatArray) -> FloatArray, val release: () -> Unit)

    override fun onDestroy() {
        worker.execute { frontend?.release?.invoke(); frontend = null }
        worker.shutdown()
        super.onDestroy()
    }
}
