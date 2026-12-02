package micmask.cli

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import micmask.core.BenchmarkSpeech
import micmask.core.VocoderSplit
import java.io.File
import java.nio.FloatBuffer

/** Compare the actual feat9 tensors before timing either graph. Only the public benchmark recording is used. */
fun main(args: Array<String>) {
    require(args.size == 2) { "Expected the dual-output HuBERT model and a scratch directory" }
    val source = File(args[0])
    val directory = File(args[1]).also { it.mkdirs() }
    require(source.isFile && directory.isDirectory)
    val derived = File.createTempFile("hubert-feat9-", ".onnx", directory)
    val env = OrtEnvironment.getEnvironment()
    val pcm = BenchmarkSpeech.read48k()
    val windows = List(6) { index ->
        val samples = 16320
        val start = (pcm.size - samples * 3) * index / 5
        FloatArray(samples) { i ->
            val j = start + i * 3
            (pcm[j] + pcm[j + 1] + pcm[j + 2]) / (3f * 32768f)
        }
    }
    fun features(model: File): List<IntArray> = OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(2)
        options.setInterOpNumThreads(1)
        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        env.createSession(model.absolutePath, options).use { session ->
            if (model == derived) check(session.outputNames == setOf("feat9"))
            windows.map { window ->
                OnnxTensor.createTensor(env, FloatBuffer.wrap(window), longArrayOf(1, window.size.toLong())).use { input ->
                    session.run(mapOf(session.inputNames.single() to input), setOf("feat9")).use { result ->
                        val output = (result[0] as OnnxTensor).floatBuffer
                        check(output.remaining() == 50 * 256)
                        IntArray(output.remaining()) { output.get().also { check(it.isFinite()) }.toRawBits() }
                    }
                }
            }
        }
    }
    try {
        VocoderSplit.writeHubertV1(VocoderSplit.map(source), derived)
        val reference = features(source)
        val candidate = features(derived)
        for (i in windows.indices) check(reference[i].contentEquals(candidate[i])) { "feat9 differed in window $i" }
        println("ORT ${env.version}: ${reference.sumOf { it.size }} bit-identical feat9 values in ${windows.size} windows")
    } finally {
        derived.delete()
    }
}
