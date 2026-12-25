package micmask.core

/**
 * 断流分计：应用欠载与设备欠载分开数（计划书阶段 2 第 5 条）。
 *
 * - 应用欠载：本进程输出环取空，交给注入轨道的这一帧（10 ms）不满。连续缺帧（含断流后重新预缓冲的等待）只算一次，
 *   缺帧总数另记在 [appMissingFrames]。
 * - 设备欠载：系统音频层报的欠载（AudioTrack.getUnderrunCount / AAudio getXRunCount），是累计值；
 *   这里按「来源」（轨道对象）取差累加，轨道重建或计数回退时重新取基准。从没读到过时 [device] = -1（未知）。
 *
 * 写线程（播放循环）调用 [appFrame] / [deviceSample]，其他线程只读计数。
 */
class UnderrunCounter {
    /** 应用欠载次数（连续缺帧算一次） */
    @Volatile var app = 0L; private set
    /** 应用欠载累计缺帧数 */
    @Volatile var appMissingFrames = 0L; private set
    /** 设备欠载次数；-1 = 还没读到过（不支持或没有轨道） */
    @Volatile var device = -1L; private set
    /** 当前是否处在一段连续缺帧里 */
    var inRun = false; private set

    private var devSource = 0
    private var devLast = -1L
    private var devSeen = false

    /**
     * 每帧调用一次：[missing] = 这一帧没送满。返回 true 表示开始了一段新的欠载（计数 +1）。
     */
    fun appFrame(missing: Boolean): Boolean {
        if (!missing) { inRun = false; return false }
        appMissingFrames++
        if (inRun) return false
        inRun = true; app++
        return true
    }

    /**
     * 读到一次系统累计欠载数 [total]（< 0 = 这次读不到，忽略）；[source] 标识轨道（如 System.identityHashCode）。
     * 第一次见到的轨道只取基准（之前的欠载不算本次）；之后换了轨道按新轨道从 0 起算；同一轨道 [deviceGone] 后回来或计数回退时重新取基准。
     * 返回本次新增的设备欠载数。
     */
    fun deviceSample(source: Int, total: Long): Long {
        if (total < 0) return 0
        if (device < 0) device = 0
        if (devLast < 0 || source != devSource) {
            // 第一次见到轨道、或同一条轨道断开后又回来：只取基准；换了新轨道：新轨道从 0 起算
            val add = if (devSeen && source != devSource) total else 0L
            devSeen = true; devSource = source
            devLast = total; device += add
            return add
        }
        if (total < devLast) { devLast = total; return 0 }
        val add = total - devLast
        devLast = total; device += add
        return add
    }

    /** 轨道没了（如走共享通道或已停止）：下次读到时按新轨道起算 */
    fun deviceGone() { devLast = -1 }

    /** 「应用 x / 设备 y」，设备未知时显示「—」 */
    fun label(): String = label(app, device)

    companion object {
        fun label(app: Long, device: Long): String = "应用 $app / 设备 ${if (device < 0) "—" else device.toString()}"
    }
}
