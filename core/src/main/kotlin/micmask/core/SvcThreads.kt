package micmask.core

/**
 * 文件变声 SVC 引擎的 CPU 线程（阶段 B6 / S0）：自动、2、4、6。
 *
 * 自动 = 不设线程数、不绑核，ORT 按物理核数开线程（8 核手机就是 8 个，大小核都用上，读码：ORT 默认 intra_op 线程数）。
 * 2 / 4 / 6 = ORT intra-op 线程数设成这个数，worker 线程绑到最高频的这几个核上（cpuinfo_max_freq 从高到低，同频按编号大的优先，
 * 安卓的大核一般编号靠后）；调用线程本身不绑，由系统调度。核不够时按实际可用核数截断。
 */
object SvcThreads {
    val CHOICES = intArrayOf(0, 2, 4, 6)

    fun clamp(n: Int): Int = if (n in CHOICES) n else 0

    /** 按最高频率从高到低挑 [n] 个核；[maxKhz] = 核编号 → cpuinfo_max_freq（读不到的核不参与） */
    fun fastest(maxKhz: Map<Int, Long>, n: Int): List<Int> =
        maxKhz.entries.sortedWith(compareByDescending<Map.Entry<Int, Long>> { it.value }.thenByDescending { it.key }).take(n).map { it.key }.sorted()

    /** ORT session.intra_op_thread_affinities：n−1 个 worker，每个都允许在 [cores] 上跑（编号从 1 起） */
    fun affinity(cores: List<Int>, threads: Int): String? =
        if (threads <= 1 || cores.isEmpty()) null else List(threads - 1) { cores.joinToString(",") { (it + 1).toString() } }.joinToString(";")

    /**
     * 日志用：这几个核是大核还是小核。[big] = 大核编号（CpuPin.bigCores 的判定，读 CPU part），为空时按频率：
     * 等于全机最高频的算大核，低于全机最低频 1.2 倍的算小核，其余算中核。
     */
    fun kind(cores: List<Int>, maxKhz: Map<Int, Long>, big: Collection<Int>): String {
        if (cores.isEmpty()) return "未知"
        val hi = maxKhz.values.maxOrNull() ?: return "未知"
        val lo = maxKhz.values.minOrNull() ?: return "未知"
        fun one(c: Int): String {
            val f = maxKhz[c] ?: return "?"
            return when {
                big.isNotEmpty() -> if (c in big) "大" else if (f <= lo * 1.2) "小" else "中"
                f >= hi -> "大"
                f <= lo * 1.2 -> "小"
                else -> "中"
            }
        }
        val g = cores.groupBy { one(it) }
        return listOf("大", "中", "小", "?").filter { it in g }.joinToString("+") { "${it}核${g.getValue(it).size}" }
    }
}
