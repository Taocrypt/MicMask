package micmask.core

import ai.onnxruntime.OrtSession

/**
 * 文件变声用的 ORT 会话设置（RVC 音色、SVC、声纹音色；原亚托莉句级引擎已于阶段 B5 移除）。
 *
 * 默认的 CPU 内存池（BFC arena）把每次推理用过的中间内存留在会话里不还，下一次输入更长、或几个合成块并发时再往上加；
 * 文件变声每次输入长度不同、句级管线 4 块并发，会话常驻时原生堆一次比一次高（真机 vivo V2329A 2731→3919→6567→7360→8159 MB，
 * 沙箱复现：句级同一段 5.1 s 连转，第 1、2 次各涨约 1.2 GB，关掉会话才回落）。
 * 文件变声不在乎每次 run 多几次 malloc，关掉内存池与内存规划，中间内存随 run 结束释放，常驻只剩权重。
 * 只改分配方式，不改计算：沙箱核对 HuBERT、RMVPE 开关前后输出逐位相同（合成器图里有随机激励，本来每次就不同）。实时通道不用这里。
 */
object FileVcOrt {
    fun applyFileMode(o: OrtSession.SessionOptions) {
        o.setCPUArenaAllocator(false)
        o.setMemoryPatternOptimization(false)
    }
}
