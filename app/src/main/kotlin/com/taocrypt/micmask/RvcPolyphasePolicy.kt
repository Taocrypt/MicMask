package com.taocrypt.micmask

/** App runtime policy, separate from limited_structure graph validation. No persisted qualification. */
internal object RvcPolyphasePolicy {
    const val MAGIC = 0x504f4c59
    const val WIRE = 1
    const val VERSION = "ort-poly-app-v1"
    const val SAMPLES = 26400

    fun requested(value: Any?): Boolean = value == "optimized"
    /** Saved ON must not acquire ownership of a split/NPU native preparation. */
    fun hotOwner(requested: Boolean, backend: Int): Boolean = requested && backend == 1
    fun decode(magic: Int?, version: Int?, value: Int?): Boolean =
        magic == MAGIC && version == WIRE && value == 1
    /** At the known tune-tail cursor only. Never search arbitrary Parcel bytes for magic. */
    fun readTail(remainingBytes: Int, readInt: () -> Int): Boolean {
        if (remainingBytes !in 12..256) return false
        val magic = readInt(); val version = readInt(); val value = readInt()
        return decode(magic, version, value)
    }
    fun startRequest(hasTune: Boolean, read: ((Boolean) -> Unit) -> Unit): Boolean {
        var request = false
        if (hasTune) read { request = it }
        return request
    }
    fun endpointRequest(requested: Boolean, endpoint: Any?, verified: Any?): Boolean =
        requested && endpoint != null && endpoint === verified

    fun refusal(requested: Boolean, manualOrt: Boolean, frames: Int, blockSamples: Int,
                phaseLock: Boolean, compat: Boolean, split: Boolean, offline: Boolean,
                qualcomm: Boolean = true, mediaTek: Boolean = false): String? = when {
        !requested -> "off"
        !manualOrt -> "manual_ort_required"
        !supportedTier(qualcomm, frames, blockSamples, mediaTek) -> "unsupported_frame_tier"
        phaseLock -> "phase_lock"
        compat -> "compatibility_model"
        split -> "split_backend"
        // Offline/replay changes input pacing, not the full-ORT graph contract.
        else -> null
    }

    fun supportedTier(qualcomm: Boolean, frames: Int, blockSamples: Int, mediaTek: Boolean = false): Boolean =
        (frames == 55 && blockSamples == 24000) ||
            (mediaTek && !qualcomm && frames == 35 && blockSamples in setOf(12000, 14400))

    fun optimizerPolicy(qualcomm: Boolean, frames: Int): String =
        if (qualcomm && frames == 55) "loop2-noskip-1" else "main-all-opt"

    // Check complete tensor metadata and buffer before flattening/resampling/PCM.
    fun audio(shape: LongArray, floatType: Boolean, count: Int, samples: Int = SAMPLES, finite: () -> Boolean) {
        require(samples == 16800 || samples == 26400) { "audio_frame_contract" }
        require(floatType && shape.contentEquals(longArrayOf(1, 1, samples.toLong()))) { "audio_type_or_shape" }
        require(count == samples) { "audio_buffer_length" }
        require(finite()) { "audio_nonfinite" }
    }

    /** Frozen before measurements. Alternate order; retain every warmup and measured slow sample. */
    fun benefit(source: LongArray, candidate: LongArray): Boolean {
        require(source.size == 9 && candidate.size == 9 && source.all { it > 0 } && candidate.all { it > 0 })
        val a = source.sorted(); val b = candidate.sorted()
        return b[4].toDouble() <= a[4] * 0.97 && b[8] <= a[8]
    }
}

/** Local screening is not sustained qualification; an alarm retires only subsequent calls. */
internal class RvcPolyphaseWatch(private val sourceMedianNs: Long) {
    private val costs = LongArray(16)
    private var count = 0
    init { require(sourceMedianNs > 0) }
    fun observe(ns: Long): Boolean {
        require(ns > 0)
        costs[count % costs.size] = ns; count++
        return count % costs.size == 0 && costs.sorted()[8].toDouble() > sourceMedianNs * 1.20
    }
}
