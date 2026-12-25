package com.taocrypt.micmask

/** App runtime policy, separate from limited_structure graph validation. No persisted qualification. */
internal object RvcPolyphasePolicy {
    const val MAGIC = 0x504f4c59
    const val WIRE = 1
    const val VERSION = "ort-poly-app-v1"
    const val SAMPLES = 26400

    fun requested(value: Any?): Boolean = value == "optimized"
    fun decode(magic: Int?, version: Int?, value: Int?): Boolean =
        magic == MAGIC && version == WIRE && value == 1
    fun startRequest(hasTune: Boolean, read: ((Boolean) -> Unit) -> Unit): Boolean {
        var request = false
        if (hasTune) read { request = it }
        return request
    }
    fun endpointRequest(requested: Boolean, endpoint: Any?, verified: Any?): Boolean =
        requested && endpoint != null && endpoint === verified

    fun refusal(requested: Boolean, manualOrt: Boolean, frames: Int, blockSamples: Int,
                phaseLock: Boolean, compat: Boolean, split: Boolean, offline: Boolean): String? = when {
        !requested -> "off"
        !manualOrt -> "manual_ort_required"
        frames != 55 || blockSamples != 24000 -> "500ms_l55_required"
        phaseLock -> "phase_lock"
        compat -> "compatibility_model"
        split -> "split_backend"
        offline -> "offline"
        else -> null
    }

    // Check complete tensor metadata and buffer before flattening/resampling/PCM.
    fun audio(shape: LongArray, floatType: Boolean, count: Int, finite: () -> Boolean) {
        require(floatType && shape.contentEquals(longArrayOf(1, 1, SAMPLES.toLong()))) { "audio_type_or_shape" }
        require(count == SAMPLES) { "audio_buffer_length" }
        require(finite()) { "audio_nonfinite" }
    }

    /** Frozen before measurements. Alternate order; retain every warmup and measured slow sample. */
    fun benefit(source: LongArray, candidate: LongArray): Boolean {
        require(source.size == 9 && candidate.size == 9 && source.all { it > 0 } && candidate.all { it > 0 })
        val a = source.sorted(); val b = candidate.sorted()
        return b[4].toDouble() <= a[4] * 0.97 && b[8] <= a[8]
    }
}
