package com.taocrypt.micmask.inject

/**
 * batch31（fb-1241 游戏无声）：本机录音串进注入通道 / 共用输入的决策逻辑。纯逻辑，不碰 Android API，JVM 单测 RecRouteTest。
 *
 * 背景（vivo V2546A + 暗区突围，实测）：本机用源 7（通话）时，游戏也以源 7 开麦，两路共用一条 VOIP_TX 输入，
 * AudioPolicy 把整条输入改到 REMOTE_SUBMIX（注入通道，设备类型 25）；游戏轨道 17–60 ms 就被移除，200 ms 一次的看门狗看不到，
 * 而本机录音一直挂在注入通道上（录到的是自己的输出），直到重开变声。
 */
object RecRoute {
    const val SRC_VOIP = 7
    const val DEV_SUBMIX = 25

    /**
     * 修法 1：目标没在录时也查本机录音设备。看门狗每 200 ms 喂一次；本机录音设备连续 [NEED] 次是注入通道就请求重建本机录音换源。
     * 返回 0 = 不动；1 = 本机是源 7（按「串进注入通道」处理，并记下本机型会共用输入）；3 = 本机不是源 7（非通话源串道，按 9 / 6 换）。
     */
    class OwnLoopWatch {
        companion object { const val NEED = 2; const val GAP_NS = 1_500_000_000L }
        private var run = 0
        private var lastNs = Long.MIN_VALUE
        /**
         * [ownDev] 本机录音设备类型（取不到 = null）；[src] 本机录音源；[pending] 已有未处理的换源请求；
         * [shareGaveUp] 非源 7 已把可换的源都试过（交给重新注册策略，这里不再请求）
         */
        fun feed(nowNs: Long, ownDev: Int?, src: Int, pending: Boolean, shareGaveUp: Boolean): Int {
            if (ownDev != DEV_SUBMIX) { run = 0; return 0 }
            if (++run < NEED || pending) return 0
            if (lastNs != Long.MIN_VALUE && nowNs - lastNs < GAP_NS) return 0
            if (src != SRC_VOIP && shareGaveUp) return 0
            run = 0; lastNs = nowNs
            return if (src == SRC_VOIP) 1 else 3
        }
        fun reset() { run = 0; lastNs = Long.MIN_VALUE }
    }

    /**
     * 修法 2：开局是否就不用源 7。[shareRec] / [silenceRec] 为 voip_share.txt / voip_silence.txt 的内容（没有文件 = null），
     * 每行开头是写入时的「厂商/型号」。先限：vivo / iQOO 上有任一记录即避开；其它机型只认写着本机厂商 / 型号的记录（文件被备份恢复到别的手机上不算）。
     */
    fun avoidVoipAtStart(src: Int, isVivo: Boolean, shareRec: String?, silenceRec: String?, manufacturer: String, model: String): Boolean {
        if (src != SRC_VOIP) return false
        val recs = listOfNotNull(shareRec, silenceRec)
        if (recs.isEmpty()) return false
        if (isVivo) return true
        val me = "$manufacturer/$model"
        return recs.any { r -> r.lineSequence().any { it.trim().startsWith("$me ") || it.trim() == me } }
    }

    /** 记录里写的「厂商/型号」（日志用，取第一行） */
    fun recModel(rec: String?): String = rec?.lineSequence()?.firstOrNull()?.trim()?.substringBefore(' ').orEmpty()

    /**
     * 修法 4：本机录音设备变化日志（旧 → 新）。变了才记；每分钟最多 [MAX_PER_MIN] 行，压下的次数记在下一行。
     * 返回要记的一行（null = 不记）。
     */
    class DevChange {
        companion object { const val MAX_PER_MIN = 20 }
        private var last: Int? = null
        private var started = false
        private var winStart = 0L; private var winN = 0; private var dropped = 0
        fun feed(nowMs: Long, dev: Int?): Pair<String, Boolean>? {
            if (!started) { started = true; last = dev; return null }
            if (dev == last) return null
            val old = last; last = dev
            if (nowMs - winStart >= 60_000L) { winStart = nowMs; winN = 0 }
            if (++winN > MAX_PER_MIN) { dropped++; return null }
            val extra = if (dropped > 0) "（前 1 分钟内另有 $dropped 次未记）" else ""
            dropped = 0
            return "本机录音设备 ${name(old)} → ${name(dev)}$extra" to (dev == DEV_SUBMIX)
        }
        fun reset() { last = null; started = false; winN = 0; dropped = 0 }
        private fun name(d: Int?) = when (d) { null -> "?"; DEV_SUBMIX -> "25(注入通道)"; 15 -> "15(机身麦)"; 3 -> "3(有线耳机)"; 22 -> "22(USB 耳机)"; 11 -> "11(USB 设备)"; 7 -> "7(蓝牙通话)"; else -> "$d" }
    }

    /** 一个目标录音会话（来自录音回调 / 系统录音列表） */
    data class Sess(val id: Int, val uid: Int, val src: Int, val pkg: String = "")

    /**
     * 修法 3 / 4：录音回调里跟踪目标会话的开始 / 结束。每次回调把当前目标会话列表喂进来：
     * 返回本次新出现的会话（[Delta.started]）和已结束、存活不足 [SHORT_MS] 的会话及存活时长（[Delta.shortEnded]）。
     */
    class SessTracker {
        companion object { const val SHORT_MS = 200L }
        class Delta(val started: List<Sess>, val shortEnded: List<Pair<Sess, Long>>)
        private val live = LinkedHashMap<Int, Pair<Sess, Long>>()
        fun feed(nowMs: Long, cur: List<Sess>): Delta {
            val ids = cur.map { it.id }.toSet()
            val started = cur.filter { it.id !in live }
            val ended = live.values.filter { it.first.id !in ids }
            for (s in started) live[s.id] = s to nowMs
            val short = ended.mapNotNull { (s, t0) -> val age = nowMs - t0; if (age < SHORT_MS) s to age else null }
            for ((s, _) in ended) live.remove(s.id)
            return Delta(started, short)
        }
        fun reset() = live.clear()
    }

    /** 限频：每分钟最多 [max] 次，压下的次数在下次放行时取走 */
    class RateGate(private val max: Int) {
        private var winStart = Long.MIN_VALUE; private var n = 0; private var dropped = 0
        /** 放行返回此前被压下的次数（≥ 0），不放行返回 -1 */
        fun allow(nowMs: Long): Int {
            if (winStart == Long.MIN_VALUE || nowMs - winStart >= 60_000L) { winStart = nowMs; n = 0 }
            if (++n > max) { dropped++; return -1 }
            val d = dropped; dropped = 0; return d
        }
    }
}
