package com.taocrypt.micmask.inject

/**
 * r303 方案一 P0：蓝牙耳机麦（输入通道选「蓝牙耳机」、选中设备是蓝牙、SDK ≥ 31）的状态机。纯逻辑，不碰 Android、不调 tr()，JVM 单测。
 *
 * 依据 jooray/android-bluetooth-microphone（Pixel 10 Pro Fold，Android 17）：
 * - 蓝牙麦是通话麦，只有 VOICE_COMMUNICATION（源 7）拿得到；其它源静默录机身麦或全 0，且不报错；
 * - setCommunicationDevice 后要等通信设备真的切过去（约 3 s 内），再等约 500 ms 才开录；
 * - startRecording 后 1.7–3.5 s 读到的是空帧或精确 0，属正常建链；**不要重开流**（关流会释放路由、LE 重新建链，永远起不来）；
 * - 零值 / 卡顿判定只在第一次读到非零之后才做，之前只有一个宽限（8 s）；超时回退机身麦一次，本次不再切回。
 *
 * 状态：[State.OFF]（不是蓝牙路径，原逻辑照旧）→ [State.WAIT]（开录后到第一块非零，最长 [GRACE_MS]）→ [State.LIVE] / [State.FAIL]。
 * - WAIT：通用全 0 提示、MicZeroHint、ownDead / stuck 换源、被静音换源（含 A1）都关，只记日志；首帧看门狗放宽到 [GRACE_MS]；
 *   超时：本次变声第一次进 WAIT（还没 LIVE 过）→ 回退（[Kind.FALLBACK]）；LIVE 过以后的重建 / 按需占用切回 → 只记日志、按 LIVE 继续（[Kind.TIMEOUT_KEEP]）。
 * - LIVE：源 7 字间输出全 0 是正常的，不按全 0 重建；只有 read 出错或连续 > [LIVE_NODATA_MS] 没帧算故障。
 *   被系统静音：不换源，每次目标开麦最多一次「原源 7 重建」（[SilAct.REBUILD7]），仍静音就登记无障碍但源保持 7（[SilAct.A11Y_KEEP7]，每次开麦一次），再往后只提示。
 */
class BtMicPolicy {
    enum class State { OFF, WAIT, LIVE, FAIL }
    enum class Kind { NONE, LIVE, FALLBACK, TIMEOUT_KEEP, LAZY_ZERO, ZERO_HINT }
    /** [ms] = 从开录（或按需占用切到蓝牙）起的毫秒数；[firstFrameMs] = 第一帧（不论是否全 0）到达的毫秒数，-1 = 一帧都没有；[zeroBlocks] = WAIT 里读到的全 0 块数 */
    data class Ev(val kind: Kind, val ms: Long = 0L, val firstFrameMs: Long = -1L, val zeroBlocks: Int = 0) {
        /** 失败时读到的是什么：一帧都没有 = 空帧；有帧但全 0 = 全 0 */
        val what: String get() = if (firstFrameMs < 0) "空帧（一帧都没读到）" else "全 0（首帧 ${firstFrameMs}ms 到达，之后 $zeroBlocks 块全 0）"
    }
    enum class SilAct { NORMAL, LOG_ONLY, REBUILD7, A11Y_KEEP7, HINT_ONLY }
    /** 设备（AudioDeviceInfo 的 id / type / address） */
    data class Dev(val id: Int, val type: Int, val address: String)

    companion object {
        /** WAIT 段宽限：startRecording（或按需占用切到蓝牙）起到第一块非零最长等这么久 */
        const val GRACE_MS = 8000L
        /** 等通信设备就绪：每 50 ms 查一次 communicationDevice，最长 3 s；就绪后再等 500 ms 才开录 */
        const val READY_POLL_MS = 50L
        const val READY_MAX_MS = 3000L
        const val READY_SETTLE_MS = 500L
        /** LIVE 段：连续这么久读不到帧才算故障（原看门狗 0.6 s） */
        const val LIVE_NODATA_MS = 1000L
        /** 按需占用切到蓝牙后这么久仍全 0：只记日志，不回退 */
        const val LAZY_ZERO_MS = 2000L
        const val SRC_VOICE_COMM = 7
        /** TYPE_BLUETOOTH_SCO(7)、TYPE_BLE_HEADSET(26，API 31)、LE 助听器新类型 33（Android 17，见原文） */
        val BT_IN_TYPES = setOf(7, 26, 33)
        /** r303 之前（基线）的蓝牙输入类型：开关「蓝牙麦用通话录音（源 7）」关时用 */
        val BT_IN_TYPES_OLD = setOf(7, 26)
        val LE_TYPES = setOf(26, 33)

        /**
         * 走蓝牙专用路径：输入通道 = 蓝牙耳机（3）、选中的输入设备是蓝牙、SDK ≥ 31（setCommunicationDevice 路径）、本次变声没回退过。
         * r303b：[bt7] = 设置「蓝牙麦用通话录音（源 7）」（默认开）；关 → 恒为 false，完全走 r303 之前的旧蓝牙逻辑
         */
        fun applies(tuneMic: Int, devType: Int, sdk: Int, fellBack: Boolean, bt7: Boolean = true): Boolean =
            bt7 && tuneMic == 3 && devType in BT_IN_TYPES && sdk >= 31 && !fellBack

        /**
         * 本次变声的录音源是否锁在源 7：输入通道 = 蓝牙耳机、SDK ≥ 31、没回退，且当前录的是蓝牙麦或按需占用暂时回落机身麦（[btSession]）。
         * 锁住时 preOk（开局源 6 无障碍）、voip7 避让、被静音换源、串道 / 纯静音 / 数字静音换源都不把源 7 换走，只记日志
         */
        fun sourceLocked(tuneMic: Int, sdk: Int, fellBack: Boolean, btSession: Boolean, bt7: Boolean = true): Boolean =
            bt7 && tuneMic == 3 && sdk >= 31 && !fellBack && btSession

        /** r303b：开关「蓝牙麦用通话录音（源 7）」决定用哪组蓝牙输入类型（关 = 基线 {7, 26}） */
        fun inTypes(bt7: Boolean): Set<Int> = if (bt7) BT_IN_TYPES else BT_IN_TYPES_OLD

        /**
         * 等通信设备就绪的下一步：[elapsedMs] = 已等的毫秒数，[readyAtMs] = 第一次看到通信设备已是蓝牙的时刻（-1 = 还没）。
         * 返回还要睡多少毫秒；≤ 0 = 可以开录（就绪 + 500 ms 已到，或等满 3 s 超时）
         */
        fun readyNext(elapsedMs: Long, readyAtMs: Long): Long = when {
            readyAtMs >= 0 -> readyAtMs + READY_SETTLE_MS - elapsedMs
            elapsedMs >= READY_MAX_MS -> 0L
            else -> minOf(READY_POLL_MS, READY_MAX_MS - elapsedMs)
        }

        /** 按需占用：开麦重新建链后多久切首选设备。[readyAtMs] 同上；SDK < 31 不走这里（沿用 TargetOpenRules.btSwitchNow） */
        fun lazySwitchNow(elapsedMs: Long, readyAtMs: Long): Boolean =
            (readyAtMs >= 0 && elapsedMs - readyAtMs >= READY_SETTLE_MS) || elapsedMs >= READY_MAX_MS

        /** 选通信设备：先挑地址与当前媒体输出（API 33+ getAudioDevicesForAttributes(USAGE_MEDIA)）一致的蓝牙设备，再 LE（26/33），再 SCO（7） */
        fun pickComm(devs: List<Dev>, mediaAddrs: Collection<String>): Dev? {
            val bt = devs.filter { it.type in BT_IN_TYPES }
            val addrs = mediaAddrs.filter { it.isNotBlank() }.map { it.uppercase() }.toSet()
            return bt.firstOrNull { it.address.isNotBlank() && it.address.uppercase() in addrs }
                ?: bt.firstOrNull { it.type in LE_TYPES } ?: bt.firstOrNull { it.type == 7 } ?: bt.firstOrNull()
        }

        /** 选与通信设备同一副耳机的输入设备：地址相同优先，否则同类型，否则任一蓝牙输入 */
        fun pickInput(inputs: List<Dev>, comm: Dev?): Dev? {
            val bt = inputs.filter { it.type in BT_IN_TYPES }
            if (comm == null) return bt.firstOrNull()
            return bt.firstOrNull { comm.address.isNotBlank() && it.address.equals(comm.address, true) }
                ?: bt.firstOrNull { it.type == comm.type } ?: bt.firstOrNull()
        }

        /** LE 耳机（26/33）开录后放 3 s 静音 primer（部分 LE Audio HAL 没有播放就整段全 0） */
        fun needsPrimer(devType: Int): Boolean = devType in LE_TYPES
        const val PRIMER_MS = 3000L

        /** 状态行原文（App 侧 tr()；MicInjector 状态行注释里登记给 i18n_check） */
        const val TEXT_WAIT = "等待蓝牙麦…"
        const val TEXT_FAIL = "蓝牙麦没建立通话链路，已改用手机麦"
        /** 开局 8 s 有帧但全 0：不回退（源 7 开局不说话也可能是精确 0），只提示；读到非零即清除 */
        const val TEXT_ZERO = "蓝牙麦 8 秒没收到声音，说话试试；一直没声音请把输入通道改成机身麦"
    }

    @Volatile var state = State.OFF; private set
    private var openMs = 0L
    private var everLive = false
    private var canFallBack = false
    private var lazy = false
    private var lazyLogged = false
    private var zeroHinted = false
    private var firstFrameMs = -1L
    private var zeroBlocks = 0
    @Volatile private var rebuild7Used = false
    @Volatile private var a11yUsed = false
    /** 本次 WAIT 是不是按需占用切到蓝牙后进的（不重建录音） */
    val lazyWait: Boolean get() = state == State.WAIT && lazy

    /** 开始一次变声（或改了输入通道）：清空 */
    fun reset() {
        state = State.OFF; everLive = false; canFallBack = false; lazy = false; lazyLogged = false; zeroHinted = false
        firstFrameMs = -1L; zeroBlocks = 0; rebuild7Used = false; a11yUsed = false
    }

    /** 离开蓝牙路径（按需占用回落机身麦、输入通道改了、蓝牙断开）：WAIT / LIVE 判定停掉，LIVE 过的记录保留 */
    fun off() { if (state != State.FAIL) state = State.OFF; lazy = false }

    /** 蓝牙录音刚 startRecording（开局或重建）：进 WAIT。本次变声还没 LIVE 过才允许超时回退 */
    fun onOpen(nowMs: Long) {
        if (state == State.FAIL) return
        state = State.WAIT; openMs = nowMs; canFallBack = !everLive; lazy = false; lazyLogged = false; zeroHinted = false
        firstFrameMs = -1L; zeroBlocks = 0
    }

    /** 按需占用：已改首选设备切到蓝牙（不重建录音）。进 WAIT，超时不回退；2 s 仍全 0 记一次日志 */
    fun onLazySwitch(nowMs: Long) {
        if (state == State.FAIL) return
        state = State.WAIT; openMs = nowMs; canFallBack = false; lazy = true; lazyLogged = false; zeroHinted = false
        firstFrameMs = -1L; zeroBlocks = 0
    }

    /** 读到一块（[nonZero] = 块里有非零样本） */
    fun onFrames(nowMs: Long, nonZero: Boolean): Ev {
        if (state != State.WAIT) return Ev(Kind.NONE)
        val el = nowMs - openMs
        if (firstFrameMs < 0) firstFrameMs = el
        if (nonZero) { state = State.LIVE; everLive = true; lazy = false; return Ev(Kind.LIVE, el, firstFrameMs, zeroBlocks) }
        zeroBlocks++
        return timeout(el)
    }

    /** 没读到帧（首帧前的非阻塞轮询）：只查超时 */
    fun onPoll(nowMs: Long): Ev = if (state != State.WAIT) Ev(Kind.NONE) else timeout(nowMs - openMs)

    private fun timeout(el: Long): Ev {
        if (lazy && !lazyLogged && el >= LAZY_ZERO_MS) { lazyLogged = true; return Ev(Kind.LAZY_ZERO, el, firstFrameMs, zeroBlocks) }
        if (el < GRACE_MS || zeroHinted) return Ev(Kind.NONE)
        // 用户 12-29：有帧但全 0 不回退（源 7 开局不说话可能就是精确 0），只提示一次并继续等非零；一帧都没有才回退
        if (canFallBack && firstFrameMs >= 0) { zeroHinted = true; return Ev(Kind.ZERO_HINT, el, firstFrameMs, zeroBlocks) }
        return if (canFallBack) { state = State.FAIL; Ev(Kind.FALLBACK, el, firstFrameMs, zeroBlocks) }
        else { state = State.LIVE; lazy = false; Ev(Kind.TIMEOUT_KEEP, el, firstFrameMs, zeroBlocks) }
    }

    /** 蓝牙路径上（WAIT / LIVE）：通用全 0 提示、MicZeroHint、ownDead / stuck 换源都关（WAIT 是建链，LIVE 是源 7 字间全 0） */
    val quietZero: Boolean get() = state == State.WAIT || state == State.LIVE

    /** 首帧看门狗：WAIT 段放宽到 [GRACE_MS]，其它照旧 */
    fun firstFrameTimeoutMs(defMs: Long): Long = if (state == State.WAIT) GRACE_MS else defMs

    /** 主看门狗「读不到数据就停录重建」的阈值：WAIT 段 [GRACE_MS]，LIVE 段 [LIVE_NODATA_MS]，其它照旧 */
    fun noDataMs(defMs: Long): Long = when (state) {
        State.WAIT -> GRACE_MS
        State.LIVE -> maxOf(defMs, LIVE_NODATA_MS)
        else -> defMs
    }

    /** 目标开麦：每次开麦重新给一次「原源 7 重建」和一次「无障碍登记（源保持 7）」 */
    fun onTargetOpen() { rebuild7Used = false; a11yUsed = false }

    /** A1（开麦即被静音）在蓝牙下：WAIT 段关（只记日志）；LIVE 段可以提前，但仍按 [onSilenced] 只做原源 7 重建一次 */
    fun fastSilenceAllowed(): Boolean = state != State.WAIT

    /** 本机录音被系统静音（满 2 s，或 A1 提前）：问蓝牙路径怎么处理，并记下用掉的次数 */
    fun onSilenced(): SilAct = when (state) {
        State.OFF, State.FAIL -> SilAct.NORMAL
        State.WAIT -> SilAct.LOG_ONLY
        State.LIVE -> when {
            !rebuild7Used -> { rebuild7Used = true; SilAct.REBUILD7 }
            !a11yUsed -> { a11yUsed = true; SilAct.A11Y_KEEP7 }
            else -> SilAct.HINT_ONLY
        }
    }

    /** 状态行：WAIT 段显示「等待蓝牙麦…」 */
    fun statusText(): String? = if (state == State.WAIT) TEXT_WAIT else null
}

/**
 * r303b 第 2 项：蓝牙 WAIT / LIVE 段、目标在录（目标录音数 ≥ 1）时连续全 0 计时。满 [ZERO_TGT_MS] 状态行提示并附一键「改用机身麦」。
 * 目标没在录、或读到非零、或离开蓝牙 WAIT / LIVE 时清零并撤提示。纯逻辑，JVM 单测；只在读麦线程里调。
 * 开局「有帧全 0 只提示、空帧 8 s 回退」（[BtMicPolicy.onFrames]）照旧，与这里分开。
 */
class BtZeroWatch(private val limitMs: Long = ZERO_TGT_MS) {
    enum class Act { NONE, SHOW, CLEAR }
    companion object { const val ZERO_TGT_MS = 8000L }
    /** 提示正在显示（状态线程读） */
    @Volatile var shown = false; private set
    private var since = -1L

    /** 每读满一块：[btActive] = 蓝牙 WAIT / LIVE 段，[tgtRec] = 目标在录，[nonZero] = 块里有非零样本。返回要不要出 / 撤提示 */
    fun onBlock(nowMs: Long, btActive: Boolean, tgtRec: Boolean, nonZero: Boolean): Act {
        if (!btActive || !tgtRec || nonZero) {
            since = -1L
            if (shown) { shown = false; return Act.CLEAR }
            return Act.NONE
        }
        if (since < 0) since = nowMs
        if (!shown && nowMs - since >= limitMs) { shown = true; return Act.SHOW }
        return Act.NONE
    }
    /** 已累计的连续全 0 毫秒（日志用；没在计时为 0） */
    fun zeroMs(nowMs: Long): Long = if (since < 0) 0L else nowMs - since
    fun reset() { shown = false; since = -1L }
}

/** r303b：注入进程经状态字段 bthint= 报给 App 的一键提示（位 1 = 第 2 项目标在录全 0 满 8 s；位 2 = 第 6 项共用通话录音可能串音） */
object BtHintField {
    const val ZERO = 1
    const val SHARE = 2
    fun encode(zero: Boolean, share: Boolean): String = ((if (zero) ZERO else 0) or (if (share) SHARE else 0)).toString()
    /** 返回（全 0, 共用）；读不到 → 都是 false */
    fun parse(v: String?): Pair<Boolean, Boolean> { val n = v?.toIntOrNull() ?: 0; return (n and ZERO != 0) to (n and SHARE != 0) }
    /** 状态行原文（App 侧 tr()） */
    const val TEXT_ZERO = "蓝牙麦在目标录音时 8 秒没收到声音"
    const val TEXT_SHARE = "蓝牙麦和目标应用共用通话录音，可能串音"
    const val TEXT_BUTTON = "改用机身麦"
}

/**
 * r303b 第 6 项：蓝牙源 7 锁定下，目标也用源 7（看门狗串道 ownLoopReq 1/2/3、voipShareKnown 共用输入、本次 avoidVoip）——
 * 原本会换源的情况 r303 改成只记日志；现在再在状态行提示「蓝牙麦和目标应用共用通话录音，可能串音」+ 一键「改用机身麦」。
 * 每次变声最多提示一次；仍然不自动换源。纯逻辑，JVM 单测。
 */
class BtShareHint {
    /** 提示正在显示（状态线程读） */
    @Volatile var shown = false; private set
    private var used = false

    /** 遇到一次共用 / 串道（[locked] = 蓝牙源 7 锁定）。返回 true = 这次要出提示（本次变声第一次） */
    @Synchronized fun onConflict(locked: Boolean): Boolean {
        if (!locked || used) return false
        used = true; shown = true; return true
    }
    /** 撤掉提示（用户点了改用机身麦 / 输入通道改了），本次变声不再提示 */
    fun hide() { shown = false }
    /** 开始一次变声 */
    @Synchronized fun reset() { shown = false; used = false }

    companion object {
        /** 日志用：看门狗报的串道类型 */
        fun why(olr: Int): String = when (olr) {
            1 -> "本机录音（源 7）串进注入通道"
            2 -> "目标以源 7 开麦、本机已知两路源 7 会共用输入"
            3 -> "本机录音挂在注入通道"
            else -> "本次已确认源 7 与目标冲突"
        }
    }
}
