package micmask.core

/** 同一份打包的人声用于各候选配置的回放，App 和 shell 进程均从自己的类加载器读取。 */
object BenchmarkSpeech {
    fun read48k(): ShortArray {
        val stream = checkNotNull(BenchmarkSpeech::class.java.getResourceAsStream("/micmask/bench-speech.wav")) {
            "缺少打包的测速人声 bench-speech.wav"
        }
        val wav = stream.use { Wav.read(it.readBytes()) }
        check(wav.sampleRate == 48_000 && wav.samples.size == 6 * 48_000) { "测速人声长度或采样率异常" }
        return ShortArray(wav.samples.size) { (wav.samples[it] * 32768f).toInt().toShort() }
    }
}
