package com.taocrypt.micmask.inject

/** Avoid the system PCM16 -> float staging tail loss during 48k -> 16k recording. */
internal object CaptureMixRate {
    data class Format(val source: Int, val rate: Int, val channels: Int)

    fun choose(formats: List<Format>, normalMode: Boolean): Int =
        if (normalMode && formats.singleOrNull()?.let { it.source == 1 && it.rate == 16000 && it.channels == 1 } == true) 32000 else 48000
}
