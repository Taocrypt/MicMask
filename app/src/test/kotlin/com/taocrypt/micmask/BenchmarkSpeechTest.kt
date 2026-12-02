package com.taocrypt.micmask

import micmask.core.BenchmarkSpeech
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem

class BenchmarkSpeechTest {
    @org.junit.Test fun verifiesBenchmarkSpeech() {
        val resource = checkNotNull(BenchmarkSpeech::class.java.getResource("/micmask/bench-speech.wav"))
        val expected = AudioSystem.getAudioInputStream(resource).use { stream ->
            val f = stream.format
            check(f.encoding == AudioFormat.Encoding.PCM_SIGNED && f.sampleSizeInBits == 16 && !f.isBigEndian)
            check(f.channels == 1 && f.sampleRate == 48_000f && stream.frameLength == 288_000L)
            val pcm = ByteBuffer.wrap(stream.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            ShortArray(pcm.remaining()).also { pcm.get(it) }
        }
        check(expected.max() > 1024 && expected.min() < -1024)
        check(expected.contentEquals(BenchmarkSpeech.read48k()))
        println("Speech fixture passed: all ${expected.size} PCM16 samples match the JDK WAV decoder")
    }
}
