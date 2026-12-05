package com.taocrypt.micmask

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import org.json.JSONObject

internal object HubertNpu {
    const val PREF = "mtk_hubert_realtime"
    private const val SPEC = "mtk-hubert/hubert_hybrid.json"
    const val TAIL = "hubert_encoder.onnx"
    const val FRONT = "hubert_frontend.tflite"
    const val META = "hubert_hybrid.json"
    const val PREPARE = IBinder.FIRST_CALL_TRANSACTION
    const val INFER = PREPARE + 1
    const val FRAMES = 50
    const val WIDTH = 512
    const val WAVE = 16_320

    fun supported() = BuildConfig.DIMENSITY_HUBERT_NPU && android.os.Build.VERSION.SDK_INT >= 31 && CpuPin.mediaTek
    private data class Model(val name: String, val size: Long, val hashKey: String)
    private val models = listOf(
        Model(TAIL, 106_432_074, "encoderSha256"),
        Model(FRONT, 16_828_960, "frontendSha256"),
    )
    private fun dir(context: Context) = File(context.filesDir, "mtk-hubert-v1")
    fun frontend(context: Context) = File(dir(context), FRONT)
    fun manifest(context: Context) = File(dir(context), META)
    fun available(context: Context) = manifest(context).isFile && models.all { model ->
        File(dir(context), model.name).length() == model.size
    }
    fun enabled(context: Context) = supported() && available(context) && Prefs.main(context).getBoolean(PREF, false)

    @Synchronized fun importModels(context: Context, uri: Uri) {
        check(supported())
        val spec = context.assets.open(SPEC).bufferedReader().use { it.readText() }
        val meta = JSONObject(spec)
        val target = dir(context)
        check(target.isDirectory || target.mkdirs()) { tr("无法创建 NPU 模型目录") }
        val input = requireNotNull(context.contentResolver.openInputStream(uri)) { tr("文件无法读取，请保存到下载目录后再选择") }
        installArchive(input, target, models.associate { it.name to (it.size to meta.getString(it.hashKey)) })
        writeAtomic(manifest(context)) { it.writeText(spec) }
    }

    internal fun installArchive(input: InputStream, target: File, expected: Map<String, Pair<Long, String>>) {
        val remaining = expected.toMutableMap()
        ZipInputStream(input.buffered()).use { zip ->
            val buffer = ByteArray(64 * 1024)
            var extras = 0L
            var entries = 0
            while (remaining.isNotEmpty()) {
                val entry = zip.nextEntry ?: break
                check(++entries <= 128) { "ZIP 内文件过多" }
                val name = entry.name.substringAfterLast('/')
                val model = remaining[name]?.takeUnless { entry.isDirectory }
                if (model == null) {
                    while (true) {
                        val count = zip.read(buffer)
                        if (count < 0) break
                        extras += count
                        check(extras <= 1_048_576) { "ZIP 内有较大的无关文件，请选择天玑 HuBERT 模型 ZIP" }
                    }
                    continue
                }
                val (size, hash) = model
                // Only the expected filename is used for storage, even when the ZIP contains paths.
                writeAtomic(File(target, name)) { temp ->
                    var left = size
                    temp.outputStream().use { output ->
                        while (left > 0) {
                            val count = zip.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                            if (count <= 0) throw IOException("模型文件不完整：$name")
                            output.write(buffer, 0, count)
                            left -= count
                        }
                        check(zip.read() == -1) { "模型文件大小不符：$name" }
                    }
                    check(QnnPack.sha256(temp) == hash) { "模型 SHA-256 校验失败：$name" }
                }
                remaining.remove(name)
            }
        }
        check(remaining.isEmpty()) { "ZIP 缺少模型文件：${remaining.keys.joinToString()}" }
    }

    fun encoderFiles(context: Context): List<Pair<String, File>> {
        check(available(context)) { "HuBERT NPU models are missing" }
        return listOf(TAIL to File(dir(context), TAIL), META to manifest(context))
    }

    fun request(peer: IBinder, code: Int, wave: FloatArray? = null): FloatArray {
        check(peer.isBinderAlive) { "NPU worker has exited" }
        val done = CountDownLatch(1)
        var answer: FloatArray? = null
        var failure: String? = null
        val callback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != IBinder.FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
                failure = data.readString()
                if (failure == null) answer = data.createFloatArray()
                done.countDown()
                return true
            }
        }
        val data = Parcel.obtain()
        try {
            data.writeStrongBinder(callback)
            if (code == INFER) data.writeFloatArray(requireNotNull(wave))
            check(peer.transact(code, data, null, IBinder.FLAG_ONEWAY)) { "NPU worker transaction rejected" }
        } finally { data.recycle() }
        val timeoutMs = if (code == PREPARE) 8_000L else 120L
        check(done.await(timeoutMs, TimeUnit.MILLISECONDS)) { "NPU worker timed out after ${timeoutMs}ms" }
        check(failure == null) { failure.orEmpty() }
        return checkNotNull(answer).also {
            check(it.size == if (code == PREPARE) 0 else FRAMES * WIDTH) { "Invalid NPU response size" }
        }
    }
}

/** The APK's app-UID worker owns vendor code. The shell passes only a PCM window and receives floats. */
internal class HubertNpuBinding private constructor(private val context: Context) : Closeable, ServiceConnection {
    private val ready = CountDownLatch(1)
    @Volatile var peer: IBinder? = null
        private set
    private var bound = false

    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        peer = service
        ready.countDown()
    }
    override fun onServiceDisconnected(name: ComponentName) { peer = null }
    override fun onNullBinding(name: ComponentName) { ready.countDown() }
    override fun onBindingDied(name: ComponentName) { peer = null; ready.countDown() }

    @Synchronized override fun close() {
        if (bound) { context.unbindService(this); bound = false }
        peer = null
    }

    companion object {
        fun open(context: Context): HubertNpuBinding {
            val binding = HubertNpuBinding(context.applicationContext)
            val intent = Intent().setClassName(context.packageName, "com.taocrypt.micmask.mtkprobe.HubertNpuService")
            binding.bound = context.applicationContext.bindService(intent, binding, Context.BIND_AUTO_CREATE)
            try {
                check(binding.bound && binding.ready.await(2, TimeUnit.SECONDS) && binding.peer != null) { "NPU worker unavailable" }
                return binding
            } catch (e: Exception) {
                binding.close()
                throw e
            }
        }

    }
}
