package com.taocrypt.micmask

import micmask.polyphase.PolyphaseCommon

/** Small bridge to the one Algorithm-owned graph implementation; no graph editing in the App. */
internal class RvcPolyphaseGraphs(source: ByteArray) : RvcPolyphaseSession.Diagnostics {
    // MISSING_METADATA is the exact normal-route absence result. Malformed or conflicting
    // existing records never fall through to the declarations-based family route.
    private val diagnostic = try { PolyphaseCommon.prepareRandomDiagnosticLimitedV2(source) }
        catch (e: PolyphaseCommon.ConversionException) {
            if (e.plan["code"] != "MISSING_METADATA" || e.plan["stage"] != "metadata") throw e
            PolyphaseCommon.prepare40kGeometryRandomDiagnosticLimitedV2(source)
        }
    override val validationVersion = diagnostic.validationVersion
    override val frames = diagnostic.frames
    override val outputSamples = diagnostic.outputSamples
    val formal = diagnostic.candidateFormalBytes()
    override val capture get() = diagnostic.sourceCaptureBytes()
    override val randomNames = diagnostic.randoms.map { it.outputTensor }
    init {
        check(validationVersion in setOf(PolyphaseCommon.LIMITED_V2_VERSION, PolyphaseCommon.GEOMETRY40K_VERSION)) { "diagnostic_validation_version" }
        check(source.contentEquals(diagnostic.sourceFormalBytes())) { "diagnostic_source_identity" }
    }
    override fun replay(shapes: Map<String, LongArray>): Pair<ByteArray, ByteArray> {
        val replay = diagnostic.replay(shapes.map { (name, dims) -> PolyphaseCommon.CapturedRandomShape(name, 1, dims.toList()) })
        check(replay.diagnosticOnly)
        check(replay.inputs.associate { it.outputTensor to it.dimensions }.all { (name, dims) -> dims == shapes[name]?.toList() })
        return replay.sourceBytes() to replay.candidateBytes()
    }
}
