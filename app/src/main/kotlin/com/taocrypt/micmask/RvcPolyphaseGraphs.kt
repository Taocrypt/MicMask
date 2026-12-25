package com.taocrypt.micmask

import micmask.polyphase.PolyphaseCommon

/** Small bridge to the one Algorithm-owned graph implementation; no graph editing in the App. */
internal class RvcPolyphaseGraphs(source: ByteArray) : RvcPolyphaseSession.Diagnostics {
    private val diagnostic = PolyphaseCommon.prepareRandomDiagnosticLimitedV2(source)
    override val validationVersion = diagnostic.validationVersion
    val formal = diagnostic.candidateFormalBytes()
    override val capture get() = diagnostic.sourceCaptureBytes()
    override val randomNames = diagnostic.randoms.map { it.outputTensor }
    init {
        check(validationVersion == "ort-poly-limited-v2-unused-imports") { "diagnostic_validation_version" }
        check(source.contentEquals(diagnostic.sourceFormalBytes())) { "diagnostic_source_identity" }
    }
    override fun replay(shapes: Map<String, LongArray>): Pair<ByteArray, ByteArray> {
        val replay = diagnostic.replay(shapes.map { (name, dims) -> PolyphaseCommon.CapturedRandomShape(name, 1, dims.toList()) })
        check(replay.diagnosticOnly)
        check(replay.inputs.associate { it.outputTensor to it.dimensions }.all { (name, dims) -> dims == shapes[name]?.toList() })
        return replay.sourceBytes() to replay.candidateBytes()
    }
}
