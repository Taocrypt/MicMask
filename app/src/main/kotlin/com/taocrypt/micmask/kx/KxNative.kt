package com.taocrypt.micmask.kx

/** 原生 FX8010 解释器（libmicmask_vocoder.so 里的 kx/kx_engine.cpp）。加载失败时 [available] = false，由 [KxRefEngine] 顶上。 */
object KxNative {
    val available: Boolean by lazy { runCatching { System.loadLibrary("micmask_vocoder"); nCreate(IntArray(0)); true }.getOrDefault(false) }
    @JvmStatic external fun nCreate(img: IntArray): Long
    @JvmStatic external fun nFree(h: Long)
    @JvmStatic external fun nProcess(h: Long, buf: FloatArray, n: Int)
    @JvmStatic external fun nPush(h: Long, cmds: IntArray): Int
    @JvmStatic external fun nInstr(h: Long): Long
    @JvmStatic external fun nReg(h: Long, i: Int): Int
    /** test10：当前线程所在 CPU、亲和掩码（低 64 核位图，-1 = 读不到）、设亲和 */
    @JvmStatic external fun nCpu(): Int
    @JvmStatic external fun nGetAff(): Long
    @JvmStatic external fun nSetAff(bits: Long): Boolean
}
