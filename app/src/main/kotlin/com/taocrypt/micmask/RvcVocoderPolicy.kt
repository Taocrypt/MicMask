package com.taocrypt.micmask

internal object RvcVocoderPolicy {
    const val ID = "loop2-noskip-1"

    fun forModel(snapdragon: Boolean, name: String): String =
        if (snapdragon && (name == "atri48_stream_qdq.onnx" || name == "atri48_stream_b50_qdq.onnx")) ID else ""

    fun keySuffix(snapdragon: Boolean, names: Collection<String>) =
        if (names.any { forModel(snapdragon, it).isNotEmpty() }) "|cpu-vocoder=$ID" else ""
}
