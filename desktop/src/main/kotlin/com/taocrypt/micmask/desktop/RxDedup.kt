package com.taocrypt.micmask.desktop

/**
 * 12-17（用户 20:21 日志，dev.66，未真机）：同一台手机两路音频去重。
 *
 * 读码确认的数据路径：电脑「发送」会话（电脑是客户端）在请手机代为变声 / 双向时也收音频，回调 DeskLink.onRxPcm；
 * 同一台手机自己的「发送」连进电脑「接收」（服务端会话），同样回调 onRxPcm。两条会话都写进同一个播放缓冲（单台时 playBuf），
 * 等于 2 倍实时：缓冲一直被撑满、MmPlayout 持续做漂移裁剪（日志每 10 秒 +约 10000 ms）→ 卡顿电音。
 * 另外 onRxPcm 里的 `rxVia !== s` 每包都在两条会话之间翻转，「在发送会话上回传声音（双向）」日志每包记一次（约 60 行/秒）。
 *
 * 规则：同一台手机（按设备 ID，取不到时按 名字@IP）在发送会话上回传时，发送会话那一路优先，丢弃它普通接收会话的音频
 * （连接不断、会话统计照常）；最近 [holdMs] 毫秒没再收到回传（关代为变声 / 发送停止）就恢复普通接收。
 * 别的手机不受影响（多台同时接收时照常混音）。纯逻辑、时间由调用方给，自测 rx-dedup 覆盖；不调 tr()。
 *
 * 12-18 selfloop：上面「回传优先」只在 [SelfLoop.preferBack] 为真时用（输入是电脑本机声源，或回传是另一台手机的代为变声结果）。
 * 否则用「普通接收优先」：[noteRx] 记下手机自己的发送，[onBackNormalFirst] 在它还在送时丢弃发送会话上的回传
 * （同样按设备、同样 [holdMs]），手机自己的发送停了回传才播放。两种模式不同时用于同一台手机。
 */
class RxDedup(val holdMs: Long = 1000L) {
    private val backAt = HashMap<String, Long>()
    private val dropping = HashSet<String>()
    /** 被丢弃的普通接收包数（日志 / 自测用） */
    @Volatile var dropped = 0L; private set

    /** 发送会话上收到 [key] 的一包回传；返回 true = 刚开始回传（状态变化，调用方记一次日志） */
    @Synchronized fun onBack(key: String, now: Long): Boolean {
        val was = backAt[key]?.let { now - it <= holdMs } == true
        backAt[key] = now
        return !was
    }

    /**
     * 普通接收会话上 [key] 的一包：0 = 照常播放；1 = 丢弃；2 = 丢弃，且是这次回传期间第一次丢（调用方记一次日志 / 改状态）
     */
    @Synchronized fun onRx(key: String, now: Long): Int {
        val t = backAt[key] ?: return 0
        if (now - t > holdMs) return 0
        dropped++
        return if (dropping.add(key)) 2 else 1
    }

    /** 回传停止超过 [holdMs] 的设备（每台只返回一次，返回后清掉）；第二项 = 这期间是否丢过它的普通接收 */
    @Synchronized fun expired(now: Long): List<Pair<String, Boolean>> {
        val gone = backAt.filter { now - it.value > holdMs }.keys.toList()
        return gone.map { k -> backAt.remove(k); k to dropping.remove(k) }
    }

    @Synchronized fun active(key: String, now: Long) = backAt[key]?.let { now - it <= holdMs } == true

    // ---- 12-18 selfloop：普通接收优先
    private val rxAt = HashMap<String, Long>()
    private val backDropping = HashSet<String>()
    /** 普通接收优先时被丢弃的回传包数（日志 / 自测用） */
    @Volatile var droppedBack = 0L; private set

    /** 普通接收优先：[key] 的普通接收（手机自己的发送）来了一包，照常播放；同时清掉回传优先时记的状态（模式切换） */
    @Synchronized fun noteRx(key: String, now: Long) { rxAt[key] = now; backAt.remove(key); dropping.remove(key) }

    /** 普通接收优先：发送会话上 [key] 的一包回传。0 = 播放（手机自己的发送没在送）；1 = 丢弃；2 = 丢弃且这期间第一次 */
    @Synchronized fun onBackNormalFirst(key: String, now: Long): Int {
        val t = rxAt[key]
        if (t == null || now - t > holdMs) { backDropping.remove(key); return 0 }
        droppedBack++
        return if (backDropping.add(key)) 2 else 1
    }

    @Synchronized fun clear() { backAt.clear(); dropping.clear(); rxAt.clear(); backDropping.clear() }
}
