package com.taocrypt.micmask

/** NPU 版 RMVPE（天玑 [MtkRmvpe] / 骁龙 [QnnRmvpe]）：flat = Rmvpe.padMel 的 [mel][帧] 展平（帧数 t）→ salience [t·360] */
interface NpuRmvpe : java.io.Closeable {
    val t: Int
    var desc: String
    fun run(flat: FloatArray): FloatArray
}
